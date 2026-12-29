package io.github.mangi.eta.core

internal interface AgentLogger {
    /**
     * 常驻运行日志已全量静默，仅保留接口签名避免改动所有调用点。
     * 后期排查新功能时请使用 AndroidAgentLogger.test(...) 临时加节点日志。
     */
    fun debug(message: () -> String)

    fun info(message: String)
    fun warn(message: String)
    fun error(message: String, throwable: Throwable? = null)
}

internal object AndroidAgentLogger : AgentLogger {
    private val logThrottle = LogThrottle()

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

    /** 按需调试通道：仅此类日志进入诊断包，排查完删除对应调用点即可恢复静默。 */
    fun test(message: String) {
        CrashLogStore.recordBreadcrumb("TEST", "[TEST] $message")
    }

    fun testThrottled(
        key: String,
        windowMs: Long = ModuleConfig.HOT_PATH_LOG_WINDOW_MS,
        message: () -> String,
    ) {
        if (logThrottle.shouldLog("test:$key", windowMs)) test(message())
    }
}
