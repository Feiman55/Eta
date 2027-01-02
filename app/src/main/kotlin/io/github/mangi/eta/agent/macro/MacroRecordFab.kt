package io.github.mangi.eta.agent.macro

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 录制两段式圆形悬浮球：点「开始录制」只出球，点球才开始采集，再点球停止并直接弹保存页。
 * 平时不挂全屏采集窗，用户可先退回并打开目标应用；录制中由本球置于采集窗之上作为唯一停止入口。
 */
internal object MacroRecordFab {
    private const val FAB_DP = 40f
    private const val LONG_PRESS_MS = 550L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var fabView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var configCallbacks: ComponentCallbacks? = null
    private var fabDpPx: Int = 0
    private var saveTheme: MacroSaveTheme? = null
    private var recordKind: MacroKind = MacroKind.MACRO
    private var captureCallback: ((MacroDraft) -> Unit)? = null
    private var recording = false
    private var dragging = false
    private var moved = false
    private var longPressed = false
    private var lastBgRecording: Boolean? = null
    private var downX = 0f
    private var downY = 0f
    private var downLpX = 0
    private var downLpY = 0
    private var touchSlop = 12f
    private val longPressRunnable = Runnable { onFabLongPress() }

    fun isShown(): Boolean = rootView != null

    /** 录制球当前窗口矩形（含少量余量，主屏像素坐标），供全屏采集窗排除球体本身。 */
    internal fun hitsFab(rawX: Float, rawY: Float): Boolean {
        val lp = layoutParams ?: return false
        val view = rootView ?: return false
        if (view.width <= 0 || view.height <= 0) return false
        val pad = fabDpPx * 0.15f
        return rawX >= lp.x - pad && rawX <= lp.x + view.width + pad &&
            rawY >= lp.y - pad && rawY <= lp.y + view.height + pad
    }

    /** 采集窗截获到落在球上的手势时，代替球完成点击语义，避免误录或点球无反应。 */
    internal fun onRecorderFabTap() {
        if (recording) onFabClick()
    }

    /** 把球重新提到同类型悬浮窗顶层，避免采集窗恢复触摸后排到球之上。 */
    internal fun raise() {
        val view = rootView ?: return
        val lp = layoutParams ?: return
        val wm = windowManager ?: return
        if (dragging) return
        runCatching {
            wm.removeView(view)
            wm.addView(view, lp)
        }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_RAISE_FAILED type=${error.javaClass.simpleName}")
        }
    }

    fun show(
        context: Context,
        theme: MacroSaveTheme? = null,
        kind: MacroKind = MacroKind.MACRO,
        onCapture: ((MacroDraft) -> Unit)? = null,
    ): Boolean {
        MacroOverlaySupport.bind(context)
        if (rootView != null) return true
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_REJECT reason=NO_OVERLAY_PERMISSION")
            return false
        }
        val wm = MacroOverlaySupport.windowManager(context) ?: run {
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_REJECT reason=NO_WINDOW_MANAGER")
            return false
        }
        val ctx = MacroOverlaySupport.overlayContext(context)
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        appContext = context.applicationContext
        windowManager = wm
        saveTheme = theme
        recordKind = kind
        captureCallback = onCapture
        recording = false

        val fab = TextView(ctx).apply {
            text = "录"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 60, 130, 200))
            }
        }
        val container = FrameLayout(ctx).apply {
            addView(fab, FrameLayout.LayoutParams(dp(FAB_DP), dp(FAB_DP)))
        }
        fabView = fab
        fab.setOnTouchListener { _, event -> handleTouch(event) }

        val fabPx = dp(FAB_DP)
        fabDpPx = fabPx
        val lp = WindowManager.LayoutParams(
            fabPx,
            fabPx,
            MacroOverlaySupport.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (screenW, _) = MacroOverlaySupport.mainDisplaySize(context)
            x = (screenW - dp(FAB_DP + 16f)).coerceAtLeast(0)
            y = dp(140f)
        }
        val added = runCatching { wm.addView(container, lp) }.onFailure { error ->
            AndroidAgentLogger.warn("MACRO_RECORD_FAB_SHOW_FAILED type=${error.javaClass.simpleName}")
        }.isSuccess
        if (!added) return false
        rootView = container
        layoutParams = lp
        observerJob?.cancel()
        observerJob = scope.launch {
            combine(MacroStore.recording, MacroStore.recordedSteps) { isRecording, steps ->
                isRecording to steps
            }.collect { (isRecording, steps) ->
                // 录制被方向变化等外部原因中止时，同步按钮状态避免误弹空保存窗。
                recording = isRecording
                render(isRecording, steps)
            }
        }
        render(recording, MacroStore.recordedSteps.value)
        val cb = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                repositionOnOrientationChange()
            }
            override fun onLowMemory() = Unit
        }
        configCallbacks = cb
        context.applicationContext.registerComponentCallbacks(cb)
        MacroStore.setRecordFabShown(true)
        return true
    }

    /** [Eta-Fork] 旋转后自动把录制球贴回右侧边缘，避免竖屏坐标停在横屏画面中间。 */
    private fun repositionOnOrientationChange() {
        val view = rootView ?: return
        val lp = layoutParams ?: return
        val wm = windowManager ?: return
        val ctx = appContext ?: return
        val (screenW, screenH) = MacroOverlaySupport.mainDisplaySize(ctx)
        val density = ctx.resources.displayMetrics.density
        val margin = (16f * density).roundToInt()
        lp.x = (screenW - fabDpPx - margin).coerceAtLeast(0)
        lp.y = lp.y.coerceIn(0, (screenH - fabDpPx - margin).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(view, lp) }
    }

    /** 录制中圆球直接显示已录步数，保留红底，不再显示方块或左上角步数条。 */
    private fun render(isRecording: Boolean, steps: Int) {
        fabView?.apply {
            text = if (isRecording) steps.toString() else "录"
            // 仅在录制状态切换时重建背景，步数变化只改文字，避免每步无谓重绘。
            if (lastBgRecording != isRecording) {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        if (isRecording) Color.argb(235, 190, 60, 60)
                        else Color.argb(220, 60, 130, 200),
                    )
                }
                lastBgRecording = isRecording
            }
        }
    }

    /** 录制窗挂起后把圆球重新置于最上层，避免被全屏透明采集层盖住。 */
    fun setRecording(context: Context, value: Boolean) {
        recording = value
        render(value, MacroStore.recordedSteps.value)
        if (value) raise()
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
                    val ctx = appContext ?: return true
                    val (screenW, screenH) = MacroOverlaySupport.mainDisplaySize(ctx)
                    val overhang = fabDpPx / 2
                    lp.x = (downLpX + dx.roundToInt()).coerceIn(
                        -overhang, (screenW - lp.width + overhang).coerceAtLeast(0),
                    )
                    lp.y = (downLpY + dy.roundToInt()).coerceIn(
                        -overhang, (screenH - lp.height + overhang).coerceAtLeast(0),
                    )
                    runCatching { wm.updateViewLayout(view, lp) }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) return true
                dragging = false
                mainHandler.removeCallbacks(longPressRunnable)
                if (!moved && !longPressed) onFabClick()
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

    /** 长按录制球 = 关闭录制球；正在采集则一并丢弃草稿，不弹保存窗。 */
    private fun onFabLongPress() {
        if (rootView == null) return
        longPressed = true
        if (MacroRecorder.isActive()) {
            MacroRecorder.stop()
            MacroStore.consumeDraft()
        }
        captureCallback = null
        hide()
    }

    private fun onFabClick() {
        val context = appContext ?: return
        if (recording) {
            MacroRecorder.stop()
            var draft = MacroStore.consumeDraft()
            // 兜底：若极端时序下仍把点球录成了末尾一步，剔除后再交给保存流程。
            val screenSize = appContext?.let { MacroOverlaySupport.mainDisplaySize(it) }
            val last = draft.steps.lastOrNull()
            if (last != null && screenSize != null &&
                hitsFab(last.x * screenSize.first, last.y * screenSize.second)
            ) {
                AndroidAgentLogger.info("MACRO_RECORD_DROP_FAB_STEP steps=${draft.steps.size}")
                draft = draft.copy(steps = draft.steps.dropLast(1))
            }
            val callback = captureCallback
            val theme = saveTheme
            val kind = recordKind
            captureCallback = null
            if (callback != null) {
                // 滑点重取回填保持原样：录完收球。
                hide()
                callback(draft)
            } else {
                // 保存窗取消或点遮罩只关窗、留球并回到待录制状态，可直接再点球重录；点保存才退球。
                recording = false
                render(false, 0)
                MacroSaveOverlay.show(context, draft, theme, kind, onSaved = { hide() })
            }
        } else {
            val started = MacroRecorder.start(context, recordKind)
            if (started) {
                setRecording(context, true)
            } else {
                Toast.makeText(context, R.string.macro_record_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(longPressRunnable)
        observerJob?.cancel()
        observerJob = null
        captureCallback = null
        recordKind = MacroKind.MACRO
        configCallbacks?.let { cb ->
            appContext?.let { runCatching { it.unregisterComponentCallbacks(cb) } }
            configCallbacks = null
        }
        val view = rootView ?: return
        val wm = windowManager
        if (wm != null) runCatching { wm.removeView(view) }
        rootView = null
        fabView = null
        layoutParams = null
        windowManager = null
        appContext = null
        saveTheme = null
        recording = false
        dragging = false
        moved = false
        longPressed = false
        lastBgRecording = null
        MacroStore.setRecordFabShown(false)
    }
}
