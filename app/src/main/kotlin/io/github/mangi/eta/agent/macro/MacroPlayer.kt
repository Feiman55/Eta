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
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

internal enum class MacroPlayResult { SUCCESS, CANCELLED, FAILED, ORIENTATION_MISMATCH }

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
    }

    fun play(
        context: Context,
        macro: Macro,
        target: MacroTargetKind,
        onFinished: (MacroPlayResult) -> Unit = {},
    ): Boolean {
        MacroOverlaySupport.bind(context)
        val targetLandscape = when (target) {
            MacroTargetKind.MAIN -> {
                val (w, h) = MacroOverlaySupport.mainDisplaySize(context)
                w > h
            }
            MacroTargetKind.VIRTUAL -> {
                val snap = VirtualDisplayController.snapshots.value
                if (snap.active) snap.landscape else null
            }
        }
        if (targetLandscape != null && macro.landscape != targetLandscape) {
            AndroidAgentLogger.warn(
                "MACRO_PLAY_REJECT reason=ORIENTATION_MISMATCH id=${macro.id} " +
                    "recorded=${macro.landscape} target=$targetLandscape",
            )
            onFinished(MacroPlayResult.ORIENTATION_MISMATCH)
            return false
        }
        if (!running.compareAndSet(false, true)) {
            AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=BUSY id=${macro.id}")
            return false
        }
        cancelRequested = false
        mutablePlayingId.value = macro.id
        val appContext = context.applicationContext
        thread(name = "eta-macro-play", isDaemon = true) {
            val result = try {
                runPlayback(appContext, macro, target)
            } catch (error: Throwable) {
                AndroidAgentLogger.warn(
                    "MACRO_PLAY_CRASH id=${macro.id} type=${error.javaClass.simpleName}",
                )
                MacroPlayResult.FAILED
            } finally {
                mutablePlayingId.value = null
                running.set(false)
            }
            mainHandler.post { onFinished(result) }
        }
        return true
    }

    private fun runPlayback(context: Context, macro: Macro, target: MacroTargetKind): MacroPlayResult =
        if (macro.kind == MacroKind.RAPID) runRapidPlayback(context, macro, target)
        else runMacroPlayback(context, macro, target)

    /** 连点：有序点序列按每步手填间隔与圆内抖动循环回放，与录制时的人手停顿完全解耦。 */
    private fun runRapidPlayback(context: Context, macro: Macro, target: MacroTargetKind): MacroPlayResult {
        val displayId: Int
        val width: Int
        val height: Int
        if (target == MacroTargetKind.VIRTUAL) {
            val snap = VirtualDisplayController.snapshots.value
            if (!snap.active || snap.width <= 0 || snap.height <= 0) {
                AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=VIRTUAL_INACTIVE id=${macro.id}")
                return MacroPlayResult.FAILED
            }
            if (VirtualDisplayController.isManualEcoMode()) {
                AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=MANUAL_ECO id=${macro.id}")
                return MacroPlayResult.CANCELLED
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
        val loops = macro.repeat.coerceIn(1, MacroDefaults.MAX_LOOP)
        val minPress = macro.pressMinMs.coerceIn(40L, 200L)
        val maxPress = macro.pressMaxMs.coerceIn(minPress, 300L)
        val mainSize = MacroOverlaySupport.mainDisplaySize(context)
        // 给一小段起手缓冲，避免刚点完悬浮球就立刻落到手指/设置页上。
        if (!sleepInterruptible(300L)) return MacroPlayResult.CANCELLED
        var executed = 0
        var completedLoops = 0
        var allOk = true
        for (round in 1..loops) {
            completedLoops = round
            for ((index, step) in macro.steps.withIndex()) {
                if (cancelRequested) break
                val wait = if (index == 0) 0L else {
                    macro.steps[index - 1].rapidWaitMs.coerceIn(
                        MacroDefaults.MIN_RAPID_WAIT_MS,
                        MacroDefaults.MAX_RAPID_WAIT_MS,
                    )
                }
                if (wait > 0L && !sleepInterruptible(wait)) break
                if (cancelRequested) break
                val press = if (maxPress <= minPress) minPress else {
                    minPress + Random.nextLong(maxPress - minPress + 1L)
                }
                val ok = dispatchRapid(
                    context = context,
                    step = step,
                    displayId = displayId,
                    width = width,
                    height = height,
                    mainWidth = mainSize.first,
                    mainHeight = mainSize.second,
                    pressMs = press,
                    round = round,
                    index = index,
                )
                if (!ok) {
                    allOk = false
                    break
                }
                executed++
            }
            if (!allOk || cancelRequested) break
            if (round < loops) {
                val roundWait = macro.steps.last().rapidWaitMs.coerceIn(
                    MacroDefaults.MIN_RAPID_WAIT_MS,
                    MacroDefaults.MAX_RAPID_WAIT_MS,
                )
                if (!sleepInterruptible(roundWait)) break
            }
        }
        val result = when {
            cancelRequested -> MacroPlayResult.CANCELLED
            allOk -> MacroPlayResult.SUCCESS
            else -> MacroPlayResult.FAILED
        }
        AndroidAgentLogger.info(
            "MACRO_PLAY_END id=${macro.id} kind=RAPID cancelled=$cancelRequested " +
                "result=$result loops=$completedLoops executed=$executed displayId=$displayId",
        )
        return result
    }

    private fun dispatchRapid(
        context: Context,
        step: MacroStep,
        displayId: Int,
        width: Int,
        height: Int,
        mainWidth: Int,
        mainHeight: Int,
        pressMs: Long,
        round: Int,
        index: Int,
    ): Boolean {
        val maxX = (width - 1).coerceAtLeast(1)
        val maxY = (height - 1).coerceAtLeast(1)
        val radiusPx = step.jitterRadiusPx.coerceIn(0, MacroDefaults.MAX_JITTER_RADIUS_PX)
        var jitterX = 0f
        var jitterY = 0f
        if (radiusPx > 0) {
            // 圆内均匀采样（sqrt(u)*r），避免 x/y 独立随机往角落堆叠。
            val radiusX = radiusPx.toFloat() / mainWidth.coerceAtLeast(1) * maxX
            val radiusY = radiusPx.toFloat() / mainHeight.coerceAtLeast(1) * maxY
            val scale = sqrt(Random.nextDouble())
            val angle = Random.nextDouble() * 2.0 * Math.PI
            jitterX = (cos(angle) * scale * radiusX).toFloat()
            jitterY = (sin(angle) * scale * radiusY).toFloat()
        }
        // 滑动时起点与终点叠加同一抖动向量，保持轨迹方向与长度不变；0 抖动即精确手势。
        val x = (step.x * maxX + jitterX).roundToInt().coerceIn(0, maxX)
        val y = (step.y * maxY + jitterY).roundToInt().coerceIn(0, maxY)
        val x2 = (step.x2 * maxX + jitterX).roundToInt().coerceIn(0, maxX)
        val y2 = (step.y2 * maxY + jitterY).roundToInt().coerceIn(0, maxY)
        val duration = step.durationMs.coerceIn(100L, 1_000L)
        val a11y = AgentAccessibilityService.current()
        val a11yResult = if (a11y != null) {
            runCatching {
                if (step.type == MacroStepType.TAP) {
                    a11y.gestureTap(x.toFloat(), y.toFloat(), durationMs = pressMs, displayId = displayId)
                } else {
                    a11y.gestureSwipe(
                        x.toFloat(),
                        y.toFloat(),
                        x2.toFloat(),
                        y2.toFloat(),
                        durationMs = duration,
                        displayId = displayId,
                    )
                }
            }.onFailure { error ->
                AndroidAgentLogger.warn(
                    "MACRO_PLAY_STEP_ERROR round=$round index=$index type=${error.javaClass.simpleName}",
                )
            }.getOrNull()
        } else null
        if (a11yResult?.ok == true) {
            AndroidAgentLogger.test("滑点回放第${round}轮第${index + 1}步 无障碍成功")
            return true
        }
        val hasFallback = RootAccess.isGranted || ShizukuAccess.isGranted
        AndroidAgentLogger.test(
            "滑点回放第${round}轮第${index + 1}步 无障碍失败：${replayFailReason(a11yResult)}" +
                if (hasFallback) "，改用${fallbackChannelName()}回落" else "，且无 Root/Shizuku 权限",
        )
        if (!hasFallback) {
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FAIL round=$round index=$index step=${step.type} displayId=$displayId reason=NO_CHANNEL",
            )
            return false
        }
        val displayArg = if (displayId == Display.DEFAULT_DISPLAY) "" else "-d $displayId "
        val cmd = if (step.type == MacroStepType.TAP) {
            "input ${displayArg}tap $x $y"
        } else {
            "input ${displayArg}swipe $x $y $x2 $y2 $duration"
        }
        // 回落通道整段异常兜底：任何异常折算为单步失败，不中断回放状态机。
        val shellOk = runCatching {
            val exec = BoundedRootCommandExecutor(
                AndroidAgentLogger,
                rootAvailable = { RootAccess.isGranted },
            )
            try {
                exec.execute(cmd, timeoutMillis = 5_000L).ok
            } finally {
                exec.close()
            }
        }.onFailure { error ->
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FALLBACK_ERROR round=$round index=$index type=${error.javaClass.simpleName}",
            )
        }.getOrDefault(false)
        AndroidAgentLogger.test(
            "滑点回放第${round}轮第${index + 1}步 ${fallbackChannelName()}回落${if (shellOk) "成功" else "失败"}",
        )
        if (!shellOk) {
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FALLBACK_FAIL round=$round index=$index displayId=$displayId cmd=$cmd",
            )
        }
        return shellOk
    }

    private fun runMacroPlayback(context: Context, macro: Macro, target: MacroTargetKind): MacroPlayResult {
        val displayId: Int
        val width: Int
        val height: Int
        if (target == MacroTargetKind.VIRTUAL) {
            val snap = VirtualDisplayController.snapshots.value
            if (!snap.active || snap.width <= 0 || snap.height <= 0) {
                AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=VIRTUAL_INACTIVE id=${macro.id}")
                return MacroPlayResult.FAILED
            }
            if (VirtualDisplayController.isManualEcoMode()) {
                AndroidAgentLogger.warn("MACRO_PLAY_REJECT reason=MANUAL_ECO id=${macro.id}")
                return MacroPlayResult.CANCELLED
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
        val leadWait = macro.leadWaitMs.coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS)
        val tailWait = macro.tailWaitMs.coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS)
        for (round in 1..repeat) {
            completedRounds = round
            if (leadWait > 0L && !sleepInterruptible(leadWait)) break
            for ((index, step) in macro.steps.withIndex()) {
                if (cancelRequested) break
                val waitMs = if (index == 0 && round == 1) {
                    0L
                } else {
                    maxOf(interval, step.waitBeforeMs.coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS))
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
            if (tailWait > 0L && !sleepInterruptible(tailWait)) break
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
        val a11yResult = if (a11y != null) {
            runCatching {
                if (step.type == MacroStepType.TAP) {
                    a11y.gestureTap(x.toFloat(), y.toFloat(), durationMs = 55L, displayId = displayId)
                } else {
                    a11y.gestureSwipe(
                        x.toFloat(),
                        y.toFloat(),
                        x2.toFloat(),
                        y2.toFloat(),
                        durationMs = duration,
                        displayId = displayId,
                    )
                }
            }.onFailure { error ->
                AndroidAgentLogger.warn(
                    "MACRO_PLAY_STEP_ERROR round=$round index=$index type=${error.javaClass.simpleName}",
                )
            }.getOrNull()
        } else null
        if (a11yResult?.ok == true) {
            AndroidAgentLogger.test("宏回放第${round}轮第${index + 1}步 无障碍成功")
            return true
        }
        val hasFallback = RootAccess.isGranted || ShizukuAccess.isGranted
        AndroidAgentLogger.test(
            "宏回放第${round}轮第${index + 1}步 无障碍失败：${replayFailReason(a11yResult)}" +
                if (hasFallback) "，改用${fallbackChannelName()}回落" else "，且无 Root/Shizuku 权限",
        )
        if (!hasFallback) {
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
        // 回落通道整段异常兜底：任何异常折算为单步失败，不中断回放状态机。
        val shellOk = runCatching {
            val exec = BoundedRootCommandExecutor(
                AndroidAgentLogger,
                rootAvailable = { RootAccess.isGranted },
            )
            try {
                exec.execute(cmd, timeoutMillis = 5_000L).ok
            } finally {
                exec.close()
            }
        }.onFailure { error ->
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FALLBACK_ERROR round=$round index=$index type=${error.javaClass.simpleName}",
            )
        }.getOrDefault(false)
        AndroidAgentLogger.test(
            "宏回放第${round}轮第${index + 1}步 ${fallbackChannelName()}回落${if (shellOk) "成功" else "失败"}",
        )
        if (!shellOk) {
            AndroidAgentLogger.warn(
                "MACRO_PLAY_FALLBACK_FAIL round=$round index=$index type=${step.type} " +
                    "displayId=$displayId cmd=$cmd",
            )
        }
        return shellOk
    }

    private fun fallbackChannelName(): String = if (RootAccess.isGranted) "Root 通道" else "Shizuku 通道"

    private fun replayFailReason(result: AgentAccessibilityService.NodeActionResult?): String = when (result?.code) {
        null -> "无障碍服务未连接"
        "GESTURE_NOT_DISPATCHED" -> "系统拒绝手势任务"
        "SERVICE_RECONNECTED" -> "无障碍连接已失效"
        "SERVICE_TIMEOUT" -> "无障碍主线程无响应"
        "ACTION_OUTCOME_UNKNOWN" -> "系统未返回结果（可能已执行）"
        else -> result?.code.orEmpty().ifBlank { "未知原因" }
    }
}
