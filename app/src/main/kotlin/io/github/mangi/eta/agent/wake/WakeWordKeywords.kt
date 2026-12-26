package io.github.mangi.eta.agent.wake

import io.github.mangi.eta.agent.model.AgentToolProfile
import java.io.File
import java.text.Normalizer

/**
 * [Eta-Fork] 唤醒词配置与校验。
 *
 * wenetspeech KWS 3.3M 模型的建模单元是**拼音（声母 + 韵母）**，
 * 唤醒词必须写成拼音 token 串（音节内空格分隔），例如「你好瓦力」= `n ǐ h ǎo w ǎ l ì`。
 *
 * 若 token 不在模型 tokens.txt 中，native 端会 Encode 失败并终止进程，
 * 所以写入配置前一律用 [filterSupported] 严格校验。
 */
internal object WakeWordKeywords {

    /** [Eta-Fork] 单个唤醒词；profile 决定本次唤醒会话的工具档位。 */
    data class Keyword(
        val text: String,
        val tokens: String,
        val profile: AgentToolProfile = AgentToolProfile.ALL,
    )

    /** [Eta-Fork] 最多允许的唤醒词数量（词越多误触发概率越高）。 */
    const val MAX_KEYWORDS = 4

    /**
     * [Eta-Fork] 预置唤醒词：两瓦力全能、两小爱纯聊，正好用满 4 词上限。
     *
     * 「瓦力 / 挖李 / 蛙里」拼音完全相同（w ǎ l ì），在模型层面是同一个唤醒词，
     * 配置多条不会提高识别率，因此合并为一条展示。
     */
    val PRESETS: List<Keyword> = listOf(
        Keyword(text = "你好瓦力", tokens = "n ǐ h ǎo w ǎ l ì", profile = AgentToolProfile.ALL),
        Keyword(text = "瓦力（挖李/蛙里等同音）", tokens = "w ǎ l ì", profile = AgentToolProfile.ALL),
        Keyword(text = "你好小爱", tokens = "n ǐ h ǎo x iǎo ài", profile = AgentToolProfile.PURE_CHAT),
        Keyword(text = "小爱", tokens = "x iǎo ài", profile = AgentToolProfile.PURE_CHAT),
    )

    /** 命中返回的拼音 token 串反查档位；容忍空白与 Unicode 组合形式差异，未知词默认全能。 */
    fun profileForTokens(keywords: List<Keyword>, tokens: String): AgentToolProfile {
        val normalized = normalize(tokens)
        return keywords.firstOrNull { normalize(it.tokens) == normalized }?.profile
            ?: AgentToolProfile.ALL
    }

    /** 统一空白与 NFC 归一化，避免词表/配置中带调拼音的组合形式不一致。 */
    fun normalize(tokens: String): String =
        Normalizer.normalize(tokens.trim(), Normalizer.Form.NFC)
            .split(Regex("\\s+"))
            .joinToString(" ")

    /** [Eta-Fork] 全局命中阈值，兼顾灵敏度与误触发。 */
    const val THRESHOLD = 0.30f

    /** 命中加权。 */
    const val BOOST = 1.5f

    /** [Eta-Fork] 纯聊词加权：高于全能词，避免共享「你好」前缀时被全能词抢先命中。 */
    const val PURE_CHAT_BOOST = 2.0f

    /** 读取模型词表（tokens.txt）中的全部 token。 */
    fun loadVocabulary(dir: File): Set<String> {
        val tokensFile = File(dir, "tokens.txt")
        if (!tokensFile.exists()) return emptySet()
        val known = HashSet<String>(2048)
        tokensFile.forEachLine { line ->
            val t = Normalizer.normalize(
                line.substringBeforeLast(' ', "").trim(),
                Normalizer.Form.NFC,
            )
            if (t.isNotEmpty()) known.add(t)
        }
        return known
    }

    /** 校验单个唤醒词的 token 是否全部存在于词表。 */
    fun isSupported(vocabulary: Set<String>, keyword: Keyword): Boolean =
        keyword.tokens.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .all { Normalizer.normalize(it, Normalizer.Form.NFC) in vocabulary }

    /** 过滤出词表支持的唤醒词。 */
    fun filterSupported(dir: File, keywords: List<Keyword>): List<Keyword> {
        val vocab = loadVocabulary(dir)
        if (vocab.isEmpty()) return emptyList()
        return keywords.filter { isSupported(vocab, it) }.take(MAX_KEYWORDS)
    }

    /**
     * 生成 keywords.txt 内容：每行 `tokens :boost @index`。
     *
     * - `@index` 让 native 直接回传配置行号，命中归属按序号精确反查，
     *   彻底避免 token 串归一化差异导致「回退到首词（全能）」；
     * - 纯聊词给更高 boost，在「你好瓦力 / 你好小爱」共享「你好」前缀的
     *   context graph 分叉处占优，减少被全能词抢先触发。
     */
    fun keywordsFileContent(keywords: List<Keyword>): String =
        keywords.mapIndexed { index, keyword ->
            val boost = if (keyword.profile == AgentToolProfile.PURE_CHAT) PURE_CHAT_BOOST else BOOST
            "${keyword.tokens} :$boost @$index"
        }.joinToString("\n")
}
