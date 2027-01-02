package io.github.mangi.eta.agent.virtualdisplay

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Display
import android.view.Surface
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionProtocol
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * 进程内 Surface 临时登记表。
 *
 * 当设备仅具 Root 而未挂载 system_server Hook 时，Eta 主进程将 ImageReader.surface
 * 以一次性随机 token 放入此表；特权子进程（UID 0 / 1000）通过受保护的 ContentProvider
 * 取出 Parcelable Surface 并在系统权限下创建受信任 VirtualDisplay。
 */
internal object VirtualDisplaySurfaceRegistry {
    private data class Entry(
        val surface: Surface,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private const val TOKEN_TTL_MS = 15_000L

    fun register(surface: Surface): String {
        pruneExpired()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(surface)
        return token
    }

    fun consume(token: String): Surface? {
        pruneExpired()
        val entry = entries.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > TOKEN_TTL_MS) return null
        return entry.surface.takeIf { it.isValid }
    }

    fun unregister(token: String) {
        entries.remove(token)
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { (_, entry) -> now - entry.createdAtMs > TOKEN_TTL_MS }
    }
}

/**
 * Root 特权虚拟屏桥接入口（由 app_process 启动）。
 *
 * 支持两种模式：
 * 1. action="hold_display"：通过 ContentProvider 取得 Eta 进程的 Surface，以系统身份创建
 *    TRUSTED VirtualDisplay，输出 ETA_VD_READY:<displayId> 后保持存活；stdin 断开即自动释放。
 * 2. action="move_to_main"：查找指定 displayId 或 packageName 的 RootTask 并调用
 *    IActivityTaskManager.moveRootTaskToDisplay 迁移至物理主屏（DEFAULT_DISPLAY）。
 */
internal object VirtualDisplayCommandMain {
    const val READY_PREFIX = "ETA_VD_READY:"
    const val RESULT_PREFIX = "ETA_VD_RESULT:"
    const val BACKEND_PREFIX = "ETA_VD_BACKEND:"

    @Volatile
    private var retainedVirtualDisplay: android.hardware.display.VirtualDisplay? = null

    @Volatile
    private var retainedSurface: Surface? = null

    @Volatile
    private var retainedPowerWakeLock: VirtualDisplayPowerKeeper.WakeLockHandle? = null

    @Volatile
    private var retainedVirtualDevice: VirtualDeviceSession? = null

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            val uid = Process.myUid()
            if (uid != Process.ROOT_UID && uid != Process.SYSTEM_UID && uid != Process.SHELL_UID) {
                println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "PRIVILEGE_REQUIRED"))
                exitProcess(1)
            }
            exemptHiddenApis()
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            val firstLine = reader.readLine()?.trim().orEmpty()
            if (firstLine.isEmpty()) exitProcess(1)
            val request = JSONObject(firstLine)
            when (request.optString("action")) {
                "hold_display" -> holdVirtualDisplay(request, reader)
                "move_to_main" -> {
                    val result = moveTaskToMainDisplay(request)
                    println(RESULT_PREFIX + result.toString())
                    exitProcess(0)
                }
                else -> {
                    println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "UNKNOWN_ACTION"))
                    exitProcess(1)
                }
            }
        } catch (t: Throwable) {
            println(
                RESULT_PREFIX + JSONObject()
                    .put("ok", false)
                    .put("code", "BRIDGE_ERROR")
                    .put("type", t.javaClass.simpleName)
                    .put("message", t.message),
            )
            exitProcess(1)
        }
    }

    private fun holdVirtualDisplay(request: JSONObject, reader: BufferedReader) {
        val userId = request.optInt("user_id", 0)
        val token = request.optString("surface_token")
        val width = request.optInt("width", 1080).coerceIn(320, 4096)
        val height = request.optInt("height", 2400).coerceIn(320, 4096)
        val densityDpi = request.optInt("density_dpi", 420).coerceIn(120, 960)

        val surface = acquireSurfaceFromApp(userId, token)
        if (surface == null || !surface.isValid) {
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "SURFACE_UNAVAILABLE"))
            exitProcess(1)
        }

        // 是否特权进程（root/system）。root 会切到 system uid 走原来的 system context；
        // shell（Shizuku）保持 uid 2000，用 FakeContext 建屏，校验降级为宽松档。
        val preferVdm = request.optBoolean("prefer_vdm", false)
        val originalUid = Process.myUid()
        val privileged = !preferVdm && (originalUid == Process.ROOT_UID || originalUid == Process.SYSTEM_UID)
        if (privileged) {
            // 切换至 SYSTEM_UID (1000) 以通过 DisplayManagerService 对 ADD_TRUSTED_DISPLAY 与 CAPTURE_VIDEO_OUTPUT 的校验
            switchToSystemUidIfPossible()
        } else if (preferVdm) {
            // VDM 的 CDM 关联归属 com.android.shell (uid 2000)，调用者需为 shell uid。
            // root 启动的桥切到 SHELL_UID；Shizuku 启动本就是 SHELL_UID。
            switchToShellUidIfPossible()
        }

        val systemContext = resolveSystemContext()
        // prefer_vdm 时只尝试 VirtualDeviceManager 独立电源组虚拟设备；
        // 失败由外层桥以原样参数重新拉起普通路径，保证 root 受信任 flags 不退化。
        var vdmSession: VirtualDeviceSession? = null
        val vdmDisplay = if (preferVdm) {
            VirtualDeviceSession.create()?.let { session ->
                val vd = runCatching {
                    session.createVirtualDisplay(
                        CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                        width,
                        height,
                        densityDpi,
                        surface,
                        CanvasRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS and
                            CanvasRoutingPolicy.FLAG_OWN_DISPLAY_GROUP.inv(),
                    )
                }.getOrNull()
                if (vd != null) {
                    vdmSession = session
                    vd
                } else {
                    session.close()
                    null
                }
            }
        } else {
            null
        }
        if (preferVdm && vdmDisplay == null) {
            surface.release()
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "VDM_UNAVAILABLE"))
            exitProcess(1)
        }
        retainedVirtualDevice = vdmSession
        val virtualDisplay = vdmDisplay ?: if (privileged) {
            createTrustedVirtualDisplay(systemContext, surface, width, height, densityDpi)
        } else {
            createShellVirtualDisplay(surface, width, height, densityDpi)
        }
        if (virtualDisplay == null) {
            surface.release()
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "CREATE_DISPLAY_FAILED"))
            exitProcess(1)
        }

        val displayId = virtualDisplay.display?.displayId ?: Display.INVALID_DISPLAY
        if (displayId <= 0) {
            runCatching { virtualDisplay.release() }
            surface.release()
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "INVALID_DISPLAY_ID"))
            exitProcess(1)
        }

        retainedVirtualDisplay = virtualDisplay
        retainedSurface = surface
        val displayFlags = virtualDisplay.display.flags
        if (privileged && !CanvasRoutingPolicy.hasRequiredDisplayFlags(displayFlags)) {
            releaseRetainedDisplay()
            println(
                RESULT_PREFIX + JSONObject()
                    .put("ok", false)
                    .put("code", "DISPLAY_ISOLATION_UNAVAILABLE")
                    .put("reason", "MISSING_DISPLAY_FLAGS")
                    .put("flags", "0x${Integer.toHexString(displayFlags)}")
                    .put("missing", CanvasRoutingPolicy.missingDisplayFlagsDescription(displayFlags))
                    .put("uid", Process.myUid()),
            )
            exitProcess(1)
        }
        if (privileged) {
            val imePolicyResult = applyDisplayImePolicyHide(displayId)
            if (!imePolicyResult.ok) {
                releaseRetainedDisplay()
                val errorJson = JSONObject()
                    .put("ok", false)
                    .put("code", "DISPLAY_ISOLATION_UNAVAILABLE")
                    .put("reason", imePolicyResult.reason)
                    .put("uid", Process.myUid())
                imePolicyResult.actualPolicy?.let { errorJson.put("actual_policy", it) }
                imePolicyResult.errorType?.let { errorJson.put("error_type", it) }
                println(RESULT_PREFIX + errorJson)
                exitProcess(1)
            }
        } else {
            // shell(uid 2000) 持有 INTERNAL_SYSTEM_WINDOW + ADD_TRUSTED_DISPLAY，
            // 受信任虚拟屏上仅执行 IME 隔离，不再输出常驻日志。
            runCatching { applyDisplayImePolicyHide(displayId) }
        }

        // 锁屏下 Keyguard 会下发全局 10 秒息屏上限；仅对当前虚拟屏 PowerGroup 持锁唤醒，不影响物理主屏。
        val powerManager = runCatching {
            systemContext?.getSystemService(android.os.PowerManager::class.java)
        }.getOrNull()
        val powerService = VirtualDisplayPowerKeeper.resolvePowerService()
        retainedPowerWakeLock = VirtualDisplayPowerKeeper.acquire(
            powerManager = powerManager,
            displayId = displayId,
            powerService = powerService,
        )
        VirtualDisplayPowerKeeper.wakeDisplay(
            displayId = displayId,
            powerManager = powerManager,
            powerService = powerService,
        )

        println("${BACKEND_PREFIX}${if (retainedVirtualDevice != null) "VDM" else "PLAIN"}")
        println("$READY_PREFIX$displayId")
        System.out.flush()

        val mainHandler = android.os.Handler(Looper.getMainLooper())
        Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    when (line.trim()) {
                        "release" -> break
                        "wake" -> VirtualDisplayPowerKeeper.wakeDisplay(
                            displayId = displayId,
                            powerManager = powerManager,
                            powerService = powerService,
                        )
                    }
                }
            } catch (_: Throwable) {
                // 宿主关闭管道或取消任务
            } finally {
                mainHandler.post {
                    releaseRetainedDisplay()
                    exitProcess(0)
                }
            }
        }, "eta-vd-stdin-watcher").apply {
            isDaemon = true
            start()
        }

        try {
            Looper.loop()
        } finally {
            releaseRetainedDisplay()
        }
        exitProcess(0)
    }

    private fun releaseRetainedDisplay() {
        val powerLock = retainedPowerWakeLock
        val vd = retainedVirtualDisplay
        val surf = retainedSurface
        val vdm = retainedVirtualDevice
        retainedPowerWakeLock = null
        retainedVirtualDisplay = null
        retainedSurface = null
        retainedVirtualDevice = null
        runCatching { powerLock?.close() }
        runCatching { vd?.release() }
        runCatching { surf?.release() }
        runCatching { vdm?.close() }
    }

    private fun exemptHiddenApis() {
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/os/",
                "Landroid/view/",
                "Landroid/hardware/display/",
                "Landroid/app/",
                "Landroid/companion/",
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun switchToSystemUidIfPossible() {
        runCatching {
            if (Process.myUid() == Process.ROOT_UID) {
                android.system.Os.setuid(Process.SYSTEM_UID)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun switchToShellUidIfPossible() {
        runCatching {
            if (Process.myUid() == Process.ROOT_UID) {
                android.system.Os.setuid(Process.SHELL_UID)
            }
        }
    }

    private fun applyDisplayImePolicyHide(displayId: Int): CanvasRoutingPolicy.ImePolicyCheckResult {
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return CanvasRoutingPolicy.ImePolicyCheckResult(ok = false, reason = "INVALID_DISPLAY_ID")
        }
        switchToSystemUidIfPossible()
        return try {
            val wms = resolveWindowManagerService()
            // DisplayContent 与 mDisplayImePolicyCache 在刚创建虚拟屏时可能存在短暂异步就绪窗口，短重试后再决定回退主屏。
            CanvasRoutingPolicy.applyDisplayImePolicyHide(
                wms = wms,
                displayId = displayId,
                retryDelaysMs = longArrayOf(15L, 30L, 50L),
            )
        } catch (exception: Exception) {
            val cause = (exception as? java.lang.reflect.InvocationTargetException)?.cause ?: exception
            CanvasRoutingPolicy.ImePolicyCheckResult(
                ok = false,
                reason = "WMS_LOOKUP_EXCEPTION",
                errorType = cause.javaClass.simpleName,
            )
        }
    }

    private fun resolveWindowManagerService(): Any? {
        // app_process 未经过 Zygote bindApplication，Android 16/17 上 WindowManagerGlobal.getWindowManagerService()
        // 可能因读取未初始化的 ApplicationSharedMemory 而抛出 IllegalStateException；优先直接获取 Binder 代理。
        val directProxy = runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val binder = smClass.getMethod("getService", String::class.java)
                .invoke(null, android.content.Context.WINDOW_SERVICE) as? IBinder ?: return@runCatching null
            val stubClass = Class.forName("android.view.IWindowManager\$Stub")
            stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
        if (directProxy != null) return directProxy

        ensureApplicationSharedMemoryInitialized()
        val wmgClass = Class.forName("android.view.WindowManagerGlobal")
        return wmgClass.getMethod("getWindowManagerService").invoke(null)
    }

    private fun ensureApplicationSharedMemoryInitialized() {
        runCatching {
            val cls = Class.forName("com.android.internal.os.ApplicationSharedMemory")
            val alreadyInitialized = runCatching {
                cls.getMethod("getInstance").invoke(null) != null
            }.getOrDefault(false)
            if (!alreadyInitialized) {
                val inst = cls.getMethod("create").invoke(null)
                cls.getMethod("setInstance", cls).invoke(null, inst)
            }
        }
    }

    private fun acquireSurfaceFromApp(userId: Int, surfaceToken: String): Surface? {
        val activityManager = Class.forName("android.app.ActivityManager")
            .getMethod("getService")
            .invoke(null) ?: return null
        val iActivityManager = Class.forName("android.app.IActivityManager")
        val iContentProvider = Class.forName("android.content.IContentProvider")
        val binderToken: IBinder = Binder()
        val holder = iActivityManager.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            IBinder::class.java,
            String::class.java,
        ).invoke(
            activityManager,
            AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
            userId,
            binderToken,
            "EtaVirtualDisplay",
        ) ?: return null

        return try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val attributionPkg = if (Process.myUid() == Process.SHELL_UID) "com.android.shell" else "root"
            val attribution = android.content.AttributionSource.Builder(Process.myUid())
                .setPackageName(attributionPkg)
                .build()
            val extras = AccessibilityProtectionProtocol.request().apply {
                putString(AccessibilityProtectionProtocol.EXTRA_SURFACE_TOKEN, surfaceToken)
            }
            val callMethod = iContentProvider.methods.firstOrNull {
                it.name == "call" && it.parameterCount == 5
            } ?: return null
            val reply = callMethod.invoke(
                provider,
                attribution,
                AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
                AccessibilityProtectionProtocol.VIRTUAL_DISPLAY_SURFACE_METHOD,
                null,
                extras,
            ) as? Bundle ?: return null
            reply.classLoader = Surface::class.java.classLoader
            reply.getParcelable(AccessibilityProtectionProtocol.EXTRA_SURFACE, Surface::class.java)
        } finally {
            runCatching {
                iActivityManager.getMethod(
                    "removeContentProviderExternalAsUser",
                    String::class.java,
                    IBinder::class.java,
                    Int::class.javaPrimitiveType,
                ).invoke(
                    activityManager,
                    AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
                    binderToken,
                    userId,
                )
            }
        }
    }

    private fun resolveSystemContext(): android.content.Context? = runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("systemMain").invoke(null)
        activityThreadClass.getMethod("getSystemContext").invoke(thread) as? android.content.Context
    }.getOrNull()

    @android.annotation.SuppressLint("WrongConstant")
    private fun createTrustedVirtualDisplay(
        systemContext: android.content.Context?,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): android.hardware.display.VirtualDisplay? = runCatching {
        val ctx = systemContext ?: resolveSystemContext() ?: return@runCatching null
        val config = android.hardware.display.VirtualDisplayConfig.Builder(
            CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
            width,
            height,
            densityDpi,
        )
            .setSurface(surface)
            .setFlags(CanvasRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS)
            .build()
        val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgClass.getMethod("getInstance").invoke(null)
        val createMethod = dmgClass.methods.firstOrNull {
            it.name == "createVirtualDisplay" &&
                it.parameterCount >= 3 &&
                it.parameterTypes[0] == android.content.Context::class.java &&
                it.parameterTypes[2] == android.hardware.display.VirtualDisplayConfig::class.java
        }
        if (createMethod != null) {
            val args = arrayOfNulls<Any?>(createMethod.parameterCount)
            args[0] = ctx
            args[1] = null // MediaProjection
            args[2] = config
            createMethod.invoke(dmg, *args) as? android.hardware.display.VirtualDisplay
        } else {
            val dm = ctx.getSystemService(android.hardware.display.DisplayManager::class.java)
            dm?.createVirtualDisplay(config)
        }
    }.getOrNull()

    /**
     * shell（Shizuku）身份建屏：使用 FakeContext 伪装 com.android.shell，
     * 走公开 DisplayManager.createVirtualDisplay + flag 常量（DSH/Operit 实机验证路径）。
     * root/system 场景仍走 [createTrustedVirtualDisplay] 的 system context 路径。
     */
    private fun createShellVirtualDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): android.hardware.display.VirtualDisplay? = runCatching {
        Workarounds.apply()
        val context = FakeContext.get()
        fun flag(name: String): Int = runCatching {
            android.hardware.display.DisplayManager::class.java.getField(name).getInt(null)
        }.getOrDefault(0)

        var flags = flag("VIRTUAL_DISPLAY_FLAG_PUBLIC") or
            flag("VIRTUAL_DISPLAY_FLAG_PRESENTATION") or
            flag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY") or
            flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH") or
            flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL") or
            flag("VIRTUAL_DISPLAY_FLAG_TRUSTED") or
            flag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP") or
            flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED") or
            flag("VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED") or
            flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS") or
            flag("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED")

        val ctor = android.hardware.display.DisplayManager::class.java
            .getDeclaredConstructor(android.content.Context::class.java)
        ctor.isAccessible = true
        val dm = ctor.newInstance(context)
        dm.createVirtualDisplay(CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME, width, height, densityDpi, surface, flags)
    }.onFailure {
        // 常驻日志已静默，失败由调用方返回值处理。
    }.getOrNull()

    private fun moveTaskToMainDisplay(request: JSONObject): JSONObject {
        val displayId = request.optInt("display_id", Display.INVALID_DISPLAY)
        val targetPackage = request.optString("package_name").trim()
        switchToSystemUidIfPossible()
        return VirtualDisplayTaskMover.moveVirtualTaskToMainDisplay(
            atmService = VirtualDisplayTaskMover.resolveActivityTaskManager(),
            virtualDisplayId = displayId,
            expectedPackage = targetPackage,
            focusAfterMove = true,
        ).toJson()
    }
}
