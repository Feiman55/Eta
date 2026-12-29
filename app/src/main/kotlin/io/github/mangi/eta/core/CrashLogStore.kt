package io.github.mangi.eta.core

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import io.github.mangi.eta.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [Eta-Fork] 本地崩溃/异常日志落盘与运行面包屑。
 *
 * logcat 环形缓冲只有 256 KiB，真机排查时往往已被冲掉；这里在每个进程
 * 捕获未处理异常并落盘，同时把 [AndroidAgentLogger] 的 info/warn/error
 * 收集成事件驱动刷盘的滚动运行日志（每进程硬上限 128 KiB，无定时器、
 * 无后台线程、无无限增长文件），随崩溃报告一起保存。报告同时写入内部与
 * 外部 files 目录，最多保留 10 份，敏感字段统一脱敏，不联网、不改原有崩溃处理语义。
 */
internal object CrashLogStore {

    private const val CRASH_DIR = "crash_reports"
    private const val BREADCRUMB_DIR = "run_logs"
    private const val MAX_REPORT_FILES = 10
    private const val MAX_BREADCRUMBS = 200
    private const val MAX_BREADCRUMB_LENGTH = 260
    /** 每进程滚动日志硬上限 128 KiB，超限按行丢弃最旧内容，文件永不持续增长。 */
    private const val MAX_DISK_LOG_BYTES = 128 * 1024
    /** 事件驱动逐条刷盘：无定时器、无后台线程，短命进程退出也不丢最新几行。 */
    private const val FLUSH_TRIM_HEADROOM_BYTES = 8 * 1024
    /** 一键复制时优先保证最新的面包屑排在最前且体积可控，避免粘贴被截断。 */
    private const val BUNDLE_BREADCRUMBS = 120
    private const val BUNDLE_REPORT_CHARS = 4_000
    private const val MAX_EXIT_TRACE_BYTES = 16 * 1024
    private const val GUARD_PREFS = "eta_crash_log_guard"
    private const val KEY_LAST_EXIT_REASON_TS = "last_exit_reason_ts"
    private const val DEDUP_WINDOW_MS = 5_000L

    /** 仅保留本次虚拟屏触摸问题验证所需的诊断日志，其余常规日志不进入诊断包。 */
    private val TEST_BREADCRUMB_PREFIXES = listOf(
        "VD_STAGE_FLAGS",
        "VD_STAGE_TOUCH",
        "VD_STAGE_YIELD",
        "VD_RELEASE_TRACE",
        "MANUAL_VD_STAGE",
        "CUSTOM_CMD_SET",
        "Virtual display ready:",
    )

    private fun isKeptBreadcrumb(level: String, message: String): Boolean =
        level == "WARN" || level == "ERROR" ||
            TEST_BREADCRUMB_PREFIXES.any { message.startsWith(it) }

    @Volatile
    private var installed = false

    @Volatile
    private var processTag = "main"

    @Volatile
    private var appContextRef: Context? = null

    private val breadcrumbLock = Any()
    private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS)
    private val pendingLines = ArrayList<String>(4)
    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun install(application: Application) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            val appContext = application.applicationContext
            appContextRef = appContext
            val processName = runCatching { Application.getProcessName() }
                .getOrDefault(appContext.packageName)
            processTag = processName.substringAfter(':', "main").ifBlank { "main" }
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    flushNow()
                    persistCrash(appContext, processName, thread, throwable)
                }
                if (previousHandler != null) {
                    previousHandler.uncaughtException(thread, throwable)
                } else {
                    throw throwable
                }
            }
        }
    }

    fun recordBreadcrumb(level: String, message: String) {
        if (message.isBlank() || !isKeptBreadcrumb(level, message)) return
        val entry = "${formatTime(System.currentTimeMillis())} [$level] " +
            sanitize(message).take(MAX_BREADCRUMB_LENGTH)
        synchronized(breadcrumbLock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) breadcrumbs.removeFirst()
            breadcrumbs.addLast(entry)
            pendingLines.add(entry)
            flushLocked()
        }
    }

    /** 立即落盘待写日志：仅在崩溃捕获与导出诊断时调用，无常驻定时器。 */
    fun flushNow() {
        synchronized(breadcrumbLock) { flushLocked() }
    }

    private fun flushLocked() {
        if (pendingLines.isEmpty()) return
        val ctx = appContextRef ?: return
        val batch = pendingLines.joinToString("\n") + "\n"
        pendingLines.clear()
        runCatching {
            val target = File(breadcrumbDir(ctx), "breadcrumbs_$processTag.txt")
            target.appendText(batch, Charsets.UTF_8)
            if (target.length() > MAX_DISK_LOG_BYTES + FLUSH_TRIM_HEADROOM_BYTES) {
                trimDiskLog(target)
            }
        }
    }

    private fun trimDiskLog(target: File) {
        if (target.length() <= MAX_DISK_LOG_BYTES) return
        var kept = runCatching { target.readLines(Charsets.UTF_8) }.getOrNull()
            ?.takeLast(MAX_BREADCRUMBS * 2)
            .orEmpty()
        var text = kept.joinToString("\n") + "\n"
        while (text.toByteArray(Charsets.UTF_8).size > MAX_DISK_LOG_BYTES && kept.isNotEmpty()) {
            kept = kept.drop(kept.size / 4 + 1)
            text = kept.joinToString("\n") + "\n"
        }
        runCatching { target.writeText(text, Charsets.UTF_8) }
    }

    /** 检查系统记录的原生崩溃 / ANR / 低内存杀进程，补充 Java handler 覆盖不到的异常。 */
    fun checkSystemExitCrash(context: Context) {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(ActivityManager::class.java) ?: return
        val reasons = runCatching {
            am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
        }.getOrNull().orEmpty()
        val prefs = appContext.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE)
        val lastSeenTs = prefs.getLong(KEY_LAST_EXIT_REASON_TS, 0L)
        val candidate = reasons.firstOrNull {
            it.timestamp > lastSeenTs && isUnexpectedExit(it.reason)
        } ?: return
        prefs.edit().putLong(KEY_LAST_EXIT_REASON_TS, candidate.timestamp).apply()

        // Java 崩溃已由 handler 落盘时，5 秒窗口内不重复写一份
        val latestCrashAt = listReportFiles(appContext).firstOrNull()?.lastModified() ?: 0L
        if (candidate.reason == ApplicationExitInfo.REASON_CRASH &&
            kotlin.math.abs(candidate.timestamp - latestCrashAt) <= DEDUP_WINDOW_MS
        ) {
            return
        }
        val trace = runCatching {
            candidate.traceInputStream?.use { stream ->
                val buf = ByteArray(MAX_EXIT_TRACE_BYTES)
                val n = stream.read(buf)
                if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
            }
        }.getOrNull().orEmpty()

        val text = buildString {
            append(environmentHeader(appContext, candidate.processName))
            append("ExitReason: ").append(exitReasonLabel(candidate.reason))
                .append(" (code=").append(candidate.reason).append(")\n")
            append("ExitStatus: ").append(candidate.status).append('\n')
            append("ExitTimestamp: ").append(formatTime(candidate.timestamp)).append('\n')
            candidate.description?.takeIf { it.isNotBlank() }?.let {
                append("Description: ").append(sanitize(it)).append('\n')
            }
            if (trace.isNotBlank()) {
                append("\n--- System Trace ---\n").append(trace).append('\n')
            }
            appendBreadcrumbs(this)
        }
        writeReport(appContext, "exit_${candidate.timestamp}.txt", text)
    }

    data class Report(
        val fileName: String,
        val headline: String,
        val displayPath: String,
        val text: String,
    )

    fun lastReport(context: Context): Report? {
        val appContext = context.applicationContext
        val file = listReportFiles(appContext).firstOrNull() ?: return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        val headline = text.lineSequence()
            .firstOrNull { it.startsWith("Exception:") || it.startsWith("ExitReason:") }
            ?.trim()
            ?: "Unexpected termination"
        val externalDir = externalDir(appContext)
        val displayPath = if (externalDir != null) {
            File(externalDir, file.name).absolutePath
        } else {
            File(internalDir(appContext), file.name).absolutePath
        }
        return Report(file.name, headline, displayPath, text)
    }

    /** 一键复制给排查用的诊断文本：环境与最新面包屑放在最前，再附最近崩溃摘要。 */
    fun diagnosticBundleText(context: Context): String {
        val appContext = context.applicationContext
        flushNow()
        val report = lastReport(appContext)
        return buildString {
            append("=== Eta Diagnostic Bundle ===\n")
            append(environmentHeader(appContext, runCatching { Application.getProcessName() }
                .getOrDefault(appContext.packageName)))
            appendBreadcrumbs(this, BUNDLE_BREADCRUMBS)
            append("\n=== Latest Report ===\n")
            if (report == null) {
                append("(none)\n")
            } else {
                append("LogPath: ").append(report.displayPath).append('\n')
                append(report.text.take(BUNDLE_REPORT_CHARS))
                if (report.text.length > BUNDLE_REPORT_CHARS) append("\n...(truncated)\n")
            }
        }
    }

    internal fun sanitize(input: String): String {
        var out = input.replace('\r', ' ').replace('\n', ' ')
        out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
        out = KEY_PREFIX_REGEX.replace(out, "[REDACTED_KEY]")
        out = AUTH_HEADER_REGEX.replace(out) { "${it.groupValues[1]}: [REDACTED]" }
        out = SECRET_KV_REGEX.replace(out) { "${it.groupValues[1]}=[REDACTED]" }
        return out.trim()
    }

    private fun persistCrash(
        appContext: Context,
        processName: String,
        thread: Thread,
        throwable: Throwable,
    ) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val nowMs = System.currentTimeMillis()
        val text = buildString {
            append(environmentHeader(appContext, processName))
            append("Thread: ").append(thread.name)
            @Suppress("DEPRECATION")
            append(" (id=").append(thread.id).append(")\n")
            append("Time: ").append(formatTime(nowMs)).append('\n')
            append("Exception: ").append(throwable::class.java.name)
            throwable.message?.let { append(": ").append(sanitize(it)) }
            append("\n\n--- Stacktrace ---\n").append(sw.toString()).append('\n')
            appendBreadcrumbs(this)
        }
        writeReport(appContext, "crash_$nowMs.txt", text)
    }

    private fun environmentHeader(context: Context, processName: String): String = buildString {
        append("App: Eta ").append(BuildConfig.VERSION_NAME)
            .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        append("Package: ").append(context.packageName).append('\n')
        append("Process: ").append(processName).append('\n')
        append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")\n")
        append("Android: ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("Build: ").append(Build.DISPLAY).append('\n')
    }

    private fun appendBreadcrumbs(out: StringBuilder, maxItems: Int = MAX_BREADCRUMBS) {
        val items = collectBreadcrumbs(maxItems)
        out.append("\n--- Breadcrumbs (").append(items.size).append(") ---\n")
        if (items.isEmpty()) {
            out.append("(empty)\n")
        } else {
            items.forEach { out.append(it).append('\n') }
        }
    }

    /** 合并各进程固定上限的滚动日志与当前进程内存缓冲，按时间戳排序保留最新若干条。 */
    private fun collectBreadcrumbs(maxItems: Int = MAX_BREADCRUMBS): List<String> {
        val ctx = appContextRef
        val fromDisk = if (ctx != null) {
            runCatching {
                breadcrumbDir(ctx)
                    .listFiles { f -> f.isFile && f.name.startsWith("breadcrumbs_") && f.name.endsWith(".txt") }
                    ?.flatMap { file ->
                        runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
                    }
                    .orEmpty()
            }.getOrDefault(emptyList())
        } else emptyList()
        val inMemory = synchronized(breadcrumbLock) { breadcrumbs.toList() }
        return (fromDisk + inMemory)
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { line ->
                val level = line.substringAfter(" [", "").substringBefore("] ")
                val body = line.substringAfter("] ", line)
                isKeptBreadcrumb(level, body)
            }
            .toSet()
            .sorted()
            .takeLast(maxItems)
            .toList()
    }

    private fun breadcrumbDir(context: Context): File =
        File(context.filesDir, BREADCRUMB_DIR).apply { mkdirs() }

    private fun internalDir(context: Context): File =
        File(context.filesDir, CRASH_DIR).apply { mkdirs() }

    private fun externalDir(context: Context): File? =
        runCatching { context.getExternalFilesDir(CRASH_DIR)?.apply { mkdirs() } }.getOrNull()

    private fun listReportFiles(context: Context): List<File> =
        internalDir(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    private fun writeReport(context: Context, name: String, content: String) {
        val cleanName = File(name).name
        val bounded = content.take(MAX_EXIT_TRACE_BYTES * 4)
        runCatching {
            externalDir(context)?.let { dir ->
                File(dir, cleanName).writeText(bounded, Charsets.UTF_8)
                prune(dir)
            }
        }
        runCatching {
            val dir = internalDir(context)
            File(dir, cleanName).writeText(bounded, Charsets.UTF_8)
            prune(dir)
        }
    }

    private fun prune(dir: File) {
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (all.size > MAX_REPORT_FILES) {
            all.drop(MAX_REPORT_FILES).forEach { runCatching { it.delete() } }
        }
    }

    private fun isUnexpectedExit(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_ANR ||
            reason == ApplicationExitInfo.REASON_LOW_MEMORY

    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        else -> "EXIT_$reason"
    }

    private fun formatTime(ms: Long): String =
        timestampFormat.get()?.format(Date(ms)) ?: ms.toString()

    private val BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._\-+/=]+""", RegexOption.IGNORE_CASE)
    private val KEY_PREFIX_REGEX = Regex("""\b(?:sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,}|gh[po]_[A-Za-z0-9]{12,})""")
    private val AUTH_HEADER_REGEX = Regex("""(?i)\b(Cookie|Authorization|x-api-key)\s*[:=]\s*[^\r\n;]+""")
    private val SECRET_KV_REGEX = Regex("""(?i)\b(pwd|password|token|secret|api_?key)\s*[:=]\s*[^\s,&;]+""")
}
