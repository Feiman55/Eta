package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.math.abs
import kotlin.math.roundToInt

/** 按需开启的宏悬浮触发键：圆键是唯一拖动/展开热区，平时默认关闭、零干扰。 */
internal object MacroTriggerOverlay {
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var panel: LinearLayout? = null
    private var dragging = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var downLpX = 0
    private var downLpY = 0
    private var touchSlop = 12f

    fun sync(context: Context, enabled: Boolean) {
        MacroOverlaySupport.bind(context)
        if (enabled) show(context) else hide()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context) {
        MacroOverlaySupport.bind(context)
        if (rootView != null) {
            refreshPanel(context)
            return
        }
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_TRIGGER_SHOW_REJECT reason=NO_OVERLAY_PERMISSION")
            return
        }
        val wm = MacroOverlaySupport.windowManager(context) ?: run {
            AndroidAgentLogger.warn("MACRO_TRIGGER_SHOW_REJECT reason=NO_WINDOW_MANAGER")
            return
        }
        val ctx = MacroOverlaySupport.overlayContext(context)
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        appContext = context.applicationContext
        windowManager = wm

        val container = FrameLayout(ctx)
        val panelView = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.argb(235, 32, 32, 36))
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
        }
        val fabView = TextView(ctx).apply {
            text = "宏"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 38, 38, 42))
            }
        }
        container.addView(
            panelView,
            FrameLayout.LayoutParams(
                dp(220f),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply { setMargins(0, dp(56f), 0, 0) },
        )
        container.addView(
            fabView,
            FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END),
        )
        panel = panelView
        fabView.setOnTouchListener { _, event -> handleFabTouch(event) }

        val lp = WindowManager.LayoutParams(
            dp(224f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            MacroOverlaySupport.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (screenW, _) = MacroOverlaySupport.mainDisplaySize(context)
            x = (screenW - dp(236f)).coerceAtLeast(0)
            y = dp(150f)
        }
        val added = runCatching { wm.addView(container, lp) }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_TRIGGER_SHOW_FAILED type=${error.javaClass.simpleName}")
        }.isSuccess
        if (!added) return
        rootView = container
        layoutParams = lp
        refreshPanel(context)
        AndroidAgentLogger.info("MACRO_TRIGGER_SHOW overlayType=${lp.type} x=${lp.x} y=${lp.y}")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun handleFabTouch(event: MotionEvent): Boolean {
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
                if (!moved) {
                    togglePanel()
                    AndroidAgentLogger.info("MACRO_TRIGGER_FAB_CLICK panel=${panel?.visibility}")
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
            else -> return true
        }
    }

    private fun togglePanel() {
        val panelView = panel ?: return
        val show = panelView.visibility != View.VISIBLE
        panelView.visibility = if (show) View.VISIBLE else View.GONE
        AndroidAgentLogger.info(if (show) "MACRO_TRIGGER_PANEL_OPEN" else "MACRO_TRIGGER_PANEL_CLOSE")
    }

    fun refreshPanel(context: Context) {
        val panelView = panel ?: return
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }
        panelView.removeAllViews()
        panelView.addView(
            TextView(panelView.context).apply {
                text = "Macro"
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(dp(4f), dp(2f), dp(4f), dp(6f))
            },
        )
        val macros = MacroStore.macros.value
        if (macros.isEmpty()) {
            panelView.addView(
                TextView(panelView.context).apply {
                    text = "-"
                    textSize = 12f
                    setTextColor(Color.argb(200, 255, 255, 255))
                    setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
                },
            )
            return
        }
        for (macro in macros.take(12)) {
            val row = LinearLayout(panelView.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2f), dp(3f), dp(2f), dp(3f))
            }
            row.addView(
                TextView(row.context).apply {
                    text = macro.name.take(14)
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            row.addView(
                makeActionButton(panelView.context, "主") {
                    AndroidAgentLogger.info("MACRO_TRIGGER_PLAY id=${macro.id} target=MAIN")
                    MacroPlayer.play(context, macro, MacroTargetKind.MAIN)
                },
            )
            row.addView(
                makeActionButton(panelView.context, "虚") {
                    val snap = VirtualDisplayController.snapshots.value
                    if (!snap.active) {
                        AndroidAgentLogger.warn("MACRO_TRIGGER_PLAY_REJECT id=${macro.id} target=VIRTUAL reason=INACTIVE")
                        return@makeActionButton
                    }
                    AndroidAgentLogger.info(
                        "MACRO_TRIGGER_PLAY id=${macro.id} target=VIRTUAL displayId=${snap.displayId}",
                    )
                    MacroPlayer.play(context, macro, MacroTargetKind.VIRTUAL)
                },
            )
            panelView.addView(row)
        }
    }

    private fun makeActionButton(context: Context, label: String, onClick: () -> Unit): TextView {
        val density = context.resources.displayMetrics.density
        val pad = (4f * density).roundToInt()
        return TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(220, 70, 96, 150))
            setPadding(pad * 2, pad / 2, pad * 2, pad / 2)
            setOnClickListener { onClick() }
        }
    }

    fun hide() {
        val view = rootView ?: return
        val wm = windowManager
        if (wm != null) runCatching { wm.removeView(view) }
        rootView = null
        layoutParams = null
        panel = null
        windowManager = null
        appContext = null
        AndroidAgentLogger.info("MACRO_TRIGGER_HIDE")
    }
}
