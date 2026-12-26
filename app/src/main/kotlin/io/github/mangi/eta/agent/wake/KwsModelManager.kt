package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * [Eta-Fork] 唤醒模型的按需下载与管理。
 *
 * 模型不随 APK 打包，用户首次启用时下载（约 10MB tar.bz2），
 * 解压后只保留 onnx / tokens / keywords，丢弃示例 wav，落盘约 5MB。
 */
internal object KwsModelManager {

    private const val DIR_NAME = "wake_kws"

    /** 与 CI 使用的同一份 mobile 版模型。 */
    private const val URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/" +
            "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile.tar.bz2"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    /** 模型是否可用：tokens.txt 与 encoder 同时在。 */
    fun isInstalled(context: Context): Boolean {
        val d = dir(context)
        if (!File(d, "tokens.txt").exists()) return false
        return findModel(d, "encoder") != null
    }

    /** 当前占用体积（字节）。 */
    fun sizeBytes(context: Context): Long {
        val d = dir(context)
        if (!d.exists()) return 0L
        return d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun delete(context: Context): Boolean {
        val d = dir(context)
        val ok = runCatching { d.deleteRecursively() }.getOrDefault(false)
        WakeWordSettings.setModelReady(context, false)
        return ok
    }

    /**
     * 下载并解压模型。
     *
     * @param onProgress 0f~1f，下载阶段回调；解压阶段回调 null 表示"正在解压"
     */
    fun install(
        context: Context,
        onProgress: (Float?) -> Unit,
    ): Result<Unit> = runCatching {
        val target = dir(context)
        if (target.exists()) target.deleteRecursively()
        target.mkdirs()

        val request = Request.Builder().url(URL).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body ?: error("empty body")
            val total = body.contentLength()

            val input = body.byteStream()
            val buffer = ByteArray(64 * 1024)
            var readTotal = 0L

            // tar.bz2 需要边下边解，先落临时文件再解压，逻辑更清晰
            val tmp = File(context.cacheDir, "kws_model.tar.bz2")
            tmp.outputStream().use { out ->
                var n: Int
                while (input.read(buffer).also { n = it } > 0) {
                    out.write(buffer, 0, n)
                    readTotal += n
                    if (total > 0) onProgress(readTotal.toFloat() / total)
                }
            }

            onProgress(null)
            extract(tmp, target)
            tmp.delete()
        }

        if (!isInstalled(context)) error("解压后缺少模型文件")

        // 校验预置唤醒词在本模型词表中是否可用，全部不可用时仍允许安装但会提示
        val supported = WakeWordKeywords.filterSupported(target, WakeWordKeywords.PRESETS)
        AndroidAgentLogger.info(
            "WakeWord: model installed, supported presets=${supported.size}/${WakeWordKeywords.PRESETS.size}",
        )
        WakeWordSettings.setModelReady(context, true)
        WakeWordSettings.migrateLegacyIfNeeded(context)
    }

    /** 解压 tar.bz2，只保留模型与词表文件。 */
    private fun extract(archive: File, target: File) {
        archive.inputStream().use { raw ->
            BZip2CompressorInputStream(raw, true).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        val name = entry.name.substringAfterLast('/')
                        if (entry.isDirectory || name.isEmpty()) continue
                        if (!isWanted(name)) continue
                        val out = File(target, name)
                        out.outputStream().use { os -> tar.copyTo(os) }
                        AndroidAgentLogger.info("WakeWord: extracted $name")
                    }
                }
            }
        }
    }

    private fun isWanted(name: String): Boolean {
        if (name.endsWith(".onnx")) return true
        if (name == "tokens.txt") return true
        if (name == "keywords.txt") return true
        if (name == "bpe.model") return true
        return false
    }

    /** 与 KwsEngine 共用：按前缀查找模型文件，优先 int8。 */
    fun findModel(dir: File, prefix: String): File? {
        val candidates = dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".onnx")
        }.orEmpty()
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.name.contains("int8") } ?: candidates.first()
    }
}
