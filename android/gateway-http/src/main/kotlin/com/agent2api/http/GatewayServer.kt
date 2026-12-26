package com.agent2api.http

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer

/**
 * 网关服务生命周期的薄封装。
 *
 * Android 侧（前台 Service / WorkManager）只依赖这几个方法：`start()` 返回实际端口、
 * `close()` 优雅停机；测试用 [module] 挂到 `testApplication`，不真的开端口。
 */
class GatewayServer(
    private val deps: GatewayDeps,
    private val config: ServerConfig = ServerConfig(),
) : AutoCloseable {

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    /** 实际监听端口（`config.port = 0` 时由系统分配）。 */
    @Volatile
    var port: Int = config.port
        private set

    val isRunning: Boolean get() = server != null

    /** 启动并立即返回实际端口（不阻塞调用线程）。 */
    suspend fun start(): Int {
        check(server == null) { "网关服务已经启动" }
        val created = embeddedServer(CIO, host = config.host, port = config.port) {
            gatewayModule(deps, config)
        }
        created.start(wait = false)
        server = created
        port = created.engine.resolvedConnectors().firstOrNull()?.port ?: config.port
        return port
    }

    override fun close() {
        val running = server ?: return
        server = null
        running.stop(gracePeriodMillis = 0, timeoutMillis = 5_000)
    }

    companion object {
        /** 供 `testApplication { application { ... } }` 直接挂载的模块。 */
        fun module(deps: GatewayDeps, config: ServerConfig = ServerConfig()): Application.() -> Unit =
            { gatewayModule(deps, config) }
    }
}
