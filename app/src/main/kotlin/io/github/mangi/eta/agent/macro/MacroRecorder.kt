package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var active = false
    @Volatile
    private var forwarding = false

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var statusView: TextView? = null

    private val recorded = ArrayList<MacroStep>()
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var activePointerId = -1
    private var ignoreGesture = false
    private var touchSlopPx = 24f

    fun isActive(): Boolean = active

    @SuppressLint("InflateParams")
    fun start(context: Context): Boolean {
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
            if (active) {
                AndroidAgentLogger.info("MACRO_RECORD_REJECT reason=ALREADY_ACTIVE")
                return true
            }
            val ctx = MacroOverlaySupport.overlayContext(context)
            val wm = MacroOverlaySupport.windowManager(context)
            if (wm == null) {
                AndroidAgentLogger.warn("MACRO_RECORD_REJECT reason=NO_WINDOW_MANAGER")
                return false
            }
            val (width, height) = MacroOverlaySupport.mainDisplaySize(context)
            appContext = context.applicationContext
            windowManager = wm
            touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            recorded.clear()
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

            val density = context.resources.displayMetrics.density
            val pad = (10f * density).roundToInt()
            val status = TextView(ctx).apply {
                text = "Macro · 0"
                textSize = 13f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(215, 30, 30, 30))
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            val stop = TextView(ctx).apply {
                text = "■"
                textSize = 14f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(235, 190, 60, 60))
                setPadding(pad, pad / 2, pad, pad / 2)
                setOnClickListener {
                    AndroidAgentLogger.info("MACRO_RECORD_STOP_CLICK steps=${recorded.size}")
                    stop()
                }
            }
            statusView = status
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(status)
                addView(stop)
            }
            container.addView(
                bar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START,
                ).apply {
                    setMargins(pad, pad, 0, 0)
                },
            )

            touchLayer.setOnTouchListener { _, event ->
                handleTouch(event, width, height)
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
            MacroStore.setRecording(true)
            AndroidAgentLogger.info(
                "MACRO_RECORD_START overlayType=${lp.type} metrics=${width}x${height} " +
                    "a11y=${a11y.javaClass.simpleName}",
            )
            return true
        }
    }

    private fun handleTouch(event: MotionEvent, width: Int, height: Int): Boolean {
        if (!active) return false
        // 无障碍注入的事件回声，不录入新步骤。
        if (event.flags and MacroOverlaySupport.FLAG_IS_ACCESSIBILITY_EVENT != 0) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount > 1) {
                    ignoreGesture = true
                    return true
                }
                activePointerId = event.getPointerId(0)
                downX = event.getRawX(0)
                downY = event.getRawY(0)
                downTimeMs = event.eventTime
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
                val distance = hypot(endX - downX, endY - downY)
                val duration = (event.eventTime - downTimeMs).coerceIn(1L, 3_000L)
                val step = if (distance < touchSlopPx) {
                    MacroStep(
                        type = MacroStepType.TAP,
                        x = (downX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y = (downY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                    )
                } else {
                    MacroStep(
                        type = MacroStepType.SWIPE,
                        x = (downX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y = (downY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                        x2 = (endX / width.coerceAtLeast(1)).coerceIn(0f, 1f),
                        y2 = (endY / height.coerceAtLeast(1)).coerceIn(0f, 1f),
                        durationMs = duration.coerceIn(100L, 1_000L),
                    )
                }
                val index = recorded.size
                recorded.add(step)
                mainHandler.post { statusView?.text = "Macro · ${recorded.size}" }
                AndroidAgentLogger.info(
                    "MACRO_RECORD_STEP index=$index type=${step.type} " +
                        "x=${"%.3f".format(step.x)} y=${"%.3f".format(step.y)} " +
                        "x2=${"%.3f".format(step.x2)} y2=${"%.3f".format(step.y2)} " +
                        "durationMs=${step.durationMs}",
                )
                forwardStep(step, index)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                ignoreGesture = false
                return true
            }
            else -> return true
        }
    }

    /** 抬手后把当前录制窗临时翻成穿透，再用无障碍把同一手势注入主屏，然后恢复。 */
    private fun forwardStep(step: MacroStep, index: Int) {
        val a11y = AgentAccessibilityService.current()
        val view = rootView
        val lp = layoutParams
        val wm = windowManager
        val ctx = appContext
        if (a11y == null || view == null || lp == null || wm == null || ctx == null) {
            AndroidAgentLogger.warn("MACRO_RECORD_FORWARD_SKIP index=$index reason=NO_FORWARDER")
            return
        }
        if (forwarding) {
            AndroidAgentLogger.warn("MACRO_RECORD_FORWARD_SKIP index=$index reason=BUSY")
            return
        }
        forwarding = true
        val (width, height) = MacroOverlaySupport.mainDisplaySize(ctx)
        val x = (step.x * (width - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val y = (step.y * (height - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val x2 = (step.x2 * (width - 1).coerceAtLeast(1)).roundToInt().toFloat()
        val y2 = (step.y2 * (height - 1).coerceAtLeast(1)).roundToInt().toFloat()
        runCatching {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(view, lp)
        }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_RECORD_FLAGS_OFF_FAILED index=$index type=${error.javaClass.simpleName}")
        }
        thread(name = "eta-macro-forward", isDaemon = true) {
            val result = runCatching {
                if (step.type == MacroStepType.TAP) {
                    a11y.gestureTap(x, y, durationMs = 55L)
                } else {
                    a11y.gestureSwipe(x, y, x2, y2, durationMs = step.durationMs.coerceIn(100L, 1_000L))
                }
            }.onFailure { error ->
                AndroidAgentLogger.warn("MACRO_RECORD_FORWARD_ERROR index=$index type=${error.javaClass.simpleName}")
            }.getOrNull()
            mainHandler.post {
                forwarding = false
                runCatching {
                    lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    wm.updateViewLayout(view, lp)
                }.onFailure { error ->
                    AndroidAgentLogger.warn("MACRO_RECORD_FLAGS_ON_FAILED index=$index type=${error.javaClass.simpleName}")
                }
                AndroidAgentLogger.info(
                    "MACRO_RECORD_FORWARD index=$index type=${step.type} " +
                        "ok=${result?.ok == true} method=${result?.method.orEmpty()}",
                )
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!active) return
            active = false
            val steps = recorded.toList()
            val view = rootView
            val wm = windowManager
            if (view != null && wm != null) {
                runCatching { wm.removeView(view) }.onFailure { error ->
                    AndroidAgentLogger.warn("MACRO_RECORD_REMOVE_FAILED type=${error.javaClass.simpleName}")
                }
            }
            rootView = null
            layoutParams = null
            windowManager = null
            statusView = null
            appContext = null
            forwarding = false
            MacroStore.setRecording(false)
            MacroStore.publishDraft(steps)
            AndroidAgentLogger.info("MACRO_RECORD_STOP steps=${steps.size}")
        }
    }
}
