package io.github.mangi.eta.agent.model

import org.json.JSONArray

/**
 * 会话级工具档位。
 *
 * 会话内保持固定，避免逐轮增删工具与提示词前缀击穿 KV Cache；
 * 切档只在切换当次失效一次。
 */
internal enum class AgentToolProfile(val wireValue: String) {
    ALL("all"),

    /** 纯聊：仅只读时间/位置、公网检索与系统通知，无设备操作、无持久记忆。 */
    PURE_CHAT("pure_chat"),
    ;

    fun filterTools(tools: JSONArray): JSONArray = when (this) {
        ALL -> tools
        PURE_CHAT -> JSONArray().also { filtered ->
            for (index in 0 until tools.length()) {
                val item = tools.optJSONObject(index) ?: continue
                val name = item.optJSONObject("function")?.optString("name").orEmpty()
                if (name in PURE_CHAT_TOOL_NAMES) filtered.put(item)
            }
        }
    }

    companion object {
        val PURE_CHAT_TOOL_NAMES: Set<String> = setOf(
            "get_current_context",
            "web_search",
            "fetch_url",
            "read_notifications",
        )

        fun fromWireValue(raw: String?): AgentToolProfile =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() } ?: ALL
    }
}
