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
    /** [Eta-Fork][临时诊断] native 原始回传（@index 为行号，旧格式为拼音 token 串）。 */
    var lastNativeKeyword: String = ""
        private set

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
        var supported = WakeWordKeywords.filterSupported(dir, configured)
        if (supported.isEmpty()) {
            AndroidAgentLogger.warn("WakeWord: configured keywords unsupported, fallback to presets")
            supported = WakeWordKeywords.filterSupported(dir, WakeWordKeywords.PRESETS)
        }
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
                maxActivePaths = 8,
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
                    val raw = result.keyword.trim()
                    lastNativeKeyword = raw
                    // [Eta-Fork] keywords.txt 每行带 @index，native 直接回传配置行号，
                    // 按序号精确反查词条与档位；兼容无 @index 的旧 token 串格式。
                    val matched = raw.toIntOrNull()?.let { activeKeywords.getOrNull(it) }
                        ?: activeKeywords.firstOrNull {
                            WakeWordKeywords.normalize(it.tokens) == WakeWordKeywords.normalize(raw)
                        }
                    // [Eta-Fork] 宁可档位回退也不能丢命中：native 返回的关键词串若与配置存在细微差异，
                    // 仍按首词触发唤醒（默认全能），避免语音完全无响应。
                    if (matched == null) {
                        AndroidAgentLogger.warn(
                            "WakeWord: keyword '$raw' not in active list, fallback to first",
                        )
                    }
                    return matched ?: activeKeywords.firstOrNull()
                }
            }
            null
        } catch (t: Throwable) {
            AndroidAgentLogger.error("WakeWord: decode failed", t)
            null
        }
    }

    fun release() {
        runCatching { stream?.release() }
        runCatching { spotter?.release() }
        stream = null
        spotter = null
        activeKeywords = emptyList()
        lastNativeKeyword = ""
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
