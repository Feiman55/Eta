package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 主屏宏录制：全屏透明接收层取归一化坐标，抬手后临时穿透并用无障碍手势原样转发。
 *
 * 全程不引用 RootAccess / ShizukuAccess；「录制即回放」保证下层按钮照常生效。
 */
internal object MacroRecorder {
    private const val WINDOW_TOUCH_OFF_SYNC_MS = 36L
    private const val WINDOW_TOUCH_ON_SYNC_MS = 24L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var active = false
    @Volatile
    private var forwarding = false
    @Volatile
    private var recordKind: MacroKind = MacroKind.MACRO
    private var recordLandscape: Boolean = false
    private var recordConfigOrientation: Int = Configuration.ORIENTATION_UNDEFINED
    private var orientationCallbacks: ComponentCallbacks? = null
    private var downWidth: Int = 0
    private var downHeight: Int = 0

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private val recorded = ArrayList<MacroStep>()
    private val forwardQueue = java.util.ArrayDeque<ForwardTask>()
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var startTimeMs = 0L
    private var lastUpTimeMs = 0L
    private var pendingWaitMs = 0L
    private var leadWaitMs = 0L
    private var activePointerId = -1
    private var ignoreGesture = false
    private var touchSlopPx = 24f

    fun isActive(): Boolean = active

    @SuppressLint("InflateParams")
    fun start(context: Context, kind: MacroKind = MacroKind.MACRO): Boolean {
        MacroOverlaySupport.bind(context)
        val a11y = AgentAccessibilityService.current()
        if (a11y == null) {
            AndroidAgentLogger.warn("MACRO_RECORD_REJECT reason=NO_ACCESSIBILITY")
            return false
        }
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_RECORD_REJECT reason=NO_OVERLAY_PERMISSION")
            return false
        }
        synchronized(lock) {
            if (active) return true
            val ctx = MacroOverlaySupport.overlayContext(context)
            val wm = MacroOverlaySupport.windowManager(context)
            if (wm == null) {
                AndroidAgentLogger.warn("MACRO_RECORD_REJECT reason=NO_WINDOW_MANAGER")
                return false
            }
            val (width, height) = MacroOverlaySupport.mainDisplaySize(context)
            appContext = context.applicationContext
            windowManager = wm
            recordKind = kind
            recordLandscape = width > height
            recordConfigOrientation = context.applicationContext.resources.configuration.orientation
            touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            recorded.clear()
            forwardQueue.clear()
            startTimeMs = SystemClock.uptimeMillis()
            lastUpTimeMs = 0L
            pendingWaitMs = 0L
            leadWaitMs = 0L
            ignoreGesture = false
            forwarding = false

            val container = FrameLayout(ctx)
            val touchLayer = View(ctx).apply {
                setWillNotDraw(true)
                isClickable = true
            }
            container.addView(
                touchLayer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )

            touchLayer.setOnTouchListener { _, event ->
                handleTouch(event)
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                MacroOverlaySupport.overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }
            val added = runCatching { wm.addView(container, lp) }.onFailure { error ->
                AndroidAgentLogger.warn("MACRO_RECORD_ADD_VIEW_FAILED type=${error.javaClass.simpleName}")
            }.isSuccess
            if (!added) return false
            rootView = container
            layoutParams = lp
            active = true
            val orientationCb = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    if (!active || newConfig.orientation == recordConfigOrientation) return
                    recordConfigOrientation = newConfig.orientation
                    onOrientationChanged()
                }
                override fun onLowMemory() = Unit
            }
            orientationCallbacks = orientationCb
            context.applicationContext.registerComponentCallbacks(orientationCb)
            MacroStore.setRecordedSteps(0)
            MacroStore.setRecording(true)
            AndroidAgentLogger.info(
                "MACRO_RECORD_START overlayType=${lp.type} metrics=${width}x${height} " +
                    "a11y=${a11y.javaClass.simpleName}",
            )
            return true
        }
    }

    /** 采集窗自身尺寸优先，杜绝横屏下 Display 指标滞后造成的坐标截断。 */
    private fun captureBounds(): Pair<Int, Int> {
        val view = rootView
        if (view != null && view.width > 0 && view.height > 0) {
            return view.width to view.height
        }
        val ctx = appContext ?: return 0 to 0
        return MacroOverlaySupport.mainDisplaySize(ctx)
    }

    /** 录制中方向变化：立即停止并丢弃草稿，避免录出横竖混坐标的废宏。 */
    private fun onOrientationChanged() {
        val ctx = appContext ?: return
        stop()
        MacroStore.consumeDraft()
        mainHandler.post {
            Toast.makeText(ctx, R.string.macro_record_orientation_changed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        if (!active) return false
        // 无障碍注入的事件回声，不录入新步骤。
        if (event.flags and MacroOverlaySupport.FLAG_IS_ACCESSIBILITY_EVENT != 0) {
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount > 1) {
                    ignoreGesture = true
                    return true
                }
                val (cw, ch) = captureBounds()
                if (cw > 0 && ch > 0) {
                    downWidth = cw
                    downHeight = ch
                    recordLandscape = cw > ch
                }
                activePointerId = event.getPointerId(0)
                downX = event.getRawX(0)
                downY = event.getRawY(0)
                downTimeMs = event.eventTime
                pendingWaitMs = if (recorded.isEmpty() || lastUpTimeMs <= 0L) {
                    (event.eventTime - startTimeMs).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS).also { leadWaitMs = it }
                } else {
                    (event.eventTime - lastUpTimeMs).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS)
                }
                ignoreGesture = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) ignoreGesture = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                val idx = event.findPointerIndex(activePointerId)
                if (ignoreGesture || idx < 0 || recorded.size >= MacroStore.MAX_STEPS) {
                    ignoreGesture = false
                    return true
                }
                val endX = event.getRawX(idx)
                val endY = event.getRawY(idx)
                val width = downWidth.coerceAtLeast(1)
                val height = downHeight.coerceAtLeast(1)
                val distance = hypot(endX - downX, endY - downY)
                val duration = (event.eventTime - downTimeMs).coerceIn(1L, 3_000L)
                val step = if (distance < touchSlopPx) {
                    MacroStep(
                        type = MacroStepType.TAP,
                        x = (downX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y = (downY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                        waitBeforeMs = pendingWaitMs,
                    )
                } else {
                    MacroStep(
                        type = MacroStepType.SWIPE,
                        x = (downX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y = (downY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                        x2 = (endX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y2 = (endY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                        durationMs = duration.coerceIn(100L, 1_000L),
                        waitBeforeMs = pendingWaitMs,
                    )
                }
                val index = recorded.size
                recorded.add(step)
                lastUpTimeMs = event.eventTime
                MacroStore.setRecordedSteps(recorded.size)
                AndroidAgentLogger.test(
                    "录制第${index + 1}步 手指抬起已记录 ${if (step.type == MacroStepType.TAP) "点击" else "滑动"}" +
                        " 手指按压=${duration}毫秒 坐标=(${downX.roundToInt()},${downY.roundToInt()})",
                )
                enqueueForward(step, index)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                ignoreGesture = false
                return true
            }
            else -> return true
        }
    }

    private data class ForwardTask(val step: MacroStep, val index: Int)

    private class ForwardEnv(
        val a11y: AgentAccessibilityService,
        val view: View,
        val lp: WindowManager.LayoutParams,
        val wm: WindowManager,
        val ctx: Context,
    )

    private fun forwardEnv(): ForwardEnv? {
        val a11y = AgentAccessibilityService.current() ?: return null
        val view = rootView ?: return null
        val lp = layoutParams ?: return null
        val wm = windowManager ?: return null
        val ctx = appContext ?: return null
        return ForwardEnv(a11y, view, lp, wm, ctx)
    }

    /** 抬手后入队转发；窗口穿透与无障碍注入严格错开，逐条串行，避免快速点击被 BUSY 吞掉。 */
    private fun enqueueForward(step: MacroStep, index: Int) {
        val env = forwardEnv() ?: run {
            AndroidAgentLogger.warn("MACRO_RECORD_FORWARD_SKIP index=$index reason=NO_FORWARDER")
            return
        }
        forwardQueue.addLast(ForwardTask(step, index))
        if (!forwarding) drainForwardQueue(env)
    }

    private fun setTouchPassthrough(env: ForwardEnv, passthrough: Boolean, index: Int) {
        if (!env.view.isAttachedToWindow) return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (passthrough) env.lp.flags or flag else env.lp.flags and flag.inv()
        if (next == env.lp.flags) return
        env.lp.flags = next
        val ok = runCatching { env.wm.updateViewLayout(env.view, env.lp) }.onFailure { error ->
            val key = if (passthrough) "MACRO_RECORD_FLAGS_OFF_FAILED" else "MACRO_RECORD_FLAGS_ON_FAILED"
            AndroidAgentLogger.warn("$key index=$index type=${error.javaClass.simpleName}")
        }.isSuccess
        AndroidAgentLogger.test(
            "录制第${index + 1}步 " +
                (if (passthrough) "画布穿透开启" else "画布恢复可触摸") +
                (if (ok) "成功" else "失败"),
        )
    }

    /** 逐条消费转发队列：先等窗口穿透生效，再注入；注入回调后再等恢复生效，然后处理下一笔。 */
    private fun drainForwardQueue(env: ForwardEnv) {
        if (forwarding || !active) return
        val task = forwardQueue.pollFirst() ?: return
        forwarding = true
        setTouchPassthrough(env, passthrough = true, index = task.index)
        // updateViewLayout 同步到 InputDispatcher 是异步的，等约两帧再注入，避免手势打回录制窗自身。
        mainHandler.postDelayed({ dispatchForward(env, task) }, WINDOW_TOUCH_OFF_SYNC_MS)
    }

    private fun dispatchForward(env: ForwardEnv, task: ForwardTask) {
        if (!active) {
            forwarding = false
            forwardQueue.clear()
            return
        }
        val (step, index) = task
        val (capturedW, capturedH) = captureBounds()
        val width = capturedW.coerceAtLeast(1)
        val height = capturedH.coerceAtLeast(1)
        val x = (step.x * (width - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val y = (step.y * (height - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val x2 = (step.x2 * (width - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val y2 = (step.y2 * (height - 1).coerceAtLeast(1)).roundToInt().toFloat()
        AndroidAgentLogger.test(
            "录制第${index + 1}步 开始转发给下层应用（等待画布穿透${WINDOW_TOUCH_OFF_SYNC_MS}毫秒后）",
        )
        thread(name = "eta-macro-forward-$index", isDaemon = true) {
            runCatching {
                val result = if (step.type == MacroStepType.TAP) {
                    env.a11y.gestureTap(x, y, durationMs = 55L)
                } else {
                    env.a11y.gestureSwipe(x, y, x2, y2, durationMs = step.durationMs.coerceIn(100L, 1_000L))
                }
                if (result.ok) {
                    AndroidAgentLogger.test("录制第${index + 1}步 转发成功：无障碍手势已被系统确认")
                } else {
                    AndroidAgentLogger.test(
                        "录制第${index + 1}步 转发失败：${forwardFailReason(result.code)}（透传无回落）",
                    )
                }
            }.onFailure { error ->
                AndroidAgentLogger.test("录制第${index + 1}步 转发异常：${error.javaClass.simpleName}（透传无回落）")
                AndroidAgentLogger.warn("MACRO_RECORD_FORWARD_ERROR index=$index type=${error.javaClass.simpleName}")
            }
            mainHandler.post {
                setTouchPassthrough(env, passthrough = false, index = index)
                // 等窗口恢复可触摸生效后，再放开队列处理下一笔。
                mainHandler.postDelayed({
                    forwarding = false
                    if (active) {
                        drainForwardQueue(env)
                    } else {
                        forwardQueue.clear()
                    }
                }, WINDOW_TOUCH_ON_SYNC_MS)
            }
        }
    }

    private fun forwardFailReason(code: String): String = when (code) {
        "GESTURE_NOT_DISPATCHED" -> "系统拒绝手势任务"
        "SERVICE_RECONNECTED" -> "无障碍连接已失效"
        "SERVICE_TIMEOUT" -> "无障碍主线程无响应"
        "ACTION_OUTCOME_UNKNOWN" -> "系统未返回结果（可能已执行）"
        else -> code.ifBlank { "未知原因" }
    }

    fun stop() {
        synchronized(lock) {
            if (!active) return
            active = false
            val steps = recorded.toList()
            val tail = if (lastUpTimeMs > 0L) {
                (SystemClock.uptimeMillis() - lastUpTimeMs).coerceIn(0L, MacroDefaults.MAX_MACRO_WAIT_MS)
            } else {
                0L
            }
            val view = rootView
            val wm = windowManager
            if (view != null && wm != null) {
                runCatching { wm.removeView(view) }.onFailure { error ->
                    AndroidAgentLogger.warn("MACRO_RECORD_REMOVE_FAILED type=${error.javaClass.simpleName}")
                }
            }
            orientationCallbacks?.let { cb ->
                appContext?.let { runCatching { it.unregisterComponentCallbacks(cb) } }
                orientationCallbacks = null
            }
            rootView = null
            layoutParams = null
            windowManager = null
            appContext = null
            forwarding = false
            forwardQueue.clear()
            MacroStore.setRecordedSteps(0)
            MacroStore.setRecording(false)
            MacroStore.publishDraft(
                MacroDraft(steps, leadWaitMs, tail, recordKind, landscape = recordLandscape),
            )
            AndroidAgentLogger.info(
                "MACRO_RECORD_STOP steps=${steps.size} leadWaitMs=$leadWaitMs tailWaitMs=$tail",
            )
        }
    }
}
