package io.github.mangi.eta.agent.wake

import io.github.mangi.eta.agent.model.AgentToolProfile

/**
 * [Eta-Fork] 一次语音唤醒会话的工具档位（仅 :voice 进程内存态）。
 *
 * 只由命中的唤醒词决定，不读写 AgentToolProfileStore，因此完全不影响
 * 聊天页的会话档位与「新对话默认档位」。GUI 收起/重建浮窗期间保持不变，
 * 仅在浮层彻底关闭或服务销毁时清除。
 */
internal object WakeWordProfileState {
    @Volatile
    private var profile: AgentToolProfile? = null

    fun set(profile: AgentToolProfile) {
        this.profile = profile
    }

    fun current(): AgentToolProfile = profile ?: AgentToolProfile.ALL

    fun clear() {
        profile = null
    }
}
