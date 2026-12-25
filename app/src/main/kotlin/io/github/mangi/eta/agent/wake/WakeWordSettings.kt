package io.github.mangi.eta.agent.wake

import android.content.Context
import java.io.File

/**
 * [Eta-Fork] 语音唤醒的持久化配置。
 *
 * 独立使用 SharedPreferences，避免改动上游 DataStore / Settings 数据模型，
 * 便于整个 agent/wake 目录删除时不留残留。
 *
 * 开关等仍由主进程写 SharedPreferences（:voice 进程只读）；
 * 唤醒词列表由主进程写、:voice 进程监听服务实时读，因此改走同包共享文件，
 * 避免 :voice 进程 SharedPreferences 缓存不刷新导致档位与词表停留在旧值。
 */
internal object WakeWordSettings {

    private const val FILE = "eta_wake_word"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_KEYWORDS = "keywords"
    private const val KEY_MODEL_READY = "model_ready"

    private fun sp(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = sp(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 模型是否已下载并解压完成。 */
    fun isModelReady(context: Context): Boolean = sp(context).getBoolean(KEY_MODEL_READY, false)

    fun setModelReady(context: Context, ready: Boolean) {
        sp(context).edit().putBoolean(KEY_MODEL_READY, ready).apply()
    }

    /**
     * 当前启用的唤醒词，每行 `展示文本|拼音token串|档位`。
     * 以共享文件为唯一真相源；文件不存在时直接返回预置四词，
     * 避免旧版 SharedPreferences 中两列无档位的配置让所有唤醒词都退化成全能。
     */
    fun keywords(context: Context): List<WakeWordKeywords.Keyword> {
        val raw = runCatching {
            val file = keywordsFile(context)
            if (file.exists()) file.readText() else null
        }.getOrNull()
        if (raw.isNullOrBlank()) return WakeWordKeywords.PRESETS
        val parsed = raw.lineSequence()
            .mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) null
                else WakeWordKeywords.Keyword(
                    text = parts[0].trim(),
                    tokens = parts[1].trim(),
                    profile = parts.getOrNull(2)?.trim()?.let {
                        io.github.mangi.eta.agent.model.AgentToolProfile.fromWireValue(it)
                    } ?: io.github.mangi.eta.agent.model.AgentToolProfile.ALL,
                )
            }
            .toList()
        if (parsed.isEmpty()) return WakeWordKeywords.PRESETS

        // [Eta-Fork] 老配置自愈：
        // 1) 旧版预置的「伊娃」两词若留在共享文件里，升级后不会自动变成「小爱」；
        // 2) 若文件里所有词都不在模型词表中，KwsEngine 会启动失败并停服，导致全部唤醒失效。
        // 这两种情况都自动迁移到当前词表支持的预置词，并覆盖共享文件，保证升级即可唤醒。
        val modelDir = KwsModelManager.dir(context)
        val vocab = runCatching { WakeWordKeywords.loadVocabulary(modelDir) }.getOrDefault(emptySet())
        val hasLegacyPreset = parsed.any { keyword ->
            WakeWordKeywords.normalize(keyword.tokens) in LEGACY_PRESET_TOKENS
        }
        val noneSupported = vocab.isNotEmpty() &&
            parsed.none { WakeWordKeywords.isSupported(vocab, it) }
        if (hasLegacyPreset || noneSupported) {
            val defaults = WakeWordKeywords.filterSupported(modelDir, WakeWordKeywords.PRESETS)
            if (defaults.isNotEmpty()) {
                runCatching { keywordsFile(context).writeText(serialize(defaults)) }
                return defaults
            }
        }
        return parsed
    }

    private val LEGACY_PRESET_TOKENS = setOf(
        "y ī w á",
        "n ǐ h ǎo y ī w á",
    )

    private fun serialize(keywords: List<WakeWordKeywords.Keyword>): String =
        keywords.joinToString("\n") { "${it.text}|${it.tokens}|${it.profile.wireValue}" }

    fun setKeywords(context: Context, keywords: List<WakeWordKeywords.Keyword>) {
        val raw = serialize(keywords)
        runCatching { keywordsFile(context).writeText(raw) }
        sp(context).edit().putString(KEY_KEYWORDS, raw).commit()
    }

    /** 恢复默认预置唤醒词。 */
    fun resetKeywords(context: Context) {
        runCatching { keywordsFile(context).delete() }
        sp(context).edit().remove(KEY_KEYWORDS).commit()
    }

    private fun keywordsFile(context: Context): File =
        File(context.applicationContext.filesDir, "wake_keywords.txt")
}
