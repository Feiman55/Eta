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

    /** 从截图的 base64 data URL 解码 Bitmap；采样降尺寸以控制内存与识别耗时。 */
    private fun decodeScreenshot(reference: String, maxDimension: Int): Bitmap? {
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
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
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
            val bitmap = decodeScreenshot(reference, maxDimension)
                ?: throw IllegalArgumentException("截图引用无法解码为位图")
            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                val result = suspendCancellableCoroutine { cont ->
                    recognizer.process(image)
                        .addOnSuccessListener { text -> if (cont.isActive) cont.resume(text) }
                        .addOnFailureListener { error -> if (cont.isActive) cont.resumeWithException(error) }
                }
                result.textBlocks.flatMap { block ->
                    block.lines.flatMap { line ->
                        line.elements.mapNotNull { element ->
                            val box = element.boundingBox ?: return@mapNotNull null
                            val text = element.text.trim()
                            if (text.isEmpty()) return@mapNotNull null
                            TextBox(
                                text = text,
                                left = box.left,
                                top = box.top,
                                right = box.right,
                                bottom = box.bottom,
                                confidence = element.confidence ?: 0f,
                            )
                        }
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn(
                "LocalVision action=ocr outcome=failed type=${throwable.javaClass.simpleName}",
            )
        }
    }
}
