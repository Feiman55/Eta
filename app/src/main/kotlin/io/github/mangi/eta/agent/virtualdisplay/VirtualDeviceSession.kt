package io.github.mangi.eta.agent.virtualdisplay

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.content.Context
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.os.IBinder
import android.view.Surface
import java.util.concurrent.Executor

/**
 * VirtualDeviceManager 独立电源组虚拟设备。
 *
 * Android 17（separate_timeouts）下，DisplayManager.createVirtualDisplay 即使带
 * FLAG_OWN_DISPLAY_GROUP 也会被并入默认电源组，随主屏黑屏被拆 Surface。
 * 通过 VirtualDeviceManager 创建的 VirtualDevice 拥有独立 display/power group，
 * 可在主屏熄灭或锁屏时继续运行其上的窗口。
 *
 * 实现参考 thtbee/nectarlink 的 VirtualDevice.kt（GPL-3.0-or-later，
 * 源自 rus152/Scrcpy-Launcher 的 vdm-display.patch）。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal class VirtualDeviceSession private constructor(private val device: Any) {

    fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
    ): VirtualDisplay {
        val config = VirtualDisplayConfig.Builder(name, width, height, dpi)
            .setFlags(flags)
            .setSurface(surface)
            .build()
        val method = device.javaClass.getMethod(
            "createVirtualDisplay",
            VirtualDisplayConfig::class.java,
            Executor::class.java,
            VirtualDisplay.Callback::class.java,
        )
        return method.invoke(device, config, null, null) as VirtualDisplay
    }

    fun close() {
        runCatching { device.javaClass.getMethod("close").invoke(device) }
        forgetAssociation()
    }

    companion object {
        private const val SHELL = "com.android.shell"
        private const val APP_STREAMING = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
        /** 与 NectarLink 一致的本地管理地址；本机实测该地址可建立 shell 的 app-streaming 关联。 */
        private const val ADDRESS = "02:00:00:4e:4c:01"
        /** VirtualDeviceParams.LOCK_STATE_ALWAYS_UNLOCKED */
        private const val LOCK_STATE_ALWAYS_UNLOCKED = 1
        private const val ASSOCIATION_POLLS = 20
        private const val ASSOCIATION_POLL_MS = 100L

        fun create(): VirtualDeviceSession? = runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
            val association = association() ?: return null
            val managerType = Class.forName("android.companion.virtual.VirtualDeviceManager")
            val serviceType = Class.forName("android.companion.virtual.IVirtualDeviceManager")
            val manager = managerType.getConstructor(serviceType, Context::class.java)
                .newInstance(service("virtualdevice", serviceType), FakeContext.get())
            val paramsType = Class.forName("android.companion.virtual.VirtualDeviceParams")
            val builderType = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder")
            val builder = builderType.getConstructor().newInstance()
            builderType.getMethod("setName", String::class.java).invoke(builder, "EtaVdm")
            builderType.getMethod("setLockState", Int::class.javaPrimitiveType)
                .invoke(builder, LOCK_STATE_ALWAYS_UNLOCKED)
            val params = builderType.getMethod("build").invoke(builder)
            val device = managerType.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsType)
                .invoke(manager, association, params) ?: return null
            VirtualDeviceSession(device)
        }.onFailure {
            System.err.println("VirtualDeviceSession create failed: ${it.javaClass.simpleName} ${it.message}")
        }.getOrNull()

        private fun association(): Int? = runCatching {
            // 本机 ColorOS 实测：positional 形式有效（与 NectarLink 一致）；
            // --mac-address/-id 形式会误报 MAC 格式错误。
            runCatching {
                val process = Runtime.getRuntime().exec(
                    arrayOf("cmd", "companiondevice", "associate", "0", SHELL, ADDRESS, APP_STREAMING),
                )
                val said = process.inputStream.bufferedReader().readText() +
                    process.errorStream.bufferedReader().readText()
                process.waitFor()
                if (findAssociation() == null) {
                    System.err.println("companiondevice associate said: ${said.trim()}")
                }
            }
            repeat(ASSOCIATION_POLLS) {
                findAssociation()?.let { return@runCatching it }
                Thread.sleep(ASSOCIATION_POLL_MS)
            }
            // 兼容仅接受 --mac-address 形式的 ROM
            runCatching {
                val process = Runtime.getRuntime().exec(
                    arrayOf(
                        "cmd", "companiondevice", "associate", "0", SHELL,
                        "--mac-address", ADDRESS, "--profile", APP_STREAMING,
                    ),
                )
                process.inputStream.bufferedReader().readText() +
                    process.errorStream.bufferedReader().readText()
                process.waitFor()
            }
            repeat(ASSOCIATION_POLLS) {
                findAssociation()?.let { return@runCatching it }
                Thread.sleep(ASSOCIATION_POLL_MS)
            }
            null
        }.onFailure {
            System.err.println("VirtualDeviceSession association failed: ${it.javaClass.simpleName}")
        }.getOrNull()

        private fun findAssociation(): Int? = runCatching {
            val serviceType = Class.forName("android.companion.ICompanionDeviceManager")
            val cdm = CompanionDeviceManager::class.java.getConstructor(serviceType, Context::class.java)
                .newInstance(service("companiondevice", serviceType), FakeContext.get())
            val getter = listOf("getMyAssociations", "myAssociations", "getAssociations")
                .mapNotNull { name -> runCatching { CompanionDeviceManager::class.java.getMethod(name) }.getOrNull() }
                .firstOrNull() ?: return null
            @Suppress("UNCHECKED_CAST")
            val list = getter.invoke(cdm) as? List<Any> ?: return null
            // 专属 MAC 即足以标识本会话关联；profile 在不同 ROM 上可能是 int 或字符串，不做强匹配。
            list.firstOrNull { item ->
                val mac = runCatching {
                    item.javaClass.getMethod("getDeviceMacAddress").invoke(item)?.toString()
                }.getOrNull()
                mac.equals(ADDRESS, ignoreCase = true)
            }?.let { item ->
                val idMethod = listOf("getId", "getID").mapNotNull { name ->
                    runCatching { item.javaClass.getMethod(name) }.getOrNull()
                }.firstOrNull() ?: return null
                runCatching { idMethod.invoke(item) as? Int }.getOrNull()
            }
        }.onFailure {
            System.err.println("VirtualDeviceSession findAssociation failed: ${it.javaClass.simpleName}")
        }.getOrNull()

        private fun forgetAssociation() {
            runCatching {
                Runtime.getRuntime().exec(
                    arrayOf("cmd", "companiondevice", "disassociate", "0", SHELL, ADDRESS),
                ).waitFor()
            }
        }

        private fun service(name: String, type: Class<*>): Any {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, name) as IBinder
            return Class.forName("${type.name}\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)!!
        }
    }
}
