package io.github.mangi.eta.agent.virtualdisplay

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.HandlerThread
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.terminal.ShellProcessSupervisor
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject

/** 已分离的资源只在工作线程回收，不再持有 Controller 的状态锁。 */
internal class VirtualDisplaySessionResources(
    val reader: ImageReader?,
    val frameWorker: HandlerThread?,
    val virtualDisplay: VirtualDisplay?,
    val bridge: RootVirtualDisplayBridge?,
    val manager: DisplayManager?,
    val listener: DisplayManager.DisplayListener?,
    val powerWakeLock: VirtualDisplayPowerKeeper.WakeLockHandle? = null,
) {
    fun close() {
        fun closePart(block: () -> Unit) {
            try {
                block()
            } catch (exception: Exception) {
                AndroidAgentLogger.warnThrottled("virtual_display_cleanup_failed") {
                    "Virtual display cleanup failed: type=${exception.safeLogType()}"
                }
            }
        }
        closePart { listener?.let { manager?.unregisterDisplayListener(it) } }
        closePart { reader?.setOnImageAvailableListener(null, null) }
        closePart { reader?.close() }
        closePart { frameWorker?.quitSafely() }
        closePart { powerWakeLock?.close() }
        closePart { virtualDisplay?.release() }
        closePart { bridge?.close() }
    }
}

internal class RootVirtualDisplayBridge private constructor(
    val displayId: Int,
    val process: Process,
    private val supervisor: ShellProcessSupervisor,
    private val disconnected: AtomicBoolean,
    val backend: String = "PLAIN",
) {
    val isAlive: Boolean
        // Shizuku Process 代理的 isAlive() 在进程存活时抛 "process hasn't exited"，
        // 以 stdout 管道存活为准；真退出时 stdout 线程会置 disconnected。
        get() = !disconnected.get()

    fun wakeDisplay() {
        if (!isAlive) return
        try {
            synchronized(process.outputStream) {
                process.outputStream.write("wake\n".toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
            }
        } catch (_: Exception) {
            // 管道已关闭时交由外层重建虚拟屏
        }
    }

    fun close() {
        try {
            synchronized(process.outputStream) {
                process.outputStream.write("release\n".toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                process.outputStream.close()
            }
        } catch (_: Exception) {
            // 断开的管道交给下面的进程树回收处理。
        }
        supervisor.beginClosing()
        try {
            val alive = runCatching { process.isAlive }.getOrDefault(!disconnected.get())
            if (alive) supervisor.terminateAndReap(process) else supervisor.reapProcess(process)
        } finally {
            supervisor.unregisterProcess(process)
        }
    }

    companion object {
        fun create(
            appContext: Context,
            surface: android.view.Surface,
            width: Int,
            height: Int,
            densityDpi: Int,
            rootAvailable: () -> Boolean,
            onDisconnected: (Process) -> Unit,
        ): RootVirtualDisplayBridge? {
            // su 可能"文件存在但被拒"——ProcessBuilder 不抛异常，进程立即退出，
            // 因此不能靠异常判断 su 可用性，必须在拿不到 READY 时改用 Shizuku 重试一次。
            // 优先 VDM（独立电源组），失败则原样回退普通虚拟屏；两者各自独立拉起桥进程，
            // 避免特权身份切换互相污染。
            attempt(
                appContext, surface, width, height, densityDpi, rootAvailable, onDisconnected,
                forceShizuku = false, preferVdm = true,
            )?.let { return it }
            if (io.github.mangi.eta.agent.device.ShizukuAccess.isGranted) {
                AndroidAgentLogger.info("Virtual display: retrying VDM via Shizuku")
                attempt(
                    appContext, surface, width, height, densityDpi, rootAvailable, onDisconnected,
                    forceShizuku = true, preferVdm = true,
                )?.let { return it }
            }
            AndroidAgentLogger.info("Virtual display: VDM unavailable, falling back to plain virtual display")
            attempt(
                appContext, surface, width, height, densityDpi, rootAvailable, onDisconnected,
                forceShizuku = false, preferVdm = false,
            )?.let { return it }
            if (io.github.mangi.eta.agent.device.ShizukuAccess.isGranted) {
                AndroidAgentLogger.info("Virtual display: retrying via Shizuku (su attempt failed)")
                attempt(
                    appContext, surface, width, height, densityDpi, rootAvailable, onDisconnected,
                    forceShizuku = true, preferVdm = false,
                )?.let { return it }
            }
            return null
        }

        private fun attempt(
            appContext: Context,
            surface: android.view.Surface,
            width: Int,
            height: Int,
            densityDpi: Int,
            rootAvailable: () -> Boolean,
            onDisconnected: (Process) -> Unit,
            forceShizuku: Boolean,
            preferVdm: Boolean,
        ): RootVirtualDisplayBridge? {
            val token = VirtualDisplaySurfaceRegistry.register(surface)
            val supervisor = ShellProcessSupervisor(rootAvailable = rootAvailable)
            var process: Process? = null
            var accepted = false
            try {
                val apkPath = appContext.applicationInfo.sourceDir
                val command = "CLASSPATH=${DeviceToolContract.quote(apkPath)} app_process /system/bin " +
                    "io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayCommandMain"
                val started = supervisor.startShellProcess(
                    "root", command, mergeStderr = true, forceShizuku = forceShizuku,
                )
                if (started == null) {
                    AndroidAgentLogger.warn(
                        "Virtual display bridge: failed to start process " +
                            "(forceShizuku=$forceShizuku root=${rootAvailable()} " +
                            "shizuku=${io.github.mangi.eta.agent.device.ShizukuAccess.isGranted})",
                    )
                    return null
                }
                process = started
                val readyLatch = CountDownLatch(1)
                val disconnected = AtomicBoolean(false)
                var resolvedDisplayId: Int? = null
                var resolvedBackend: String = "PLAIN"
                var failureResultLine: String? = null
                val payload = JSONObject()
                    .put("action", "hold_display")
                    .put("user_id", DeviceToolContract.appUserId(appContext))
                    .put("surface_token", token)
                    .put("width", width)
                    .put("height", height)
                    .put("density_dpi", densityDpi)
                    .put("prefer_vdm", preferVdm)
                    .toString() + "\n"

                thread(name = "eta-vd-bridge-stdout", isDaemon = true) {
                    try {
                        BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.startsWith(VirtualDisplayCommandMain.READY_PREFIX)) {
                                    resolvedDisplayId = line.removePrefix(VirtualDisplayCommandMain.READY_PREFIX)
                                        .trim().toIntOrNull()
                                    readyLatch.countDown()
                                } else if (line.startsWith(VirtualDisplayCommandMain.RESULT_PREFIX)) {
                                    failureResultLine = line
                                    readyLatch.countDown()
                                } else if (line.startsWith(VirtualDisplayCommandMain.BACKEND_PREFIX)) {
                                    resolvedBackend = line.removePrefix(VirtualDisplayCommandMain.BACKEND_PREFIX).trim()
                                }
                            }
                        }
                    } catch (_: java.io.IOException) {
                        // 管道关闭与子进程退出共用失效路径。
                    } finally {
                        disconnected.set(true)
                        readyLatch.countDown()
                        onDisconnected(started)
                    }
                }
                started.outputStream.write(payload.toByteArray(Charsets.UTF_8))
                started.outputStream.flush()
                val awaited = try {
                    readyLatch.await(4, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                val id = resolvedDisplayId
                // Shizuku 的 Process 代理 isAlive() 内部走 exitValue()，进程存活时抛
                // "process hasn't exited"；用 runCatching 兜底，并以 disconnected/READY 为准。
                val alive = runCatching { started.isAlive }.getOrDefault(!disconnected.get())
                if (!awaited || id == null || !CanvasRoutingPolicy.isVirtualDisplay(id) ||
                    disconnected.get() || !alive
                ) {
                    AndroidAgentLogger.warn(
                        formatFailureSummary(
                            resultLine = failureResultLine,
                            awaited = awaited,
                            resolvedDisplayId = id,
                            disconnected = disconnected.get(),
                            alive = runCatching { started.isAlive }.getOrDefault(!disconnected.get()),
                        ),
                    )
                    return null
                }
                accepted = true
                return RootVirtualDisplayBridge(id, started, supervisor, disconnected, resolvedBackend)
            } catch (exception: Exception) {
                AndroidAgentLogger.warn("Virtual display bridge failed: type=${exception.safeLogType()}")
                return null
            } finally {
                VirtualDisplaySurfaceRegistry.unregister(token)
                if (!accepted) {
                    supervisor.beginClosing()
                    process?.let { failed ->
                        try {
                            val alive = runCatching { failed.isAlive }.getOrDefault(true)
                            if (alive) supervisor.terminateAndReap(failed) else supervisor.reapProcess(failed)
                        } finally {
                            supervisor.unregisterProcess(failed)
                        }
                    }
                }
            }
        }

        internal fun formatFailureSummary(
            resultLine: String?,
            awaited: Boolean,
            resolvedDisplayId: Int?,
            disconnected: Boolean,
            alive: Boolean,
        ): String {
            val rawJson = resultLine?.removePrefix(VirtualDisplayCommandMain.RESULT_PREFIX)?.trim()
            val parsed = rawJson?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (parsed != null) {
                val parts = buildList {
                    parsed.optString("code").takeIf { it.isNotBlank() }?.let { add("code=$it") }
                    parsed.optString("reason").takeIf { it.isNotBlank() }?.let { add("reason=$it") }
                    parsed.optString("flags").takeIf { it.isNotBlank() }?.let { add("flags=$it") }
                    parsed.optString("missing").takeIf { it.isNotBlank() }?.let { add("missing=$it") }
                    if (parsed.has("actual_policy")) add("actualPolicy=${parsed.opt("actual_policy")}")
                    parsed.optString("error_type").takeIf { it.isNotBlank() }?.let { add("errorType=$it") }
                    parsed.optString("type").takeIf { it.isNotBlank() }?.let { add("type=$it") }
                    if (parsed.has("uid")) add("uid=${parsed.opt("uid")}")
                }
                if (parts.isNotEmpty()) {
                    return "Virtual display bridge rejected: ${parts.joinToString(" ")}"
                }
            }
            return "Virtual display bridge rejected: awaited=$awaited displayId=$resolvedDisplayId disconnected=$disconnected alive=$alive"
        }
    }
}
