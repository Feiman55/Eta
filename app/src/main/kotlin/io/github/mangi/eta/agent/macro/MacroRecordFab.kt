package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 录制两段式圆形悬浮球：点「开始录制」只出球，点球才开始采集，再点球停止并直接弹保存页。
 * 平时不挂全屏采集窗，用户可先退回并打开目标应用；录制中由本球置于采集窗之上作为唯一停止入口。
 */
internal object MacroRecordFab {
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var fabView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var recording = false
    private var dragging = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var downLpX = 0
    private var downLpY = 0
    private var touchSlop = 12f

    fun isShown(): Boolean = rootView != null

    fun show(context: Context) {
        MacroOverlaySupport.bind(context)
        if (rootView != null) return
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_REJECT reason=NO_OVERLAY_PERMISSION")
            return
        }
        val wm = MacroOverlaySupport.windowManager(context) ?: run {
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_REJECT reason=NO_WINDOW_MANAGER")
            return
        }
        val ctx = MacroOverlaySupport.overlayContext(context)
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        appContext = context.applicationContext
        windowManager = wm
        recording = false

        val fab = TextView(ctx).apply {
            text = "录"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 60, 130, 200))
            }
        }
        val container = FrameLayout(ctx).apply { addView(fab, FrameLayout.LayoutParams(dp(48f), dp(48f))) }
        fabView = fab
        fab.setOnTouchListener { _, event -> handleTouch(event) }

        val lp = WindowManager.LayoutParams(
            dp(48f),
            dp(48f),
            MacroOverlaySupport.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (screenW, _) = MacroOverlaySupport.mainDisplaySize(context)
            x = (screenW - dp(64f)).coerceAtLeast(0)
            y = dp(140f)
        }
        val added = runCatching { wm.addView(container, lp) }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_SHOW_FAILED type=${error.javaClass.simpleName}")
        }.isSuccess
        if (!added) return
        rootView = container
        layoutParams = lp
        AndroidAgentLogger.info("MACRO_RECORD_FAB_SHOW overlayType=${lp.type} x=${lp.x} y=${lp.y}")
    }

    /** 录制窗挂起后把圆球重新置于最上层，避免被全屏透明采集层盖住。 */
    fun setRecording(context: Context, value: Boolean) {
        recording = value
        fabView?.apply {
            text = if (value) "■" else "录"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    if (value) Color.argb(235, 190, 60, 60)
                    else Color.argb(220, 60, 130, 200),
                )
            }
        }
        val view = rootView
        val lp = layoutParams
        val wm = windowManager
        if (view != null && lp != null && wm != null && value) {
            runCatching {
                wm.removeView(view)
                wm.addView(view, lp)
            }.onFailure { error ->
                AndroidAgentLogger.warn("MACRO_RECORD_FAB_RAISE_FAILED type=${error.javaClass.simpleName}")
            }
        }
        AndroidAgentLogger.info("MACRO_RECORD_FAB_STATE recording=$value")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun handleTouch(event: MotionEvent): Boolean {
        val lp = layoutParams ?: return false
        val wm = windowManager ?: return false
        val view = rootView ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                moved = false
                downX = event.rawX
                downY = event.rawY
                downLpX = lp.x
                downLpY = lp.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                if (moved) {
                    lp.x = downLpX + dx.roundToInt()
                    lp.y = downLpY + dy.roundToInt()
                    runCatching { wm.updateViewLayout(view, lp) }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) return true
                dragging = false
                if (!moved) onFabClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
            else -> return true
        }
    }

    private fun onFabClick() {
        val context = appContext ?: return
        if (recording) {
            AndroidAgentLogger.info("MACRO_RECORD_FAB_CLICK action=STOP")
            MacroRecorder.stop()
            hide()
            val intent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_OPEN_MACRO_EDITOR
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { context.startActivity(intent) }.onFailure { error ->
                AndroidAgentLogger.warn("MACRO_RECORD_FAB_OPEN_EDITOR_FAILED type=${error.javaClass.simpleName}")
            }
        } else {
            AndroidAgentLogger.info("MACRO_RECORD_FAB_CLICK action=START")
            val started = MacroRecorder.start(context)
            if (started) {
                setRecording(context, true)
            } else {
                Toast.makeText(context, R.string.macro_record_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun hide() {
        val view = rootView ?: return
        val wm = windowManager
        if (wm != null) runCatching { wm.removeView(view) }
        rootView = null
        fabView = null
        layoutParams = null
        windowManager = null
        appContext = null
        recording = false
        AndroidAgentLogger.info("MACRO_RECORD_FAB_HIDE")
    }
}
