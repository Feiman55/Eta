package io.github.mangi.eta.agent.localvision

import android.content.Context
import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * [Eta-Fork][LocalVision] 本地视觉定位工具集。
 *
 * 设计与接入边界：
 * - 只依赖 Eta 已有的 RootShellDeviceController 截图封装（无障碍 / root / Shizuku 三通道自动切换），
 *   不直接调用 AccessibilityScreenshotCapturer，因此无障碍开关与否都能工作。
 * - 只输出结构化坐标文本，不返回图片、不调用任何大模型，token 消耗为零。
 * - 不与输入链路耦合：命中后由模型走已有的 tap + paste_text，本模块不实现点击与输入。
 * - 抛弃时删除整个 localvision 包，并撤销 AgentToolCatalog / AgentToolRequirements /
 *   AgentLocalTools / build.gradle.kts 中带 [LocalVision] 标记的改动即可。
 */
internal object LocalVisionTools {
    const val TOOL_LOCAL_OCR = "local_ocr"
    const val TOOL_LOCAL_LOCATE = "local_locate"

    private const val DEFAULT_MAX_NODES = 1
    // [Eta-Fork][LocalVision] 诊断性测试：阈值设 0 全放，验证单字不准是否由置信度过滤导致；测完按结果恢复 0.5f
    private const val CONFIDENCE_THRESHOLD = 0f
    // [Eta-Fork][LocalVision] 档位二：hint 用紧凑纯文本列文字框，上限恢复为 60（真机测试 20 框不够用）
    private const val MAX_HINT_BOXES = 60

    /**
     * [Eta-Fork][LocalVision] 观察阶段硬约束结果。
     * @param ocrHit 本地 OCR 是否命中文字坐标；true 时调用方应压掉截图，只用 OCR 坐标点击。
     */
    data class OcrAnnotated(
        val content: String,
        val ocrHit: Boolean,
    )

    /**
     * [Eta-Fork][LocalVision] 观察阶段硬约束：节点空且已附图时强制先用本地 OCR。
     * - OCR 命中 → 把 screen 文字坐标作为 local_ocr_hint 并入 content，并置 ocrHit=true，
     *   调用方据此压掉截图：模型只能用 OCR 坐标点击，核对改走 after 的状态变化 + UI 树文字。
     * - OCR 无结果 / 识别失败 / 门控关闭 → ocrHit=false、content 原样，调用方照常把截图给模型，
     *   自动降级到「大模型看图识别坐标」（纯图标 / 地图 / 二维码等无文字界面走这条）。
     * - 抛弃模块时删调用点即可；任何失败一律静默降级，绝不影响 observe_screen 主链路。
     */
    fun annotateContentWithOcr(
        context: Context,
        content: String,
        imageReference: String?,
        coordinateSpace: RootShellDeviceController.CoordinateSpace?,
    ): OcrAnnotated {
        val passthrough = OcrAnnotated(content, false)
        if (!Prefs.isToolEnabled(TOOL_LOCAL_LOCATE)) return passthrough
        if (imageReference.isNullOrBlank()) return passthrough
        val boxes = runCatching {
            runBlocking { LocalOcr.recognize(context, imageReference) }
                .getOrElse { return passthrough }
        }.getOrElse { return passthrough }

        val space = coordinateSpace
        fun toScreen(box: LocalOcr.TextBox): LocalOcr.TextBox {
            if (space == null) return box
            val p1 = space.fromScreenshot(
                box.left.coerceIn(0, space.screenshotWidth - 1),
                box.top.coerceIn(0, space.screenshotHeight - 1),
            )
            val p2 = space.fromScreenshot(
                (box.right - 1).coerceIn(0, space.screenshotWidth - 1),
                (box.bottom - 1).coerceIn(0, space.screenshotHeight - 1),
            )
            return box.copy(left = p1.x, top = p1.y, right = p2.x + 1, bottom = p2.y + 1)
        }

        // [Eta-Fork][LocalVision] 紧凑纯文本行「文字|x,y」，可选第三段「版面提示」；
        // 只留前 MAX_HINT_BOXES 个，坐标仍是 screen 真实像素——模型拿到即可直接 tap，不改点击口径。
        val screenBoxes = boxes
            .filter { it.confidence >= CONFIDENCE_THRESHOLD }
            .map(::toScreen)
            .take(MAX_HINT_BOXES)
        val medianHeight = screenBoxes
            .mapNotNull { (it.bottom - it.top).takeIf { h -> h > 0 } }
            .sorted()
            .let { heights -> if (heights.isEmpty()) 0f else heights[heights.size / 2].toFloat() }
        val compact = StringBuilder()
        screenBoxes.forEach { box ->
            if (compact.isNotEmpty()) compact.append('\n')
            compact.append(box.text.replace('\n', ' ')).append('|')
                .append(box.centerX).append(',').append(box.centerY)
            val tag = if (space != null) layoutHint(box, space, medianHeight) else ""
            if (tag.isNotEmpty()) compact.append('|').append(tag)
        }
        if (compact.isEmpty()) return passthrough

        val enriched = runCatching {
            JSONObject(content)
                .put(
                    "local_ocr_hint",
                    JSONObject()
                        .put("coordinate_space", "screen")
                        .put("note", "节点为空，已在设备端本地 OCR 出以下屏幕文字，每行格式为「文字|x,y」，行尾可能附可选第三段「版面提示」（顶/底=上下位置，大/小=相对字号，中=水平居中，标题?/按钮?=按位置与字号推测的角色，仅供参考不代表可点；同名文字如页面标题与按钮请结合位置与字号区分），坐标是 screen 真实像素，直接用 x,y 点击即可，无需自己数像素；本轮截图已省略，动作结果请依据 after 的状态变化与 UI 树文字核对。若这些文字里没有你要找的目标（纯图标/图片/地图/二维码等无文字内容，或目标被认错），请调用 request_screenshot 获取当前界面截图自行看图识别坐标，不要反复 observe_screen，也不要用 shell 自行拷贝图片。")
                        .put("lines", compact.toString()),
                )
                .toString()
        }.getOrElse { return passthrough }
        return OcrAnnotated(enriched, true)
    }

    /**
     * [Eta-Fork][LocalVision] 版面提示：只复用已有 bounds 与 screen 尺寸做粗分，
     * 输出「顶/底·大/小·中·标题?/按钮?」短标签作为可选第三段；不删框、不改坐标口径，
     * 仅作参考线索，不能据此断定可点击性。缺少屏幕尺寸时返回空串保持原格式。
     */
    private fun layoutHint(
        box: LocalOcr.TextBox,
        space: RootShellDeviceController.CoordinateSpace,
        medianHeight: Float,
    ): String {
        val h = box.bottom - box.top
        val w = box.right - box.left
        if (h <= 0 || w <= 0 || space.screenWidth <= 0 || space.screenHeight <= 0) return ""
        val cy = box.centerY.toFloat() / space.screenHeight.toFloat()
        val cx = box.centerX.toFloat() / space.screenWidth.toFloat()

        val topZone = cy < 0.16f
        val bottomZone = cy > 0.80f
        val large = medianHeight > 0f && h >= medianHeight * 1.35f
        val small = medianHeight > 0f && h <= medianHeight * 0.75f
        val centered = kotlin.math.abs(cx - 0.5f) <= 0.06f && w < space.screenWidth * 0.75f

        val tags = ArrayList<String>(4)
        if (topZone) tags.add("顶") else if (bottomZone) tags.add("底")
        if (large) tags.add("大") else if (small) tags.add("小")
        if (centered) tags.add("中")
        when {
            topZone && (large || centered) -> tags.add("标题?")
            bottomZone && box.text.length <= 8 && !large -> tags.add("按钮?")
        }
        return tags.joinToString("·")
    }

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_LOCAL_OCR,
                description =
                    "本地中文 OCR：在设备端识别当前屏幕上的文字并返回每个文字框的坐标与置信度，" +
                    "不上传截图、不消耗图像 token。当 observe_screen 的 UI 节点里没有目标文字时优先用它。" +
                    "返回坐标为 screen（真实屏幕像素），可直接传给 tap。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "contains",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "可选：只返回包含该子串的文字框，大小写不敏感。"),
                            ),
                    ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = TOOL_LOCAL_LOCATE,
                description =
                    "本地文字定位：用设备端 OCR 找到屏幕上与目标文字最匹配的文字框，返回其中心坐标、" +
                    "矩形与置信度。优先于请求截图给大模型；仅在 UI 节点无法定位时使用。" +
                    "返回的 center 为 screen 坐标，可直接传给 tap 的 coordinate_space=screen。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "要定位的目标文字，支持中文与英文。"),
                            )
                            .put(
                                "match",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("exact").put("contains"))
                                    .put("description", "匹配方式：exact 完全相等，contains 包含子串（默认）。"),
                            ),
                    )
                    .put("required", JSONArray().put("text")),
            ),
        )
    }

    /** 由 AgentLocalTools 在执行分发处调用；返回纯 JSON 文本。 */
    fun execute(
        context: Context,
        toolName: String,
        args: JSONObject,
        deviceController: RootShellDeviceController,
        displayId: Int,
    ): String {
        val containsFilter = args.optString("contains", "").trim()
        val target = args.optString("text", "").trim()
        val match = args.optString("match", "contains").trim().lowercase()
        if (toolName == TOOL_LOCAL_LOCATE && target.isEmpty()) {
            return error("INVALID_ARGUMENT", "text 不能为空")
        }

        val observation = deviceController.observe(
            includeScreenshot = true,
            includeUiTree = false,
            maxNodes = DEFAULT_MAX_NODES,
            displayId = displayId,
            allowAutoScreenshotFallback = true,
        )
        val reference = observation.image?.reference
        if (reference.isNullOrBlank()) {
            return error("SCREENSHOT_UNAVAILABLE", "无法获取截图，本地 OCR 未执行")
        }

        val boxes = runBlocking { LocalOcr.recognize(context, reference) }
            .getOrElse { throwable ->
                val topFrame = throwable.stackTrace.firstOrNull()?.toString() ?: "no-stack"
                return error(
                    "OCR_FAILED",
                    "${throwable.javaClass.simpleName}: ${throwable.message} @ $topFrame",
                )
            }

        val space = observation.coordinateSpace
        fun toScreen(box: LocalOcr.TextBox): LocalOcr.TextBox {
            if (space == null) return box
            val p1 = space.fromScreenshot(box.left.coerceIn(0, space.screenshotWidth - 1), box.top.coerceIn(0, space.screenshotHeight - 1))
            val p2 = space.fromScreenshot(
                (box.right - 1).coerceIn(0, space.screenshotWidth - 1),
                (box.bottom - 1).coerceIn(0, space.screenshotHeight - 1),
            )
            return box.copy(left = p1.x, top = p1.y, right = p2.x + 1, bottom = p2.y + 1)
        }

        val filtered = boxes
            .filter { it.confidence >= CONFIDENCE_THRESHOLD }
            .map(::toScreen)
            .filter { box ->
                when (toolName) {
                    TOOL_LOCAL_OCR -> containsFilter.isEmpty() || box.text.contains(containsFilter, ignoreCase = true)
                    else -> when (match) {
                        "exact" -> box.text.equals(target, ignoreCase = true)
                        else -> box.text.contains(target, ignoreCase = true)
                    }
                }
            }

        if (toolName == TOOL_LOCAL_OCR) {
            val array = JSONArray()
            filtered.take(50).forEach { box -> array.put(boxToJson(box)) }
            return JSONObject()
                .put("ok", true)
                .put("tool", TOOL_LOCAL_OCR)
                .put("count", filtered.size)
                .put("boxes", array)
                .put("source", observation.image?.source ?: "unknown")
                .toString()
        }

        val best = filtered.maxByOrNull { it.confidence }
            ?: return JSONObject()
                .put("ok", false)
                .put("tool", TOOL_LOCAL_LOCATE)
                .put("code", "NOT_FOUND")
                .put("message", "本地 OCR 未在屏幕上找到目标文字：${target}")
                .put("source", observation.image?.source ?: "unknown")
                .toString()

        return JSONObject()
            .put("ok", true)
            .put("tool", TOOL_LOCAL_LOCATE)
            .put("text", best.text)
            .put("confidence", best.confidence)
            .put("center", JSONArray().put(best.centerX).put(best.centerY))
            .put("bounds", JSONArray().put(best.left).put(best.top).put(best.right).put(best.bottom))
            .put("coordinate_space", "screen")
            .put("source", observation.image?.source ?: "unknown")
            .toString()
    }

    private fun boxToJson(box: LocalOcr.TextBox): JSONObject = JSONObject()
        .put("text", box.text)
        .put("confidence", box.confidence)
        .put("center", JSONArray().put(box.centerX).put(box.centerY))
        .put("bounds", JSONArray().put(box.left).put(box.top).put(box.right).put(box.bottom))

    private fun error(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()
}
