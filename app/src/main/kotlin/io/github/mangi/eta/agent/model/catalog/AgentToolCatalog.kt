package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.model.AgentToolProfile
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray

/** 声明模型可见的工具及其 JSON Schema；不包含任何执行逻辑。 */
internal object AgentToolCatalog {
    fun build(
        terminalTools: Boolean,
        browserTools: Boolean,
        deviceDirectTools: Boolean = true,
        deviceSensitiveReadTools: Boolean = false,
        deviceSensitiveActionTools: Boolean = false,
        skillGitHubDiscovery: Boolean = false,
        skillGitHubInstall: Boolean = false,
        memoryTools: Boolean = false,
        memoryWritable: Boolean = true,
        capabilities: AgentToolCapabilities = AgentToolCapabilities(rootAvailable = true),
        localWebSearch: Boolean = true,
        disabledTools: Set<String> = emptySet(),
        toolProfile: AgentToolProfile = AgentToolProfile.ALL,
    ): JSONArray =
        capabilities.project(JSONArray().also { tools ->
            AgentContextAppToolCatalog.appendTo(tools)
            // [Eta-Fork] 纯聊通知只读工具：仅纯聊档位注入，避免全能档位与既有通知工具重复；
            // 仍走 capabilities 的通知使用权门禁
            if (toolProfile == AgentToolProfile.PURE_CHAT) {
                AgentNotificationReadToolCatalog.appendTo(tools)
            }
            AgentContextAppToolCatalog.appendAppFunctions(
                tools = tools,
                allowList = deviceDirectTools,
                allowExecute = deviceSensitiveActionTools,
            )
            AgentGestureToolCatalog.appendTo(tools)
            // [Eta-Fork][LocalVision] 本地 OCR 定位工具，独立于上游工具目录，删除本行即可整体撤销
            io.github.mangi.eta.agent.localvision.LocalVisionTools.appendTo(tools)
            // [Eta-Fork][LocalVision] 虚拟屏回消息确定性工具（准备/确认两段式），删除本行即可整体撤销
            io.github.mangi.eta.agent.localvision.ReplyMessageTools.appendTo(tools)
            // [Eta-Fork][LocalVision] 显式看图工具：OCR hint 无目标文字时给模型一条正规看图通道，删除本行即可整体撤销
            io.github.mangi.eta.agent.localvision.RequestScreenshotTools.appendTo(tools)
            AgentTextSystemToolCatalog.appendTo(tools)
            AgentDeviceToolCatalog.appendTo(
                tools,
                directTools = deviceDirectTools,
                sensitiveReadTools = deviceSensitiveReadTools,
                sensitiveActionTools = deviceSensitiveActionTools,
            )
            if (browserTools) {
                AgentWebToolCatalog.appendTo(tools, includeSearch = localWebSearch)
                AgentBrowserToolCatalog.appendTo(tools)
            }
            AgentSkillToolCatalog.appendTo(
                tools,
                githubDiscovery = skillGitHubDiscovery,
                githubInstall = skillGitHubInstall,
            )
            if (memoryTools) {
                AgentMemoryToolCatalog.appendTo(tools, writable = memoryWritable)
                AgentMindToolCatalog.appendTo(tools, writable = memoryWritable)
            }
            if (terminalTools) {
                AgentFileVisionToolCatalog.appendTo(tools)
                AgentTerminalToolCatalog.appendTo(tools)
                AgentFileToolCatalog.appendTo(tools)
            }
        }).let { projected ->
            // [Eta-Fork][LocalVision] OCR 启用时把坐标来源优先级写进 observe_screen 描述；抛弃模块时删本行与 applyLocalOcrObserveGuidance
            if (Prefs.isToolEnabledInSet(
                    io.github.mangi.eta.agent.localvision.LocalVisionTools.TOOL_LOCAL_LOCATE,
                    disabledTools,
                )
            ) {
                applyLocalOcrObserveGuidance(projected)
            }
            if (disabledTools.isEmpty()) {
                projected
            } else {
                JSONArray().also { filtered ->
                    for (index in 0 until projected.length()) {
                        val tool = projected.getJSONObject(index)
                        val name = tool.getJSONObject("function").getString("name")
                        if (!Prefs.isToolEnabledInSet(name, disabledTools)) continue
                        if (AgentConsolidatedTools.find(name) != null) {
                            AgentConsolidatedTools.filterTool(tool) { member ->
                                Prefs.isToolEnabledInSet(member.legacyName, disabledTools)
                            }?.let(filtered::put)
                        } else {
                            filtered.put(tool)
                        }
                    }
                }
            }
        }

    /**
     * [Eta-Fork][LocalVision] 把「节点 → 本地 OCR → 显式截图」的坐标来源顺序写进 observe_screen 工具描述。
     * 只在此处改写，不动上游 AgentContextAppToolCatalog，减少同步上游的冲突；抛弃模块时删本函数与调用处即可。
     * 未匹配到上游原文时静默跳过，上游改文案也不会出错。
     */
    private fun applyLocalOcrObserveGuidance(tools: JSONArray) {
        val descMarker = "节点为空、目标无法唯一识别、界面以 Canvas/地图/图片/二维码等视觉内容为主，或任务依赖颜色、图像、空间布局时，显式设置 include_screenshot=true"
        val descReplacement = "节点为空或目标无法唯一定位、界面文字可见但 UI 树缺失时，传 include_screenshot=true；系统会先做设备端本地 OCR，命中时返回 local_ocr_hint（屏幕文字坐标）并省略截图，直接用其中的 screen 坐标点击即可，动作结果依据 after 的状态变化与 UI 树文字核对，无需自己数像素；本地 OCR 只要识别出任意文字就会省略截图，若 local_ocr_hint 里没有你要找的目标文字（纯图标、图片、地图、二维码或 OCR 认错字），请调用 request_screenshot 获取当前界面截图自行看图识别坐标，不要反复 observe_screen，也不要用 shell 自行拷贝图片"
        val paramMarker = "是否附加当前屏幕原图给模型，默认 false；仅在 UI 节点不足以完成任务时显式开启"
        val paramReplacement = "是否附加当前屏幕原图给模型，默认 false；节点不足需要定位时开启。开启后若界面有文字，会返回本地 OCR 坐标（local_ocr_hint）并省略截图；hint 里没有目标文字时改用 request_screenshot 看原图"
        for (index in 0 until tools.length()) {
            val fn = tools.getJSONObject(index).optJSONObject("function") ?: continue
            if (fn.optString("name") != "observe_screen") continue
            val desc = fn.optString("description")
            if (desc.contains(descMarker)) {
                fn.put("description", desc.replace(descMarker, descReplacement))
            }
            fn.optJSONObject("parameters")
                ?.optJSONObject("properties")
                ?.optJSONObject("include_screenshot")
                ?.let { prop ->
                    if (prop.optString("description") == paramMarker) {
                        prop.put("description", paramReplacement)
                    }
                }
            break
        }
    }
}
