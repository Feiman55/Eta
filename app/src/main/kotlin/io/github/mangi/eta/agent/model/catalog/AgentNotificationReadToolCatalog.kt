package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/**
 * [Eta-Fork] 纯聊档位可用的极简通知只读工具。
 *
 * 只读取系统通知历史与当前状态栏通知，不触碰短信、相册、文件、账单等其他个人数据源，
 * 也不触发整段 <phone_context> 取证提示词。仅在用户授予系统通知使用权时可见。
 */
internal object AgentNotificationReadToolCatalog {
    const val TOOL_NAME = "read_notifications"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "只读查询系统通知：notification_history 查近 7 天通知历史（含已划掉），active_notifications 查当前状态栏通知。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "source",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("notification_history").put("active_notifications"))
                                    .put("description", "查询来源，默认 notification_history"),
                            )
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "通知标题或正文关键词，可选"),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "最多返回条数 1–50，默认 20"),
                            )
                            .put(
                                "max_age_hours",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "notification_history 回溯小时数 1–168，默认 168"),
                            ),
                    ),
            ),
        )
    }
}
