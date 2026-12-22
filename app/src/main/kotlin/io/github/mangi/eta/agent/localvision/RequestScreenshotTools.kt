package io.github.mangi.eta.agent.localvision

import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.core.AndroidAgentLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * [Eta-Fork][LocalVision] 显式「看图」工具。
 *
 * 背景：observe_screen 在本地 OCR 命中任意文字时会压掉截图（硬约束省 token），
 * 但 OCR 结果里没有目标文字时（纯图标 / 图片 / 地图 / 二维码 / 认错字），模型拿不到画面。
 * 本工具给模型一条正规看图通道：直接复用 Eta 截图封装拿全量原图，跳过 OCR 压图逻辑，
 * 截图 base64 内联进模型请求，不落盘、看完即销毁。
 *
 * 抛弃方式：删除本文件，并撤销 AgentToolCatalog / AgentLocalTools / AgentToolRequirements
 * 中带 [LocalVision] 的接入点即可，与 localvision 包其余部分同源。
 */
internal object RequestScreenshotTools {
    const val TOOL_REQUEST_SCREENSHOT = "request_screenshot"

    private const val TAG = "RequestScreenshot"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_REQUEST_SCREENSHOT,
                description =
                    "获取当前界面的完整截图，由你自行看图识别目标并给出坐标。" +
                    "仅在 observe_screen 返回的 local_ocr_hint 里没有你要找的目标文字时使用——" +
                    "例如目标是纯图标、图片、地图、二维码，或 OCR 把目标认成了别的字。" +
                    "若 local_ocr_hint 里已有目标文字，请直接用其中的 screen 坐标点击，不要调用本工具。" +
                    "截图为当前屏幕原始画面，返回中附带坐标系尺寸；你看完图后按屏幕像素给出坐标，" +
                    "可用 tap 的 coordinate_space=screen 点击。截图不落盘。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject())
                    .put("required", JSONArray()),
            ),
        )
    }

    /** 返回带图的 ToolResult；分发层直接透传，不套 textResult。 */
    fun execute(
        deviceController: RootShellDeviceController,
        displayId: Int,
    ): AgentModelClient.ToolResult {
        val observation = runCatching {
            deviceController.observe(
                includeScreenshot = true,
                includeUiTree = false,
                maxNodes = 1,
                displayId = displayId,
                allowAutoScreenshotFallback = true,
            )
        }.getOrNull()

        val image = observation?.image
        if (image == null || image.reference.isNullOrBlank()) {
            AndroidAgentLogger.debug { "$TAG outcome=unavailable display=$displayId" }
            return AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("tool", TOOL_REQUEST_SCREENSHOT)
                    .put("code", "SCREENSHOT_UNAVAILABLE")
                    .put("message", "当前无法获取截图，未返回画面；请改用 observe_screen 或常规步骤。")
                    .toString(),
            )
        }

        val space = observation.coordinateSpace
        val content = JSONObject()
            .put("ok", true)
            .put("tool", TOOL_REQUEST_SCREENSHOT)
            .put("message", "当前界面截图已附上，请自行看图识别目标并按屏幕像素给出坐标；截图不落盘。")
            .put("coordinate_space", "screen")
            .put("screen_width", space?.screenWidth ?: image.width ?: 0)
            .put("screen_height", space?.screenHeight ?: image.height ?: 0)
            .put("screenshot_width", space?.screenshotWidth ?: image.width ?: 0)
            .put("screenshot_height", space?.screenshotHeight ?: image.height ?: 0)
            .put("source", image.source)
            .toString()

        AndroidAgentLogger.debug { "$TAG outcome=ok display=$displayId bytes=${image.bytes} space=${space?.summary()}" }
        return AgentModelClient.ToolResult(
            content = content,
            // 直接复用 observation.image（已是 ModelImage，base64 内联、不落盘），零构造风险。
            images = listOf(image),
        )
    }
}
