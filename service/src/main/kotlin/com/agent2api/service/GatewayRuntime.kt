package com.agent2api.service

import android.content.Context
import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.data.secret.KeystoreSecretBox
import com.agent2api.data.store.AppDatabase
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.DefaultGatewayAuthenticator
import com.agent2api.http.GatewayDeps
import com.agent2api.http.GatewayServer
import com.agent2api.http.ServerConfig
import com.agent2api.http.UpstreamProxy
import com.agent2api.http.defaultUpstreamHttp
import com.agent2api.service.plugin.PluginManager
import com.agent2api.service.plugin.PluginEgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 网关运行态（进程内共享：FGS 与 Compose 界面同进程）。 */
object GatewayStatus {
    data class State(
        val running: Boolean = false,
        val host: String = ServerConfig.LOOPBACK_HOST,
        val port: Int = 0,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    internal fun markStarting(host: String, port: Int) {
        _state.value = State(running = false, host = host, port = port, error = null)
    }

    internal fun markRunning(host: String, port: Int) {
        _state.value = State(running = true, host = host, port = port, error = null)
    }

    internal fun markStopped() {
        _state.value = _state.value.copy(running = false, port = 0)
    }

    internal fun markFailed(message: String) {
        _state.value = _state.value.copy(running = false, error = message)
    }
}

/**
 * 进程内单例：装配 Room / Keystore / Provider 注册表 / 网关服务端。
 *
 * 只有 [start] 与 [stop] 由 FGS 调用；界面侧通过 [GatewayStatus] 观察状态。
 */
object GatewayRuntime {

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var storageInstance: GatewayStorage? = null

    @Volatile
    private var pluginManager: PluginManager? = null

    private var server: GatewayServer? = null
    private val mutex = Mutex()

    /** 进程内后台任务（云端统计上报循环）；[stop] 时取消。 */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var reporter: UsageReporter? = null

    fun install(context: Context) {
        appContext = context.applicationContext
    }

    fun storage(): GatewayStorage {
        storageInstance?.let { return it }
        synchronized(this) {
            storageInstance?.let { return it }
            val context = appContext ?: throw IllegalStateException("GatewayRuntime.install() 尚未调用")
            val created = GatewayStorage(
                db = AppDatabase.create(context),
                secrets = KeystoreSecretBox(),
            )
            storageInstance = created
            return created
        }
    }

    /** 已安装提供商插件（WASM）的管理器；首次访问时创建并扫描 `filesDir/plugins`。 */
    fun plugins(): PluginManager {
        pluginManager?.let { return it }
        synchronized(this) {
            pluginManager?.let { return it }
            val context = appContext ?: throw IllegalStateException("GatewayRuntime.install() 尚未调用")
            val created = PluginManager(context, storage())
            pluginManager = created
            return created
        }
    }

    /** 启动网关，返回实际监听端口；重复调用是幂等的。 */
    suspend fun start(config: ServerConfig, envKeys: Set<String> = emptySet()): Int = mutex.withLock {
        server?.let { return@withLock GatewayStatus.state.value.port }
        GatewayStatus.markStarting(config.host, config.port)

        val storage = storage()
        storage.refresh()
        val plugins = plugins()
        runCatching { plugins.scan() }

        val proxyText = storage.setting(GatewaySettingKeys.UPSTREAM_PROXY_URL, "")
        val proxy = runCatching { UpstreamProxy.parse(proxyText) }
            .getOrElse { error ->
                GatewayStatus.markFailed(error.message ?: "上游代理配置无效")
                throw IllegalStateException(error.message ?: "上游代理配置无效", error)
            }
        PluginEgress.update(proxy)
        val http = defaultUpstreamHttp(proxy)
        val deps = GatewayDeps(
            catalogProvider = storage,
            providers = ConfigProviderRegistry(storage, http, plugins),
            accounts = storage,
            configs = storage,
            stats = storage,
            cooldowns = InMemoryCooldownStore(),
            authenticator = DefaultGatewayAuthenticator(storage, envKeys = envKeys),
            imageTranscoder = AndroidImageTranscoder(),
        )

        val created = GatewayServer(deps, config)
        try {
            val boundPort = created.start()
            server = created
            reporter = UsageReporter(storage, http)
            startReportLoop()
            GatewayStatus.markRunning(config.host, boundPort)
            return@withLock boundPort
        } catch (error: Exception) {
            runCatching { created.close() }
            GatewayStatus.markFailed(error.message ?: error.javaClass.simpleName)
            throw error
        }
    }

    suspend fun stop() = mutex.withLock {
        workScope.coroutineContext.cancelChildren()
        reporter = null
        val running = server ?: run {
            GatewayStatus.markStopped()
            return@withLock
        }
        server = null
        runCatching { running.close() }
        GatewayStatus.markStopped()
    }

    fun isRunning(): Boolean = server != null

    /** 界面上「立即上报」按钮触发一次云端统计上报。 */
    suspend fun reportUsageNow(): UsageReporter.Outcome =
        reporter?.reportNow() ?: UsageReporter.Outcome(false, 0, "网关未启动")

    private fun startReportLoop() {
        workScope.launch {
            while (isActive) {
                val minutes = storage().setting(GatewaySettingKeys.CLOUD_REPORT_INTERVAL_MINUTES, "")
                    .toIntOrNull()?.coerceAtLeast(MIN_REPORT_INTERVAL_MINUTES)
                    ?: UsageReporter.DEFAULT_INTERVAL_MINUTES
                delay(minutes * 60_000L)
                runCatching { reporter?.reportNow() }
            }
        }
    }

    private const val MIN_REPORT_INTERVAL_MINUTES = 1
}
