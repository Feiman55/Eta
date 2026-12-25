package io.github.mangi.eta.agent.wake

import android.content.Context

/**
 * [Eta-Fork] 语音唤醒的持久化配置。
 *
 * 独立使用 SharedPreferences，避免改动上游 DataStore / Settings 数据模型，
 * 便于整个 agent/wake 目录删除时不留残留。
 *
 * 注意：读写都必须发生在**主进程**。服务运行在 `:voice` 进程，
 * 跨进程写 SharedPreferences 不会刷新主进程缓存（历史问题：通知停止后开关不同步）。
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
     * 第三列省略时按全能兼容旧配置；未配置过时返回预置列表。
     */
    fun keywords(context: Context): List<WakeWordKeywords.Keyword> {
        val raw = sp(context).getString(KEY_KEYWORDS, null)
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
        return parsed.ifEmpty { WakeWordKeywords.PRESETS }
    }

    fun setKeywords(context: Context, keywords: List<WakeWordKeywords.Keyword>) {
        val raw = keywords.joinToString("\n") { "${it.text}|${it.tokens}|${it.profile.wireValue}" }
        sp(context).edit().putString(KEY_KEYWORDS, raw).apply()
    }

    /** 恢复默认预置唤醒词。 */
    fun resetKeywords(context: Context) {
        sp(context).edit().remove(KEY_KEYWORDS).apply()
    }
}
