package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.agent.model.AgentToolProfile
import java.io.File

/**
 * [Eta-Fork] 一次语音唤醒会话的工具档位。
 *
 * :voice 进程内存态只覆盖本次唤醒；因为主进程的浮层服务与语音 SessionService 都读不到
 * :voice 的静态态，所以额外用同包共享 filesDir 下的一次性交接文件把档位交给主进程。
 * 不读写 AgentToolProfileStore，因此完全不影响聊天页的会话档位与「新对话默认档位」。
 */
internal object WakeWordProfileState {
    @Volatile
    private var profile: AgentToolProfile? = null

    fun set(profile: AgentToolProfile) {
        this.profile = profile
    }

    /** :voice 进程命中唤醒词时写入交接文件，供主进程浮层服务读取。 */
    fun setForHandoff(context: Context, profile: AgentToolProfile) {
        this.profile = profile
        runCatching {
            handoffFile(context).writeText("${System.currentTimeMillis()}|${profile.wireValue}")
        }
    }

    /**
     * 主进程浮层启动时读取 :voice 写入的交接档位；超过时效视为无效，避免影响其他入口。
     * 不在读取时删除：同一次唤醒可能被系统多次 ACTION_SHOW，重复读取可保证档位不被重置为全能；
     * 由浮层关闭或恢复监听时统一清理。
     */
    fun takeHandoff(context: Context): AgentToolProfile {
        val raw = runCatching {
            val file = handoffFile(context)
            if (file.exists()) file.readText().trim() else ""
        }.getOrDefault("")
        val parts = raw.split('|')
        if (parts.size != 2) return AgentToolProfile.ALL
        val writtenAt = parts[0].toLongOrNull() ?: return AgentToolProfile.ALL
        if (System.currentTimeMillis() - writtenAt > HANDOFF_MAX_AGE_MS) {
            return AgentToolProfile.ALL
        }
        return AgentToolProfile.fromWireValue(parts[1])
    }

    fun clear() {
        profile = null
    }

    fun clearHandoff(context: Context) {
        profile = null
        runCatching { handoffFile(context).delete() }
    }

    fun current(): AgentToolProfile = profile ?: AgentToolProfile.ALL

    private fun handoffFile(context: Context): File = File(context.filesDir, "wake_tool_profile.txt")

    private const val HANDOFF_MAX_AGE_MS = 15_000L
}
