package io.github.mangi.eta.agent.localvision

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * [Eta-Fork][LocalVision] 把本地 OCR 读屏文本落到当前会话的 messages 表，方便退后台再回前台刷新对话框时回看、复制。
 *
 * 只写 conversation_messages，不触碰 conversation_context_checkpoints（history / journal）：
 * 模型上下文完全不变，零 token、不经过大模型。
 */
internal object ScreenReadStore {
    private const val TYPE_USER = "user"

    suspend fun append(context: Context, text: String): Boolean = withContext(Dispatchers.IO) {
        val content = text.trim()
        if (content.isBlank()) return@withContext false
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
            type = TYPE_USER,
            content = content,
            imagesJson = "[]",
        )
        dao.insertMessages(listOf(row))
        AndroidAgentLogger.info("LocalVision screen read recorded: chars=${content.length} conversation=$conversationId")
        true
    }
}
