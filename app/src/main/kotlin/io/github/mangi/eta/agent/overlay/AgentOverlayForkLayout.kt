package io.github.mangi.eta.agent.overlay

import android.view.Gravity
import android.view.WindowManager

/**
 * [Eta-Fork] 顶栏胶囊本地布局定制：收起态贴状态栏左侧（时间右边、挖孔左边），展开态维持上游居中。
 *
 * 只在 AgentRuntimeOverlayHost / AgentOverlayCapsule 中引用；抛弃时把 ENABLED 置 false 即回到上游默认居中。
 * 数值基于本机 1272x2772@560dpi 实测（时间右缘 x=208px、挖孔左缘 x=597px、状态栏高 141px），
 * 换设备或改字体缩放后需重新核对；收起态宽度受"微缩镜右沿不得进入挖孔"约束。
 */
internal object AgentOverlayForkLayout {
    /** 总开关：false 时完全走上游默认居中布局。 */
    const val ENABLED = true

    /** 收起态窗口宽度（窗口含左右各 12dp 内边距）。 */
    const val COLLAPSED_WINDOW_WIDTH_DP = 128
    /** 收起态 Compose 内容宽度 = 窗口宽 - 左右 padding 12dp*2，需与上面联动。 */
    const val COLLAPSED_CONTENT_WIDTH_DP = 104
    /** 收起态窗口高度，与上游 CAPSULE_COLLAPSED_HEIGHT_DP 保持一致（68dp）。 */
    const val COLLAPSED_HEIGHT_DP = 68
    /** 收起态左边缘（dp）：对齐时间右缘 208px + 间距。 */
    const val COLLAPSED_LEFT_DP = 56
    /** 收起态上边缘（dp）：比时间上缘 63px 高一点，不贴 0。 */
    const val COLLAPSED_TOP_DP = 9

    /** 收起态：贴顶栏左侧，用 START 重力 + 固定 x/y；放开所有 inset，避免窗口被状态栏/挖孔下推。 */
    fun applyCollapsed(lp: WindowManager.LayoutParams, leftPx: Int, topPx: Int) {
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = leftPx
        lp.y = topPx
        // 关键：不放开 inset 时，非应用窗口原点会被状态栏+挖孔整体下推约 141px，y 就不准了。
        lp.setFitInsetsTypes(0)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    /** 展开态：维持上游居中，贴状态栏下方；恢复构造默认的 inset/cutout，保证与上游位置一致。 */
    fun applyExpanded(
        lp: WindowManager.LayoutParams,
        statusBarHeightPx: Int,
        defaultFitInsets: Int,
        defaultCutoutMode: Int,
    ) {
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.x = 0
        lp.y = statusBarHeightPx
        lp.setFitInsetsTypes(defaultFitInsets)
        lp.layoutInDisplayCutoutMode = defaultCutoutMode
    }
}
