package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.math.abs

/**
 * [Eta-Fork][LocalVision] 读屏专用的小型可移动浮窗：只提供「暂停/继续/停止」，不占用大屏、不参与 OCR。
 *
 * OCR 取帧发生在浮窗创建之前，因此浮窗不会进入识别输入；若系统未授予悬浮窗权限，
 * 显示失败静默降级，朗读仍照常进行。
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
    private var pauseButton: Button? = null
    private var paused = false
    private var showing = false

    fun show() {
        if (showing) return
        val density = context.resources.displayMetrics.density
        val pad = (8 * density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, (4 * density).toInt(), pad, (4 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20 * density
                setColor(Color.argb(215, 28, 28, 32))
            }
        }
        val label = TextView(context).apply {
            text = "读屏中"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            isClickable = true
        }
        val toggle = Button(context).apply {
            text = "暂停"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            isAllCaps = false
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
            pauseButton = this
        }
        val stop = Button(context).apply {
            text = "停止"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            isAllCaps = false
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val screenWidth = context.resources.displayMetrics.widthPixels
            x = (screenWidth * 0.72f).toInt()
            y = (110 * density).toInt()
            windowAnimations = 0
        }
        label.attachDrag(lp)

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
        pauseButton = null
        runCatching { rootView?.let(windowManager::removeViewImmediate) }
        rootView = null
        params = null
    }

    /** 「读屏中」标签作为拖动手柄：DOWN 即接管，三个按钮保持独立点击。 */
    private fun View.attachDrag(lp: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        val slop = 4 * context.resources.displayMetrics.density
        setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) {
                        lp.x = startX + dx.toInt()
                        lp.y = (startY + dy.toInt()).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(this, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }
}
