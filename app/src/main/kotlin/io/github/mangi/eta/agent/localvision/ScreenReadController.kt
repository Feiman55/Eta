package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.view.Display
import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * [Eta-Fork][LocalVision] 本地读屏 / 记录屏幕文字总调度，零模型轮次、零 token。
 *
 * 关键时序：先等语音监听胶囊彻底 detach → 再取帧 OCR → 最后才创建读屏浮窗。
 * 取帧时刻画面上不存在任何 Eta 浮窗，因此不传 screenshotExcludedPackages：
 * 传自身包名会触发 ScreenshotWindowPolicy.BLOCK_UNKNOWN 并禁止 root screencap 回退，
 * 反而使截图直接失败。
 */
internal object ScreenReadController {
    enum class Mode { READ_ALOUD, RECORD_ONLY }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var current: Session? = null

    fun start(context: Context, mode: Mode) {
        val app = context.applicationContext
        current?.stop()
        val session = Session(app)
        current = session
        session.run(mode) { if (current === session) current = null }
    }

    fun stopCurrent() {
        val session = current ?: return
        current = null
        session.stop()
    }

    private class Session(private val context: Context) {
        private var playback: ScreenReadPlayback? = null
        private var overlay: ScreenReadOverlay? = null
        private var job: Job? = null
        @Volatile
        private var stopped = false

        fun run(mode: Mode, onFinish: () -> Unit) {
            job = scope.launch(Dispatchers.IO) {
                val device = RootShellDeviceController(logger = AndroidAgentLogger)
                try {
                    val observation = device.observe(
                        includeScreenshot = true,
                        includeUiTree = false,
                        maxNodes = 1,
                        displayId = Display.DEFAULT_DISPLAY,
                        allowAutoScreenshotFallback = true,
                    )
                    val reference = observation.image?.reference
                    if (reference.isNullOrBlank()) {
                        AndroidAgentLogger.warn(
                            "LocalVision screen read: screenshot unavailable " +
                                "observation=${observation.content.take(120)}"
                        )
                        return@launch
                    }
                    val boxes = LocalOcr.recognize(context, reference).getOrElse { error ->
                        AndroidAgentLogger.warn("LocalVision screen read OCR failed: ${error.message}")
                        return@launch
                    }
                    val space = observation.coordinateSpace
                    val scale = if (space != null && space.screenHeight > 0 && space.screenshotHeight > 0) {
                        space.screenshotHeight.toFloat() / space.screenHeight.toFloat()
                    } else 1f
                    val statusBarCutoff = (ScreenReadText.statusBarCutoff(context) * scale).roundToInt()
                    val text = ScreenReadText.organize(
                        boxes = boxes,
                        topCutoffPx = statusBarCutoff,
                        screenshotHeightPx = space?.screenshotHeight ?: 0,
                    )
                    if (text.isBlank()) {
                        AndroidAgentLogger.info("LocalVision screen read: no text recognized boxes=${boxes.size}")
                        return@launch
                    }
                    val recorded = ScreenReadStore.append(context, text)
                    AndroidAgentLogger.info(
                        "LocalVision screen read: mode=$mode boxes=${boxes.size} " +
                            "chars=${text.length} recorded=$recorded"
                    )
                    if (mode == Mode.RECORD_ONLY || stopped) return@launch

                    withContext(Dispatchers.Main) {
                        if (stopped) return@withContext
                        val overlayInstance = ScreenReadOverlay(
                            context = context,
                            onPause = { playback?.pause() },
                            onResume = { playback?.resume() },
                            onStop = { stop(); onFinish() },
                        )
                        val playbackInstance = ScreenReadPlayback(context, scope) {
                            if (!stopped) {
                                stopped = true
                                scope.launch(Dispatchers.Main.immediate) {
                                    overlayInstance.hide()
                                    overlay = null
                                    playback = null
                                    onFinish()
                                }
                            }
                        }
                        overlay = overlayInstance
                        playback = playbackInstance
                        overlayInstance.show()
                        playbackInstance.start(text)
                    }
                } catch (error: Exception) {
                    AndroidAgentLogger.warn("LocalVision screen read failed: ${error.javaClass.simpleName} ${error.message}")
                }
            }
        }

        fun stop() {
            if (stopped) return
            stopped = true
            job?.cancel()
            job = null
            playback?.stop(notify = false)
            playback = null
            val overlayToHide = overlay
            overlay = null
            scope.launch(Dispatchers.Main.immediate) { overlayToHide?.hide() }
        }
    }
}
