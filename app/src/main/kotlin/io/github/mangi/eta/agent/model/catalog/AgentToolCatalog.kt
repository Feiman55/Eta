package io.github.mangi.eta.agent.model.catalog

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
    ): JSONArray =
        capabilities.project(JSONArray().also { tools ->
            AgentContextAppToolCatalog.appendTo(tools)
            AgentGestureToolCatalog.appendTo(tools)
            // [Eta-Fork][LocalVision] 本地 OCR 定位工具，独立于上游工具目录，删除本行即可整体撤销
            io.github.mangi.eta.agent.localvision.LocalVisionTools.appendTo(tools)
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
            if (memoryTools) AgentMemoryToolCatalog.appendTo(tools, writable = memoryWritable)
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
        val descReplacement = "节点为空或目标无法唯一定位、界面文字可见但 UI 树缺失时，先调用 local_locate 做本地 OCR 定位取得文字坐标，命中后直接用其 screen 坐标点击；仅当 local_locate 返回 NOT_FOUND/OCR_FAILED，或界面为纯图标、地图、颜色、二维码等无可用文字的视觉内容时，才显式设置 include_screenshot=true 让模型从截图识别坐标"
        val paramMarker = "是否附加当前屏幕原图给模型，默认 false；仅在 UI 节点不足以完成任务时显式开启"
        val paramReplacement = "是否附加当前屏幕原图给模型，默认 false；仅在 local_locate 本地 OCR 失败或界面无可用文字时才显式开启，正常定位优先用 local_locate"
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
