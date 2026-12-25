package io.github.mangi.eta.agent.localvision

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationStateEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.ui.state.AgentAppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * [Eta-Fork][LocalVision] 把本地 OCR 读屏文本落成一条独立会话，方便回看、复制。
 *
 * 与语音唤醒/快捷开关一致，每条记录新建独立会话并设为当前选中会话；消息为
 * system_notice(screen_read)，不进入 history / journal，模型上下文完全不变。
 *
 * 两条写入通道严格互斥：
 * - Eta 主界面已创建 [AgentAppState] 时走内存态追加，界面立即刷新并持久化；
 * - 仅由快捷开关拉起语音浮层、主界面从未创建时直接按同一形态写库，
 *   下次打开 Eta 即可看到这条新会话。绝不在内存态存在时绕过它写库，
 *   以免 saveChanges 用旧内存快照删掉直接插入的行。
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
        val title = content.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            .take(AgentAppState.MAX_TITLE_CHARS)
        val conversationId = AgentAppState.newConversationId()
        val now = System.currentTimeMillis()
        val dao = EtaDatabase.get(context.applicationContext).conversationDao()
        dao.insertConversations(
            listOf(
                ConversationEntity(
                    id = conversationId,
                    title = title,
                    thinkingEnabled = false,
                    historyJson = "[]",
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
        )
        val row = ConversationMessageEntity(
            id = "screen-read-${UUID.randomUUID()}",
            conversationId = conversationId,
            sortIndex = dao.nextMessageIndex(conversationId),
            type = TYPE_SYSTEM_NOTICE,
            content = CODE_SCREEN_READ,
            resultSummary = content,
            renderMarkdown = false,
        )
        dao.insertMessages(listOf(row))
        dao.insertState(ConversationStateEntity(selectedConversationId = conversationId))
        AndroidAgentLogger.info(
            "LocalVision screen read recorded via dao: chars=${content.length} conversation=$conversationId",
        )
        true
    }
}
