package io.github.mangi.eta.agent.macro

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.math.roundToInt

/** 从 Eta 当前 Compose 主题解析出的保存窗配色。 */
internal data class MacroSaveTheme(
    val isDark: Boolean,
    val cardBg: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val accent: Int,
)

/**
 * 录制结束就地弹出的保存窗：不拉起 Eta 主界面，直接在悬浮层改名并保存。
 * 配色优先取 Eta 当前主题快照，缺省时按系统深/浅模式兜底；取消仅关窗留球，保存后收起。
 */
internal object MacroSaveOverlay {
    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var saveKind: MacroKind = MacroKind.MACRO

    fun isShown(): Boolean = rootView != null

    fun show(
        context: Context,
        draft: MacroDraft,
        theme: MacroSaveTheme? = null,
        kind: MacroKind = MacroKind.MACRO,
        onSaved: (() -> Unit)? = null,
    ) {
        if (draft.steps.isEmpty()) return
        hide()
        saveKind = kind
        MacroOverlaySupport.bind(context)
        if (!MacroOverlaySupport.canOverlay(context)) {
            AndroidAgentLogger.warn("MACRO_SAVE_OVERLAY_REJECT reason=NO_OVERLAY_PERMISSION")
            return
        }
        val wm = MacroOverlaySupport.windowManager(context) ?: run {
            AndroidAgentLogger.warn("MACRO_SAVE_OVERLAY_REJECT reason=NO_WINDOW_MANAGER")
            return
        }
        // 不使用宿主的 XML 主题包裹，避免默认浅色控件背景（尤其 EditText）把整张保存窗染白。
        val themed = MacroOverlaySupport.overlayContext(context)
        val density = context.resources.displayMetrics.density
        val dp = { value: Float -> (value * density).roundToInt() }

        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val resolved = theme ?: if (systemDark) {
            MacroSaveTheme(
                isDark = true,
                cardBg = Color.rgb(36, 36, 36),
                textPrimary = Color.rgb(240, 240, 240),
                textSecondary = Color.rgb(165, 165, 165),
                accent = Color.rgb(124, 169, 255),
            )
        } else {
            MacroSaveTheme(
                isDark = false,
                cardBg = Color.WHITE,
                textPrimary = Color.rgb(28, 28, 28),
                textSecondary = Color.rgb(102, 102, 102),
                accent = Color.rgb(66, 133, 244),
            )
        }
        // 主题快照异常时做对比度兜底，保证深色主题一定是深色卡片、浅色主题一定是浅色卡片。
        fun luminance(color: Int): Float =
            0.2126f * (Color.red(color) / 255f) +
                0.7152f * (Color.green(color) / 255f) +
                0.0722f * (Color.blue(color) / 255f)

        val isDark = theme?.isDark ?: systemDark
        val cardBg = when {
            isDark && luminance(resolved.cardBg) > 0.45f -> Color.rgb(36, 36, 36)
            !isDark && luminance(resolved.cardBg) < 0.2f -> Color.rgb(250, 250, 250)
            else -> resolved.cardBg
        }
        val textPrimary = when {
            isDark && luminance(resolved.textPrimary) < 0.35f -> Color.rgb(240, 240, 240)
            !isDark && luminance(resolved.textPrimary) > 0.75f -> Color.rgb(28, 28, 28)
            else -> resolved.textPrimary
        }
        val textSecondary = when {
            isDark && luminance(resolved.textSecondary) < 0.3f -> Color.rgb(165, 165, 165)
            !isDark && luminance(resolved.textSecondary) > 0.8f -> Color.rgb(102, 102, 102)
            else -> resolved.textSecondary
        }
        val accent = resolved.accent

        val dim = View(themed).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setOnClickListener { hide() }
        }
        val card = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(cardBg)
                cornerRadius = dp(14f).toFloat()
            }
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
        }
        card.addView(TextView(themed).apply {
            text = context.getString(
                if (saveKind == MacroKind.RAPID) R.string.rapid_save_title else R.string.macro_save_title,
            )
            textSize = 16f
            setTextColor(textPrimary)
        })
        card.addView(TextView(themed).apply {
            text = context.getString(R.string.macro_steps_info, draft.steps.size)
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(4f), 0, 0)
        })

        fun field(hint: String, initial: String, inputType: Int): EditText =
            EditText(themed).apply {
                this.hint = hint
                setText(initial)
                setTextColor(textPrimary)
                setHintTextColor(textSecondary)
                // 自绘透明描边输入框，彻底摆脱系统默认白色 EditText 背景。
                backgroundTintList = null
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6f).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(
                        dp(1f),
                        Color.argb(
                            140,
                            Color.red(accent),
                            Color.green(accent),
                            Color.blue(accent),
                        ),
                    )
                }
                this.inputType = inputType
                textSize = 14f
            }

        val isRapid = saveKind == MacroKind.RAPID
        val nameInput = field(
            context.getString(R.string.macro_name_label),
            context.getString(if (isRapid) R.string.rapid_default_name else R.string.macro_default_name),
            InputType.TYPE_CLASS_TEXT,
        )
        val repeatInput = field(
            context.getString(if (isRapid) R.string.rapid_loop_label else R.string.macro_repeat_label),
            if (isRapid) MacroDefaults.DEFAULT_RAPID_LOOP.toString() else "1",
            InputType.TYPE_CLASS_NUMBER,
        )
        val fields = if (isRapid) listOf(nameInput, repeatInput) else listOf(
            nameInput,
            repeatInput,
            field(
                context.getString(R.string.macro_interval_label),
                "0",
                InputType.TYPE_CLASS_NUMBER,
            ),
        )
        for (input in fields) {
            input.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            card.addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10f) },
            )
        }

        val actions = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14f), 0, 0)
        }
        val cancel = Button(themed).apply {
            text = context.getString(android.R.string.cancel)
            setTextColor(textSecondary)
            setBackgroundColor(Color.TRANSPARENT)
        }
        val save = Button(themed).apply {
            text = context.getString(R.string.macro_save)
            setTextColor(accent)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                MacroStore.load(context)
                val saved = MacroStore.save(
                    context,
                    Macro(
                        id = "",
                        name = nameInput.text.toString(),
                        repeat = repeatInput.text.toString().toIntOrNull()
                            ?: if (isRapid) MacroDefaults.DEFAULT_RAPID_LOOP else 1,
                        intervalMs = if (isRapid) 0L else fields.getOrNull(2)?.text.toString().toLongOrNull() ?: 0L,
                        steps = if (isRapid) {
                            draft.steps.map { MacroDefaults.rapidStepFrom(it) }
                        } else {
                            draft.steps
                        },
                        leadWaitMs = draft.leadWaitMs,
                        tailWaitMs = draft.tailWaitMs,
                        kind = saveKind,
                        pressMinMs = MacroDefaults.PRESS_MIN_MS,
                        pressMaxMs = MacroDefaults.PRESS_MAX_MS,
                        landscape = draft.landscape,
                    ),
                )
                hide()
                onSaved?.invoke()
                AndroidAgentLogger.info(
                    "MACRO_SAVE_OVERLAY_SAVED saved=$saved steps=${draft.steps.size} " +
                        "leadWaitMs=${draft.leadWaitMs} tailWaitMs=${draft.tailWaitMs}",
                )
            }
        }
        cancel.setOnClickListener { hide() }
        actions.addView(cancel)
        actions.addView(save)
        card.addView(
            actions,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val container = FrameLayout(themed).apply {
            addView(
                dim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                card,
                FrameLayout.LayoutParams(
                    (context.resources.displayMetrics.widthPixels - dp(48f)).coerceAtLeast(dp(200f)),
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            MacroOverlaySupport.overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        var added = runCatching { wm.addView(container, lp) }.isSuccess
        if (!added) {
            // 部分机型不允许无障碍浮窗获取输入焦点，退化为不可编辑但可保存默认名。
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            added = runCatching { wm.addView(container, lp) }.isSuccess
        }
        if (!added) {
            AndroidAgentLogger.warn("MACRO_SAVE_OVERLAY_SHOW_FAILED")
            return
        }
        rootView = container
        appContext = context.applicationContext
        windowManager = wm
    }

    fun hide() {
        saveKind = MacroKind.MACRO
        val view = rootView ?: return
        val wm = windowManager
        if (wm != null) runCatching { wm.removeView(view) }
        rootView = null
        appContext = null
        windowManager = null
    }
}
