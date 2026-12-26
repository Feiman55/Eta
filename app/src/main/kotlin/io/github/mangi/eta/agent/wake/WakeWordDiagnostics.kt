package io.github.mangi.eta.agent.wake

import android.content.Context
import io.github.mangi.eta.core.CrashLogStore
import java.io.File

/**
 * [Eta-Fork][临时诊断] 唤醒档位链路状态，供设置页直接展示。
 *
 * logcat 环形缓冲只有 256 KiB，喊完唤醒再查往往已被冲掉；
 * 这里把命中、桥、浮层三段状态落到同包共享文件，设置页打开即可看到上次唤醒的完整链路。
 * 功能验证完成后整体移除本文件及三处埋点。
 */
internal object WakeWordDiagnostics {

    private const val FILE_NAME = "wake_diagnostics.txt"
    private const val MAX_LINES = 12

    /** 命中唤醒词时开始新一轮记录。 */
    fun reset(context: Context, line: String) {
        CrashLogStore.recordBreadcrumb("WAKE", line)
        runCatching { file(context).writeText(line.trim() + "\n") }
    }

    fun append(context: Context, line: String) {
        CrashLogStore.recordBreadcrumb("WAKE", line)
        runCatching {
            val target = file(context)
            val existing = if (target.exists()) {
                target.readText().lineSequence().filter { it.isNotBlank() }.toList()
            } else emptyList()
            target.writeText((existing + line.trim()).takeLast(MAX_LINES).joinToString("\n") + "\n")
        }
    }

    fun read(context: Context): String =
        runCatching {
            val target = file(context)
            if (target.exists()) target.readText().trim() else ""
        }.getOrDefault("")

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)
}
