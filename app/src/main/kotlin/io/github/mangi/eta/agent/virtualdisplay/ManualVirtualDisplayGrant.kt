package io.github.mangi.eta.agent.virtualdisplay

import android.content.Context
import java.io.File

/**
 * [Eta-Fork] 手动「自定义指令集」虚拟屏的临时放行标记。
 *
 * 与「后台虚拟屏执行」总开关解耦：仅当手动会话活跃时，系统 Hook 才为
 * Eta 自身放行受信任标志、IME 隔离与全屏移交；虚拟屏释放后立即清除标记，
 * 总开关继续只约束大模型自动建屏。
 */
internal object ManualVirtualDisplayGrant {
    private const val FILE_NAME = "eta_manual_vd_active.txt"

    @Volatile
    private var appContext: Context? = null

    fun grant(context: Context) {
        appContext = context.applicationContext
        val dir = appContext?.getExternalFilesDir(null) ?: return
        runCatching { File(dir, FILE_NAME).writeText(System.currentTimeMillis().toString()) }
    }

    fun revoke(context: Context? = null) {
        val dir = (context?.applicationContext ?: appContext)?.getExternalFilesDir(null) ?: return
        runCatching { File(dir, FILE_NAME).delete() }
    }

    /** 供 system_server Hook 侧跨进程读取；只认 Eta 自身的外部 files 目录。 */
    fun isActive(packageName: String): Boolean = runCatching {
        File("/storage/emulated/0/Android/data/$packageName/files/$FILE_NAME").exists()
    }.getOrDefault(false)
}
