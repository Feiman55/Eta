package io.github.mangi.eta.agent.virtualdisplay

import android.view.Display
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap

/**
 * 虚拟屏画布内的微距触控视觉反馈。
 * 坐标全部归一化到 [0f, 1f]，与画布当前渲染尺寸解耦，在微缩镜与画廊视窗中均可精确绘制。
 */
@Immutable
internal sealed interface VirtualTouchEffect {
    val sequence: Long
    val createdAtMs: Long

    @Immutable
    data class Tap(
        override val sequence: Long,
        override val createdAtMs: Long,
        val normalizedX: Float,
        val normalizedY: Float,
        val longPress: Boolean = false,
        val durationMs: Int = 600,
    ) : VirtualTouchEffect

    @Immutable
    data class Swipe(
        override val sequence: Long,
        override val createdAtMs: Long,
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Int = 420,
        val isScrollAction: Boolean = false,
    ) : VirtualTouchEffect
}

/**
 * 虚拟屏实时状态快照，供顶部胶囊微缩镜、画廊装裱视窗与破壁全屏过渡共享订阅。
 */
@Immutable
internal data class VirtualDisplaySnapshot(
    val active: Boolean = false,
    val displayId: Int = Display.DEFAULT_DISPLAY,
    val width: Int = 1080,
    val height: Int = 2400,
    /** [Eta-Fork] 横屏虚拟屏会话：宽高取主屏横屏 realSize，画面与宏坐标同主屏横屏 1:1。 */
    val landscape: Boolean = false,
    val appName: String = "",
    val packageName: String = "",
    /** 用户是否已在画廊视窗内开启手动触控接管。 */
    val userControlling: Boolean = false,
    /** [Eta-Fork] 仅手动「自定义指令集」会话：本会话由用户手动启动到虚拟屏。 */
    val manualSession: Boolean = false,
    /** [Eta-Fork] 仅手动会话：节能挂机态，只停 Eta 预览同步，虚拟屏内应用照常运行。 */
    val ecoMode: Boolean = false,
    /** [Eta-Fork] 手动虚拟屏会话静音状态（会话末态沿用至下次手动启动）。 */
    val audioMuted: Boolean = false,
    /** [Eta-Fork] 仅测试标记：当前虚拟屏建屏后端，VDM（独立电源组）或 PLAIN（普通虚拟屏）。 */
    val vdmBackend: String = "",
    /** 是否正在执行从虚拟屏到物理主屏的破壁全屏放大动画。 */
    val materializingToMain: Boolean = false,
    /** 最新采集的画面帧。 */
    val frame: ImageBitmap? = null,
    val frameSequence: Long = 0L,
    /** 最近一次在虚拟屏内发生的手势光效。 */
    val touchEffect: VirtualTouchEffect? = null,
) {
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) {
            (width.toFloat() / height.toFloat()).coerceIn(0.38f, 2.6f)
        } else {
            9f / 19.5f
        }

    companion object {
        val Inactive = VirtualDisplaySnapshot()
    }
}
