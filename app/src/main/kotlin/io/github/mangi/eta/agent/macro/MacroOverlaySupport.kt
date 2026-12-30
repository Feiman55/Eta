package io.github.mangi.eta.agent.macro

import android.content.Context
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService

/** 宏录制与悬浮触发键共用的窗口上下文与尺寸工具。 */
internal object MacroOverlaySupport {
    /** MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT（@hide）：无障碍注入事件标记。 */
    const val FLAG_IS_ACCESSIBILITY_EVENT = 0x800

    @Volatile
    private var appContext: Context? = null

    fun bind(context: Context) {
        appContext = context.applicationContext
    }

    fun canOverlay(context: Context): Boolean =
        AgentAccessibilityService.current() != null || Settings.canDrawOverlays(context)

    fun overlayType(): Int =
        if (AgentAccessibilityService.current() != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    fun overlayContext(context: Context): Context =
        AgentAccessibilityService.current() ?: appContext ?: context.applicationContext

    fun windowManager(context: Context): WindowManager? =
        overlayContext(context).getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    fun mainDisplaySize(context: Context): Pair<Int, Int> {
        // [Eta-Fork] 优先使用当前旋转窗口的实时最大边界，避免 Service 上下文中
        // Display 指标滞后导致横屏按竖屏尺寸归一化。
        val wm = windowManager(context)
        if (wm != null) {
            val bounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = (overlayContext(context).getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        if (dm != null) {
            runCatching { dm.getRealMetrics(metrics) }
        }
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            return metrics.widthPixels to metrics.heightPixels
        }
        val fallback = context.resources.displayMetrics
        return fallback.widthPixels.coerceAtLeast(1) to fallback.heightPixels.coerceAtLeast(1)
    }
}
