package com.agent2api.service.plugin

import android.content.Context
import android.util.Log
import com.agent2api.data.store.GatewayStorage
import dev.agent2api.provider.wasm.PackManifest
import dev.agent2api.provider.wasm.PluginHost
import dev.agent2api.provider.wasm.PluginPackage
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WasmPlugin
import dev.agent2api.provider.wasm.hostContract
import dev.agent2api.provider.wasm.CapabilityState
import dev.agent2api.provider.wasm.capabilityReport
import dev.agent2api.provider.wasm.missingCapabilities
import dev.agent2api.provider.wasm.WireError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 已安装插件包的管理与调用入口。
 *
 * 目录布局：`filesDir/plugins/<packId>/{pack.json,*.wasm,assets/…}`。启动时扫描一次，
 * 安装/删除后刷新 [providers]。
 */
class PluginManager(
    context: Context,
    private val storage: GatewayStorage,
) {

    data class PluginProvider(
        val id: String,
        val label: String,
        val packId: String,
        val packName: String,
        /** 插件清单里的版本号，用于与官方发布比对是否可更新。 */
        val packVersion: String = "",
        val iconFile: File?,
        val defaultEnabled: Boolean,
        /** 插件声明了但安卓宿主未实现的主程序能力；非空时该提供商不可用。 */
        val missingCapabilities: List<String> = emptyList(),
        /** 插件在清单里声明的能力（含已由宿主支持的），供界面判断可用登录方式。 */
        val capabilities: List<String> = emptyList(),
        /** `wasm.json` 里 `managed_login.authorization_origins`，托管登录时回给插件做来源校验。 */
        val managedLoginOrigins: List<String> = emptyList(),
    )

    /** 安装结果摘要（不含 wasm 细节，便于 UI 层直接展示）。 */
    data class InstalledPack(
        val id: String,
        val name: String,
        val version: String,
        val providerCount: Int,
    )

    /**
     * 单项宿主能力的状态，供插件中心的「能力」诊断对话框展示。
     *
     * [state] 取 `supported` / `placeholder` / `missing`：占位能力已经登记在宿主契约里、
     * 插件能安装，但宿主没有对应子系统，运行时调用会失败。
     */
    data class CapabilityInfo(
        val name: String,
        val state: String,
        val label: String,
        val note: String? = null,
    )

    private val root = File(context.applicationContext.filesDir, "plugins")
    private val cacheRoot = File(context.applicationContext.cacheDir, "plugin-downloads")
    private val appContext = context.applicationContext
    /** 插件下载与宿主网络共用的出口客户端（跟随设置页「上游代理」）。 */
    private val client: OkHttpClient get() = PluginEgress.client()

    private val loaded = ConcurrentHashMap<String, Loaded>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val state = PluginStateStore()
    private val router = RouterHost()

    private val _providers = MutableStateFlow<List<PluginProvider>>(emptyList())
    val providers: StateFlow<List<PluginProvider>> = _providers.asStateFlow()

    private class Loaded(val manifest: PackManifest, val plugin: WasmPlugin, val directory: File)

    /** 宿主上下文路由：插件实例只认一个 [PluginHost]，真正的会话按调用线程绑定。 */
    private class RouterHost : PluginHost {
        private val current = ThreadLocal<PluginHost?>()

        fun bind(host: PluginHost?) {
            if (host == null) current.remove() else current.set(host)
        }

        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement {
            val host = current.get() ?: throw PluginCallException(WireError("插件宿主上下文缺失", code = "host_state"))
            return host.dispatch(plugin, method, params)
        }
    }

    suspend fun scan() = withContext(Dispatchers.IO) {
        // 插件子系统在网关未启动时也会联网（市场目录、插件下载），这里按最新设置刷新出口代理。
        runCatching {
            PluginEgress.update(
                com.agent2api.http.UpstreamProxy.parse(
                    storage.setting(com.agent2api.core.GatewaySettingKeys.UPSTREAM_PROXY_URL, ""),
                ),
            )
        }
        root.mkdirs()
        val list = ArrayList<PluginProvider>()
        root.listFiles()?.sortedBy { it.name }?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            if (!File(dir, "pack.json").isFile) return@forEach
            val pkg = runCatching { PluginPackage.readDirectory(dir) }.getOrElse {
                Log.w(TAG, "读取插件包失败：${dir.name}", it)
                return@forEach
            }
            val manifest = pkg.manifest
            val missing = pkg.spec.missingCapabilities()
            manifest.providers.forEach { provider ->
                list += PluginProvider(
                    id = provider.id,
                    label = provider.label,
                    packId = manifest.id,
                    packName = manifest.name,
                    packVersion = manifest.version,
                    iconFile = manifest.iconDir?.let { iconDir -> File(dir, iconDir) },
                    defaultEnabled = provider.defaultEnabled,
                    missingCapabilities = missing,
                    capabilities = pkg.spec.requires,
                    managedLoginOrigins = pkg.spec.managedLoginOrigins,
                )
            }
        }
        _providers.value = list
    }

    fun adapter(providerId: String): WasmProviderAdapter? {
        val provider = _providers.value.firstOrNull { it.id.equals(providerId, ignoreCase = true) } ?: return null
        return WasmProviderAdapter(provider.id, provider.label, this)
    }

    suspend fun install(zip: File): InstalledPack = withContext(Dispatchers.IO) {
        val staging = File(root, "staging-${System.currentTimeMillis()}")
        try {
            val manifest = PluginPackage.extractZip(zip, staging).manifest
            val target = File(root, manifest.id)
            if (target.exists()) target.deleteRecursively()
            if (!staging.renameTo(target)) {
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
            loaded.remove(manifest.id)
            scan()
            manifest.toInstalled()
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    /** 从 URL 下载一个插件 zip 并安装（官方发布包形如 `agent2api-wasm-<id>-<ver>-wasm32-unknown-unknown.zip`）。 */
    suspend fun installFromUrl(url: String): InstalledPack = withContext(Dispatchers.IO) {
        require(url.startsWith("http://") || url.startsWith("https://")) { "插件地址必须是 http(s) URL" }
        cacheRoot.mkdirs()
        val temp = File(cacheRoot, "plugin-${System.currentTimeMillis()}.zip")
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("下载插件失败：HTTP ${response.code}")
                val body = response.body ?: throw IllegalStateException("下载插件失败：响应为空")
                body.byteStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            }
            install(temp)
        } finally {
            temp.delete()
        }
    }

    suspend fun installDirectory(directory: File): InstalledPack = withContext(Dispatchers.IO) {
        val manifest = PluginPackage.readDirectory(directory).manifest
        val target = File(root, manifest.id)
        if (target.canonicalFile != directory.canonicalFile) {
            if (target.exists()) target.deleteRecursively()
            directory.copyRecursively(target, overwrite = true)
        }
        loaded.remove(manifest.id)
        scan()
        manifest.toInstalled()
    }

    suspend fun removePack(packId: String) = withContext(Dispatchers.IO) {
        loaded.entries.filter { it.value.manifest.id == packId }.forEach { (providerId, _) ->
            loaded.remove(providerId)
        }
        File(root, packId).deleteRecursively()
        scan()
        Unit
    }

    /** 调用插件方法；[sink] 非空时接收 `stream.head/chunk`。 */
    suspend fun selfCheck(providerId: String) {
        invoke(providerId, "init", hostContract(), 0L)
    }

    suspend fun invoke(
        providerId: String,
        method: String,
        params: JsonElement,
        accountId: Long,
        sink: PluginStreamSink? = null,
    ): JsonElement {
        val json = params as? JsonObject
        val flow = (json?.get("flow") as? JsonPrimitive)?.content.orEmpty()
        // 与桌面 host 一致：交互描述由宿主登记的快照返回，不再交给插件；提交前先校验字段与验证码。
        if (method == "login.interaction" && flow.isNotEmpty()) {
            return LoginInteractions.snapshot(flow) ?: JsonNull
        }
        if (method == "login.submit" && json != null) loginStep { LoginInteractions.check(flow, json) }
        val capabilities = _providers.value.firstOrNull { it.id.equals(providerId, ignoreCase = true) }
            ?.capabilities?.toSet().orEmpty()
        val plugin = ensureLoaded(providerId)
        val lock = locks.getOrPut(providerId.lowercase()) { Mutex() }
        return lock.withLock {
            val session = WasmPluginSession(
                storage = storage,
                client = client,
                providerId = providerId,
                accountId = accountId,
                account = storage.getAccount(accountId),
                stream = sink,
                context = appContext,
                stateStore = state,
                capabilities = capabilities,
            )
            // 库库导入：`account.normalize` + `source.kind=file_base64` 时先预读 Cookie 库，
            // 插件看不到库文件本身，只通过 `resource.cookie-file.take` 拿到 Cookie 列表。
            var effectiveParams = params
            if (
                method == "account.normalize" &&
                providerId.equals(CookieDatabase.PROVIDER, ignoreCase = true) &&
                CookieDatabase.CAPABILITY in capabilities &&
                (json?.get("source") as? JsonObject)?.let { (it["kind"] as? JsonPrimitive)?.content } == "file_base64"
            ) {
                session.cookieFile = CookieDatabase.prepare(json)
                effectiveParams = stripSourceContent(json)
            }
            router.bind(session)
            try {
                val result = withContext(Dispatchers.IO) { plugin.invoke(method, effectiveParams) }
                if (method in LOGIN_FLOW_METHODS) {
                    val current = if (method == "login.start") {
                        ((result as? JsonObject)?.get("flow") as? JsonPrimitive)?.content.orEmpty().ifEmpty { flow }
                    } else {
                        flow
                    }
                    loginStep { LoginInteractions.remember(current, result, capabilities) }
                    if (method == "login.submit" && json != null) LoginInteractions.accepted(flow, json)
                }
                result
            } finally {
                router.bind(null)
            }
        }
    }

    private inline fun <T> loginStep(block: () -> T): T = try {
        block()
    } catch (error: LoginInteractionException) {
        throw PluginCallException(WireError(error.message ?: "登录步骤无效", code = "invalid"))
    }

    /** 把 `source.content` 摘掉再交给插件：原始库文件只留在宿主的 `session.cookieFile` 里。 */
    private fun stripSourceContent(json: JsonObject): JsonObject {
        val source = json["source"] as? JsonObject ?: return json
        val stripped = JsonObject(source.filterKeys { it != "content" })
        return JsonObject(json.mapValues { (key, value) -> if (key == "source") stripped else value })
    }

    private suspend fun ensureLoaded(providerId: String): WasmPlugin {
        loaded[providerId]?.let { return it.plugin }
        val provider = _providers.value.firstOrNull { it.id.equals(providerId, ignoreCase = true) }
            ?: throw PluginCallException(WireError("未安装该提供商的插件：$providerId", code = "plugin_missing"))
        val directory = File(root, provider.packId)
        val pkg = PluginPackage.readDirectory(directory)
        if (pkg.spec.requires.isNotEmpty() && pkg.spec.missingCapabilities().isNotEmpty()) {
            val unsupported = pkg.spec.missingCapabilities().joinToString("、")
            throw PluginCallException(
                WireError(
                    "插件 $providerId 需要主程序能力 $unsupported，安卓宿主尚未实现，请在桌面端使用该提供商",
                    code = "unsupported_capability",
                ),
            )
        }
        val plugin = withContext(Dispatchers.IO) { WasmPlugin.load(pkg.manifest, pkg.wasmBytes, router) }
        // 与上游一致：装载后立即用宿主契约握手一次，插件据此决定能力是否满足（缺能力会直接报错）。
        val session = WasmPluginSession(
            storage = storage,
            client = client,
            providerId = providerId,
            accountId = 0L,
            account = null,
            stream = null,
            context = appContext,
            stateStore = state,
            capabilities = provider.capabilities?.toSet().orEmpty(),
        )
        router.bind(session)
        try {
            withContext(Dispatchers.IO) { plugin.invoke("init", hostContract()) }
        } finally {
            router.bind(null)
        }
        loaded[providerId] = Loaded(pkg.manifest, plugin, directory)
        return plugin
    }

    private fun PackManifest.toInstalled() = InstalledPack(
        id = id,
        name = name,
        version = version,
        providerCount = providers.size,
    )

    companion object {
        const val TAG = "PluginManager"
        val LOGIN_FLOW_METHODS = setOf("login.start", "login.poll", "login.callback", "login.submit")

        /** 把插件声明的能力列表转成界面可用的状态列表（顺序与声明一致）。 */
        fun capabilityInfo(requires: Collection<String>): List<CapabilityInfo> =
            capabilityReport(requires).map { status ->
                CapabilityInfo(
                    name = status.name,
                    state = when (status.state) {
                        CapabilityState.Supported -> "supported"
                        CapabilityState.Placeholder -> "placeholder"
                        CapabilityState.Missing -> "missing"
                    },
                    label = status.state.label,
                    note = status.note,
                )
            }
    }
}
