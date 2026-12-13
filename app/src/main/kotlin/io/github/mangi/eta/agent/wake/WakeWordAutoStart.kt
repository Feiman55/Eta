package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * [Eta-Fork] App 启动时的自动恢复。
 *
 * 只在三个条件同时满足时拉起监听：开关为开、模型已安装、服务未在运行。
 * 因此用户手动关掉开关后，重启 App 也不会被自动激活。
 */
internal object WakeWordAutoStart {

    fun ensureRunning(context: Context) {
        if (!WakeWordSettings.isEnabled(context)) return
        if (!KwsModelManager.isInstalled(context)) {
            AndroidAgentLogger.warn("WakeWord: enabled but model missing, skip auto start")
            return
        }
        runCatching { WakeWordService.start(context) }
            .onFailure { AndroidAgentLogger.warn("WakeWord: auto start failed: ${it.javaClass.simpleName}") }
    }
}
