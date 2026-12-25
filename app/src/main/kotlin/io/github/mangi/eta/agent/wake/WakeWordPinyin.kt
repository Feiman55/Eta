package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.R
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * [Eta-Fork] 中文唤醒词 → 模型拼音 token 串的离线转换。
 *
 * 内置 CJK 常用汉字首选带声调拼音表（res/raw/wake_pinyin_table.txt，约 72KB，零第三方依赖），
 * 再把带调音节拆成「声母 + 带调韵母」，与 wenetspeech KWS tokens.txt 的建模单元一致，
 * 例如「你好小爱」→ `n ǐ h ǎo x iǎo ài`。多音字可用设置页的手动拼音微调纠正。
 */
internal object WakeWordPinyin {

    data class Conversion(
        val tokens: String,
        val unsupportedChars: List<Char>,
    )

    private val initialToSyllable = HashMap<Char, String>(20_000)
    private var loaded = false

    /** 最长声母优先，y/w 也作为声母，与模型现有预置词 `y ī`、`w ǎ` 保持一致。 */
    private val INITIALS = listOf(
        "zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
        "j", "q", "x", "r", "z", "c", "s", "y", "w",
    )

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        context.resources.openRawResource(R.raw.wake_pinyin_table).use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    val space = line.indexOf(' ')
                    if (space <= 0) return@forEach
                    val syllable = line.substring(0, space)
                    for (index in space + 1 until line.length) {
                        initialToSyllable.putIfAbsent(line[index], syllable)
                    }
                }
            }
        }
        loaded = true
    }

    fun convert(context: Context, text: String): Conversion {
        ensureLoaded(context.applicationContext)
        val tokens = mutableListOf<String>()
        val unsupported = mutableListOf<Char>()
        for (ch in text) {
            if (ch.isWhitespace()) continue
            val syllable = initialToSyllable[ch]
            if (syllable == null) {
                if (ch !in unsupported) unsupported.add(ch)
                continue
            }
            tokens.addAll(splitSyllable(syllable))
        }
        return Conversion(tokens.joinToString(" "), unsupported)
    }

    private fun splitSyllable(syllable: String): List<String> {
        for (initial in INITIALS) {
            if (syllable.startsWith(initial) && syllable.length > initial.length) {
                return listOf(initial, syllable.substring(initial.length))
            }
        }
        return listOf(syllable)
    }
}
