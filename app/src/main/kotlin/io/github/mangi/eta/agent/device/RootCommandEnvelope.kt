package io.github.mangi.eta.agent.device

import java.util.UUID

/**
 * 在固定命令执行前确认特权身份，避免把命令自身的非零退出误判为授权撤销。
 *
 * [allowShell] 为 true 时允许 uid 0（root）或 uid 2000（shell，Shizuku/ADB）执行；
 * 无 root 但走 Shizuku 时进程是 shell 身份，必须用此模式，否则 uid 0 检查会
 * 直接 exit 77，命令根本不执行且 marker 不打印。
 */
internal class RootCommandEnvelope(
    command: String,
    token: String = UUID.randomUUID().toString(),
    allowShell: Boolean = false,
) {
    private val marker = "ETA_ROOT_GRANTED_$token\n"
    val markerBytes: Int get() = marker.length
    private val identityGuard = if (allowShell) {
        "[ \"\$(id -u)\" = 0 ] || [ \"\$(id -u)\" = 2000 ] || exit 77; "
    } else {
        "[ \"\$(id -u)\" = 0 ] || exit 77; "
    }
    val script: String = identityGuard +
        "printf '%s\\n' ${quote(marker.trimEnd())} >&2; " +
        "exec /system/bin/sh -c ${quote(command)}"

    fun inspect(stderr: String): Output {
        val index = stderr.indexOf(marker)
        return if (index < 0) Output(granted = false, stderr = stderr) else {
            Output(granted = true, stderr = stderr.removeRange(index, index + marker.length))
        }
    }

    data class Output(val granted: Boolean, val stderr: String) {
        fun denied(completed: Boolean): Boolean = completed && !granted
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
