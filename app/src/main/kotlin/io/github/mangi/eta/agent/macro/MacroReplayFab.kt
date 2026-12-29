package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 每条宏独立开关对应的回放圆球：开 A 宏开关出球，球内显示宏名首字。
 * 未播放：单击主屏回放、长按虚拟屏回放、双击关闭该宏开关并收起球；播放中：单击停止，长按/双击忽略。
 * 回放中仅以绿色描边区分，文字不变；拖动始终是移动球位置。
 */
internal object MacroReplayFab {
    private const val FAB_DP = 40f
    private const val LONG_PRESS_MS = 550L
    private const val DOUBLE_TAP_MS = 260L
    private val mainHandler = Handler(Looper.getMainLooper())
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
    private var longPressed = false
    private var downX = 0f
    private var downY = 0f
    private var downLpX = 0
    private var downLpY = 0
    private var touchSlop = 12f
    private var tapPending = false
    private var lastTapUpMs = 0L
    private val longPressRunnable = Runnable { onFabLongPress() }
    private val singleTapRunnable = Runnable { onSingleTap() }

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
            text = initialForMacro(boundMacroId)
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 70, 96, 150))
            }
        }
        val container = FrameLayout(ctx).apply {
            addView(fab, FrameLayout.LayoutParams(dp(FAB_DP), dp(FAB_DP)))
        }
        fabView = fab
        fab.setOnTouchListener { _, event -> handleFabTouch(event) }

        val lp = WindowManager.LayoutParams(
            dp(FAB_DP),
            dp(FAB_DP),
            MacroOverlaySupport.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (screenW, _) = MacroOverlaySupport.mainDisplaySize(context)
            x = (screenW - dp(FAB_DP + 16f)).coerceAtLeast(0)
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

    private fun initialForMacro(id: String?): String {
        val name = id?.let { MacroStore.find(it)?.name }?.trim().orEmpty()
        val first = name.firstOrNull() ?: return "宏"
        return first.uppercaseChar().toString()
    }

    private fun updateFabText(playing: Boolean) {
        val density = appContext?.resources?.displayMetrics?.density ?: 1f
        val strokePx = (2f * density).roundToInt().coerceAtLeast(1)
        fabView?.apply {
            text = initialForMacro(boundMacroId)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 70, 96, 150))
                // 回放中只在圆球边缘加绿色描边，文字仍为宏名首字。
                if (playing) setStroke(strokePx, Color.rgb(74, 222, 128))
                else setStroke(0, Color.TRANSPARENT)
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
                longPressed = false
                downX = event.rawX
                downY = event.rawY
                downLpX = lp.x
                downLpY = lp.y
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    moved = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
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
                mainHandler.removeCallbacks(longPressRunnable)
                if (moved || longPressed) {
                    tapPending = false
                    mainHandler.removeCallbacks(singleTapRunnable)
                    return true
                }
                val now = SystemClock.uptimeMillis()
                if (tapPending && now - lastTapUpMs <= DOUBLE_TAP_MS) {
                    tapPending = false
                    lastTapUpMs = 0L
                    mainHandler.removeCallbacks(singleTapRunnable)
                    onDoubleTap()
                } else if (MacroPlayer.playingId.value != null) {
                    // 播放中单击即停止，不做双击等待。
                    tapPending = false
                    lastTapUpMs = 0L
                    mainHandler.removeCallbacks(singleTapRunnable)
                    onSingleTap()
                } else {
                    tapPending = true
                    lastTapUpMs = now
                    mainHandler.removeCallbacks(singleTapRunnable)
                    mainHandler.postDelayed(singleTapRunnable, DOUBLE_TAP_MS)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                mainHandler.removeCallbacks(longPressRunnable)
                return true
            }
            else -> return true
        }
    }

    /** 单击：未播放则主屏回放，播放中则停止（主屏与虚拟屏共用同一起停手势）。 */
    private fun onSingleTap() {
        tapPending = false
        lastTapUpMs = 0L
        val context = appContext ?: return
        if (MacroPlayer.playingId.value != null) {
            AndroidAgentLogger.info("MACRO_REPLAY_FAB_GESTURE action=STOP gesture=SINGLE_TAP")
            MacroPlayer.cancel()
            return
        }
        playTarget(context, MacroTargetKind.MAIN, "SINGLE_TAP_MAIN")
    }

    /** 长按（播放中忽略）：虚拟屏回放，未建虚拟屏时直接提示。 */
    private fun onFabLongPress() {
        val context = appContext ?: return
        if (rootView == null) return
        longPressed = true
        tapPending = false
        mainHandler.removeCallbacks(singleTapRunnable)
        if (MacroPlayer.playingId.value != null) {
            AndroidAgentLogger.info("MACRO_REPLAY_FAB_GESTURE action=IGNORE gesture=LONG_PRESS playing=true")
            return
        }
        val snap = VirtualDisplayController.snapshots.value
        if (!snap.active) {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_GESTURE action=REJECT gesture=LONG_PRESS reason=VIRTUAL_INACTIVE")
            Toast.makeText(context, R.string.macro_play_virtual_hint, Toast.LENGTH_SHORT).show()
            return
        }
        playTarget(context, MacroTargetKind.VIRTUAL, "LONG_PRESS_VIRTUAL")
    }

    /** 双击（仅未播放时）：关掉该宏开关并收起球。 */
    private fun onDoubleTap() {
        val context = appContext ?: return
        if (rootView == null) return
        if (MacroPlayer.playingId.value != null) {
            AndroidAgentLogger.info("MACRO_REPLAY_FAB_GESTURE action=IGNORE gesture=DOUBLE_TAP playing=true")
            return
        }
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_GESTURE action=CLOSE gesture=DOUBLE_TAP id=$boundMacroId")
        MacroStore.setReplayFabMacro(context, null)
        hide()
    }

    private fun playTarget(context: Context, target: MacroTargetKind, gesture: String) {
        val id = boundMacroId
        val macro = id?.let { MacroStore.find(it) }
        if (macro == null) {
            AndroidAgentLogger.warn("MACRO_REPLAY_FAB_GESTURE_REJECT gesture=$gesture reason=MACRO_MISSING id=$id")
            return
        }
        AndroidAgentLogger.info(
            "MACRO_REPLAY_FAB_GESTURE action=PLAY gesture=$gesture id=$id " +
                "target=$target steps=${macro.steps.size}",
        )
        MacroPlayer.play(context, macro, target) { result ->
            // 用户主动点球/按钮停止属于正常取消，不弹「回放失败」；只有真实执行失败才提示。
            if (result == MacroPlayResult.FAILED) {
                Toast.makeText(context, R.string.macro_play_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(singleTapRunnable)
        tapPending = false
        lastTapUpMs = 0L
        val view = rootView ?: return
        val wm = windowManager
        if (wm != null) runCatching { wm.removeView(view) }
        rootView = null
        fabView = null
        layoutParams = null
        windowManager = null
        appContext = null
        boundMacroId = null
        dragging = false
        moved = false
        longPressed = false
        AndroidAgentLogger.info("MACRO_REPLAY_FAB_HIDE")
    }
}
