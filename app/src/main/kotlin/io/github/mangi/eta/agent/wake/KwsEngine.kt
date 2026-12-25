package io.github.mangi.eta.agent.wake

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File

/**
 * [Eta-Fork] sherpa-onnx 关键词识别引擎封装。
 *
 * 模型由用户在设置页按需下载（[KwsModelManager]），这里只负责加载与推理。
 */
internal class KwsEngine(private val context: Context) {

    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    /** 本次引擎实际加载的唤醒词（含档位），命中时直接返回对应条目，避免字符串反查失配。 */
    private var activeKeywords: List<WakeWordKeywords.Keyword> = emptyList()

    /** 加载模型并创建流；失败返回 false（不会让进程崩溃）。 */
    fun start(): Boolean {
        val dir = KwsModelManager.dir(context)
        val encoder = KwsModelManager.findModel(dir, "encoder")
        val decoder = KwsModelManager.findModel(dir, "decoder")
        val joiner = KwsModelManager.findModel(dir, "joiner")
        val tokens = File(dir, "tokens.txt")

        if (encoder == null || decoder == null || joiner == null || !tokens.exists()) {
            AndroidAgentLogger.error("WakeWord: model not installed at ${dir.absolutePath}")
            return false
        }

        // [Eta-Fork] 严格校验唤醒词 token：任一 token 不在词表中，native 端会终止进程
        val configured = WakeWordSettings.keywords(context)
        val supported = WakeWordKeywords.filterSupported(dir, configured)
        if (supported.isEmpty()) {
            AndroidAgentLogger.error("WakeWord: no supported keyword in model vocab")
            return false
        }

        val keywordsFile = File(dir, "keywords.txt")
        keywordsFile.writeText(WakeWordKeywords.keywordsFileContent(supported))
        activeKeywords = supported

        return try {
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath,
                    ),
                    tokens = tokens.absolutePath,
                    modelType = "zipformer2",
                ),
                maxActivePaths = 4,
                keywordsFile = keywordsFile.absolutePath,
                keywordsScore = WakeWordKeywords.BOOST,
                keywordsThreshold = WakeWordKeywords.THRESHOLD,
                numTrailingBlanks = 2,
            )

            val created = KeywordSpotter(assetManager = null, config = config)
            spotter = created
            stream = created.createStream()
            AndroidAgentLogger.info(
                "WakeWord: engine ready, keywords=${supported.joinToString { it.text }}",
            )
            true
        } catch (t: Throwable) {
            AndroidAgentLogger.error("WakeWord: engine init failed", t)
            release()
            false
        }
    }

    /** 送入一帧 16kHz 采样，命中唤醒词时返回对应的 [WakeWordKeywords.Keyword]（含档位），否则返回 null。 */
    fun accept(samples: FloatArray): WakeWordKeywords.Keyword? {
        val engine = spotter ?: return null
        val s = stream ?: return null
        return try {
            s.acceptWaveform(samples, SAMPLE_RATE)
            while (engine.isReady(s)) {
                engine.decode(s)
                val result = engine.getResult(s)
                if (result.keyword.isNotEmpty()) {
                    engine.reset(s)
                    val normalized = normalize(result.keyword)
                    return activeKeywords.firstOrNull { normalize(it.tokens) == normalized }
                }
            }
            null
        } catch (t: Throwable) {
            AndroidAgentLogger.error("WakeWord: decode failed", t)
            null
        }
    }

    private fun normalize(tokens: String): String =
        tokens.trim().split(Regex("\\s+")).joinToString(" ")

    fun release() {
        runCatching { stream?.release() }
        runCatching { spotter?.release() }
        stream = null
        spotter = null
        activeKeywords = emptyList()
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
