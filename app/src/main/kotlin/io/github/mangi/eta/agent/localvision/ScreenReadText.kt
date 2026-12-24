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
     * 把整理好的文本按行与句末标点切成短块，保证暂停/继续的粒度足够细，
     * 不会一句没读完就不得不在「继续」时重读整屏。
     */
    fun readableChunks(text: String): List<String> {
        val maxChars = 60
        val result = mutableListOf<String>()
        for (line in text.split('\n').map { it.trim() }.filter { it.isNotBlank() }) {
            val sentences = line.split(SentenceBreak)
            var buffer = ""
            for (sentence in sentences) {
                val piece = sentence.trim()
                if (piece.isEmpty()) continue
                if (buffer.isNotEmpty() && buffer.length + piece.length > maxChars) {
                    result += buffer
                    buffer = ""
                }
                buffer += piece
            }
            if (buffer.isNotBlank()) result += buffer
        }
        return result
    }

    private val Whitespace = Regex("\\s+")
    private val MultipleSpaces = Regex(" {2,}")
    private val SentenceBreak = Regex("(?<=[。！？!?；;：:])")
}
