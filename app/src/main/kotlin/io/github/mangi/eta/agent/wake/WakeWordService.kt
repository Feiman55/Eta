package io.github.mangi.eta.agent.wake

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.media.SoundPool
import androidx.core.app.NotificationCompat
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.agent.voice.EtaVoiceAssistBridgeActivity
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [Eta-Fork] 语音唤醒前台服务。
 *
 * 生命周期与设置页总开关严格绑定：开关打开时启动，关闭时停止并释放模型。
 *
 * 运行在 `:voice` 进程。命中唤醒词后**先启动透明桥 Activity**，由桥去唤起浮层：
 * Android 14+ 只有在应用存在可见 Activity 时，才允许启动 microphone 类型的前台服务，
 * 直接调 show() 会失败并提示「系统不允许当前浮窗使用音频」。
 */
class WakeWordService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private var engine: KwsEngine? = null
    private var audio: WakeWordAudio? = null
    private var overlayReceiver: BroadcastReceiver? = null

    // [Eta-Fork] 语音唤醒确认音：仅语音唤醒路径播放，SoundPool 预加载保证命中后毫秒级出声
    private var wakeAckPool: SoundPool? = null
    private var wakeAckSoundId = 0
    @Volatile
    private var wakeAckLoaded = false

    @Volatile
    private var paused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // [Eta-Fork] 预加载唤醒确认音（"来了"），命中唤醒词后立即播放
        wakeAckPool = SoundPool.Builder().setMaxStreams(1).build().also { pool ->
            pool.setOnLoadCompleteListener { _, soundId, status ->
                if (status == 0) {
                    wakeAckSoundId = soundId
                    wakeAckLoaded = true
                }
            }
            wakeAckSoundId = pool.load(this, R.raw.wake_ack, 1)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // [Eta-Fork] 必须先转前台再判断：若直接 stopSelf 而不 startForeground，
        // startForegroundService 启动的服务会被系统判定为超时未转前台而崩溃。
        startForegroundCompat()
        if (!KwsModelManager.isInstalled(this)) {
            AndroidAgentLogger.warn("WakeWord: model missing, stop service")
            stopSelf()
            return START_NOT_STICKY
        }
        if (loopJob == null) startLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        loopJob?.cancel()
        loopJob = null
        unregisterOverlayReceiver()
        runCatching { audio?.close() }
        audio = null
        runCatching { engine?.release() }
        engine = null
        scope.cancel()
        // [Eta-Fork] 释放确认音播放器
        runCatching { wakeAckPool?.release() }
        wakeAckPool = null
        wakeAckSoundId = 0
        wakeAckLoaded = false
        AndroidAgentLogger.info("WakeWord: service stopped")
        super.onDestroy()
    }

    // ---- 监听循环 ----

    private fun startLoop() {
        loopJob = scope.launch {
            AndroidAgentLogger.info("WakeWord: starting engine")
            val kws = KwsEngine(this@WakeWordService)
            if (!kws.start()) {
                AndroidAgentLogger.error("WakeWord: engine start failed, stop service")
                stopSelf()
                return@launch
            }
            engine = kws

            val rec = WakeWordAudio()
            if (!rec.open()) {
                AndroidAgentLogger.error("WakeWord: audio open failed, stop service")
                stopSelf()
                return@launch
            }
            audio = rec

            var audioOpened = true
            try {
                while (isActive) {
                    // [Eta-Fork] 唤醒后暂停：释放麦克风让给 ASR，等浮层关闭再恢复
                    if (paused) {
                        if (audioOpened) {
                            rec.close()
                            audioOpened = false
                        }
                        delay(PAUSE_POLL_MS)
                        continue
                    }
                    if (!audioOpened) {
                        if (!rec.open()) {
                            delay(PAUSE_POLL_MS)
                            continue
                        }
                        audioOpened = true
                    }

                    val n = rec.readFrame()
                    if (n <= 0) {
                        delay(20)
                        continue
                    }

                    // [Eta-Fork] 能量门控：静音帧不推理，显著降低 CPU 占用
                    if (rec.rms(n) < WakeWordAudio.ENERGY_GATE) continue

                    val keyword = kws.accept(rec.toFloatArray(n))
                    if (keyword != null) {
                        AndroidAgentLogger.info(
                            "WakeWord: hit '${keyword.text}' profile=${keyword.profile.wireValue}",
                        )
                        onWakeWord(keyword, kws.lastNativeKeyword)
                    }
                }
            } finally {
                runCatching { rec.close() }
            }
        }
    }

    // ---- 唤醒分发 ----

    /**
     * [Eta-Fork] 通过透明桥 Activity 唤起助理。
     *
     * 桥让应用获得可见 Activity，浮层才能合法启动 microphone 前台服务；
     * 桥自身延迟 1 秒结束，确保前台服务已建立。
     */
    private fun onWakeWord(keyword: WakeWordKeywords.Keyword, raw: String = "") {
        paused = true
        // [Eta-Fork] 命中词自带档位，直接写入 :voice -> 主进程的一次性交接文件
        WakeWordProfileState.setForHandoff(this, keyword.profile)
        // [Eta-Fork][临时诊断] 记录命中词、档位与 native 原始回传（@index）
        WakeWordDiagnostics.reset(
            this,
            "hit '${keyword.text}' tokens=${keyword.tokens} " +
                "profile=${keyword.profile.wireValue} raw=$raw",
        )

        // [Eta-Fork] 播放唤醒确认音：仅在语音唤醒命中时执行；
        // 快捷开关与长按电源键不经过 WakeWordService，因此不会发声。
        playWakeAck()

        // [Eta-Fork] 熄屏时点亮屏幕 3 秒：浮层虽有 FLAG_SHOW_WHEN_LOCKED，
        // 但不会自动亮屏，不点亮则入场光效与波形都看不见。
        wakeScreenIfNeeded()

        // [Eta-Fork] 语音唤醒的桥策略：
        // - 解锁：不保持桥，与快捷开关一致，由桥 onCreate 内立即 finish，只借用一次前台身份；
        // - 锁屏：保持桥可见直到浮层关闭，三方 overlay 无法自行显示在 ColorOS 安全锁屏上。
        val keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val intent = Intent(this, EtaVoiceAssistBridgeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // [Eta-Fork] 档位随启动桥的 Intent 真实跨进程传递（:voice -> 主进程），
            // 不依赖主进程读取 :voice 的静态态，也不依赖交接文件的时序
            putExtra(EtaVoiceAssistBridgeActivity.EXTRA_TOOL_PROFILE, keyword.profile.wireValue)
            if (keyguardLocked) {
                putExtra(EtaVoiceAssistBridgeActivity.EXTRA_KEEP_UNTIL_DISMISS, true)
            }
        }
        runCatching { startActivity(intent) }
            .onFailure {
                AndroidAgentLogger.error("WakeWord: bridge launch failed, fallback to overlay", it)
                // [Eta-Fork] 回退浮层时同样启用连续对话与唤醒档位
                runCatching {
                    EtaAssistantOverlayService.show(
                        this,
                        null,
                        continuousDialogue = true,
                        toolProfile = keyword.profile,
                    )
                }
            }

        listenOverlayClosed()
    }

    /** [Eta-Fork] 播放"来了"确认音。音量跟随媒体音量，失败不影响唤醒主流程。 */
    private fun playWakeAck() {
        val pool = wakeAckPool
        val id = wakeAckSoundId
        if (pool == null || id == 0 || !wakeAckLoaded) return
        runCatching { pool.play(id, 1f, 1f, 1, 0, 1f) }
            .onFailure { AndroidAgentLogger.warn("WakeWord: play ack failed: ${it.javaClass.simpleName}") }
    }

    /** [Eta-Fork] 屏幕熄灭时短暂点亮，让浮层入场光效可见。 */
    private fun wakeScreenIfNeeded() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isScreenOn) return
        runCatching {
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "EtaFork:WakeWordScreen",
            )
            wl.acquire(SCREEN_WAKE_MS)
        }.onFailure { AndroidAgentLogger.warn("WakeWord: wake screen failed: ${it.javaClass.simpleName}") }
    }

    /** [Eta-Fork] 浮层关闭后恢复监听；60 秒兜底防止广播丢失导致永久暂停。 */
    private fun listenOverlayClosed() {
        unregisterOverlayReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_OVERLAY_CLOSED) {
                    resumeListening("overlay-closed")
                }
            }
        }
        overlayReceiver = receiver
        registerReceiver(receiver, IntentFilter(ACTION_OVERLAY_CLOSED), RECEIVER_NOT_EXPORTED)

        scope.launch {
            withTimeoutOrNull(RESUME_FALLBACK_MS) {
                while (isActive) {
                    if (!paused) return@withTimeoutOrNull
                    delay(1_000)
                }
            }
            if (paused) resumeListening("timeout")
        }
    }

    private fun resumeListening(reason: String) {
        if (!paused) return
        paused = false
        unregisterOverlayReceiver()
        // [Eta-Fork] 唤醒会话结束即清档位，避免残留档位影响后续快捷开关/电源键入口
        WakeWordProfileState.clearHandoff(this)
        AndroidAgentLogger.info("WakeWord: resume listening ($reason)")
    }

    private fun unregisterOverlayReceiver() {
        overlayReceiver?.let { runCatching { unregisterReceiver(it) } }
        overlayReceiver = null
    }

    // ---- 通知 ----

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.wake_word_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        // [Eta-Fork] 用广播关闭，由主进程的 WakeWordControlReceiver 处理，
        // 避免从通知再启动服务触发后台启动限制，也避免跨进程写开关不同步
        val stopIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(ACTION_STOP).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wake_word)
            .setContentTitle(getString(R.string.wake_word_notification_title))
            .setContentText(getString(R.string.wake_word_notification_text))
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_wake_word, getString(R.string.wake_word_action_stop), stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /** [Eta-Fork] 通知按钮发送的关闭广播。 */
        const val ACTION_STOP = "io.github.mangi.eta.action.STOP_WAKE_WORD"

        /** [Eta-Fork] 浮层关闭广播，由 EtaAssistantOverlayService 在退出路径发出。 */
        const val ACTION_OVERLAY_CLOSED = "io.github.mangi.eta.action.VOICE_OVERLAY_CLOSED"

        private const val CHANNEL_ID = "eta_wake_word"
        private const val NOTIFICATION_ID = 4219
        private const val RESUME_FALLBACK_MS = 60_000L
        private const val PAUSE_POLL_MS = 500L

        /** [Eta-Fork] 唤醒点亮屏幕的保持时长。 */
        private const val SCREEN_WAKE_MS = 3_000L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, WakeWordService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }
    }
}
