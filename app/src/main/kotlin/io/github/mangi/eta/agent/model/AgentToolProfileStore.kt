package io.github.mangi.eta.agent.model

import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * 会话级工具档位的持久化与当前状态。
 *
 * 会话内固定，避免逐轮增删工具与系统前缀击穿 KV Cache；
 * 用户切换档位时同步记住「新对话默认档位」，这样纯聊只需手动选一次。
 */
internal object AgentToolProfileStore {
    private const val MAX_SAVED_PROFILES = 64

    private val _profiles = MutableStateFlow(loadProfiles())
    private val _defaultProfile = MutableStateFlow(loadDefaultProfile())
    private val _activeConversationId = MutableStateFlow<String?>(null)
    private val _activeProfile = MutableStateFlow(_defaultProfile.value)

    val activeProfile: StateFlow<AgentToolProfile> = _activeProfile.asStateFlow()

    /**
     * 已显式设置档位的会话按各自记录；从未设置过的历史会话固定为全能，
     * 绝不跟随「新对话默认档位」变化，避免切换默认时误改历史会话。
     */
    fun profileFor(conversationId: String?): AgentToolProfile =
        if (conversationId == null) _defaultProfile.value
        else _profiles.value[conversationId] ?: AgentToolProfile.ALL

    /** 由 AgentAppState 在选中会话或新建会话时同步，确保 UI 与运行配置读到同一档位。 */
    fun setActiveConversation(conversationId: String?) {
        _activeConversationId.value = conversationId
        _activeProfile.value = profileFor(conversationId)
    }

    /** 仅在新会话创建时调用：把当前「新对话默认档位」固定到该会话，不影响历史会话。 */
    fun bindNewConversation(conversationId: String, profile: AgentToolProfile = _defaultProfile.value) {
        if (profile == AgentToolProfile.ALL) return
        persistProfiles(LinkedHashMap(_profiles.value).apply { put(conversationId, profile) })
        if (_activeConversationId.value == conversationId) _activeProfile.value = profile
        AndroidAgentLogger.info(
            "ToolProfile: bind conversation=${conversationId.take(48)} profile=${profile.wireValue}",
        )
    }

    fun select(profile: AgentToolProfile) {
        val conversationId = _activeConversationId.value
        if (conversationId != null) {
            // 历史会话切档只改自己，不串改「新对话默认档位」
            persistProfiles(LinkedHashMap(_profiles.value).apply { put(conversationId, profile) })
        } else {
            // 仅在空白新对话切档时记住新对话默认
            Prefs.putLocalAgentString(Prefs.Keys.AGENT_DEFAULT_TOOL_PROFILE, profile.wireValue)
            _defaultProfile.value = profile
        }
        _activeProfile.value = profile
        AndroidAgentLogger.info(
            "ToolProfile: select profile=${profile.wireValue} conversation=${conversationId?.take(48) ?: "new"}",
        )
    }

    private fun persistProfiles(updated: LinkedHashMap<String, AgentToolProfile>) {
        while (updated.size > MAX_SAVED_PROFILES) {
            val oldest = updated.keys.firstOrNull() ?: break
            updated.remove(oldest)
        }
        val encoded = JSONObject().also { json ->
            updated.forEach { (id, value) -> json.put(id, value.wireValue) }
        }.toString()
        Prefs.putLocalAgentString(Prefs.Keys.AGENT_CONVERSATION_TOOL_PROFILES_JSON, encoded)
        _profiles.value = updated
    }

    private fun loadDefaultProfile(): AgentToolProfile =
        AgentToolProfile.fromWireValue(
            Prefs.getLocalAgentString(Prefs.Keys.AGENT_DEFAULT_TOOL_PROFILE),
        )

    private fun loadProfiles(): Map<String, AgentToolProfile> {
        val raw = Prefs.getLocalAgentString(Prefs.Keys.AGENT_CONVERSATION_TOOL_PROFILES_JSON)
            ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, AgentToolProfile>()
        obj.keys().forEach { key ->
            val profile = AgentToolProfile.fromWireValue(obj.optString(key))
            if (profile != AgentToolProfile.ALL) result[key] = profile
        }
        return result
    }
}
