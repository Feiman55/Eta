package io.github.mangi.eta.agent.macro

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.ShizukuAccess
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

internal enum class MacroPlayResult { SUCCESS, CANCELLED, FAILED }

/**
 * 确定性宏回放，不经过大模型、不耗 token。
 *
 * 目标主屏：无障碍手势注入即可，零特权；目标虚拟屏：动态读取 displayId，
 * 优先无障碍带 displayId，失败回落 Root/Shizuku 的 input -d。
 */
internal object MacroPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    @Volatile
    private var cancelRequested = false

    private val mutablePlayingId = MutableStateFlow<String?>(null)
    val playingId: StateFlow<String?> = mutablePlayingId.asStateFlow()

    fun cancel() {
        if (!running.get()) return
        cancelRequested = true
        AndroidAgentLogger.info("MACRO_PLAY_CANCEL requested")
    }

    fun play(
        context: Context,
        macro: Macro,
        target: MacroTargetKind,
        onFinished: (MacroPlayResult) -> Unit = {},
    ): Boolean {
        MacroOverlaySupport.bind(context)
        if (!running.compareAndSet(false, true)) {
            AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=BUSY id=${macro.id}")
            return false
        }
        cancelRequested = false
        mutablePlayingId.value = macro.id
        val appContext = context.applicationContext
        thread(name = "eta-macro-play", isDaemon = true) {
            val result = runPlayback(appContext, macro, target)
            mutablePlayingId.value = null
            running.set(false)
            mainHandler.post { onFinished(result) }
        }
        return true
    }

    private fun runPlayback(context: Context, macro: Macro, target: MacroTargetKind): MacroPlayResult {
        val displayId: Int
        val width: Int
        val height: Int
        if (target == MacroTargetKind.VIRTUAL) {
            val snap = VirtualDisplayController.snapshots.value
            if (!snap.active || snap.width <= 0 || snap.height <= 0) {
                AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=VIRTUAL_INACTIVE id=${macro.id}")
                return MacroPlayResult.FAILED
            }
            displayId = snap.displayId
            width = snap.width
            height = snap.height
        } else {
            displayId = Display.DEFAULT_DISPLAY
            val size = MacroOverlaySupport.mainDisplaySize(context)
            width = size.first
            height = size.second
        }
        val repeat = macro.repeat.coerceIn(1, 50)
        val interval = macro.intervalMs.coerceIn(0L, 2_000L)
        AndroidAgentLogger.info(
            "MACRO_PLAY_BEGIN id=${macro.id} target=$target displayId=$displayId " +
                "size=${width}x${height} steps=${macro.steps.size} repeat=$repeat " +
                "intervalMs=$interval leadWaitMs=${macro.leadWaitMs} tailWaitMs=${macro.tailWaitMs} " +
                "a11y=${AgentAccessibilityService.current() != null} " +
                "root=${RootAccess.isGranted} shizuku=${ShizukuAccess.isGranted}",
        )
        var allOk = true
        var executed = 0
        var completedRounds = 0
        val leadWait = macro.leadWaitMs.coerceIn(0L, 10_000L)
        val tailWait = macro.tailWaitMs.coerceIn(0L, 10_000L)
        for (round in 1..repeat) {
            completedRounds = round
            if (leadWait > 0L && !sleepInterruptible(leadWait)) break
            for ((index, step) in macro.steps.withIndex()) {
                if (cancelRequested) break
                val waitMs = if (index == 0 && round == 1) {
                    0L
                } else {
                    maxOf(interval, step.waitBeforeMs.coerceIn(0L, 10_000L))
                }
                if (waitMs > 0L && !sleepInterruptible(waitMs)) break
                if (cancelRequested) break
                val dispatched = dispatch(context, step, displayId, width, height, round, index, waitMs)
                if (!dispatched) {
                    allOk = false
                    break
                }
                executed++
            }
            if (!allOk || cancelRequested) break
            if (tailWait > 0L) {
                AndroidAgentLogger.info(
                    "MACRO_PLAY_TAIL_WAIT id=${macro.id} round=$round waitMs=$tailWait",
                )
                if (!sleepInterruptible(tailWait)) break
            }
        }
        val result = when {
            cancelRequested -> MacroPlayResult.CANCELLED
            allOk -> MacroPlayResult.SUCCESS
            else -> MacroPlayResult.FAILED
        }
        AndroidAgentLogger.info(
            "MACRO_PLAY_END id=${macro.id} ok=$allOk cancelled=$cancelRequested " +
                "result=$result rounds=$completedRounds executed=$executed displayId=$displayId",
        )
        return result
    }

    private fun sleepInterruptible(waitMs: Long): Boolean {
        var remaining = waitMs
        while (remaining > 0L && !cancelRequested) {
            val slice = minOf(remaining, 50L)
            runCatching { Thread.sleep(slice) }
            remaining -= slice
        }
        return !cancelRequested
    }

    private fun dispatch(
        context: Context,
        step: MacroStep,
        displayId: Int,
        width: Int,
        height: Int,
        round: Int,
        index: Int,
        waitMs: Long,
    ): Boolean {
        val maxX = (width - 1).coerceAtLeast(1)
        val maxY = (height - 1).coerceAtLeast(1)
        val x = (step.x * maxX).roundToInt().coerceIn(0, maxX)
        val y = (step.y * maxY).roundToInt().coerceIn(0, maxY)
        val x2 = (step.x2 * maxX).roundToInt().coerceIn(0, maxX)
        val y2 = (step.y2 * maxY).roundToInt().coerceIn(0, maxY)
        val duration = step.durationMs.coerceIn(100L, 1_000L)
        val a11y = AgentAccessibilityService.current()
        val a11yOk = if (a11y != null) {
            runCatching {
                if (step.type == MacroStepType.TAP) {
                    a11y.gestureTap(x.toFloat(), y.toFloat(), durationMs = 55L, displayId = displayId).ok
                } else {
                    a11y.gestureSwipe(
                        x.toFloat(),
                        y.toFloat(),
                        x2.toFloat(),
                        y2.toFloat(),
                        durationMs = duration,
                        displayId = displayId,
                    ).ok
                }
            }.onFailure { error ->
                AndroidAgentLogger.warn(
                    "MACRO_PLAY_STEP_ERROR round=$round index=$index type=${error.javaClass.simpleName}",
                )
            }.getOrDefault(false)
        } else false
        if (a11yOk) {
            AndroidAgentLogger.info(
                "MACRO_PLAY_STEP round=$round index=$index type=${step.type} " +
                    "displayId=$displayId x=$x y=$y x2=$x2 y2=$y2 waitMs=$waitMs method=A11Y",
            )
            return true
        }
        if (!RootAccess.isGranted && !ShizukuAccess.isGranted) {
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FAIL round=$round index=$index type=${step.type} " +
                    "displayId=$displayId waitMs=$waitMs reason=NO_CHANNEL",
            )
            return false
        }
        val displayArg = if (displayId == Display.DEFAULT_DISPLAY) "" else "-d $displayId "
        val cmd = if (step.type == MacroStepType.TAP) {
            "input ${displayArg}tap $x $y"
        } else {
            "input ${displayArg}swipe $x $y $x2 $y2 $duration"
        }
        val exec = BoundedRootCommandExecutor(
            AndroidAgentLogger,
            rootAvailable = { RootAccess.isGranted },
        )
        val shellOk = try {
            exec.execute(cmd, timeoutMillis = 5_000L).ok
        } finally {
            exec.close()
        }
        AndroidAgentLogger.info(
            "MACRO_PLAY_FALLBACK round=$round index=$index type=${step.type} " +
                "displayId=$displayId waitMs=$waitMs cmd=$cmd ok=$shellOk",
        )
        return shellOk
    }
}
