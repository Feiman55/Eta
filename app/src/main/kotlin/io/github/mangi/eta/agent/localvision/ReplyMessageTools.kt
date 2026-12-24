package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.view.Display
import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * [Eta-Fork][LocalVision] 虚拟屏「回消息」确定性工具（准备 / 确认两段式）。
 *
 * 设计边界（与 LocalVisionTools 同源，删除本文件并撤销 Catalog / LocalTools /
 * Requirements 中带 [LocalVision] 的接入点即可整体抛弃）：
 * - reply_message 只做「准备」：定位会话、核对对象、切输入模式、粘贴文字，然后停下把实际结果
 *   交回模型核对，绝不发送。confirm_send 才执行不可逆的发送动作。
 * - 发送前必须由模型核对 contact_seen / text_seen 与自己传入的参数是否一致；这是硬闸，工具不越过。
 * - 只在虚拟屏（displayId != DEFAULT_DISPLAY）生效；非虚拟屏返回 need_decision 并明确引导先用
 *   launch_app(display=auto) 启动到后台虚拟屏，不替模型做应用启动决策。
 * - 全程本地 OCR，不上传截图、不消耗图像 token；OCR 结果只在工具内部用，核对信息以文本交回。
 * - 三态返回：success / need_decision / failed。拿不准一律交回模型，失败绝不自动重发。
 */
internal object ReplyMessageTools {
    const val TOOL_REPLY_MESSAGE = "reply_message"
    const val TOOL_CONFIRM_SEND = "confirm_send"

    private const val TAG = "ReplyMessage"
    private const val MAX_CLIPBOARD_CHARS = 4000
    private const val MAX_OCR_BOXES = 60
    private const val SETTLE_MS = 450
    private const val LOCATE_ATTEMPTS = 3
    private const val TOP_Y_RATIO = 0.18f
    private const val BOTTOM_Y_RATIO = 0.80f

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_REPLY_MESSAGE,
                description =
                    "准备一条文字消息（仅后台虚拟屏场景；若目标应用尚未在虚拟屏，请先用 launch_app 的 display=auto 启动到后台虚拟屏，启动后直接调用本工具，无需先用 observe_screen 查看界面或无障碍节点）。" +
                    "当你能确定「发给谁、发什么」时调用：contact 传联系人显示名，text 传要发送的原文；工具会自行用本地 OCR 定位会话并核对对象。" +
                    "工具在设备端用本地 OCR 自行定位会话、核对对象、切换文字输入模式并粘贴文字，不上传截图、不消耗图像 token；" +
                    "若当前是语音输入界面，请先点底部小键盘图标（该图标无文字，本工具无法定位），点后界面会变成「按住 转文字」，此时直接调用本工具即可，" +
                    "工具会自动点一次「按住 转文字」激活文字输入框再粘贴，你不要自己点它、也不要自己输入文字。" +
                    "但【不会发送】。返回 status=need_confirm 时附上实际会话对象与实际粘贴内容，你必须先核对它们与你传入的 contact/text 是否一致；" +
                    "核对只看核心文字是否一致：OCR 附带的括号、标点、空格属于噪声，不要因多了这类符号就判为不一致；但少字、多字、错字必须判为不一致。" +
                    "一致才调用 confirm_send 发送，不一致请用常规 GUI 步骤纠正，不要发送。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "contact",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "目标联系人的显示名称，必填。"),
                            )
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "要发送的消息原文，必填。"),
                            ),
                    )
                    .put("required", JSONArray().put("contact").put("text")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = TOOL_CONFIRM_SEND,
                description =
                    "确认并发送上一步 reply_message 已粘贴好的消息（仅后台虚拟屏，且必须已调用 reply_message 并核对无误）。" +
                    "contact 传回你核对过的联系人显示名，text 传回你核对过的原文。" +
                    "点击发送前工具会用同一帧本地 OCR 再次复核顶部会话对象与底部输入内容，发现已切换会话或正文不在才停止发送并交回你处理；" +
                    "这是不可逆动作：只有你确认对象与内容都正确后才调用；返回 status=success 表示已发送，" +
                    "need_decision 表示发送前复核未通过或无法确认发送结果（请查看界面，工具不会自动重发），failed 表示失败。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "contact",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "已核对过的目标联系人显示名，必填，用于发送前复核会话对象。"),
                            )
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "已核对过的消息原文，必填，用于发送前复核与发送后核对。"),
                            ),
                    )
                    .put("required", JSONArray().put("contact").put("text")),
            ),
        )
    }

    fun execute(
        context: Context,
        toolName: String,
        args: JSONObject,
        deviceController: RootShellDeviceController,
        displayId: Int,
    ): String {
        val text = args.optString("text", "")
        if (text.isEmpty()) return result(toolName, "failed", code = "INVALID_ARGUMENT", message = "text 不能为空")
        if (text.length > MAX_CLIPBOARD_CHARS) {
            return result(toolName, "failed", code = "TEXT_TOO_LONG", message = "text 超过 $MAX_CLIPBOARD_CHARS 字符上限")
        }
        if (displayId == Display.DEFAULT_DISPLAY) {
            return result(
                toolName,
                "need_decision",
                message = "当前不在后台虚拟屏。请先用 launch_app 的 display=auto 把目标应用启动到后台虚拟屏，" +
                    "启动后直接调用本工具即可，无需先 observe_screen；本工具不会替你决定启动哪个应用。",
            )
        }
        return try {
            if (toolName == TOOL_CONFIRM_SEND) {
                confirmSend(context, deviceController, displayId, args.optString("contact", "").trim(), text)
            } else {
                prepare(context, deviceController, displayId, args.optString("contact", "").trim(), text)
            }
        } catch (t: Throwable) {
            val top = t.stackTrace.firstOrNull()?.toString() ?: "no-stack"
            AndroidAgentLogger.error("$TAG tool=$toolName outcome=exception type=${t.javaClass.simpleName} msg=${t.message} top=$top", t)
            result(toolName, "failed", code = "EXCEPTION", message = "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 第一阶段：进会话、切模式、粘贴文字，停下交回模型核对，绝不发送。 */
    private fun prepare(
        context: Context,
        device: RootShellDeviceController,
        displayId: Int,
        contact: String,
        text: String,
    ): String {
        if (contact.isEmpty()) return result(TOOL_REPLY_MESSAGE, "failed", code = "INVALID_ARGUMENT", message = "contact 不能为空")

        // 启动到虚拟屏后界面可能尚未渲染完，首次抓屏容易拿到空白/加载中画面。
        // 定位会话做最多 LOCATE_ATTEMPTS 次「截图→OCR→匹配」重试，只读不写，安全。
        var listObs: RootShellDeviceController.Observation? = null
        var listBoxes: List<LocalOcr.TextBox> = emptyList()
        var target: LocalOcr.TextBox? = null
        for (attempt in 1..LOCATE_ATTEMPTS) {
            val obs = observe(device, displayId)
            if (obs == null) {
                if (attempt == LOCATE_ATTEMPTS) return result(TOOL_REPLY_MESSAGE, "failed", code = "SCREENSHOT_UNAVAILABLE", message = "无法获取当前界面截图")
                wait(device)
                continue
            }
            val boxes = ocr(context, obs).orEmpty()
            val match = bestMatch(boxes, contact)
            if (match != null) {
                listObs = obs
                listBoxes = boxes
                target = match
                break
            }
            listObs = obs
            listBoxes = boxes
            if (attempt < LOCATE_ATTEMPTS) wait(device)
        }
        val targetBox = target ?: return needDecision(
            TOOL_REPLY_MESSAGE,
            "没找到联系人「$contact」；请确认名称，或改用常规 GUI 步骤。本工具未做任何改动。",
            listBoxes, listObs?.coordinateSpace,
        )
        val p1 = toPoint(targetBox.centerX, targetBox.centerY, listObs!!.coordinateSpace)
        device.tap(p1.x, p1.y, displayId)
        wait(device)

        val chatObs = observe(device, displayId)
            ?: return result(TOOL_REPLY_MESSAGE, "failed", code = "SCREENSHOT_UNAVAILABLE", message = "无法获取会话页截图")
        val chatBoxes = ocr(context, chatObs).orEmpty()
        val topBoxes = topAreaBoxes(chatBoxes, chatObs.coordinateSpace)
        val header = bestMatch(topBoxes, contact) ?: bestMatch(chatBoxes, contact)
            ?: return needDecision(
                TOOL_REPLY_MESSAGE,
                "已进入会话，但顶部未核到「$contact」，可能会话不对或形近字误识；请确认后再决定是否发送。",
                chatBoxes, chatObs.coordinateSpace,
            )

        val bottom = bottomBoxes(chatBoxes, chatObs.coordinateSpace)
        // 底部输入区三态：
        //  1) 语音态「按住 说话」——模型尚未点小键盘；
        //  2) 转文字态「按住 转文字」——模型已点小键盘，但输入框尚未取得焦点，直接粘贴会粘不上；
        //  3) 文字态「发送 / 输入框」。
        // OCR 对「转文字」常识别成「转 文字」「转文字」或漏空格，用 isTurnText 放宽匹配，
        // 避免在转文字态误判回语音态、把动作交回模型造成反复空转思考。
        val turnText = bottom.firstOrNull { isTurnText(it.text) }
        val holdToTalk = bottom.firstOrNull { containsAny(listOf(it), listOf("说话", "按住说话")) }

        if (turnText == null && holdToTalk != null) {
            // 语音态：小键盘图标无文字，工具无法可靠定位，交回模型点一次。
            return needDecision(
                TOOL_REPLY_MESSAGE,
                "当前是语音输入模式（底部为「按住 说话」），键盘切换图标无文字、工具无法可靠定位，故交回你处理；" +
                    "请点底部小键盘图标，点后界面会变成「按住 转文字」，然后重新调用 reply_message(contact, text)。" +
                    "切换后本工具会自动点一次「按住 转文字」激活文字输入框再粘贴，" +
                    "你不要自己点「按住 转文字」、不要自己输入文字、也不要自己点发送。本工具未发送。",
                bottom, chatObs.coordinateSpace,
            )
        }

        val clip = runCatching { JSONObject(device.clipboardSet(context, text)) }.getOrNull()
        if (clip == null || !clip.optBoolean("ok")) {
            return result(TOOL_REPLY_MESSAGE, "failed", code = "CLIPBOARD_FAILED", message = "写剪贴板失败：${clip?.optString("message") ?: "unknown"}")
        }

        if (turnText != null) {
            // 【必经的确定性动作】转文字态下输入框没有焦点，直接 PASTE 会粘不上；
            // 必须先点一次「按住 转文字」把它切成文字输入，再由工具发 PASTE。不交回模型、不依赖模型记得点。
            val tp = toPoint(turnText.centerX, turnText.centerY, chatObs.coordinateSpace)
            device.tap(tp.x, tp.y, displayId)
            wait(device)
        } else {
            // 已是文字态：点输入框锚点取得焦点。
            val inputAnchor = bottom.firstOrNull { containsAny(listOf(it), listOf("发送", "输入")) }
                ?: return needDecision(TOOL_REPLY_MESSAGE, "无法定位文字输入框，请改用常规步骤。", bottom, chatObs.coordinateSpace)
            val ip = toPoint(inputAnchor.centerX, inputAnchor.centerY, chatObs.coordinateSpace)
            device.tap(ip.x, ip.y, displayId)
            wait(device)
        }

        val paste = runCatching { JSONObject(device.pressKey("PASTE", displayId)) }.getOrNull()
        if (paste == null || !paste.optBoolean("ok")) {
            return needDecision(TOOL_REPLY_MESSAGE, "粘贴未成功（特权 shell 或输入焦点问题），未发送；请改用常规步骤。", bottom, chatObs.coordinateSpace)
        }

        // 粘贴后读一次，把「实际会话对象 + 实际粘贴内容」交回模型核对。
        // 两者必须取自同一帧：上面的 header 只是粘贴前的早筛，绝不能当作 contact_seen 交给模型，
        // 否则粘贴期间切换会话后，模型拿到的仍是旧对象，会误判一致而放行发送。
        val afterObs = observe(device, displayId)
            ?: return needDecision(
                TOOL_REPLY_MESSAGE,
                "粘贴后无法获取截图核对会话对象与内容，未发送；请查看界面后再决定是否发送。",
                emptyList(), null,
            )
        val afterBoxes = ocr(context, afterObs).orEmpty()
        val afterHeader = bestMatch(topAreaBoxes(afterBoxes, afterObs.coordinateSpace), contact)
            ?: return needDecision(
                TOOL_REPLY_MESSAGE,
                "粘贴后顶部未核到「$contact」，可能已切换会话或顶部被遮挡，未发送；请查看界面后再决定。",
                afterBoxes, afterObs.coordinateSpace,
            )
        val afterBottom = bottomBoxes(afterBoxes, afterObs.coordinateSpace)
        val textSeen = afterBottom.firstOrNull { fuzzyContains(it.text, text) }?.text.orEmpty()

        return JSONObject()
            .put("tool", TOOL_REPLY_MESSAGE)
            .put("status", "need_confirm")
            .put("ok", true)
            .put("contact_expected", contact)
            .put("contact_seen", afterHeader.text)
            .put("text_expected", text)
            .put("text_seen", textSeen)
            .put("message", "消息已粘贴但【未发送】。请核对 contact_seen 与 contact_expected、text_seen 与 text_expected 是否一致；" +
                "只看核心文字，括号、标点、空格等 OCR 附带符号不算差异，不要因多了这些符号就判不一致；但少字、多字、错字必须判不一致。" +
                "都一致才调用 confirm_send(contact, text)，否则用常规 GUI 步骤纠正，不要发送。")
            .put("ocr_lines", linesJson(listOf(afterHeader) + afterBottom, afterObs.coordinateSpace))
            .toString()
    }

    /** 第二阶段：模型核对无误后，真正发送并核结果。 */
    private fun confirmSend(
        context: Context,
        device: RootShellDeviceController,
        displayId: Int,
        contact: String,
        text: String,
    ): String {
        val obs = observe(device, displayId)
            ?: return result(TOOL_CONFIRM_SEND, "failed", code = "SCREENSHOT_UNAVAILABLE", message = "无法获取截图，未发送")
        val boxes = ocr(context, obs).orEmpty()
        val bottom = bottomBoxes(boxes, obs.coordinateSpace)
        val sendBox = bottom.firstOrNull { containsAny(listOf(it), listOf("发送")) }
            ?: return needDecision(TOOL_CONFIRM_SEND, "未定位到「发送」按钮，未发送；请按常规步骤点击发送。", bottom, obs.coordinateSpace)

        // 发送前最后一道确定性复核：与「发送」按钮同一帧 OCR，核顶部对象是否仍是目标联系人、
        // 底部输入框正文是否还在。任一不成立即停止发送，把当前画面交回模型，绝不越过模型核对。
        if (contact.isEmpty()) {
            return needDecision(
                TOOL_CONFIRM_SEND,
                "confirm_send 缺少 contact 参数，无法复核会话对象，未发送；请重新调用 confirm_send(contact, text)。",
                boxes, obs.coordinateSpace,
            )
        }
        if (bestMatch(topAreaBoxes(boxes, obs.coordinateSpace), contact) == null) {
            return needDecision(
                TOOL_CONFIRM_SEND,
                "发送前顶部未核到「$contact」，可能已切换会话或顶部被遮挡，未发送；请查看界面后自行处理，本工具不会发送。",
                boxes, obs.coordinateSpace,
            )
        }
        val bottomText = bottom.joinToString("") { it.text.replace(Regex("\\s+"), "") }
        val textStillThere = bottom.any { fuzzyContains(it.text, text) } ||
            fuzzyContains(bottomText, text.replace(Regex("\\s+"), ""))
        if (!textStillThere) {
            return needDecision(
                TOOL_CONFIRM_SEND,
                "发送前底部未找到待发送正文「$text」，可能输入框被清空或已切换界面，未发送；请查看界面后自行处理，本工具不会发送。",
                boxes, obs.coordinateSpace,
            )
        }

        val sendPoint = toPoint(sendBox.centerX, sendBox.centerY, obs.coordinateSpace)
        device.tap(sendPoint.x, sendPoint.y, displayId)
        wait(device)

        val doneObs = observe(device, displayId)
            ?: return needDecision(TOOL_CONFIRM_SEND, "已点击发送，但无法截图确认结果；请查看界面，本工具不会自动重发。", emptyList(), null)
        val doneBoxes = ocr(context, doneObs).orEmpty()
        val doneBottom = bottomBoxes(doneBoxes, doneObs.coordinateSpace)
        // 发送成功的判据是「发送」按钮消失：有文字输入时工具栏才显示「发送」，
        // 发出后输入框清空、按钮变回语音/加号。不能用「目标文字是否还在」判断——
        // 发出去的消息会在聊天区生成一条含同样文字的气泡，正好落在底部区域造成假阴性。
        val sendStillThere = doneBottom.any { containsAny(listOf(it), listOf("发送")) }
        if (sendStillThere) {
            // 发送按钮仍在 = 大概率没发出去，这才是真正值得交回模型的失败。
            return needDecision(TOOL_CONFIRM_SEND, "点击发送后「发送」按钮仍在，疑似未发送成功；请查看界面，本工具不会自动重发。", doneBottom, doneObs.coordinateSpace)
        }
        // 发送按钮已消失 = 判成功，直接返回，不再让模型多核对一轮。
        return JSONObject()
            .put("tool", TOOL_CONFIRM_SEND)
            .put("status", "success")
            .put("ok", true)
            .put("sent", text)
            .put("message", "已点击发送，发送按钮已消失，判定发送成功。")
            .toString()
    }

    // ---- helpers ----

    private fun observe(device: RootShellDeviceController, displayId: Int): RootShellDeviceController.Observation? =
        runCatching {
            device.observe(includeScreenshot = true, includeUiTree = false, maxNodes = 1,
                displayId = displayId, allowAutoScreenshotFallback = true)
        }.getOrNull()?.takeIf { !it.image?.reference.isNullOrBlank() }

    private fun ocr(context: Context, obs: RootShellDeviceController.Observation): List<LocalOcr.TextBox>? {
        val ref = obs.image?.reference ?: return null
        return runBlocking { LocalOcr.recognize(context, ref) }.getOrNull()
    }

    private fun toPoint(
        x: Int,
        y: Int,
        space: RootShellDeviceController.CoordinateSpace?,
    ): RootShellDeviceController.ScreenPoint {
        if (space == null) return RootShellDeviceController.ScreenPoint(x, y)
        return runCatching {
            space.fromScreenshot(
                x.coerceIn(0, space.screenshotWidth - 1),
                y.coerceIn(0, space.screenshotHeight - 1),
            )
        }.getOrDefault(RootShellDeviceController.ScreenPoint(x, y))
    }

    private fun bestMatch(boxes: List<LocalOcr.TextBox>, target: String): LocalOcr.TextBox? {
        if (target.isEmpty()) return null
        return boxes.map { it to similarity(it.text, target) }
            .filter { it.second >= 0.5f }.maxByOrNull { it.second }?.first
    }

    private fun similarity(candidate: String, target: String): Float {
        val a = candidate.trim(); val b = target.trim()
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a.equals(b, ignoreCase = true)) return 1f
        if (a.contains(b, ignoreCase = true) || b.contains(a, ignoreCase = true)) return 0.9f
        return longestCommonSubstring(a, b).toFloat() / maxOf(a.length, b.length).toFloat()
    }

    private fun fuzzyContains(candidate: String, target: String): Boolean {
        if (target.length <= 2) return candidate.contains(target, ignoreCase = true)
        return longestCommonSubstring(candidate, target).toFloat() / target.length.toFloat() >= 0.8f
    }

    private fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var prev = IntArray(b.length + 1); var cur = IntArray(b.length + 1); var best = 0
        for (i in 1..a.length) {
            cur[0] = 0
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return best
    }

    private fun containsAny(boxes: List<LocalOcr.TextBox>, keys: List<String>): Boolean =
        boxes.any { box -> keys.any { k -> box.text.contains(k, ignoreCase = true) } }

    /** OCR 对「按住 转文字」常识别成「转 文字」「转文字」「转 文 字」等，放宽为去空格后同时含「转」「文字」。 */
    private fun isTurnText(text: String): Boolean {
        val t = text.replace(Regex("\\s+"), "")
        return t.contains("转文字") || (t.contains("转") && t.contains("文字"))
    }

    private fun topAreaBoxes(boxes: List<LocalOcr.TextBox>, space: RootShellDeviceController.CoordinateSpace?): List<LocalOcr.TextBox> {
        val h = space?.screenshotHeight ?: Int.MAX_VALUE
        val limit = (h * TOP_Y_RATIO).toInt().coerceAtLeast(1)
        return boxes.filter { it.top in 0 until limit }
    }

    private fun bottomBoxes(boxes: List<LocalOcr.TextBox>, space: RootShellDeviceController.CoordinateSpace?): List<LocalOcr.TextBox> {
        val h = space?.screenshotHeight ?: Int.MAX_VALUE
        return boxes.filter { it.centerY >= (h * BOTTOM_Y_RATIO).toInt() }
    }

    private fun linesJson(boxes: List<LocalOcr.TextBox>, space: RootShellDeviceController.CoordinateSpace?): JSONArray {
        val lines = JSONArray()
        boxes.take(MAX_OCR_BOXES).forEach { box ->
            val p = toPoint(box.centerX, box.centerY, space)
            lines.put("${box.text.replace('\n', ' ')}|${p.x},${p.y}")
        }
        return lines
    }

    private fun wait(device: RootShellDeviceController) { runCatching { device.waitMs(SETTLE_MS) } }

    private fun needDecision(tool: String, message: String, boxes: List<LocalOcr.TextBox>, space: RootShellDeviceController.CoordinateSpace?): String =
        JSONObject()
            .put("tool", tool)
            .put("status", "need_decision")
            .put("ok", true)
            .put("message", message)
            .put("ocr_lines", linesJson(boxes, space))
            .put("note", "ocr_lines 每行「文字|x,y」，x 为 screen 像素，可用 tap(coordinate_space=screen) 点击。")
            .toString()

    private fun result(tool: String, status: String, code: String? = null, message: String? = null): String =
        JSONObject()
            .put("tool", tool)
            .put("status", status)
            .put("ok", status == "success" || status == "need_confirm" || status == "need_decision")
            .apply { if (code != null) put("code", code); if (message != null) put("message", message) }
            .toString()
}
