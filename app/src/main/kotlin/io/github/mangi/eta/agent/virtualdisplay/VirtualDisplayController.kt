package io.github.mangi.eta.agent.virtualdisplay

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.scale
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.ShizukuAccess
import io.github.mangi.eta.agent.terminal.ShellProcessSupervisor
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.ModuleConfig
import io.github.mangi.eta.core.safeLogType
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * 虚拟屏会话与生命周期中枢。
 *
 * 画面通过常驻 [ImageReader] 接收：
 * - 收起态（仅胶囊微缩取景器可见）按 ~6fps 节流更新，兼顾真实动感与低功耗；
 * - 展开态（画廊装裱视窗 / 用户手动接管）提升至 ~30fps 实时更新；
 * - Agent 调用 observe_screen(include_screenshot=true) 时直接提取最新原尺寸 Bitmap，无需等待无障碍截图冷却。
 */
internal object VirtualDisplayController {


    /** [Eta-Fork] 手动会话方向偏好与自定义指令集共用同一存储文件。 */
    private const val ORIENTATION_PREFS = "eta_custom_command_sets"
    private const val ORIENTATION_PREFIX = "vd_orientation_"

    private val lock = Any()
    @Volatile private var orientationSwitchUntilMs = 0L
    private var lastManualLaunch: ManualLaunch? = null

    private data class ManualLaunch(
        val packageName: String,
        val appName: String,
        val launchIntent: Intent,
        val rootAvailable: () -> Boolean,
    )

    fun isSwitchingOrientation(): Boolean =
        SystemClock.elapsedRealtime() < orientationSwitchUntilMs

    /** 读目标 Activity 在 Manifest 中声明的方向：横/竖返回布尔，UNSPECIFIED 等运行时决定返回 null。 */
    fun declaredLandscape(context: Context, packageName: String, activityName: String): Boolean? {
        val info = runCatching {
            context.applicationContext.packageManager.getActivityInfo(
                ComponentName(packageName, activityName),
                PackageManager.ComponentInfoFlags.of(0L),
            )
        }.getOrNull() ?: return null
        return when (info.screenOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> true
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> false
            else -> null
        }
    }

    fun manualOrientation(context: Context, packageName: String): Boolean? {
        val value = context.applicationContext
            .getSharedPreferences(ORIENTATION_PREFS, Context.MODE_PRIVATE)
            .getString(ORIENTATION_PREFIX + packageName, null) ?: return null
        return value == "landscape"
    }

    fun rememberManualOrientation(context: Context, packageName: String, landscape: Boolean) {
        context.applicationContext.getSharedPreferences(ORIENTATION_PREFS, Context.MODE_PRIVATE)
            .edit().putString(ORIENTATION_PREFIX + packageName, if (landscape) "landscape" else "portrait")
            .apply()
    }
    private val creationLock = Any()
    private val sessionState = VirtualDisplaySessionState()
    private val mutableSnapshots = MutableStateFlow(VirtualDisplaySnapshot.Inactive)
    val snapshots: StateFlow<VirtualDisplaySnapshot> = mutableSnapshots.asStateFlow()

    private val frameSequenceGenerator = AtomicLong(0L)
    private val touchSequenceGenerator = AtomicLong(0L)

    @Volatile
    private var highFrequencyPreview: Boolean = false

    private var displayResources: VirtualDisplaySessionResources? = null
    private var latestFullBitmap: Bitmap? = null
    private var lastUiFrameAtElapsedMs: Long = 0L
    @Volatile
    private var lastFrameAtElapsedMs: Long = 0L
    @Volatile
    private var sessionRootAvailable: () -> Boolean = { RootAccess.isGranted }
    @Volatile
    private var sessionAppContext: Context? = null
    private val mutedPackages = linkedSetOf<String>()

    /** [Eta-Fork] 手动虚拟屏当前静音态，切换时同步写入 Prefs 供下次手动启动沿用。 */
    @Volatile
    private var manualAudioMuted = false

    /** [Eta-Fork] 串行执行虚拟屏相关 appops，避免与主屏音频决策并发竞争。 */
    private val audioOpsExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-vd-audio-ops").apply { isDaemon = true }
    }

    private data class AudioOpOverride(
        val originalPlayAudio: String,
        val originalTakeFocus: String,
        var writtenPlayAudio: String? = null,
        var writtenTakeFocus: String? = null,
    )

    /** 包名 -> 我们介入前的 appops 原值；仅在 audioOpsExecutor 内访问。 */
    private val audioOpLedger = linkedMapOf<String, AudioOpOverride>()

    fun isBackendAvailable(rootAvailable: Boolean, lsposedAvailable: Boolean): Boolean =
        rootAvailable || lsposedAvailable || ShizukuAccess.isGranted

    fun setStageExpanded(expanded: Boolean) {
        highFrequencyPreview = expanded
    }

    fun setUserControlling(controlling: Boolean) {
        synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || current.userControlling == controlling) return
            mutableSnapshots.value = current.copy(userControlling = controlling)
            if (controlling) highFrequencyPreview = true
        }
    }

    fun currentDisplayId(): Int = synchronized(lock) {
        sessionState.active?.displayId ?: Display.DEFAULT_DISPLAY
    }

    /** [Eta-Fork] 手动虚拟屏切换节能挂机；自动虚拟屏调用此函数无效。 */
    fun setEcoMode(enabled: Boolean) {
        synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || !current.manualSession || current.ecoMode == enabled) return
            mutableSnapshots.value = current.copy(ecoMode = enabled)
            val pkg = current.packageName
            if (enabled) {
                highFrequencyPreview = false
                // [Eta-Fork] 静音态下节能挂机也不放行音频焦点，保证节能与接管态都静音。
                if (pkg.isNotBlank() && !current.audioMuted) allowPackageAudioFocus(pkg)
            } else {
                lastUiFrameAtElapsedMs = 0L
                highFrequencyPreview = true
                sessionAppContext?.let { ctx ->
                    if (pkg.isNotBlank()) mutePackageAudioFocusIfPossible(ctx, pkg, sessionRootAvailable)
                }
            }
        }
    }

    /** [Eta-Fork] 手动会话是否处于节能挂机态（用于画布手势与宏/连点门控）。 */
    fun isManualEcoMode(): Boolean = synchronized(lock) {
        val current = mutableSnapshots.value
        current.active && current.manualSession && current.ecoMode
    }

    /** [Eta-Fork] 手动虚拟屏静音开关：只作用于当前会话内的包，末态留存供下次手动启动沿用。 */
    fun setManualAudioMuted(enabled: Boolean) {
        synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || !current.manualSession || current.audioMuted == enabled) return
            mutableSnapshots.value = current.copy(audioMuted = enabled)
            manualAudioMuted = enabled
        }
        Prefs.setManualVirtualDisplayAudioMuted(enabled)
        val appContext = sessionAppContext ?: return
        val rootAvailable = sessionRootAvailable
        val packages = synchronized(lock) { mutedPackages.toList() }
        if (packages.isEmpty() || !rootAvailable()) return
        val eco = synchronized(lock) { mutableSnapshots.value.ecoMode }
        val userId = DeviceToolContract.appUserId(appContext)
        audioOpsExecutor.execute {
            val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
            try {
                for (pkg in packages) {
                    if (!DeviceToolContract.validPackageName(pkg)) continue
                    val ledger = ensureAudioOpLedger(exec, userId, pkg)
                    if (enabled) {
                        writeAppOpsMode(exec, userId, pkg, "PLAY_AUDIO", "ignore")
                        ledger.writtenPlayAudio = "ignore"
                        writeAppOpsMode(exec, userId, pkg, "TAKE_AUDIO_FOCUS", "ignore")
                        ledger.writtenTakeFocus = "ignore"
                    } else {
                        restorePackageAppOps(exec, userId, pkg, ledger, restoreFocus = true, focusEco = eco)
                    }
                }
            } catch (_: Throwable) {
                // 部分 ROM 不支持对应 appops，保留会话状态与偏好，不阻断虚拟屏。
            } finally {
                exec.close()
            }
        }
    }

    /** [Eta-Fork] 点「接管」或「全屏」前主动抓一帧当前画面，避免依赖下一帧回调。 */
    fun refreshLatestFrame() {
        val reader = synchronized(lock) { displayResources?.reader } ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return
        try {
            val bitmap = decodeImageToBitmap(image) ?: return
            var oldBitmap: Bitmap? = null
            synchronized(lock) {
                if (sessionState.active == null || displayResources?.reader !== reader) {
                    bitmap.recycle()
                    return
                }
                oldBitmap = latestFullBitmap
                latestFullBitmap = bitmap
                lastUiFrameAtElapsedMs = SystemClock.elapsedRealtime()
                val previewBitmap = createUiPreviewBitmap(bitmap)
                val current = mutableSnapshots.value
                if (current.active) {
                    mutableSnapshots.value = current.copy(
                        frame = previewBitmap.asImageBitmap(),
                        frameSequence = frameSequenceGenerator.incrementAndGet(),
                    )
                }
            }
            oldBitmap?.let { old ->
                if (!old.isRecycled) old.recycle()
            }
        } catch (_: Throwable) {
            // 单帧刷新异常不影响会话
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * 确保受信任虚拟屏已就绪并返回其 displayId；不可用时返回 null，由调用方平滑回退至物理主屏。
     */
    fun ensureVirtualDisplay(
        context: Context,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        manual: Boolean = false,
        landscape: Boolean = false,
    ): Int? {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(DisplayManager::class.java) ?: return null
        // 创建可包含 Binder 与 Root 等待；发布状态和释放不等待这把创建锁。
        synchronized(creationLock) {
            val existing = synchronized(lock) { sessionState.active }
            if (existing != null) {
                val bridge = synchronized(lock) { displayResources?.bridge }
                if ((bridge == null || bridge.isAlive) && isDisplayUsable(manager, existing.displayId)) {
                    val displayState = runCatching { manager.getDisplay(existing.displayId)?.state }.getOrNull()
                    if (displayState != null && displayState != Display.STATE_ON) {
                        bridge?.wakeDisplay()
                    }
                    synchronized(lock) {
                        if (sessionState.isCurrent(existing.token)) return existing.displayId
                    }
                }
                releaseSession(appContext, rootAvailable, existing.token, reason = "replace_existing")
            }
            val token = synchronized(lock) { sessionState.begin() }
            // 放在旧会话 releaseSession 之后，避免释放旧屏时误删新手动会话的放行标记。
            if (manual) ManualVirtualDisplayGrant.grant(appContext)
            val frameWorker = HandlerThread("eta-virtual-display-frame")
            var reader: ImageReader? = null
            var inProcessDisplay: VirtualDisplay? = null
            var rootBridge: RootVirtualDisplayBridge? = null
            var listener: DisplayManager.DisplayListener? = null
            var powerWakeLock: VirtualDisplayPowerKeeper.WakeLockHandle? = null
            var accepted = false
            try {
                val (width, height, densityDpi) = resolvePhysicalDisplayMetrics(appContext, landscape)
                frameWorker.start()
                val frames = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                reader = frames
                val handler = Handler(frameWorker.looper)
                frames.setOnImageAvailableListener(::onFrameAvailable, handler)
                val privilegedShell = rootAvailable() || ShizukuAccess.isGranted
                if (privilegedShell) {
                    rootBridge = RootVirtualDisplayBridge.create(
                        appContext, frames.surface, width, height, densityDpi,
                        { rootAvailable() || ShizukuAccess.isGranted },
                    ) { process ->
                        val ownsSession = synchronized(lock) {
                            sessionState.isCurrent(token) && displayResources?.bridge?.process === process
                        }
                        if (ownsSession) {
                            releaseSession(appContext, rootAvailable, token, reason = "bridge_process_died")
                        }
                    }
                }
                val id = rootBridge?.displayId ?: run {
                    if (EtaApp.serviceInstance == null) return null
                    inProcessDisplay = tryCreateInProcessVirtualDisplay(
                        appContext, frames.surface, width, height, densityDpi,
                    )
                    inProcessDisplay?.display?.displayId ?: return null
                }
                listener = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = Unit
                    override fun onDisplayChanged(displayId: Int) {
                        if (displayId == id && !isDisplayUsable(manager, id)) {
                            releaseSession(appContext, rootAvailable, token, reason = "display_not_usable")
                        }
                    }
                    override fun onDisplayRemoved(displayId: Int) {
                        if (displayId == id) {
                            releaseSession(appContext, rootAvailable, token, reason = "display_removed")
                        }
                    }
                }
                manager.registerDisplayListener(listener, handler)
                if (!isDisplayUsable(manager, id)) {
                    val display = runCatching { manager.getDisplay(id) }.getOrNull()
                    val flags = display?.flags ?: 0
                    AndroidAgentLogger.warn(
                        "Virtual display rejected: displayId=$id reason=DISPLAY_NOT_USABLE " +
                            "present=${display != null} valid=${display?.isValid == true} " +
                            "flags=0x${Integer.toHexString(flags)} " +
                            "missing=${CanvasRoutingPolicy.missingDisplayFlagsDescription(flags)}",
                    )
                    return null
                }
                if (rootBridge == null) {
                    // 进程内 LSPosed 路径：system_server Hook 会以 SYSTEM_UID 持主保活锁；
                    // 这里另保一份 displayContext / 3 参兜底锁，兼容 Hook 尚未重启激活的过渡期。
                    runCatching { HiddenApiBypass.addHiddenApiExemptions("Landroid/os/") }
                    val createdDisplay = inProcessDisplay?.display ?: runCatching { manager.getDisplay(id) }.getOrNull()
                    powerWakeLock = VirtualDisplayPowerKeeper.acquire(
                        powerManager = appContext.getSystemService(PowerManager::class.java),
                        displayId = id,
                        appContext = appContext,
                        display = createdDisplay,
                    )
                    if (powerWakeLock == null) {
                        AndroidAgentLogger.debug {
                            "Virtual display app-side wake lock unavailable: displayId=$id"
                        }
                    }
                }
                synchronized(lock) {
                    if (rootBridge?.isAlive == false || !sessionState.activate(token, id)) return null
                    displayResources = VirtualDisplaySessionResources(
                        frames, frameWorker, inProcessDisplay, rootBridge, manager, listener, powerWakeLock,
                    )
                    mutableSnapshots.value = VirtualDisplaySnapshot(
                        active = true,
                        displayId = id,
                        width = width,
                        height = height,
                        landscape = landscape,
                        vdmBackend = rootBridge?.backend ?: "",
                    )
                    accepted = true
                }
                AndroidAgentLogger.info("Virtual display ready: displayId=$id size=${width}x$height")
                return id
            } catch (exception: Exception) {
                AndroidAgentLogger.warn("Virtual display creation failed: type=${exception.safeLogType()}")
                return null
            } finally {
                if (!accepted) {
                    synchronized(lock) { sessionState.invalidate(token) }
                    VirtualDisplaySessionResources(
                        reader, frameWorker, inProcessDisplay, rootBridge, manager, listener, powerWakeLock,
                    ).close()
                }
            }
        }
    }

    private fun isDisplayUsable(manager: DisplayManager, displayId: Int): Boolean = try {
        val display = manager.getDisplay(displayId)
        if (display == null || !display.isValid || !CanvasRoutingPolicy.isVirtualDisplay(displayId)) return false
        // root/system 建的屏要求受信任标志齐全；shell（Shizuku）建的屏可能拿不全，
        // 只要是我们命名且有效的虚拟屏就放行（flags 缺失只影响 IME 与焦点体验）。
        val required = CanvasRoutingPolicy.hasRequiredDisplayFlags(display.flags)
        if (!required) {
            AndroidAgentLogger.warnThrottled("virtual_display_relaxed_flags") {
                "Virtual display flags relaxed (shell mode): " +
                    CanvasRoutingPolicy.missingDisplayFlagsDescription(display.flags)
            }
        }
        true
    } catch (exception: Exception) {
        AndroidAgentLogger.warnThrottled("virtual_display_validation_failed") {
            "Virtual display validation failed: type=${exception.safeLogType()}"
        }
        false
    }

    /**
     * 在虚拟屏上启动指定应用，并对其施加后台音频焦点静默保护。
     */
    fun launchAppOnVirtualDisplay(
        context: Context,
        packageName: String,
        appName: String,
        launchIntent: Intent,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        checkCancellation: () -> Unit = {},
        manual: Boolean = false,
        defaultUserControlling: Boolean = false,
        landscape: Boolean = false,
    ): Int? {
        checkCancellation()
        val displayId = ensureVirtualDisplay(context, rootAvailable, manual = manual, landscape = landscape)
        if (displayId == null) {
            if (manual) ManualVirtualDisplayGrant.revoke(context)
            return null
        }
        checkCancellation()
        val appContext = context.applicationContext
        manualAudioMuted = if (manual) Prefs.manualVirtualDisplayAudioMuted() else false
        mutePackageAudioFocusIfPossible(appContext, packageName, rootAvailable)

        var launchedByRoot = false
        if (rootAvailable() || ShizukuAccess.isGranted) {
            val userId = DeviceToolContract.appUserId(appContext)
            val component = launchIntent.component?.flattenToShortString()
            if (!component.isNullOrBlank()) {
                val cmd = "am start --user $userId --display $displayId -n ${DeviceToolContract.quote(component)}"
                val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
                try {
                    launchedByRoot = exec.execute(cmd, timeoutMillis = 6_000L).exitCode == 0
                } finally {
                    exec.close()
                }
            }
        }

        if (!launchedByRoot) {
            checkCancellation()
            val startedInProcess = runCatching {
                val intent = Intent(launchIntent).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                appContext.startActivity(intent, options.toBundle())
                true
            }.getOrElse { throwable ->
                AndroidAgentLogger.debug {
                    "Virtual display startActivity in-process fallback: type=${throwable.safeLogType()}"
                }
                false
            }
            if (!startedInProcess) {
                if (manual) ManualVirtualDisplayGrant.revoke(context)
                return null
            }
        }

        synchronized(lock) {
            val current = mutableSnapshots.value
            if (current.active && current.displayId == displayId) {
                mutableSnapshots.value = current.copy(
                    appName = appName,
                    packageName = packageName,
                    materializingToMain = false,
                    manualSession = manual,
                    ecoMode = false,
                    audioMuted = if (manual) manualAudioMuted else false,
                    landscape = landscape,
                )
            }
        }
        sessionRootAvailable = rootAvailable
        sessionAppContext = appContext
        if (manual) {
            synchronized(lock) {
                lastManualLaunch = ManualLaunch(
                    packageName = packageName,
                    appName = appName,
                    launchIntent = launchIntent,
                    rootAvailable = rootAvailable,
                )
            }
        }
        if (defaultUserControlling) setUserControlling(true)
        return displayId
    }

    /** [Eta-Fork] 会话内切换方向：释放旧会话后按新方向重建，保留手动应用与音频/节能状态。 */
    fun switchManualOrientation(
        context: Context,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
    ): Boolean {
        val snap = synchronized(lock) { mutableSnapshots.value }
        if (!snap.active || !snap.manualSession) return false
        val launch = synchronized(lock) { lastManualLaunch } ?: return false
        val wasEco = snap.ecoMode
        val wasMuted = snap.audioMuted
        val newLandscape = !snap.landscape
        orientationSwitchUntilMs = SystemClock.elapsedRealtime() + 2_000L
        try {
            releaseSession(context.applicationContext, rootAvailable, reason = "orientation_switch")
            val id = launchAppOnVirtualDisplay(
                context = context,
                packageName = launch.packageName,
                appName = launch.appName,
                launchIntent = launch.launchIntent,
                rootAvailable = launch.rootAvailable,
                manual = true,
                defaultUserControlling = false,
                landscape = newLandscape,
            ) ?: return false
            setUserControlling(true)
            if (wasEco) setEcoMode(true)
            val rebuilt = synchronized(lock) { mutableSnapshots.value }
            if (wasMuted && !rebuilt.audioMuted) setManualAudioMuted(true)
            rememberManualOrientation(context, launch.packageName, newLandscape)
            return id > 0
        } finally {
            // 宽限窗口自然过期，避免 collector 晚到把重建误判为会话结束。
        }
    }

    /**
     * 在虚拟屏上打开外部 URI。
     */
    fun openUriOnVirtualDisplay(
        context: Context,
        intent: Intent,
        targetLabel: String,
        packageName: String = "",
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        checkCancellation: () -> Unit = {},
    ): Int? {
        checkCancellation()
        val displayId = ensureVirtualDisplay(context, rootAvailable) ?: return null
        checkCancellation()
        val appContext = context.applicationContext
        val normalizedPackage = packageName.trim()
        if (normalizedPackage.isNotEmpty()) {
            mutePackageAudioFocusIfPossible(appContext, normalizedPackage, rootAvailable)
        }
        val started = runCatching {
            val launch = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            appContext.startActivity(launch, options.toBundle())
            true
        }.getOrDefault(false)

        if (!started && rootAvailable()) {
            checkCancellation()
            val uriString = intent.dataString ?: return null
            val userId = DeviceToolContract.appUserId(appContext)
            val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
            val ok = try {
                exec.execute(
                    "am start --user $userId --display $displayId -a android.intent.action.VIEW -d ${DeviceToolContract.quote(uriString)}",
                    timeoutMillis = 6_000L,
                ).exitCode == 0
            } finally {
                exec.close()
            }
            if (!ok) return null
        } else if (!started) {
            return null
        }

        synchronized(lock) {
            val current = mutableSnapshots.value
            if (current.active && current.displayId == displayId) {
                mutableSnapshots.value = current.copy(
                    appName = targetLabel.ifBlank { current.appName },
                    packageName = normalizedPackage.ifBlank { current.packageName },
                    materializingToMain = false,
                )
            }
        }
        return displayId
    }

    /**
     * 将虚拟屏中正在运行的应用无缝破壁移交到物理主屏（DEFAULT_DISPLAY）。
     * 先触发 UI 层的全屏放大贴合过渡，同时在底层原位迁移 RootTask，迁移落定后再释放虚拟屏。
     */
    fun handoffToMainDisplay(
        context: Context,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
    ): Boolean {
        val snapshot = synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || current.materializingToMain || !CanvasRoutingPolicy.isVirtualDisplay(current.displayId)) {
                return false
            }
            mutableSnapshots.value = current.copy(
                userControlling = false,
                ecoMode = false,
                materializingToMain = true,
            )
            highFrequencyPreview = true
            current
        }

        // [Eta-Fork] 节能态画面冻结，移交前主动抓一帧最新画面用于放大贴合动画。
        refreshLatestFrame()
        val handoffStartedAtMs = SystemClock.elapsedRealtime()
        val appContext = context.applicationContext
        restoreMutedPackages(appContext, rootAvailable)

        val outcome = moveVirtualTaskToMainDisplay(
            context = appContext,
            displayId = snapshot.displayId,
            packageName = snapshot.packageName,
            rootAvailable = rootAvailable,
        )

        if (outcome.moved) {
            AndroidAgentLogger.info(
                "Virtual display handoff succeeded: displayId=${snapshot.displayId} " +
                    "method=${outcome.method} detail=${outcome.detail}",
            )
            val settleDelayMs = if (outcome.method == HANDOFF_METHOD_LAUNCH_FALLBACK) {
                // 兜底 startActivity 为异步任务迁移：无论前面路径耗时多久，都留出落定窗口后再销毁虚拟屏。
                HANDOFF_FALLBACK_SETTLE_MS
            } else {
                // moveRootTaskToDisplay 同步完成，只需补齐 280ms 放大贴合动画的剩余时间。
                val elapsed = SystemClock.elapsedRealtime() - handoffStartedAtMs
                (HANDOFF_ANIMATION_MS - elapsed).coerceAtLeast(0L)
            }
            if (settleDelayMs > 0L) {
                try {
                    Thread.sleep(settleDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } else {
            AndroidAgentLogger.warn(
                "Virtual display handoff failed: displayId=${snapshot.displayId} " +
                    "method=${outcome.method} detail=${outcome.detail}",
            )
        }

        release(appContext, rootAvailable)
        return outcome.moved
    }

    /**
     * 当虚拟屏内部发生跨应用跳转（如从应用 A 跳往应用 B 或拉起授权页）时，同步更新当前虚拟屏承载的包名与应用名。
     */
    fun onTopPackageObserved(
        context: Context,
        observedPackage: String,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
    ) {
        val pkg = observedPackage.trim()
        if (pkg.isBlank() || pkg == "android" || pkg == "com.android.systemui" || pkg == context.packageName) return
        val current = synchronized(lock) { mutableSnapshots.value }
        if (!current.active || current.packageName == pkg) return
        val appContext = context.applicationContext
        val resolvedName = runCatching {
            val pm = appContext.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().trim().takeIf { it.isNotBlank() }
        }.getOrNull() ?: pkg
        mutePackageAudioFocusIfPossible(appContext, pkg, rootAvailable)
        synchronized(lock) {
            val latest = mutableSnapshots.value
            if (latest.active && latest.packageName != pkg) {
                mutableSnapshots.value = latest.copy(
                    packageName = pkg,
                    appName = resolvedName,
                )
            }
        }
    }
    fun captureScreenshotBitmap(waitUpToMs: Long = 450L): Bitmap? {
        val deadline = SystemClock.elapsedRealtime() + waitUpToMs.coerceAtLeast(0L)
        while (true) {
            synchronized(lock) {
                val bmp = latestFullBitmap
                if (bmp != null && !bmp.isRecycled) {
                    return runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                }
                if (sessionState.active == null) return null
            }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            try {
                Thread.sleep(40L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    fun emitTapEffect(x: Int, y: Int, longPress: Boolean = false, durationMs: Int = 600) {
        synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || current.width <= 0 || current.height <= 0) return
            val nx = (x.toFloat() / current.width).coerceIn(0f, 1f)
            val ny = (y.toFloat() / current.height).coerceIn(0f, 1f)
            val effect = VirtualTouchEffect.Tap(
                sequence = touchSequenceGenerator.incrementAndGet(),
                createdAtMs = SystemClock.uptimeMillis(),
                normalizedX = nx,
                normalizedY = ny,
                longPress = longPress,
                durationMs = durationMs.coerceIn(180, 3_000),
            )
            mutableSnapshots.value = current.copy(touchEffect = effect)
        }
    }

    fun emitSwipeEffect(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int = 420,
        isScrollAction: Boolean = false,
    ) {
        synchronized(lock) {
            val current = mutableSnapshots.value
            if (!current.active || current.width <= 0 || current.height <= 0) return
            val effect = VirtualTouchEffect.Swipe(
                sequence = touchSequenceGenerator.incrementAndGet(),
                createdAtMs = SystemClock.uptimeMillis(),
                startX = (x1.toFloat() / current.width).coerceIn(0f, 1f),
                startY = (y1.toFloat() / current.height).coerceIn(0f, 1f),
                endX = (x2.toFloat() / current.width).coerceIn(0f, 1f),
                endY = (y2.toFloat() / current.height).coerceIn(0f, 1f),
                durationMs = durationMs.coerceIn(100, 2_000),
                isScrollAction = isScrollAction,
            )
            mutableSnapshots.value = current.copy(touchEffect = effect)
        }
    }

    /**
     * 用户在画廊视窗画布上直接触摸时，将归一化坐标注入虚拟屏。
     */
    fun dispatchUserTapOnCanvas(
        normalizedX: Float,
        normalizedY: Float,
        longPress: Boolean = false,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
    ) {
        val snapshot = mutableSnapshots.value
        if (!snapshot.active || !CanvasRoutingPolicy.isVirtualDisplay(snapshot.displayId)) return
        val x = (normalizedX.coerceIn(0f, 1f) * (snapshot.width - 1)).roundToInt()
        val y = (normalizedY.coerceIn(0f, 1f) * (snapshot.height - 1)).roundToInt()
        emitTapEffect(x, y, longPress = longPress)
        thread(name = "eta-vd-user-tap", isDaemon = true) {
            val duration = if (longPress) 650L else 55L
            val dispatched = AgentAccessibilityService.current()
                ?.gestureTap(x.toFloat(), y.toFloat(), durationMs = duration, displayId = snapshot.displayId)
                ?.ok == true
            if (!dispatched && (rootAvailable() || ShizukuAccess.isGranted)) {
                val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
                try {
                    val cmd = if (longPress) {
                        "input -d ${snapshot.displayId} swipe $x $y $x $y 650"
                    } else {
                        "input -d ${snapshot.displayId} tap $x $y"
                    }
                    exec.execute(cmd, timeoutMillis = 5_000L)
                } finally {
                    exec.close()
                }
            }
        }
    }

    fun dispatchUserSwipeOnCanvas(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int = 320,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
    ) {
        val snapshot = mutableSnapshots.value
        if (!snapshot.active || !CanvasRoutingPolicy.isVirtualDisplay(snapshot.displayId)) return
        val x1 = (startX.coerceIn(0f, 1f) * (snapshot.width - 1)).roundToInt()
        val y1 = (startY.coerceIn(0f, 1f) * (snapshot.height - 1)).roundToInt()
        val x2 = (endX.coerceIn(0f, 1f) * (snapshot.width - 1)).roundToInt()
        val y2 = (endY.coerceIn(0f, 1f) * (snapshot.height - 1)).roundToInt()
        val safeDuration = durationMs.coerceIn(140, 1_000)
        emitSwipeEffect(x1, y1, x2, y2, safeDuration)
        thread(name = "eta-vd-user-swipe", isDaemon = true) {
            val dispatched = AgentAccessibilityService.current()
                ?.gestureSwipe(
                    x1.toFloat(),
                    y1.toFloat(),
                    x2.toFloat(),
                    y2.toFloat(),
                    durationMs = safeDuration.toLong(),
                    displayId = snapshot.displayId,
                )?.ok == true
            if (!dispatched && (rootAvailable() || ShizukuAccess.isGranted)) {
                val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
                try {
                    exec.execute(
                        "input -d ${snapshot.displayId} swipe $x1 $y1 $x2 $y2 $safeDuration",
                        timeoutMillis = 5_000L,
                    )
                } finally {
                    exec.close()
                }
            }
        }
    }

    fun release(
        context: Context? = null,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        reason: String = "unspecified",
    ) = releaseSession(context, rootAvailable, reason = reason)

    private fun releaseSession(
        context: Context?,
        rootAvailable: () -> Boolean,
        expected: VirtualDisplaySessionState.Token? = null,
        reason: String = "unspecified",
    ) {
        val (resources, trace) = synchronized(lock) {
            if (expected != null && !sessionState.isCurrent(expected)) return
            val active = sessionState.active
            val now = SystemClock.elapsedRealtime()
            val sinceFrameMs = if (lastFrameAtElapsedMs > 0L) now - lastFrameAtElapsedMs else -1L
            val caller = Throwable().stackTrace.firstOrNull { frame ->
                !(frame.className.startsWith("io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController") &&
                    (frame.methodName == "releaseSession" || frame.methodName == "release"))
            }?.let { "${it.className.substringAfterLast('.')}.${it.methodName}" } ?: "unknown"
            val traceLine = "VD_RELEASE_TRACE reason=$reason caller=$caller " +
                "active=${active != null} displayId=${active?.displayId ?: -1} " +
                "grant=${ManualVirtualDisplayGrant.isActive(ModuleConfig.ETA_PACKAGE)} " +
                "sinceFrameMs=$sinceFrameMs"
            sessionState.invalidate()
            highFrequencyPreview = false
            mutableSnapshots.value = VirtualDisplaySnapshot.Inactive
            ManualVirtualDisplayGrant.revoke(context)
            if (context != null && mutedPackages.isNotEmpty()) {
                restoreMutedPackages(context.applicationContext, rootAvailable)
            } else {
                mutedPackages.clear()
            }
            val detached = displayResources
            displayResources = null
            latestFullBitmap?.let { if (!it.isRecycled) it.recycle() }
            latestFullBitmap = null
            lastUiFrameAtElapsedMs = 0L
            lastFrameAtElapsedMs = 0L
            sessionRootAvailable = { RootAccess.isGranted }
            sessionAppContext = null
            manualAudioMuted = false
            detached to traceLine
        }
        AndroidAgentLogger.info(trace)
        if (resources != null) {
            thread(name = "eta-vd-cleanup", isDaemon = true) { resources.close() }
        }
    }

    private fun onFrameAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val now = SystemClock.elapsedRealtime()
            lastFrameAtElapsedMs = now
            val current = mutableSnapshots.value
            if (current.active && current.manualSession && current.ecoMode) {
                // [Eta-Fork] 节能挂机：持续消费 ImageReader 避免阻塞 SurfaceFlinger，
                // 不解码、不更新 UI 预览与 frameSequence；接管/全屏时由
                // refreshLatestFrame() 按需抓取最新一帧。
                return
            }
            val minIntervalMs = if (highFrequencyPreview) 30L else 160L
            val shouldUpdateUi = now - lastUiFrameAtElapsedMs >= minIntervalMs || latestFullBitmap == null

            val bitmap = decodeImageToBitmap(image) ?: return
            var oldBitmap: Bitmap? = null
            synchronized(lock) {
                if (sessionState.active == null || displayResources?.reader !== reader) {
                    bitmap.recycle()
                    return
                }
                oldBitmap = latestFullBitmap
                latestFullBitmap = bitmap
                if (shouldUpdateUi) {
                    lastUiFrameAtElapsedMs = now
                    val previewBitmap = createUiPreviewBitmap(bitmap)
                    val current = mutableSnapshots.value
                    if (current.active) {
                        mutableSnapshots.value = current.copy(
                            frame = previewBitmap.asImageBitmap(),
                            frameSequence = frameSequenceGenerator.incrementAndGet(),
                        )
                    }
                }
            }
            oldBitmap?.let { old ->
                if (!old.isRecycled) old.recycle()
            }
        } catch (_: Throwable) {
            // 单帧解码异常不影响后续帧流
        } finally {
            runCatching { image.close() }
        }
    }

    private fun decodeImageToBitmap(image: Image): Bitmap? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null

        // 优先直接通过 HardwareBuffer 映射，避免不同 ROM Gralloc 行尾 padding 差异导致的 BufferUnderflowException
        runCatching {
            image.hardwareBuffer?.use { hb ->
                val wrapped = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))
                if (wrapped != null) {
                    try {
                        return wrapped.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        if (!wrapped.isRecycled) wrapped.recycle()
                    }
                }
            }
        }

        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        if (paddedWidth < width) return null

        val requiredBytes = paddedWidth * height * 4
        val safeHeight = if (buffer.remaining() >= requiredBytes) {
            height
        } else {
            (buffer.remaining() / (paddedWidth * 4)).coerceAtMost(height)
        }
        if (safeHeight <= 0) return null

        val rawBitmap = Bitmap.createBitmap(paddedWidth, safeHeight, Bitmap.Config.ARGB_8888)
        rawBitmap.copyPixelsFromBuffer(buffer)
        return if (paddedWidth == width && safeHeight == height) {
            rawBitmap
        } else {
            val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, safeHeight)
            rawBitmap.recycle()
            cropped
        }
    }

    private fun createUiPreviewBitmap(source: Bitmap): Bitmap {
        val maxTargetHeight = if (highFrequencyPreview) 1080 else 480
        if (source.height <= maxTargetHeight) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        val ratio = maxTargetHeight.toFloat() / source.height.toFloat()
        val targetW = (source.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = maxTargetHeight
        return source.scale(targetW, targetH)
    }

    @android.annotation.SuppressLint("WrongConstant")
    private fun tryCreateInProcessVirtualDisplay(
        appContext: Context,
        surface: android.view.Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): VirtualDisplay? = runCatching {
        runCatching { HiddenApiBypass.addHiddenApiExemptions("Landroid/hardware/display/") }
        val dm = appContext.getSystemService(DisplayManager::class.java) ?: return@runCatching null
        val config = VirtualDisplayConfig.Builder(
            CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
            width,
            height,
            densityDpi,
        )
            .setSurface(surface)
            .setFlags(CanvasRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS)
            .build()
        dm.createVirtualDisplay(config)
    }.getOrNull()

    private data class HandoffMoveOutcome(
        val moved: Boolean,
        val method: String,
        val detail: String,
    )

    private fun moveVirtualTaskToMainDisplay(
        context: Context,
        displayId: Int,
        packageName: String,
        rootAvailable: () -> Boolean,
    ): HandoffMoveOutcome {
        val diagnostics = mutableListOf<String>()

        // 1. 尝试进程内通过 system_server Hook 放行的 getAllRootTaskInfosOnDisplay + moveRootTaskToDisplay 迁移
        try {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/os/",
                "Landroid/app/ActivityTaskManager",
                "Landroid/app/IActivityTaskManager",
                "Landroid/app/TaskInfo",
            )
        } catch (_: Exception) {
            // 豁免失败不阻断，后续反射调用会返回结构化错误并平滑回退 Root 桥。
        }
        val inProcessResult = VirtualDisplayTaskMover.moveVirtualTaskToMainDisplay(
            atmService = VirtualDisplayTaskMover.resolveActivityTaskManager(),
            virtualDisplayId = displayId,
            expectedPackage = packageName,
            focusAfterMove = false,
        )
        if (inProcessResult.ok) {
            return HandoffMoveOutcome(
                moved = true,
                method = HANDOFF_METHOD_IN_PROCESS,
                detail = "source=${inProcessResult.source} taskId=${inProcessResult.taskId}",
            )
        }
        diagnostics += "in_process=${formatMoveFailure(inProcessResult)}"

        // 2. Root/Shizuku 特权桥调用 moveRootTaskToDisplay
        if (rootAvailable() || ShizukuAccess.isGranted) {
            val apkPath = context.applicationInfo.sourceDir
            val cmd = "CLASSPATH=${DeviceToolContract.quote(apkPath)} app_process /system/bin " +
                "io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayCommandMain"
            val req = JSONObject()
                .put("action", "move_to_main")
                .put("display_id", displayId)
                .put("package_name", packageName)
                .toString() + "\n"
            val supervisor = ShellProcessSupervisor(rootAvailable = rootAvailable)
            val proc = supervisor.startShellProcess("root", cmd, mergeStderr = true)
            if (proc != null) {
                val bridgeResult = try {
                    proc.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    proc.outputStream.flush()
                    proc.outputStream.close()
                    val out = proc.inputStream.bufferedReader().readText()
                    proc.waitFor(4, TimeUnit.SECONDS)
                    VirtualDisplayTaskMover.parseBridgeResult(out)
                        ?: VirtualDisplayTaskMover.MoveResult(ok = false, code = "BRIDGE_NO_RESULT")
                } catch (throwable: Exception) {
                    VirtualDisplayTaskMover.MoveResult(
                        ok = false,
                        code = "BRIDGE_IO_ERROR",
                        errorType = throwable.safeLogType(),
                    )
                } finally {
                    supervisor.beginClosing()
                    val alive = runCatching { proc.isAlive }.getOrDefault(false)
                    if (alive) supervisor.terminateAndReap(proc) else supervisor.reapProcess(proc)
                    supervisor.unregisterProcess(proc)
                }
                if (bridgeResult.ok) {
                    return HandoffMoveOutcome(
                        moved = true,
                        method = HANDOFF_METHOD_ROOT_BRIDGE,
                        detail = "source=${bridgeResult.source} taskId=${bridgeResult.taskId}",
                    )
                }
                diagnostics += "root_bridge=${formatMoveFailure(bridgeResult)}"
            } else {
                diagnostics += "root_bridge=PROCESS_START_FAILED"
            }
        }

        // 3. 兜底：以 SINGLE_TOP + NEW_TASK 在 DEFAULT_DISPLAY 唤起该应用
        if (packageName.isNotBlank()) {
            val fallbackError = runCatching {
                val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    ?: return@runCatching "NO_LAUNCH_INTENT"
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                context.startActivity(intent, options.toBundle())
                null
            }.getOrElse { throwable -> throwable.safeLogType() }
            if (fallbackError == null) {
                return HandoffMoveOutcome(
                    moved = true,
                    method = HANDOFF_METHOD_LAUNCH_FALLBACK,
                    detail = diagnostics.joinToString(";"),
                )
            }
            diagnostics += "fallback=$fallbackError"
        } else {
            diagnostics += "fallback=EMPTY_PACKAGE"
        }
        return HandoffMoveOutcome(
            moved = false,
            method = HANDOFF_METHOD_FAILED,
            detail = diagnostics.joinToString(";"),
        )
    }

    private fun formatMoveFailure(result: VirtualDisplayTaskMover.MoveResult): String =
        if (result.errorType.isNotBlank()) "${result.code}(${result.errorType})" else result.code

    private const val HANDOFF_ANIMATION_MS = 280L
    private const val HANDOFF_FALLBACK_SETTLE_MS = 260L
    private const val HANDOFF_METHOD_IN_PROCESS = "in_process"
    private const val HANDOFF_METHOD_ROOT_BRIDGE = "root_bridge"
    private const val HANDOFF_METHOD_LAUNCH_FALLBACK = "launch_fallback"
    private const val HANDOFF_METHOD_FAILED = "failed"

    /**
     * [Eta-Fork] 只干预进入虚拟屏的包：
     * - 静音态下同时施加 PLAY_AUDIO ignore 与 TAKE_AUDIO_FOCUS ignore；
     * - 有声态下维持原有 TAKE_AUDIO_FOCUS ignore 焦点防护。
     * 改动前的原值记入账本，推前台或结束时只撤销我们自己写下的值。
     */
    private fun mutePackageAudioFocusIfPossible(
        context: Context,
        packageName: String,
        rootAvailable: () -> Boolean,
    ) {
        if (!rootAvailable() || !DeviceToolContract.validPackageName(packageName)) return
        val added = synchronized(lock) { mutedPackages.add(packageName) }
        if (!added) return
        val mutePlayAudio = manualAudioMuted && synchronized(lock) {
            val snap = mutableSnapshots.value
            snap.active && snap.manualSession
        }
        val userId = DeviceToolContract.appUserId(context)
        audioOpsExecutor.execute {
            val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
            try {
                val ledger = ensureAudioOpLedger(exec, userId, packageName)
                if (mutePlayAudio) {
                    writeAppOpsMode(exec, userId, packageName, "PLAY_AUDIO", "ignore")
                    ledger.writtenPlayAudio = "ignore"
                }
                writeAppOpsMode(exec, userId, packageName, "TAKE_AUDIO_FOCUS", "ignore")
                ledger.writtenTakeFocus = "ignore"
            } catch (_: Throwable) {
                // 忽略部分 ROM appops 差异
            } finally {
                exec.close()
            }
        }
    }

    /** [Eta-Fork] 有声节能挂机放行目标应用音频焦点；手动静音态下不调用此方法。 */
    private fun allowPackageAudioFocus(packageName: String) {
        val context = sessionAppContext ?: return
        val rootAvailable = sessionRootAvailable
        if (!rootAvailable() || !DeviceToolContract.validPackageName(packageName)) return
        if (synchronized(lock) { mutableSnapshots.value.audioMuted }) return
        val userId = DeviceToolContract.appUserId(context)
        audioOpsExecutor.execute {
            val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
            try {
                val ledger = ensureAudioOpLedger(exec, userId, packageName)
                writeAppOpsMode(exec, userId, packageName, "TAKE_AUDIO_FOCUS", "allow")
                ledger.writtenTakeFocus = "allow"
            } catch (_: Throwable) {
            } finally {
                exec.close()
            }
        }
    }

    /**
     * [Eta-Fork] 移交主屏或结束会话时撤销我们的 appops 干预，主屏前台软件始终按自己的决策出声。
     * 只在当前模式仍等于我们最后一次写入的值时恢复原值；期间若主屏或用户自行改过则不写。
     */
    private fun restoreMutedPackages(
        context: Context,
        rootAvailable: () -> Boolean,
    ) {
        val toRestore = synchronized(lock) {
            val copy = mutedPackages.toList()
            mutedPackages.clear()
            copy
        }
        if (toRestore.isEmpty() || !rootAvailable()) {
            audioOpsExecutor.execute { audioOpLedger.clear() }
            return
        }
        val userId = DeviceToolContract.appUserId(context.applicationContext)
        audioOpsExecutor.execute {
            val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
            try {
                for (pkg in toRestore) {
                    if (!DeviceToolContract.validPackageName(pkg)) continue
                    val ledger = audioOpLedger[pkg] ?: continue
                    restorePackageAppOps(exec, userId, pkg, ledger, restoreFocus = true, focusEco = false)
                    audioOpLedger.remove(pkg)
                }
            } catch (_: Throwable) {
            } finally {
                exec.close()
            }
        }
    }

    private fun ensureAudioOpLedger(
        exec: BoundedRootCommandExecutor,
        userId: Int,
        packageName: String,
    ): AudioOpOverride = audioOpLedger.getOrPut(packageName) {
        AudioOpOverride(
            originalPlayAudio = readAppOpsMode(exec, userId, packageName, "PLAY_AUDIO") ?: "default",
            originalTakeFocus = readAppOpsMode(exec, userId, packageName, "TAKE_AUDIO_FOCUS") ?: "default",
        )
    }

    private fun readAppOpsMode(
        exec: BoundedRootCommandExecutor,
        userId: Int,
        packageName: String,
        op: String,
    ): String? {
        val stdout = runCatching {
            exec.execute(
                "cmd appops get --user $userId ${DeviceToolContract.quote(packageName)}",
                timeoutMillis = 3_000L,
            ).stdout
        }.getOrNull() ?: return null
        val line = stdout.lineSequence()
            .firstOrNull { it.trimStart().startsWith(op, ignoreCase = true) } ?: return null
        val rest = line.trimStart().substringAfter(op, "").trimStart().removePrefix(":").trim()
        val token = rest.substringBefore(' ').substringBefore('\t').trim().lowercase()
        return token.takeIf { it in setOf("allow", "ignore", "default", "foreground") }
    }

    private fun writeAppOpsMode(
        exec: BoundedRootCommandExecutor,
        userId: Int,
        packageName: String,
        op: String,
        mode: String,
    ) {
        exec.execute(
            "cmd appops set --user $userId ${DeviceToolContract.quote(packageName)} $op $mode",
            timeoutMillis = 3_000L,
        )
    }

    private fun restorePackageAppOps(
        exec: BoundedRootCommandExecutor,
        userId: Int,
        packageName: String,
        ledger: AudioOpOverride,
        restoreFocus: Boolean,
        focusEco: Boolean,
    ) {
        val writtenPlay = ledger.writtenPlayAudio
        if (writtenPlay != null && readAppOpsMode(exec, userId, packageName, "PLAY_AUDIO") == writtenPlay) {
            writeAppOpsMode(exec, userId, packageName, "PLAY_AUDIO", ledger.originalPlayAudio)
            ledger.writtenPlayAudio = null
        }
        if (restoreFocus) {
            val targetFocus = if (focusEco) "allow" else "ignore"
            writeAppOpsMode(exec, userId, packageName, "TAKE_AUDIO_FOCUS", targetFocus)
            ledger.writtenTakeFocus = targetFocus
        }
    }

    private fun resolvePhysicalDisplayMetrics(
        context: Context,
        landscape: Boolean = false,
    ): Triple<Int, Int, Int> {
        val dm = context.resources.displayMetrics
        var width = dm.widthPixels.coerceAtLeast(720)
        var height = dm.heightPixels.coerceAtLeast(1280)
        val density = dm.densityDpi.coerceIn(160, 640)
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val point = Point()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealSize(point)
            if (point.x > 0 && point.y > 0) {
                width = point.x
                height = point.y
            }
        }
        if (landscape) {
            val longSide = maxOf(width, height)
            val shortSide = minOf(width, height)
            width = longSide
            height = shortSide
        }
        return Triple(width, height, density)
    }
}
