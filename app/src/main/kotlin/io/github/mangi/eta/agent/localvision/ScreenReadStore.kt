package io.github.mangi.eta.agent.localvision

import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.state.AgentAppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [Eta-Fork][LocalVision] 把本地 OCR 读屏文本落成一条独立会话，方便回看、复制。
 *
 * 与语音唤醒/快捷开关一致，每条记录新建独立会话并切换过去；走
 * [AgentAppState.appendScreenReadNotice] 的 conversationsById / selectConversation /
 * persistConversations 同一条状态链，消息为 system_notice(screen_read)，
 * 不进入 history / journal，模型上下文完全不变，零 token、不经过大模型。
 */
internal object ScreenReadStore {
    suspend fun append(text: String): Boolean = withContext(Dispatchers.IO) {
        val content = text.trim()
        if (content.isBlank()) return@withContext false
        if (!AgentAppState.appendScreenReadNotice(content)) {
            AndroidAgentLogger.warn("LocalVision screen read: app state unavailable, record skipped")
            return@withContext false
        }
        AndroidAgentLogger.info("LocalVision screen read recorded: chars=${content.length}")
        true
    }
}
