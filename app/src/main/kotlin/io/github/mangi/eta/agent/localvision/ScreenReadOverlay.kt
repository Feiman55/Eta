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
    private var paused = false
    private var showing = false

    fun show() {
        if (showing) return
        val density = context.resources.displayMetrics.density
        val pad = (5 * density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, (2 * density).toInt(), pad, (2 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12 * density
                setColor(Color.argb(225, 28, 28, 32))
            }
        }
        val label = TextView(context).apply {
            text = "读屏"
            textSize = 10f
            setTextColor(Color.WHITE)
            setPadding((5 * density).toInt(), 0, (5 * density).toInt(), 0)
        }
        val toggle = TextView(context).apply {
            text = "暂停"
            textSize = 10f
            setTextColor(Color.WHITE)
            setPadding((5 * density).toInt(), (3 * density).toInt(), (5 * density).toInt(), (3 * density).toInt())
            isClickable = true
            setOnClickListener {
                if (paused) {
                    paused = false
                    text = "暂停"
                    onResume()
                } else {
                    paused = true
                    text = "继续"
                    onPause()
                }
            }
        }
        val stop = TextView(context).apply {
            text = "停止"
            textSize = 10f
            setTextColor(Color.WHITE)
            setPadding((5 * density).toInt(), (3 * density).toInt(), (5 * density).toInt(), (3 * density).toInt())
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
            x = (screenWidth * 0.78f).toInt()
            y = (96 * density).roundToInt()
            alpha = 0.3f
            windowAnimations = 0
        }
        container.attachDrag(lp, listOf(toggle, stop))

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
        paused = false
        runCatching { rootView?.let(windowManager::removeViewImmediate) }
        rootView = null
        params = null
    }

    /**
     * 整个浮窗都可作为拖动手柄；触摸点落在按钮上时放行点击，
     * 拖动时更新根视图布局（更新子 View 会导致 updateViewLayout 失效）。
     */
    private fun View.attachDrag(lp: WindowManager.LayoutParams, buttons: List<View>) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = 3 * context.resources.displayMetrics.density
        setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (buttons.any { it.containsScreenPoint(event.rawX, event.rawY) }) {
                        return@setOnTouchListener false
                    }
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
                        runCatching { windowManager.updateViewLayout(this, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
                else -> false
            }
        }
    }

    private fun View.containsScreenPoint(x: Float, y: Float): Boolean {
        val location = IntArray(2)
        getLocationOnScreen(location)
        return x >= location[0] && x <= location[0] + width &&
            y >= location[1] && y <= location[1] + height
    }
}
