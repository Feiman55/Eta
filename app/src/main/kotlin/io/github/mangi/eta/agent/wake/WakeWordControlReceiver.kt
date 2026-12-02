package io.github.mangi.eta.agent.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * [Eta-Fork] 处理通知「关闭」按钮的广播。
 *
 * 必须运行在**主进程**：开关状态存在 SharedPreferences，而服务在 `:voice` 进程，
 * 跨进程写不会刷新主进程缓存（曾导致「通知里关了，设置里还开着，要重启 App 才同步」）。
 * 在 manifest 静态注册，不依赖服务是否在跑。
 */
class WakeWordControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            WakeWordService.ACTION_STOP -> {
                AndroidAgentLogger.info("WakeWord: stop requested from notification")
                WakeWordController.setEnabled(context, false)
            }
        }
    }
}
