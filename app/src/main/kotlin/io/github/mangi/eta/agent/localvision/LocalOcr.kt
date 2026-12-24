package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.fleey.ppocr.ocr.OcrEngine
import me.fleey.ppocr.ocr.OcrImage
import me.fleey.ppocr.ocr.OcrMode
import me.fleey.ppocr.ocr.pack.PackKind
import me.fleey.ppocr.ocr.pack.PackStore

/** [Eta-Fork][LocalVision] 本地中文 OCR：PP-OCRv6 tiny 检测 + small 识别，纯设备端识别，不上传、不消耗图像 token。 */
internal object LocalOcr {
    data class TextBox(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val confidence: Float,
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    private val engineMutex = Mutex()
    private var engine: OcrEngine? = null

    /** 引擎单例按进程复用，模型只加载一次；首次加载失败不缓存，下次识别可重试。 */
    private suspend fun engine(context: Context): OcrEngine = engineMutex.withLock {
        engine ?: run {
            val packs = PackStore(context.applicationContext).list()
            val detector = packs.firstOrNull { it.info.kind == PackKind.Detector }
                ?: throw IllegalStateException("PP-OCRv6 检测模型包缺失")
            val recognizer = packs.firstOrNull { it.info.kind == PackKind.Recognizer }
                ?: throw IllegalStateException("PP-OCRv6 识别模型包缺失")
            OcrEngine.create(detector, recognizer).also { engine = it }
        }
    }

    /** 解码结果：降采样后的位图，以及它在缩回原图坐标系时所需的缩放因子。 */
    private data class DecodedBitmap(
        val bitmap: Bitmap,
        val scaleX: Float,
        val scaleY: Float,
    )

    /**
     * 从截图的 base64 data URL 解码软件 ARGB_8888 位图；采样降尺寸以控制内存与识别耗时。
     * 同时记录 source/decoded 比例，供识别后把引擎框坐标缩放回原始截图像素坐标系——
     * 否则半分辨率坐标会被 fromScreenshot 当成全分辨率坐标，导致点击位置偏移一半。
     */
    private fun decodeScreenshot(reference: String, maxDimension: Int): DecodedBitmap? {
        val raw = reference.substringAfter("base64,", missingDelimiterValue = reference)
        val bytes = runCatching { Base64.decode(raw, Base64.DEFAULT) }.getOrNull() ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDimension || bounds.outHeight / sample > maxDimension) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodedBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        // PP-OCR 引擎要求软件 ARGB_8888 位图；极少情况下系统返回硬件位图时复制一份。
        val bitmap = if (decodedBitmap.isHardware) {
            val software = decodedBitmap.copy(Bitmap.Config.ARGB_8888, false)
            decodedBitmap.recycle()
            software
        } else {
            decodedBitmap
        }
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            bitmap.recycle()
            return null
        }
        // inSampleSize 按 2 的幂向下取整，实际尺寸未必精确等于 source/sample；
        // 用真实解码尺寸计算缩放因子，保证坐标还原精确。
        return DecodedBitmap(
            bitmap = bitmap,
            scaleX = bounds.outWidth.toFloat() / bitmap.width.toFloat(),
            scaleY = bounds.outHeight.toFloat() / bitmap.height.toFloat(),
        )
    }

    /**
     * 识别截图中的文字并返回原图像素坐标系下的文本框。
     * @param reference observe_screen 返回的 image.reference（data:image/png;base64,...）
     * @param maxDimension 解码时的最大边长，避免大屏原图占用过多内存
     */
    suspend fun recognize(
        context: Context,
        reference: String,
        maxDimension: Int = 1600,
    ): Result<List<TextBox>> = withContext(Dispatchers.Default) {
        runCatching {
            val decoded = decodeScreenshot(reference, maxDimension)
                ?: throw IllegalArgumentException("截图引用无法解码为位图")
            val bitmap = decoded.bitmap
            try {
                // Page 模式使用重叠切片检测小字，适合界面截图中的小号/细号文字。
                val result = engine(context).recognize(OcrImage.Bitmap(bitmap), OcrMode.Page)
                // corners 以 result.width/height 为坐标系；先归一到 decoded bitmap，
                // 再乘 source/decoded 比例还原到原始截图像素坐标系，与 screenshot 基准一致。
                val ratioX = decoded.scaleX * result.width.toFloat() / bitmap.width.toFloat()
                val ratioY = decoded.scaleY * result.height.toFloat() / bitmap.height.toFloat()
                result.lines.mapNotNull { line ->
                    val text = line.text.trim()
                    if (text.isEmpty()) return@mapNotNull null
                    val corners = line.corners
                    if (corners.size < 8) return@mapNotNull null
                    var minX = Float.MAX_VALUE
                    var minY = Float.MAX_VALUE
                    var maxX = -Float.MAX_VALUE
                    var maxY = -Float.MAX_VALUE
                    var i = 0
                    while (i < 8) {
                        val x = corners[i]
                        val y = corners[i + 1]
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                        i += 2
                    }
                    TextBox(
                        text = text,
                        left = (minX * ratioX).toInt(),
                        top = (minY * ratioY).toInt(),
                        right = (maxX * ratioX).toInt(),
                        bottom = (maxY * ratioY).toInt(),
                        confidence = line.confidence,
                    )
                }
            } finally {
                bitmap.recycle()
            }
        }.onFailure { throwable ->
            val topFrame = throwable.stackTrace.firstOrNull()?.toString() ?: "no-stack"
            AndroidAgentLogger.error(
                "LocalVision action=ocr outcome=failed type=${throwable.javaClass.simpleName} " +
                    "msg=${throwable.message} top=$topFrame",
                throwable,
            )
        }
    }
}
