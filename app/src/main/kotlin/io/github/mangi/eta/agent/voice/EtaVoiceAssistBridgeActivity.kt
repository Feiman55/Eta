package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle

/**
 * 瞬时桥接 Activity。
 *
 * 用途：
 * 1) 快捷设置开关：SystemUI 只在 tile 调用 `startActivityAndCollapse(...)` 时收起控制中心面板；
 * 2) 语音唤醒：Android 14+ 只有在应用存在可见 Activity 时才允许启动 microphone 类型前台服务，
 *    否则浮层录音会报「系统不允许当前浮窗使用音频」。
 *
 * 使用透明主题 + 独立 taskAffinity，不会把 Eta 主任务栈带到前台。
 *
 * [Eta-Fork] 两种 finish 策略，靠 intent extra 区分，互不影响：
 * - 默认（快捷开关等）：立即 finish，与历史行为一致；
 * - [EXTRA_KEEP_UNTIL_DISMISS] = true（语音唤醒）：保持可见直到浮层关闭，
 *   让浮层在 ColorOS 安全锁屏上持续显示（浮层自身的 FLAG_SHOW_WHEN_LOCKED 对三方 overlay 不够）。
 */
class EtaVoiceAssistBridgeActivity : Activity() {

    private var dismissReceiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // [Eta-Fork] 语音唤醒（解锁/锁屏）：浮层已由 WakeWordService 直接拉起，
        // 本桥只负责提供一次前台身份，即使被影视仓抢掉前台没走到这里也不影响浮层。
        // 快捷开关不传此 extra，仍在 onCreate 内起浮层，行为不变。
        val skipEntry = intent?.getBooleanExtra(EXTRA_SKIP_ENTRY, false) == true
        if (!skipEntry && !EtaVoiceInteractionService.requestSession()) {
            EtaAssistantOverlayService.show(this, null, continuousDialogue = true)
        }

        // [Eta-Fork] 语音唤醒：保持可见直到浮层关闭，避免锁屏下浮层 1 秒后被 Keyguard 挡住
        val keepUntilDismiss = intent?.getBooleanExtra(EXTRA_KEEP_UNTIL_DISMISS, false) == true
        if (keepUntilDismiss) {
            registerDismissReceiver()
        } else {
            // 快捷开关等历史入口：立即结束，行为不变
            finish()
        }
    }

    private fun registerDismissReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_OVERLAY_CLOSED) {
                    finish()
                }
            }
        }
        dismissReceiver = receiver
        registerReceiver(receiver, IntentFilter(ACTION_OVERLAY_CLOSED), RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        dismissReceiver?.let { runCatching { unregisterReceiver(it) } }
        dismissReceiver = null
        super.onDestroy()
    }

    /**
     * [Eta-Fork] 返回键：主动关闭浮层（会发 ACTION_OVERLAY_CLOSED 广播），
     * 随后由广播接收器 finish 自己。若锁屏下收不到返回键，浮层仍会在自身超时后关闭并发出广播。
     */
    override fun onBackPressed() {
        // 用 dismissForUser 才会走 dismissAndStop 并发出 VOICE_OVERLAY_CLOSED 广播，
        // 桥收到广播后自行 finish；直接 dismiss 只是 stopService，不会发广播。
        EtaAssistantOverlayService.dismissForUser(this)
    }

    companion object {
        /** [Eta-Fork] 为 true 时保持桥可见直到收到浮层关闭广播；默认 false（立即 finish）。 */
        const val EXTRA_KEEP_UNTIL_DISMISS =
            "io.github.mangi.eta.extra.BRIDGE_KEEP_UNTIL_DISMISS"

        /** [Eta-Fork] 为 true 时桥不再起浮层（浮层已由调用方直接拉起），仅借用前台身份。 */
        const val EXTRA_SKIP_ENTRY = "io.github.mangi.eta.extra.BRIDGE_SKIP_ENTRY"

        /** [Eta-Fork] 浮层关闭广播，由 EtaAssistantOverlayService 发出。 */
        private const val ACTION_OVERLAY_CLOSED =
            "io.github.mangi.eta.action.VOICE_OVERLAY_CLOSED"
    }
}
