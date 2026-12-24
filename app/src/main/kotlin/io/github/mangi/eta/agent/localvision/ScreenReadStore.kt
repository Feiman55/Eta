package io.github.mangi.eta.agent.localvision

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.ui.state.AgentAppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * [Eta-Fork][LocalVision] 把本地 OCR 读屏文本落到当前会话，方便回看、复制。
 *
 * 首选 [AgentAppState.appendScreenReadNotice]：与 Eta 新建对话/落库同一条状态链，
 * 既立刻出现在界面上，也由会话存储正常持久化；消息为 system_notice(screen_read)，
 * 不进入 history / journal，模型上下文完全不变，零 token、不经过大模型。
 * 仅当 UI 状态尚未创建时才退回直接写库，避免完全丢记录。
 */
internal object ScreenReadStore {
    private const val TYPE_SYSTEM_NOTICE = "system_notice"
    private const val CODE_SCREEN_READ = "screen_read"

    suspend fun append(context: Context, text: String): Boolean = withContext(Dispatchers.IO) {
        val content = text.trim()
        if (content.isBlank()) return@withContext false
        if (AgentAppState.appendScreenReadNotice(content)) {
            AndroidAgentLogger.info("LocalVision screen read recorded via app state: chars=${content.length}")
            return@withContext true
        }
        val dao = EtaDatabase.get(context.applicationContext).conversationDao()
        val conversationId = dao.state()?.selectedConversationId
            ?: dao.conversations().firstOrNull()?.id
            ?: run {
                AndroidAgentLogger.warn("LocalVision screen read: no conversation available for recording")
                return@withContext false
            }
        val sortIndex = dao.nextMessageIndex(conversationId)
        val row = ConversationMessageEntity(
            id = "screen-read-${UUID.randomUUID()}",
            conversationId = conversationId,
            sortIndex = sortIndex,
            type = TYPE_SYSTEM_NOTICE,
            content = CODE_SCREEN_READ,
            resultSummary = content,
            renderMarkdown = false,
        )
        dao.insertMessages(listOf(row))
        AndroidAgentLogger.info("LocalVision screen read recorded via dao: chars=${content.length} conversation=$conversationId")
        true
    }
}
