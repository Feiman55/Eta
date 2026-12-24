package io.github.mangi.eta.agent.localvision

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

    fun organize(boxes: List<LocalOcr.TextBox>): String {
        if (boxes.isEmpty()) return ""
        val valid = boxes.filter { it.text.isNotBlank() }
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

    private val Whitespace = Regex("\\s+")
    private val MultipleSpaces = Regex(" {2,}")
}
