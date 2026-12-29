package io.github.mangi.eta.core

import io.github.libxposed.api.XposedModule

/** 注入侧常驻日志同样全量静默，仅保留作用域接口。 */
internal class ModuleLogger private constructor(
    private val scope: String?,
) : AgentLogger {

    @Suppress("UNUSED_PARAMETER")
    constructor(module: XposedModule) : this(null)

    fun scoped(childScope: String): ModuleLogger {
        require(childScope.isNotBlank()) { "日志作用域不能为空" }
        val combinedScope = scope?.let { "$it/$childScope" } ?: childScope
        return ModuleLogger(combinedScope)
    }

    override fun debug(message: () -> String) = Unit
    override fun info(message: String) = Unit
    override fun warn(message: String) = Unit
    override fun error(message: String, throwable: Throwable?) = Unit

    fun warnThrottled(
        key: String,
        windowMs: Long = ModuleConfig.HOT_PATH_LOG_WINDOW_MS,
        message: () -> String,
    ) = Unit

    fun errorThrottled(
        key: String,
        throwable: Throwable? = null,
        windowMs: Long = ModuleConfig.HOT_PATH_LOG_WINDOW_MS,
        message: () -> String,
    ) = Unit
}
