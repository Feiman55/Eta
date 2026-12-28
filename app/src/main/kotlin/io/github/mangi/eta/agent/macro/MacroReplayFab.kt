package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 每条宏独立开关对应的回放圆球：开 A 宏开关出球，点开软件后点球开始回放，再点球结束。
 * 目标固定主屏（与「点开桌面软件再点球」一致）；虚拟屏回放走第二栏的「虚拟屏播放」。
 */
internal object MacroReplayFab {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var fabView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var boundMacroId: String? = null
    private var dragging = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var downLpX = 0
    private var downLpY = 0
    private var touchSlop = 12f

    fun sync(context: Context, macroId: String?) {
        MacroOverlaySupport.bind(context)
        if (macroId == null) {
            hide()
            return
        }
        MacroStore.load(context)
        if (MacroStore.find(macroId) == null) {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_REJECT reason=MACRO_MISSING id=$macroId")
            return
        }
        boundMacroId = macroId
        ensureObserver(context)
        if (rootView != null) {
            updateFabText(MacroPlayer.playingId.value != null)
            AndroidAgentLogger.info("MACRO_REPLAY_FAB_BIND id=$macroId")
            return
        }
        show(context)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(context: Context) {
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_REJECT reason=NO_OVERLAY_PERMISSION")
            return
        }
        val wm = MacroOverlaySupport.windowManager(context) ?: run {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_REJECT reason=NO_WINDOW_MANAGER")
            return
        }
        val ctx = MacroOverlaySupport.overlayContext(context)
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        appContext = context.applicationContext
        windowManager = wm

        val fab = TextView(ctx).apply {
            text = "宏"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 70, 96, 150))
            }
        }
        val container = FrameLayout(ctx).apply { addView(fab, FrameLayout.LayoutParams(dp(48f), dp(48f))) }
        fabView = fab
        fab.setOnTouchListener { _, event -> handleFabTouch(event) }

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
            y = dp(200f)
        }
        val added = runCatching { wm.addView(container, lp) }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_SHOW_FAILED type=${error.javaClass.simpleName}")
        }.isSuccess
        if (!added) return
        rootView = container
        layoutParams = lp
        updateFabText(MacroPlayer.playingId.value != null)
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_SHOW id=$boundMacroId overlayType=${lp.type} x=${lp.x} y=${lp.y}")
    }

    private fun ensureObserver(context: Context) {
        if (observing) return
        observing = true
        val app = context.applicationContext
        scope.launch {
            combine(MacroPlayer.playingId, MacroStore.macros) { playing, macros -> playing to macros }
                .collect { (playing, macros) ->
                    if (rootView == null) return@collect
                    val id = boundMacroId
                    if (id != null && macros.none { it.id == id }) {
                        MacroStore.setReplayFabMacro(app, null)
                        hide()
                        return@collect
                    }
                    updateFabText(playing != null)
                }
        }
    }

    private fun updateFabText(playing: Boolean) {
        fabView?.apply {
            text = if (playing) "■" else "宏"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    if (playing) Color.argb(235, 190, 60, 60)
                    else Color.argb(220, 70, 96, 150),
                )
            }
        }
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
        if (MacroPlayer.playingId.value != null) {
            AndroidAgentLogger.info("MACRO_REPLAY_FAB_CLICK action=STOP")
            MacroPlayer.cancel()
            return
        }
        val id = boundMacroId
        val macro = id?.let { MacroStore.find(it) }
        if (macro == null) {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_CLICK_REJECT reason=MACRO_MISSING id=$id")
            return
        }
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_CLICK action=PLAY id=$id target=MAIN steps=${macro.steps.size}")
        MacroPlayer.play(context, macro, MacroTargetKind.MAIN)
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
        boundMacroId = null
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_HIDE")
    }
}
