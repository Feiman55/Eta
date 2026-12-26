package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * [Eta-Fork] 语音唤醒开关的唯一入口。
 *
 * 设置页与通知按钮都通过这里启停，避免「持久化开关」与「服务实际状态」各自为政：
 * 先写开关，再启停服务，两者始终一致。
 */
internal object WakeWordController {

    fun setEnabled(context: Context, enabled: Boolean) {
        WakeWordSettings.setEnabled(context, enabled)
        if (enabled) {
            WakeWordSettings.migrateLegacyIfNeeded(context)
            runCatching { WakeWordService.start(context) }
                .onFailure { AndroidAgentLogger.error("WakeWord: start service failed", it) }
        } else {
            runCatching { WakeWordService.stop(context) }
                .onFailure { AndroidAgentLogger.error("WakeWord: stop service failed", it) }
        }
    }
}
