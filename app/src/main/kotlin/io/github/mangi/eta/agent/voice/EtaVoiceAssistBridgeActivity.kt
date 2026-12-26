package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.app.PendingIntent
import io.github.mangi.eta.agent.model.AgentToolProfile
import io.github.mangi.eta.agent.wake.WakeWordDiagnostics
import io.github.mangi.eta.core.AndroidAgentLogger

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
        // [Eta-Fork] 重拉保活：连续对话经过 GUI 操作后，浮窗重建前重新拉起桥，
        // 仅为麦克风前台服务提供「可见 Activity」身份。此时会话与浮窗已存在，
        // 绝不能重新 requestSession/show，否则会清空会话历史、起新会话。
        if (!isReattachIntent(intent)) {
            // [Eta-Fork] 从 :voice 启动桥的 Intent 读取档位；快捷开关等未传时保持全能。
            // 绝不能读 WakeWordProfileState.current()：那是 :voice 进程的静态态，主进程永远为 ALL，
            // 会把唤醒档位以 EXTRA_TOOL_PROFILE="all" 显式覆盖掉。
            val profile = intent?.getStringExtra(EXTRA_TOOL_PROFILE)
                ?.let { AgentToolProfile.fromWireValue(it) }
                ?: AgentToolProfile.ALL
            AndroidAgentLogger.info("WakeWord: bridge profile=${profile.wireValue}")
            // [Eta-Fork][临时诊断] 记录桥收到的档位
            WakeWordDiagnostics.append(
                this,
                "bridge extra=${intent?.getStringExtra(EXTRA_TOOL_PROFILE)} profile=${profile.wireValue}",
            )
            // 首选 voice interaction 会话（与长按电源键一致），失败回退浮层，两者都不启动其它界面。
            // [Eta-Fork] 桥仅被语音唤醒与快捷开关使用，两者都需要连续对话，故统一传 true；
            // 长按电源键不经过本 Activity，行为保持原样。
            if (!EtaVoiceInteractionService.requestSession(profile)) {
                EtaAssistantOverlayService.show(
                    this,
                    null,
                    continuousDialogue = true,
                    toolProfile = profile,
                )
            }
        }

        // [Eta-Fork] 语音唤醒：保持可见直到浮层关闭，避免锁屏下浮层 1 秒后被 Keyguard 挡住。
        // [Eta-Fork][连续对话] GUI 后重拉桥：与解锁唤醒一致——解锁态只借用一次「可见 Activity」
        // 身份让麦克风前台服务能启动，随后立即 finish，避免长时间占前台压停后台媒体（如视频）；
        // 锁屏态仍需桥撑住浮层，保持可见直到关闭广播。
        val keepUntilDismiss = when {
            isReattachIntent(intent) -> isKeyguardLocked()
            else -> intent?.getBooleanExtra(EXTRA_KEEP_UNTIL_DISMISS, false) == true
        }
        if (keepUntilDismiss) {
            registerDismissReceiver()
        } else {
            // 快捷开关 / 解锁唤醒 / 解锁重拉：立即结束，行为与历史一致
            finish()
        }
    }

    private fun isKeyguardLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /**
     * [Eta-Fork] 桥为 singleTask：GUI 操作期间若桥实例仍在，重新拉起不会再走 onCreate，
     * 而是走这里。此时同样只做保活，绝不重新初始化会话。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isReattachIntent(intent)) return
        // 与 onCreate 一致：解锁态重拉只借用可见身份后立即结束，锁屏态保持保活。
        if (isKeyguardLocked()) {
            if (dismissReceiver == null) registerDismissReceiver()
        } else {
            finish()
        }
    }

    private fun isReattachIntent(intent: Intent?): Boolean =
        intent?.getBooleanExtra(EXTRA_REATTACH_ONLY, false) == true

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

        /** [Eta-Fork] 重拉保活标记：只借用可见 Activity 身份，不重新初始化会话。 */
        const val EXTRA_REATTACH_ONLY =
            "io.github.mangi.eta.extra.BRIDGE_REATTACH_ONLY"

        /** [Eta-Fork] :voice 进程启动桥时随 Intent 传入本次唤醒的工具档位。 */
        const val EXTRA_TOOL_PROFILE =
            "io.github.mangi.eta.extra.BRIDGE_TOOL_PROFILE"

        /**
         * [Eta-Fork] 连续对话经过 GUI 操作后重拉桥，供麦克风前台服务取得可见 Activity。
         * 用 PendingIntent + 后台启动放行，与 tile / 浮窗交接保持一致的写法。
         */
        fun reattach(context: Context) {
            val intent = Intent(context, EtaVoiceAssistBridgeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_REATTACH_ONLY, true)
            val creatorOptions = ActivityOptions.makeBasic().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    pendingIntentCreatorBackgroundActivityStartMode =
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
            }.toBundle()
            val pendingIntent = PendingIntent.getActivity(
                context, REATTACH_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                creatorOptions,
            )
            val senderOptions = ActivityOptions.makeBasic().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    pendingIntentBackgroundActivityStartMode =
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
            }.toBundle()
            runCatching { pendingIntent.send(context, 0, null, null, null, null, senderOptions) }
                .onFailure { android.util.Log.w("EtaBridge", "reattach failed: ${it.javaClass.simpleName}") }
        }

        private const val REATTACH_REQUEST_CODE = 0x52454154

        /** [Eta-Fork] 浮层关闭广播，由 EtaAssistantOverlayService 发出。 */
        private const val ACTION_OVERLAY_CLOSED =
            "io.github.mangi.eta.action.VOICE_OVERLAY_CLOSED"
    }
}
