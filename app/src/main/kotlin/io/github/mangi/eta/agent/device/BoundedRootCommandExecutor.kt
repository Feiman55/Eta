package io.github.mangi.eta.agent.device

import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 只执行 Eta 内部构造的固定 Root 命令。调用方不得把模型参数直接拼成脚本。
 *
 * 输出在读取时即截断，但仍持续排空管道，避免子进程因缓冲区写满而挂起。
 */
internal class BoundedRootCommandExecutor(
    private val logger: AgentLogger,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val onRootDenied: () -> Unit = RootAccess::markDenied,
    private val processStarter: (String) -> Process = { script ->
        RootAccess.processBuilder(script)
            .redirectErrorStream(false)
            .start()
    },
) : AutoCloseable {
    private val activeProcesses = ConcurrentHashMap.newKeySet<Process>()
    private val closed = AtomicBoolean(false)

    fun execute(
        command: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): Result {
        if (input != null && input.size > 128 * 1024) return Result.failed("ROOT_INPUT_LIMIT")
        if (closed.get()) return Result.failed("ROOT_EXECUTOR_CLOSED")
        val useShizuku = !rootAvailable() && ShizukuAccess.isGranted
        if (!rootAvailable() && !useShizuku) return Result.failed("ROOT_REQUIRED")
        val started = runCatching {
            if (useShizuku) {
                // 无 root 有 Shizuku：以 shell(uid 2000) 身份执行同一条固定命令。
                // envelope 必须放行 shell，否则 uid 0 检查会 exit 77 使命令根本不执行。
                val shellEnvelope = RootCommandEnvelope(command, allowShell = true)
                ShizukuAccess.newProcess(
                    arrayOf("/system/bin/sh", "-c", shellEnvelope.script), null, null,
                )?.let { it to shellEnvelope }
                    ?: throw IllegalStateException("SHIZUKU_PROCESS_UNAVAILABLE")
            } else {
                val rootEnvelope = RootCommandEnvelope(command)
                ProcessBuilder("su", "-c", rootEnvelope.script)
                    .redirectErrorStream(false)
                    .start()
                    .let { it to rootEnvelope }
            }
        }.getOrElse {
            return Result.failed(if (useShizuku) "SHIZUKU_UNAVAILABLE" else "ROOT_UNAVAILABLE")
        }
        val (process, envelope) = started
        if (!activeProcesses.add(process) || closed.get()) {
            terminate(process)
            return Result.failed("ROOT_EXECUTOR_CLOSED")
        }

        val ioPool = Executors.newFixedThreadPool(if (input == null) 2 else 3)
        return try {
            val stdoutFuture = ioPool.submit<BoundedOutput> {
                process.inputStream.use { it.readBounded(maxOutputBytes) }
            }
            val stderrFuture = ioPool.submit<BoundedOutput> {
                process.errorStream.use {
                    it.readBounded(maxOutputBytes.coerceIn(1, MAX_MAX_OUTPUT_BYTES) + envelope.markerBytes)
                }
            }
            // 正文从 stdin 传递，避免进入 su/app_process 的进程参数。
            val inputFuture = if (input == null) {
                process.outputStream.close()
                null
            } else ioPool.submit { process.outputStream.use { it.write(input) } }

            // ShizukuRemoteProcess 的 waitFor/isAlive 对存活进程会抛
            // "process hasn't exited"，不能作为完成判据（否则命令其实已执行完仍被判超时）。
            // 改为：等待输出流读到 EOF（进程退出即关闭管道），这是虚拟屏已验证的方式。
            val stdoutRead = runCatching { stdoutFuture.get(timeoutMillis.coerceIn(500L, MAX_TIMEOUT_MS), TimeUnit.MILLISECONDS) }.getOrNull()
            val stderrRead = runCatching { stderrFuture.get(IO_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            val completed = stdoutRead != null && stderrRead != null
            if (!completed) {
                terminate(process)
            }
            val stdout = stdoutRead ?: BoundedOutput.EMPTY
            val stderr = stderrRead ?: BoundedOutput.EMPTY
            val rootOutput = envelope.inspect(stderr.text)
            val inputWritten = inputFuture == null || runCatching { inputFuture.get(IO_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.isSuccess
            if (stderrRead != null && rootOutput.denied(completed)) {
                onRootDenied()
                logger.warn("Agent root access outcome=denied code=ROOT_REQUIRED")
                return Result.failed("ROOT_REQUIRED")
            }
            Result(
                // 输出流 EOF 即进程退出，此时读取真实退出码，保留命令结果语义。
                exitCode = if (!completed) -2 else
                    runCatching { process.exitValue() }.getOrDefault(if (rootOutput.granted) 0 else -1),
                stdout = stdout.text,
                stderr = rootOutput.stderr,
                timedOut = !completed,
                rootGranted = rootOutput.granted,
                truncated = stdout.truncated || stderr.truncated,
                errorCode = when {
                    !inputWritten -> "ROOT_INPUT_FAILED"
                    stdoutRead == null || stderrRead == null -> "ROOT_OUTPUT_FAILED"
                    else -> ""
                },
            )
        } finally {
            activeProcesses.remove(process)
            terminate(process)
            ioPool.shutdownNow()
        }.also { result ->
            logger.debug {
                "Agent root command outcome=${if (result.ok) "completed" else "failed"} " +
                    "exit=${result.exitCode} timeout=${result.timedOut} " +
                    "output_chars=${result.stdout.length + result.stderr.length} " +
                    "truncated=${result.truncated}"
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeProcesses.toList().forEach(::terminate)
        activeProcesses.clear()
    }

    private fun terminate(process: Process) {
        // Shizuku Process 代理的 isAlive() 内部走 exitValue()，对已结束/存活进程都可能抛
        // "process hasn't exited"；finally 里任何异常都会覆盖正常结果，必须用安全判断。
        fun alive(): Boolean = runCatching { process.isAlive }.getOrDefault(false)
        if (alive()) {
            runCatching { process.destroy() }
            runCatching { process.waitFor(250L, TimeUnit.MILLISECONDS) }
        }
        if (alive()) runCatching { process.destroyForcibly() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun InputStream.readBounded(maxBytes: Int): BoundedOutput {
        val limit = maxBytes.coerceIn(1, MAX_MAX_OUTPUT_BYTES)
        val collected = ByteArrayOutputStream(limit.coerceAtMost(32 * 1024))
        val buffer = ByteArray(8 * 1024)
        var truncated = false
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            val remaining = limit - collected.size()
            if (remaining > 0) collected.write(buffer, 0, read.coerceAtMost(remaining))
            if (read > remaining) truncated = true
        }
        return BoundedOutput(
            text = collected.toString(StandardCharsets.UTF_8.name()),
            truncated = truncated,
        )
    }

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val errorCode: String = "",
        val rootGranted: Boolean = false,
    ) {
        val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode.isBlank()

        companion object {
            fun failed(code: String): Result = Result(
                exitCode = -1,
                stdout = "",
                stderr = "",
                timedOut = false,
                truncated = false,
                errorCode = code,
            )
        }
    }

    private data class BoundedOutput(
        val text: String,
        val truncated: Boolean,
    ) {
        companion object {
            val EMPTY = BoundedOutput("", truncated = false)
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000L
        const val MAX_TIMEOUT_MS = 30_000L
        const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        const val MAX_MAX_OUTPUT_BYTES = 2 * 1024 * 1024
        const val IO_JOIN_TIMEOUT_MS = 2_000L
    }
}
