package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * [Eta-Fork][LocalVision] 读屏专用的紧凑可移动浮窗：只提供「暂停/继续/停止」，不占用大屏、不参与 OCR。
 *
 * OCR 取帧发生在浮窗创建之前，因此浮窗不会进入识别输入；若系统未授予悬浮窗权限，
 * 显示失败静默降级，朗读仍照常进行。
 * FLAG_KEEP_SCREEN_ON 保证朗读期间不息屏，hide() 后由系统自动释放，不残留 WakeLock。
 *
 * 交互分工：「读屏」标签是唯一拖动手柄，暂停/停止是独立可点按钮，互不拦截触摸事件；
 * 透明度做在根视图而非 WindowManager.LayoutParams 上，避免部分系统对半透明窗口丢失触摸。
 */
internal class ScreenReadOverlay(
    private val context: Context,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    private val onStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var showing = false

    fun show() {
        if (showing) return
        val density = context.resources.displayMetrics.density
        val pad = (6 * density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0.3f
            setPadding(pad, (4 * density).toInt(), pad, (4 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14 * density
                setColor(Color.argb(235, 28, 28, 32))
            }
        }
        val label = TextView(context).apply {
            text = "读屏"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding((9 * density).toInt(), (5 * density).toInt(), (9 * density).toInt(), (5 * density).toInt())
        }
        var paused = false
        val toggle = TextView(context).apply {
            text = "暂停"
            textSize = 13f
            setTextColor(Color.WHITE)
            minWidth = (48 * density).roundToInt()
            minimumHeight = (30 * density).roundToInt()
            gravity = Gravity.CENTER
            setPadding((8 * density).toInt(), (5 * density).toInt(), (8 * density).toInt(), (5 * density).toInt())
            isClickable = true
            setOnClickListener {
                paused = !paused
                text = if (paused) "继续" else "暂停"
                if (paused) onPause() else onResume()
            }
        }
        val stop = TextView(context).apply {
            text = "停止"
            textSize = 13f
            setTextColor(Color.WHITE)
            minWidth = (48 * density).roundToInt()
            minimumHeight = (30 * density).roundToInt()
            gravity = Gravity.CENTER
            setPadding((8 * density).toInt(), (5 * density).toInt(), (8 * density).toInt(), (5 * density).toInt())
            isClickable = true
            setOnClickListener { onStop() }
        }
        container.addView(label)
        container.addView(toggle)
        container.addView(stop)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val screenWidth = context.resources.displayMetrics.widthPixels
            x = (screenWidth * 0.72f).toInt()
            y = (96 * density).roundToInt()
            windowAnimations = 0
        }
        label.attachDrag(lp, container)

        try {
            windowManager.addView(container, lp)
            rootView = container
            params = lp
            showing = true
        } catch (error: Exception) {
            AndroidAgentLogger.warn("LocalVision screen read overlay unavailable: ${error.javaClass.simpleName} ${error.message}")
        }
    }

    fun hide() {
        if (!showing) return
        showing = false
        runCatching { rootView?.let(windowManager::removeViewImmediate) }
        rootView = null
        params = null
    }

    /** 只绑在「读屏」手柄上；拖动时更新根视图布局，按钮完全不参与触摸拦截。 */
    private fun View.attachDrag(lp: WindowManager.LayoutParams, root: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = 3 * context.resources.displayMetrics.density
        setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.roundToInt()
                        lp.y = (startY + dy.roundToInt()).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(root, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
                else -> false
            }
        }
    }
}
