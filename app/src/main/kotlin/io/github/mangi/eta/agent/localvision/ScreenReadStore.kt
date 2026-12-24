package io.github.mangi.eta.agent.localvision

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * [Eta-Fork][LocalVision] 把本地 OCR 读屏文本以系统提示类消息落到当前会话，
 * 方便退后台再回前台刷新对话框时回看、复制。
 *
 * 使用 conversation_messages 的 system_notice 类型（content=screen_read，
 * 原文保存在 resultSummary），由 [io.github.mangi.eta.ui.state.AgentConversationStore]
 * 正常加载与保存，因此既不会被保存流程当作多余后缀清理掉，也不进入 history / journal，
 * 模型上下文完全不变，零 token、不经过大模型。
 */
internal object ScreenReadStore {
    private const val TYPE_SYSTEM_NOTICE = "system_notice"
    private const val CODE_SCREEN_READ = "screen_read"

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
            type = TYPE_SYSTEM_NOTICE,
            content = CODE_SCREEN_READ,
            resultSummary = content,
            renderMarkdown = false,
        )
        dao.insertMessages(listOf(row))
        AndroidAgentLogger.info("LocalVision screen read recorded: chars=${content.length} conversation=$conversationId")
        true
    }
}
