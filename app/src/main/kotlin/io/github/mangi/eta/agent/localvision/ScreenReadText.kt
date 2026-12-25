package io.github.mangi.eta.agent.localvision

import android.content.Context
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * [Eta-Fork][LocalVision] 本地 OCR 读屏文本整理：把散落的文字框按阅读顺序聚成行，供 TTS 与对话框记录使用。
 *
 * 只做确定性几何聚类，不调用模型、不输出坐标、不猜测标题/按钮等语义。
 * 抛弃整个 localvision 包即可整体移除。
 */
internal object ScreenReadText {
    private const val MIN_LINE_TOLERANCE = 12
    private const val LINE_HEIGHT_RATIO = 0.6f
    private val ClockText = Regex("^\\d{1,2}:\\d{2}$")

    /** 系统状态栏底部（屏幕像素），用于按物理高度滤掉时间/电量/信号等系统栏文字。 */
    fun statusBarCutoff(context: Context): Int {
        val res = context.resources
        val id = res.getIdentifier("status_bar_height", "dimen", "android")
        val base = if (id > 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0) else 0
        val fallback = (28 * res.displayMetrics.density).roundToInt()
        return (maxOf(base, fallback) + (6 * res.displayMetrics.density).roundToInt())
    }

    fun organize(
        boxes: List<LocalOcr.TextBox>,
        topCutoffPx: Int = 0,
        screenshotHeightPx: Int = 0,
    ): String {
        if (boxes.isEmpty()) return ""
        val clockCutoff = if (screenshotHeightPx > 0) screenshotHeightPx * 0.08f else Float.MAX_VALUE
        val valid = boxes.filter {
            it.text.isNotBlank() &&
                !(topCutoffPx > 0 && it.bottom <= topCutoffPx) &&
                !(it.bottom <= clockCutoff && ClockText.matches(it.text.trim()))
        }
        if (valid.isEmpty()) return ""

        val heights = valid.map { (it.bottom - it.top).coerceAtLeast(1) }.sorted()
        val medianHeight = heights[heights.size / 2]
        val tolerance = maxOf(MIN_LINE_TOLERANCE, (medianHeight * LINE_HEIGHT_RATIO).roundToInt())

        val sorted = valid.sortedBy { it.centerY }
        val rows = mutableListOf<MutableList<LocalOcr.TextBox>>()
        var currentRow = mutableListOf<LocalOcr.TextBox>()
        var rowCenterY = sorted.first().centerY.toFloat()
        for (box in sorted) {
            if (currentRow.isNotEmpty() && abs(box.centerY - rowCenterY) > tolerance) {
                rows += currentRow
                currentRow = mutableListOf()
                rowCenterY = box.centerY.toFloat()
            }
            currentRow += box
            rowCenterY = (rowCenterY * (currentRow.size - 1) + box.centerY) / currentRow.size
        }
        if (currentRow.isNotEmpty()) rows += currentRow

        val lines = mutableListOf<String>()
        for (row in rows) {
            val line = row
                .sortedBy { it.left }
                .joinToString("") { it.text.replace(Whitespace, " ").trim() }
                .replace(MultipleSpaces, " ")
                .trim()
            if (line.isNotEmpty() && (lines.isEmpty() || lines.last() != line)) {
                lines += line
            }
        }
        return lines.joinToString("\n")
    }

    /**
     * 把整理好的文本最多切成 2 块供语音读屏流式合成，避免逐行切块导致每句都重新请求云端 TTS、
     * 出现明显断续；同时保留一个断点，使暂停后「继续」能从下一块开始。
     *
     * 行间用空格连接（不再把每个 \n 当硬边界），切点优先落在中点附近的句末标点或空格处。
     */
    fun readableChunks(text: String): List<String> {
        val flat = text.split('\n').map { it.trim() }.filter { it.isNotBlank() }.joinToString(" ")
        if (flat.isBlank()) return emptyList()
        if (flat.length < 40) return listOf(flat)

        val target = flat.length / 2
        val lower = (target * 0.65).toInt()
        val upper = (target * 1.35).toInt().coerceAtMost(flat.length - 1)
        var cut = -1
        for (index in target until upper) {
            if (flat[index] in "。！？!?；;") {
                cut = index + 1
                break
            }
        }
        if (cut < 0) {
            for (index in target - 1 downTo lower) {
                if (flat[index] in "。！？!?；;") {
                    cut = index + 1
                    break
                }
            }
        }
        if (cut < 0) {
            cut = (lower until upper).lastOrNull { flat[it] == ' ' } ?: target
        }
        while (cut > 0 && (Character.isLowSurrogate(flat[cut]) || Character.isHighSurrogate(flat[cut]))) cut--

        val first = flat.substring(0, cut).trim()
        val second = flat.substring(cut).trim()
        return listOfNotNull(first.takeIf(String::isNotBlank), second.takeIf(String::isNotBlank))
    }

    private val Whitespace = Regex("\\s+")
    private val MultipleSpaces = Regex(" {2,}")
}
