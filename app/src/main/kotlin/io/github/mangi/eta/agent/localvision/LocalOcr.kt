package io.github.mangi.eta.agent.localvision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** [Eta-Fork][LocalVision] 本地中文 OCR：ML Kit bundled 模型，纯设备端识别，不上传、不消耗图像 token。 */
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

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** 解码结果：降采样后的位图，以及它在缩回原图坐标系时所需的缩放因子。 */
    private data class DecodedBitmap(
        val bitmap: Bitmap,
        val scaleX: Float,
        val scaleY: Float,
    )

    /**
     * 从截图的 base64 data URL 解码 Bitmap；采样降尺寸以控制内存与识别耗时。
     * 同时记录 source/decoded 比例，供识别后把 ML Kit 的框坐标缩放回原始截图像素坐标系——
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
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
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
        // [Eta-Fork][LocalVision] 诊断性测试后恢复 1600：全分辨率版单字无改善，说明瓶颈不在采样精度，
        // 回到原值与置信度全放（CONFIDENCE_THRESHOLD=0）组合测试。抛弃模块时删本模块即可。
        maxDimension: Int = 1600,
    ): Result<List<TextBox>> = withContext(Dispatchers.Default) {
        runCatching {
            val decoded = decodeScreenshot(reference, maxDimension)
                ?: throw IllegalArgumentException("截图引用无法解码为位图")
            val bitmap = decoded.bitmap
            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                val result = suspendCancellableCoroutine { cont ->
                    recognizer.process(image)
                        .addOnSuccessListener { text ->
                            if (!cont.isActive) return@addOnSuccessListener
                            if (text == null) {
                                cont.resumeWithException(
                                    IllegalStateException("ML Kit 识别结果为空"),
                                )
                            } else {
                                cont.resume(text)
                            }
                        }
                        .addOnFailureListener { error ->
                            if (cont.isActive) {
                                cont.resumeWithException(error)
                            }
                        }
                }
                // ML Kit 的 getter 是 Java 平台类型（String!/List!/Float!），运行时可能返回 null。
                // 每一层都做 null-safe，避免任意一层为空时在 Kotlin 侧触发 NullPointerException。
                result.textBlocks.orEmpty().flatMap { block ->
                    block.lines.orEmpty().flatMap { line ->
                        line.elements.orEmpty().mapNotNull { element ->
                            val box = element.boundingBox ?: return@mapNotNull null
                            val rawText = element.text ?: return@mapNotNull null
                            val text = rawText.trim()
                            if (text.isEmpty()) return@mapNotNull null
                            val confidence = runCatching { element.confidence }.getOrNull() ?: 0f
                            // ML Kit 的框坐标相对降采样后的位图；乘回缩放因子还原到原始截图像素坐标系，
                            // 与 observation.coordinateSpace 的 screenshot 尺寸基准保持一致。
                            TextBox(
                                text = text,
                                left = (box.left * decoded.scaleX).toInt(),
                                top = (box.top * decoded.scaleY).toInt(),
                                right = (box.right * decoded.scaleX).toInt(),
                                bottom = (box.bottom * decoded.scaleY).toInt(),
                                confidence = confidence,
                            )
                        }
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }.onFailure { throwable ->
            // 打印完整堆栈，便于定位是 ML Kit 内部还是本模块哪一行为空导致 NPE。
            val topFrame = throwable.stackTrace.firstOrNull()?.toString() ?: "no-stack"
            AndroidAgentLogger.error(
                "LocalVision action=ocr outcome=failed type=${throwable.javaClass.simpleName} " +
                    "msg=${throwable.message} top=$topFrame",
                throwable,
            )
        }
    }
}
