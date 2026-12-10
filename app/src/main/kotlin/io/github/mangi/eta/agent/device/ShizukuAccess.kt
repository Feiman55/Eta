package io.github.mangi.eta.agent.device

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

/**
 * [Shizuku] 免 Root 特权通道访问层。
 *
 * 只负责「探测授权 / 申请授权 / 以 shell 身份起进程」，不改变 [RootAccess] 的语义——
 * 后者始终代表「真 root」，供读私有目录、CHROOT 等只有 uid 0 才能做的事使用。
 * 需要「特权 shell（root 或 shizuku 任一）」的地方统一用 [isPrivilegedShellAvailable]。
 *
 * 所有 Shizuku API 调用都收敛在本文件，便于云端构建时按实际 API 版本微调。
 */
internal object ShizukuAccess {
    const val PERMISSION_REQUEST_CODE = 0x5A1A

    data class State(
        val installed: Boolean = false,
        val binderAlive: Boolean = false,
        val granted: Boolean = false,
        val checking: Boolean = true,
    ) {
        val isGranted: Boolean get() = granted
    }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()
    val isGranted: Boolean get() = mutableState.value.isGranted

    private var initialized = false

    /** 监听器回调切回主线程，避免并发改 StateFlow。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 权限申请结果监听器；生命周期跟随本对象（单例）。 */
    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, resultCode ->
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val granted = resultCode == PackageManager.PERMISSION_GRANTED
            mutableState.value = mutableState.value.copy(granted = granted, checking = false)
            AndroidAgentLogger.info("Shizuku permission result granted=$granted")
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        mutableState.value = State(installed = true, binderAlive = false, granted = false, checking = false)
    }

    /** Sticky：注册时若 binder 已存在会立即回调，是启动后拿到 binder 状态的关键。 */
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refresh()
    }

    /** 在 Application.onCreate 调用；注册监听器并首次探测。 */
    fun initialize() {
        if (initialized) return
        initialized = true
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionResultListener, mainHandler)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener, mainHandler)
            Shizuku.addBinderDeadListener(binderDeadListener, mainHandler)
        }.onFailure { t ->
            AndroidAgentLogger.warn("Shizuku listener register failed: ${t.javaClass.simpleName}")
        }
        refresh()
    }

    /** 重新探测授权状态。 */
    fun refresh() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = runCatching {
            alive && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        mutableState.value = State(
            installed = alive || runCatching { Shizuku.getVersion() > 0 }.getOrDefault(false),
            binderAlive = alive,
            granted = granted,
            checking = false,
        )
    }

    /** 申请结果，供 UI 给出明确反馈（避免"点了没反应"）。 */
    enum class RequestOutcome { REQUESTED, ALREADY_GRANTED, BINDER_NOT_READY, UNSUPPORTED, FAILED }

    /** 从 Activity 发起授权请求。 */
    fun requestPermission(): RequestOutcome {
        return try {
            if (Shizuku.isPreV11()) {
                AndroidAgentLogger.warn("Shizuku not supported (pre-v11) on this device")
                return RequestOutcome.UNSUPPORTED
            }
            if (!Shizuku.pingBinder()) {
                // binder 未连接：多半是 Shizuku 应用未运行/未授权启动，或 provider 未生效。
                refresh()
                AndroidAgentLogger.warn("Shizuku binder not ready, cannot request permission")
                return RequestOutcome.BINDER_NOT_READY
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                mutableState.value = mutableState.value.copy(granted = true, checking = false)
                return RequestOutcome.ALREADY_GRANTED
            }
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            RequestOutcome.REQUESTED
        } catch (t: Throwable) {
            AndroidAgentLogger.warn("Shizuku requestPermission failed: ${t.javaClass.simpleName}")
            RequestOutcome.FAILED
        }
    }

    /**
     * 以 shell 身份起进程；参数语义等同 su -c 拉起的独立进程。
     *
     * 技术债（暂不改动，仅记录）：Shizuku 13.1.5 的 newProcess 是 private static
     * （返回 ShizukuRemoteProcess : Process），没有公开 API，因此靠反射调用。
     * 这依赖 Shizuku 内部实现，未来升级 Shizuku 版本可能导致方法签名变化而失效。
     * 更稳的长期方案是改用 Shizuku 官方 UserService 或 rish 通道，但那需要改进程架构。
     *
     * 反射 Method 缓存为 lazy，避免每次建屏重复 Class.forName/getDeclaredMethod。
     */
    private val newProcessMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            Class.forName("rikka.shizuku.Shizuku").getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
        }.onFailure { t ->
            AndroidAgentLogger.warn("Shizuku newProcess method resolve failed: ${t.javaClass.simpleName}")
        }.getOrNull()
    }

    fun newProcess(args: Array<String>, env: Array<String>?, dir: String?): Process? {
        if (!isGranted) return null
        val method = newProcessMethod ?: return null
        return try {
            method.invoke(null, args, env, dir) as? Process
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.cause ?: t
            AndroidAgentLogger.warn("Shizuku newProcess failed: ${cause.javaClass.simpleName}")
            null
        }
    }
    /**
     * 当前是否具备「特权 shell」能力：真 root 或已授权的 Shizuku。
     * 供虚拟屏后端、input 注入回退等只需要 shell 身份的地方使用。
     */
    fun isPrivilegedShellAvailable(): Boolean = RootAccess.isGranted || isGranted
}
