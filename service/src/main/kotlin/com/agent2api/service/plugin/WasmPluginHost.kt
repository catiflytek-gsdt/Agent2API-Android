package com.agent2api.service.plugin

import android.util.Log
import com.agent2api.core.AccountRecord
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.OkHttpUpstreamHttp
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.PluginHost
import dev.agent2api.provider.wasm.WasmPlugin
import dev.agent2api.provider.wasm.WireError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 插件流式数据的接收端（`stream.head` / `stream.chunk`）。 */
interface PluginStreamSink {
    fun onHead(status: Int, headers: Map<String, String>)

    fun onBytes(bytes: ByteArray)
}

/**
 * 一次插件调用的宿主环境：把插件发起的 `http.*` / `store.*` / `settings.*` 等请求
 * 落到 Android 侧的 OkHttp 与本地设置库。
 *
 * 生命周期与一次 `chat` 调用绑定；宿主方法都是同步的（插件在自己的栈上等待回应）。
 */
class WasmPluginSession(
    private val storage: GatewayStorage,
    private val client: OkHttpClient,
    private val providerId: String,
    private val accountId: Long,
    private val account: AccountRecord?,
    private val stream: PluginStreamSink?,
    private val context: android.content.Context? = null,
    private val stateStore: PluginStateStore = PluginStateStore(),
    private val capabilities: Set<String> = emptySet(),
) : PluginHost {

    private data class OpenResponse(val response: Response)

    private val responses = ConcurrentHashMap<String, OpenResponse>()
    private val sessions = ConcurrentHashMap<String, Pair<JsonElement, Long>>()
    private val locks = ConcurrentHashMap<String, Boolean>()
    private val ids = AtomicLong()
    private val blobs = HashMap<String, Blob>()
    private var blobBytes = 0L
    private val protocolConverters = WasmProtocolConverters()
    private val verificationLeases = WasmVerificationLeases()

    /** `account.normalize` 预读的库库客户端 Cookie 库；`resource.cookie-file.take` 取过一次即作废。 */
    var cookieFile: ByteArray? = null

    /** 单次调用内的二进制资源（请求体、图片下载的宿主侧缓冲），与上游 `resources.rs` 语义对齐。 */
    private class Blob(val mime: String) {
        val out = java.io.ByteArrayOutputStream()
        var sealed = false
    }

    override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement {
        val p = params as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "clock.now" -> JsonPrimitive(System.currentTimeMillis())
            "clock.sleep" -> {
                Thread.sleep((p.long("milliseconds") ?: 0L).coerceIn(0L, 30_000L))
                JsonNull
            }
            "log" -> {
                val level = p.string("level") ?: "info"
                val message = p.string("message").orEmpty()
                if (level == "error" || level == "warn") Log.w(TAG, "[$providerId] $message") else Log.i(TAG, "[$providerId] $message")
                JsonNull
            }
            "notify" -> JsonNull
            "account.get" -> accountJson()
            "store.get" -> readStore(p.string("account") ?: accountId.toString())
            "store.list" -> buildJsonArray { add(readStore(accountId.toString())) }
            "store.update" -> {
                writeStore(p.string("account") ?: accountId.toString(), p["secret"] ?: JsonNull)
                JsonNull
            }
            "store.mark_limited" -> JsonNull
            "store.ledger_get" -> readLedger(p.string("kind") ?: "default")
            "store.ledger_put" -> {
                writeLedger(p.string("kind") ?: "default", p["value"] ?: JsonNull)
                JsonNull
            }
            // 桌面 3.6.11 `plugin_host/wasm/services.rs` 的现役方法名（与旧版 store.* 并存）：
            // 插件自续期走 `account.update`（期望值 CAS 写回），台账读写走 `ledger.*`。
            "ledger.get" -> readLedger(ledgerKindOrThrow(p))
            "ledger.put" -> {
                val kind = ledgerKindOrThrow(p)
                val value = p["value"] ?: JsonNull
                if (value.toString().length > 64 * 1024) {
                    throw PluginCallException(WireError("插件台账超过大小限制"))
                }
                writeLedger(kind, value)
                JsonNull
            }
            "account.update" -> updateAccount(p)
            "random.bytes" -> JsonPrimitive(randomBytesOrThrow(p))
            "settings.get" -> {
                val key = settingsKeyOrThrow(p)
                JsonPrimitive(setting(settingsKey(key)) ?: "")
            }
            "settings.set" -> {
                putSetting(settingsKey(settingsKeyOrThrow(p)), (p["value"] ?: JsonNull).toString())
                JsonNull
            }
            "catalog.get" ->
                setting("plugin.catalog.$providerId")?.let { runCatching { com.agent2api.core.GatewayJson.parseToJsonElement(it) }.getOrNull() } ?: JsonNull
            "catalog.set" -> {
                putSetting("plugin.catalog.$providerId", (p["value"] ?: JsonNull).toString())
                JsonNull
            }
            "lock.acquire" -> {
                val id = "lock-${ids.incrementAndGet()}"
                locks[id] = true
                JsonPrimitive(id)
            }
            "lock.release" -> {
                locks.remove(p.string("id").orEmpty())
                JsonNull
            }
            "session.get" -> sessions[sessionIdOrThrow(p)]?.let { (value, expireAt) ->
                if (expireAt < System.currentTimeMillis()) null else value
            } ?: JsonNull
            "session.put" -> {
                val id = sessionIdOrThrow(p)
                val value = p["value"] ?: JsonNull
                if (WasmHostAbi.sessionValueTooLarge(value)) {
                    throw PluginCallException(WireError("插件临时会话超过限额"))
                }
                val ttl = WasmHostAbi.sessionTtl(p.long("ttl_ms"))
                sessions[id] = value to System.currentTimeMillis() + ttl
                JsonNull
            }
            "session.remove" -> {
                sessions.remove(sessionIdOrThrow(p))
                JsonNull
            }
            // 与桌面端 state.rs 对齐：登录流程用它在 start 与 poll 之间传递快照。
            "state.get" -> stateStore.get(stateNamespace(p), stateKey(p), p.long("schema") ?: stateKeyError())
            "state.compare_exchange" -> stateStore.compareExchange(
                namespace = stateNamespace(p),
                key = stateKey(p),
                schema = p.long("schema") ?: stateKeyError(),
                expected = p.long("revision") ?: throw IllegalStateException("状态写入必须携带读取版本"),
                value = p["value"] ?: JsonNull,
                ttlMs = p.long("ttl_ms") ?: 900_000L,
            )
            "request.context" -> buildJsonObject { put("client_stream", true) }
            "runtime.platform" -> JsonPrimitive("other")
            "runtime.architecture" -> JsonPrimitive(hostArchitecture())
            "runtime.client_fingerprint" -> JsonPrimitive(clientFingerprint())
            "resource.create" -> {
                val mime = p.string("mime") ?: ""
                if (blobs.size >= MAX_RESOURCES || mime !in ALLOWED_MIME) {
                    throw PluginCallException(WireError("资源数量或类型无效", code = "plugin_resource_limit"))
                }
                val id = "blob_" + java.util.UUID.randomUUID().toString().replace("-", "")
                blobs[id] = Blob(mime)
                buildJsonObject { put("id", id) }
            }
            "resource.append" -> {
                val blob = blobs[p.string("id") ?: ""]
                    ?: throw PluginCallException(WireError("资源不属于当前调用", code = "plugin_resource_limit"))
                if (blob.sealed) throw PluginCallException(WireError("资源已封存", code = "plugin_resource_limit"))
                val bytes = decodeBase64(p.string("data").orEmpty())
                if (bytes.size > 96 * 1024) throw PluginCallException(WireError("资源分片过大", code = "plugin_resource_limit"))
                if (blobBytes + bytes.size > MAX_RESOURCE_BYTES) {
                    throw PluginCallException(WireError("单次调用资源总量超过 128 MiB", code = "plugin_resource_limit"))
                }
                blob.out.write(bytes)
                blobBytes += bytes.size
                buildJsonObject { put("size", blob.out.size()) }
            }
            "resource.seal" -> {
                val id = p.string("id") ?: ""
                val blob = blobs[id] ?: throw PluginCallException(WireError("资源不属于当前调用", code = "plugin_resource_limit"))
                if (blob.out.size() == 0) throw PluginCallException(WireError("不能封存空资源", code = "plugin_resource_limit"))
                blob.sealed = true
                buildJsonObject {
                    put("id", id)
                    put("size", blob.out.size())
                    put("mime", blob.mime)
                }
            }
            "resource.read" -> {
                val id = p.string("id") ?: ""
                val blob = blobs[id] ?: throw PluginCallException(WireError("资源不属于当前调用", code = "plugin_resource_limit"))
                val bytes = blob.out.toByteArray()
                val offset = p.int("offset") ?: 0
                val length = p.int("length") ?: (64 * 1024)
                if (offset > bytes.size || length <= 0 || length > 64 * 1024) {
                    throw PluginCallException(WireError("资源读取范围无效", code = "plugin_resource_limit"))
                }
                val end = minOf(offset + length, bytes.size)
                buildJsonObject {
                    put("data", Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)))
                    put("done", end == bytes.size)
                    put("size", bytes.size)
                }
            }
            "resource.remove" -> {
                blobs.remove(p.string("id") ?: "")?.let { blobBytes -= it.out.size() }
                JsonNull
            }
            "resource.fetch_public" -> {
                val url = p.string("url") ?: throw PluginCallException(WireError("公共图片下载只接受 url 参数", code = "bad_params"))
                if (!url.startsWith("https://")) throw PluginCallException(WireError("公共下载只接受 https 地址", code = "bad_params"))
                fetchPublic(url)
            }
            // 库库客户端 Cookie 库的一次性交接（桌面端 cookie_file.rs / kuku.rs 的对等实现）。
            "resource.cookie-file.take" -> {
                if (CookieDatabase.CAPABILITY !in capabilities) {
                    throw PluginCallException(WireError("插件未声明 ${CookieDatabase.CAPABILITY}", code = "unsupported_capability"))
                }
                if (!providerId.equals(CookieDatabase.PROVIDER, ignoreCase = true)) {
                    throw PluginCallException(WireError("Cookie 数据库导入只支持库库（kuku）", code = "forbidden"))
                }
                if (p.isNotEmpty()) throw PluginCallException(WireError("Cookie 数据库交接不接受参数", code = "invalid"))
                val raw = cookieFile
                    ?: throw PluginCallException(WireError("本次没有用户选定的 Cookie 数据库，或材料已经使用", code = "desktop_credentials_unavailable"))
                cookieFile = null
                CookieDatabase.parse(raw, context)
            }
            "stream.head" -> {
                stream?.onHead(p.int("status") ?: 200, headerMap(p["headers"]))
                JsonNull
            }
            "stream.chunk" -> {
                val bytes = decodeBase64(p.string("data").orEmpty())
                stream?.onBytes(bytes)
                JsonNull
            }
            "http.open" -> {
                val body = p.string("resource")?.let { rawBlob(it) } ?: p.string("body")?.let(::decodeBase64)
                open(p.string("method") ?: "GET", p.string("url").orEmpty(), p["headers"], body, timeout(p))
            }
            "http.open_account" -> {
                val base = accountBaseUrl()
                    ?: throw PluginCallException(WireError("该账号缺少服务地址，无法发起账号级请求", code = "unsupported"))
                val body = p.string("resource")?.let { rawBlob(it) } ?: p.string("body")?.let(::decodeBase64)
                open(p.string("method") ?: "GET", base.trimEnd('/') + p.string("path").orEmpty(), p["headers"], body, timeout(p))
            }
            "http.read" -> readBody(p.string("id").orEmpty())
            "http.close" -> {
                closeBody(p.string("id").orEmpty())
                JsonNull
            }
            "native.call" -> throw PluginCallException(
                WireError(
                    "安卓端没有桌面客户端的本机辅助流程：${p.string("helper").orEmpty()}，" +
                        "请在登录对话框改用令牌/网页登录，或用账号页的 OpenAI 兼容配置接入",
                    code = "native_helper_unavailable",
                ),
            )
            "desktop.credentials.read" -> throw PluginCallException(
                WireError(
                    "安卓端无法读取桌面客户端的本机登录态，请粘贴令牌或改用网页登录",
                    code = "native_helper_unavailable",
                ),
            )
            "desktop.launch.context", "desktop.launch.read" -> throw PluginCallException(
                WireError("安卓端不支持拉起桌面客户端，请改用令牌或网页登录", code = "native_helper_unavailable"),
            )
            "login.context" -> PluginLoginHost.context(providerId)
            "login.input.take" -> PluginLoginHost.takeInput(providerId)
            "login.loopback.open" -> {
                val lease = PluginLoginHost.openLoopback(
                    provider = providerId,
                    profile = p.string("profile").orEmpty(),
                    expected = p.string("expected").orEmpty(),
                    choice = p.string("choice"),
                )
                PluginLoginHost.leaseResponse(lease)
            }
            "login.loopback.close" -> buildJsonObject {
                put("closed", PluginLoginHost.closeLoopback(p.string("leaseId").orEmpty()))
            }
            "login.loopback.kiro.advance" -> {
                val lease = PluginLoginHost.advanceKiro(
                    provider = providerId,
                    leaseId = p.string("leaseId").orEmpty(),
                    expected = p.string("expected").orEmpty(),
                )
                PluginLoginHost.leaseResponse(lease)
            }
            "login.kiro.exchange" -> {
                val body = (p["body"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (body.isEmpty()) throw PluginCallException(WireError("兑换正文为空", code = "invalid"))
                val lease = PluginLoginHost.arrivedLease(providerId)
                    ?: throw PluginCallException(WireError("尚未收到本机回调", code = "conflict", status = 409))
                val proof = PluginLoginHost.evidence(lease)
                val prepared = KiroLogin.prepare(body, proof, lease.expiresAt)
                runBlocking {
                    KiroLogin.exchange(OkHttpUpstreamHttp(client), prepared)
                }
            }
            "login.step.publish" -> {
                PluginLoginHost.publishStep(providerId, p)
                JsonNull
            }
            // credential.kiro-external-refresh.v1：外部 IdP 账号续期由宿主代跑（与桌面端一致）。
            "credential.kiro.external.refresh" -> externalRefresh(p)
            // login.codearts.v1：华为云授权码由宿主回调采集与兑换（与桌面端一致）。
            "codearts.login.start" -> codeArtsLogin {
                requireCodeArts()
                CodeArtsLogin.start(p)
            }
            "codearts.login.poll" -> codeArtsLogin { CodeArtsLogin.poll(OkHttpUpstreamHttp(client), p) }
            "codearts.login.callback" -> codeArtsLogin { CodeArtsLogin.callback(OkHttpUpstreamHttp(client), p) }
            "codearts.login.cancel" -> codeArtsLogin { CodeArtsLogin.cancel(p) }
            // http.codearts-session.v1：对话会话登记与心跳。
            "codearts.session.open" -> codeArtsSession {
                requireCodeArts()
                if (p.isNotEmpty()) throw CodeArtsSession.CodeArtsSessionException("CodeArts 会话登记不接受参数")
                CodeArtsSession.open(accountId, account?.credentials as? JsonObject, OkHttpUpstreamHttp(client))
            }
            "codearts.session.close" -> codeArtsSession {
                if (p.isNotEmpty()) throw CodeArtsSession.CodeArtsSessionException("CodeArts 会话注销不接受参数")
                CodeArtsSession.close(accountId)
            }
            // protocol.convert.v1：套餐池通道（zcode 等）的请求体与 SSE 流协议转换。
            "protocol.request" -> protocolConverters.request(p)
            "protocol.open" -> protocolConverters.open(p)
            "protocol.push" -> protocolConverters.push(p)
            "protocol.close" -> protocolConverters.close(p)
            // verification.account.v1 / verification.claim.v1：领取验证租约的打开、轮询与关闭。
            "verification.lease.open" -> verificationLeases.open(verificationTtl(p))
            "verification.lease.check" -> verificationLeases.check(verificationRequestId(p))
            "verification.lease.close" -> verificationLeases.close(verificationRequestId(p))
            // crypto.monkeycode-cap.v1：MonkeyCode 官方计算验证（签到 PoW，与桌面端 monkeycode_cap.rs 一致）。
            "crypto.monkeycode.cap.solve" -> try {
                MonkeycodeCap.solve(providerId, p)
            } catch (error: MonkeycodeCap.MonkeycodeCapException) {
                throw PluginCallException(WireError(error.message ?: "MonkeyCode 计算验证失败", code = error.code))
            }
            else -> throw PluginCallException(WireError("宿主不支持该能力：$method", code = "unsupported"))
        }
    }

    private fun requireCodeArts() {
        if (providerId != CodeArtsLogin.PROVIDER) {
            throw CodeArtsLogin.CodeArtsLoginException("CodeArts 登录流程只对该插件开放")
        }
    }

    private fun verificationTtl(p: JsonObject): Long = p.long("ttlMs")
        ?: throw PluginCallException(WireError("验证租约参数无效", code = "bad_params"))

    private fun verificationRequestId(p: JsonObject): String =
        p.string("requestId")?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw PluginCallException(WireError("验证租约参数无效", code = "bad_params"))

    private inline fun <T> codeArtsLogin(block: () -> T): T = try {
        block()
    } catch (error: CodeArtsLogin.CodeArtsLoginException) {
        throw PluginCallException(WireError(error.message ?: "CodeArts 登录失败", code = error.code))
    }

    private inline fun <T> codeArtsSession(block: () -> T): T = try {
        block()
    } catch (error: CodeArtsSession.CodeArtsSessionException) {
        throw PluginCallException(WireError(error.message ?: "CodeArts 会话失败", code = error.code))
    }

    /**
     * 外部 IdP 续期：只接受 kiro 账号里已保存的端点与材料，一次性 stamp 防止在插件未落盘时重复消费。
     *
     * 与桌面端的差别：桌面把 stamp 存进插件状态并等插件结算（settle）后清除；安卓在下次调用时
     * 对比账号里的 refresh 是否已更新来判定「上次结果已确认」，未更新则拒绝再次续期。
     */
    private fun externalRefresh(p: JsonObject): JsonElement {
        if (providerId != "kiro" || p.isNotEmpty()) throw PluginCallException(WireError("外部续期参数无效"))
        val secret = account?.credentials as? JsonObject
            ?: throw PluginCallException(WireError("账号凭据缺失"))
        if (secret.string("method") != "external-idp") {
            throw PluginCallException(WireError("账号不是外部 IdP 登录，无需宿主续期"))
        }
        val endpoint = KiroExternalRefresh.endpointOf(secret)
            ?: throw PluginCallException(WireError("外部续期端点无效"))
        val refresh = KiroExternalRefresh.text(secret, listOf("refresh", "refreshToken", "refresh_token"))
        val stamp = KiroExternalRefresh.stampOf(endpoint, refresh)
        val previous = stampRecord()
        if (previous != null && previous.stamp == stamp && previous.refresh == refresh) {
            throw PluginCallException(
                WireError(
                    "上次外部授权续期结果未确认，请重新登录；不会重复消费原凭据",
                    code = "kiro_external_refresh_unconfirmed",
                ),
            )
        }
        writeStamp(stamp, refresh)
        val result = KiroExternalRefresh.exchange(client, secret)
        return buildJsonObject {
            put("accessToken", result.accessToken)
            put("refreshToken", result.refreshToken)
            if (result.expiresAt != null) put("expiresAt", result.expiresAt) else put("expiresAt", JsonNull)
        }
    }

    private data class RefreshStamp(val stamp: String, val refresh: String)

    private fun stampKey() = "plugin.host.kiro.stamp.$accountId"

    private fun stampRecord(): RefreshStamp? {
        val raw = setting(stampKey()) ?: return null
        val value = runCatching {
            com.agent2api.core.GatewayJson.parseToJsonElement(raw) as? JsonObject
        }.getOrNull() ?: return null
        return RefreshStamp(value.string("stamp").orEmpty(), value.string("refresh").orEmpty())
    }

    private fun writeStamp(stamp: String, refresh: String) {
        putSetting(
            stampKey(),
            buildJsonObject {
                put("stamp", stamp)
                put("refresh", refresh)
            }.toString(),
        )
    }

    private fun accountJson(): JsonElement {
        // 同一次调用里插件可能刚通过 `account.update` 写回新凭据；读取以存储快照为准。
        val record = storage.getAccount(accountId) ?: account
        return buildJsonObject {
            put("id", accountId.toString())
            put("provider", providerId)
            put("name", record?.name ?: "")
            putJsonObject("public") {
                put("id", accountId.toString())
                put("name", record?.name ?: "")
                put("provider", providerId)
                put("enabled", record?.enabled ?: true)
                put("priority", record?.priority ?: 0)
            }
            put("secret", record?.credentials ?: JsonObject(emptyMap()))
            put("usageQueryCall", false)
            put("accountMaintenanceCall", false)
        }
    }

    private fun accountBaseUrl(): String? {
        val credentials = account?.credentials ?: return null
        for (key in listOf("baseUrl", "base_url", "apiBase", "api_base")) {
            credentials[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun readStore(account: String): JsonElement =
        setting(storeKey(account))?.let { runCatching { com.agent2api.core.GatewayJson.parseToJsonElement(it) }.getOrNull() } ?: JsonNull

    private fun writeStore(account: String, value: JsonElement) {
        putSetting(storeKey(account), value.toString())
    }

    private fun readLedger(kind: String): JsonElement =
        setting(ledgerKey(kind))?.let { runCatching { com.agent2api.core.GatewayJson.parseToJsonElement(it) }.getOrNull() } ?: JsonNull

    private fun writeLedger(kind: String, value: JsonElement) {
        putSetting(ledgerKey(kind), value.toString())
    }

    private fun ledgerKindOrThrow(p: JsonObject): String = try {
        WasmHostAbi.ledgerKind(p)
    } catch (error: IllegalArgumentException) {
        throw PluginCallException(WireError(error.message ?: "台账名称无效"))
    }

    private fun randomBytesOrThrow(p: JsonObject): String = try {
        WasmHostAbi.randomBytes(p.long("length"))
    } catch (error: IllegalArgumentException) {
        throw PluginCallException(WireError(error.message ?: "随机字节长度无效"))
    }

    /**
     * `account.update`：按桌面语义做「期望值 CAS」写回——只有当前凭据仍等于插件读到的
     * `expect`（对象，或旧版 JSON 字符串）时才写入 `secret`，并可选同步 `public.name`。
     * 期望值已变化返回 `{updated:false}`（不是错误），插件应重新读账号再决定。
     */
    private fun updateAccount(p: JsonObject): JsonElement {
        if (p.toString().length > 512 * 1024) {
            throw PluginCallException(WireError("插件账号写入超过大小限制"))
        }
        val secret = p["secret"] as? JsonObject
        val view = p["public"] as? JsonObject
        val expect = WasmHostAbi.expectedSecret(p["expect"] ?: JsonNull)
        if (secret == null || view == null || expect == null) {
            throw PluginCallException(WireError("账号写入必须包含凭据原值、新值和公开视图"))
        }
        WasmHostAbi.publicViewProblem(view, secret)?.let {
            throw PluginCallException(WireError(it))
        }
        val current = storage.getAccount(accountId) ?: account
        val currentSecret = current?.credentials ?: JsonObject(emptyMap())
        if (currentSecret != expect) {
            return buildJsonObject { put("updated", JsonPrimitive(false)) }
        }
        runBlocking { storage.saveCredentials(accountId, secret) }
        val name = (view["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (name != null && name != current?.name) {
            runBlocking { storage.renameAccount(accountId, name, current?.priority ?: 0) }
        }
        return buildJsonObject { put("updated", JsonPrimitive(true)) }
    }

    private fun storeKey(account: String) = "plugin.store.$providerId.$account"

    private fun ledgerKey(kind: String) = "plugin.ledger.$providerId.$accountId.$kind"

    private fun settingsKey(key: String) = "plugin.setting.$providerId.$key"

    private fun settingsKeyOrThrow(p: JsonObject): String {
        val key = p.string("key") ?: ""
        WasmHostAbi.settingsKeyProblem(key)?.let { throw PluginCallException(WireError(it)) }
        return key
    }

    private fun sessionIdOrThrow(p: JsonObject): String {
        val id = p.string("id") ?: ""
        WasmHostAbi.sessionIdProblem(id)?.let { throw PluginCallException(WireError(it)) }
        return id
    }

    /** 登录域按「提供商」隔离（安卓同一时刻只跑一条登录流程），会话域按会话标识隔离。 */
    private fun stateNamespace(p: JsonObject): String = when (p.string("scope")) {
        "login" -> "$providerId:login"
        "conversation" -> "$providerId:conv:" + (p.string("conversation") ?: "default")
        else -> "$providerId:call"
    }

    private fun stateKey(p: JsonObject): String {
        val key = p.string("key").orEmpty()
        if (key.isEmpty() || key.length > 256 || key.contains('\u0000')) throw IllegalStateException("插件状态名称无效")
        return key
    }

    private fun stateKeyError(): Nothing = throw IllegalStateException("插件状态格式版本无效")

    private fun setting(key: String): String? = runCatching {
        val value = runBlocking { storage.setting(key, "") }
        value.takeIf { it.isNotEmpty() }
    }.getOrElse {
        Log.w(TAG, "读取插件设置失败：$key", it)
        null
    }

    private fun putSetting(key: String, value: String) {
        runCatching { runBlocking { storage.putSetting(key, value) } }
            .onFailure { Log.w(TAG, "写入插件设置失败：$key", it) }
    }

    private fun open(method: String, url: String, headers: JsonElement?, body: ByteArray?, timeoutMs: Long?): JsonElement {
        if (url.isBlank()) throw PluginCallException(WireError("请求缺少地址", code = "invalid_request"))
        val builder = Request.Builder().url(url)
        headerMap(headers).forEach { (name, value) -> builder.addHeader(name, value) }
        val contentType = headerMap(headers)["content-type"]?.toMediaType()
        val upper = method.uppercase()
        if (upper == "GET" || upper == "HEAD") {
            builder.method(upper, null)
        } else {
            builder.method(upper, (body ?: ByteArray(0)).toRequestBody(contentType))
        }

        val call = client.newBuilder()
            .readTimeout((timeoutMs ?: 120_000L).coerceIn(1_000L, 600_000L), TimeUnit.MILLISECONDS)
            .build()
            .newCall(builder.build())

        val response = try {
            call.execute()
        } catch (error: Exception) {
            throw PluginCallException(WireError("网络请求失败：${error.message ?: error.javaClass.simpleName}", code = "network"))
        }

        val id = "http-${ids.incrementAndGet()}"
        responses[id] = OpenResponse(response)
        val raw = response.headers.map { name -> JsonArray(listOf(JsonPrimitive(name.first.lowercase()), JsonPrimitive(name.second))) }
        return buildJsonObject {
            put("status", response.code)
            put("headers", JsonObject(response.headers.map { it.first.lowercase() to JsonPrimitive(it.second) }.toMap()))
            put("headers_raw", JsonArray(raw))
            put("id", id)
        }
    }

    private fun readBody(id: String): JsonElement {
        val entry = responses[id] ?: throw PluginCallException(WireError("网络连接已关闭", code = "network"))
        val input = entry.response.body?.byteStream()
            ?: return buildJsonObject { put("done", true) }
        val buffer = ByteArray(64 * 1024)
        val read = runCatching { input.read(buffer) }.getOrElse { -1 }
        if (read <= 0) {
            closeBody(id)
            return buildJsonObject { put("done", true) }
        }
        return buildJsonObject {
            put("data", Base64.getEncoder().encodeToString(buffer.copyOf(read)))
        }
    }

    private fun closeBody(id: String) {
        responses.remove(id)?.let { entry ->
            runCatching { entry.response.body?.close() }
            runCatching { entry.response.close() }
        }
    }

    private fun timeout(params: JsonObject): Long? = params.long("timeout_ms")

    private fun headerMap(element: JsonElement?): Map<String, String> = when (element) {
        null, JsonNull -> emptyMap()
        is JsonObject -> element.entries.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.contentOrNull?.let { key.lowercase() to it }
        }.toMap()
        is JsonArray -> element.mapNotNull { item ->
            val pair = item as? JsonArray ?: return@mapNotNull null
            val name = (pair.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val value = (pair.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            name.lowercase() to value
        }.toMap()
        else -> emptyMap()
    }

    private fun decodeBase64(text: String): ByteArray =
        if (text.isEmpty()) ByteArray(0) else runCatching { Base64.getDecoder().decode(text) }
            .getOrElse { throw PluginCallException(WireError("请求正文编码无效", code = "invalid_request")) }

    private fun rawBlob(id: String): ByteArray {
        val blob = blobs[id]?.takeIf { it.sealed }
            ?: throw PluginCallException(WireError("资源未完成或不属于当前调用", code = "plugin_resource_limit"))
        return blob.out.toByteArray()
    }

    /** 下载已授权公网图片：不带任何账号凭据，结果登记为已封存资源（与上游 `Resources::fetch_public` 对齐）。 */
    private fun fetchPublic(url: String): JsonElement {
        if (blobs.size >= MAX_RESOURCES) {
            throw PluginCallException(WireError("单次调用资源数量超过 16 个", code = "plugin_resource_limit"))
        }
        val remaining = MAX_RESOURCE_BYTES - blobBytes
        if (remaining <= 0) throw PluginCallException(WireError("单次调用资源总量超过 128 MiB", code = "plugin_resource_limit"))
        val request = Request.Builder().url(url).get().build()
        val response = runCatching { client.newCall(request).execute() }
            .getOrElse { throw PluginCallException(WireError("网络请求失败：${it.message}", code = "network")) }
        return response.use { res ->
            if (!res.isSuccessful) throw PluginCallException(WireError("公共下载失败：HTTP ${res.code}", code = "network"))
            val length = res.body?.contentLength() ?: -1L
            if (length > remaining) throw PluginCallException(WireError("公共下载超过资源总量上限", code = "plugin_resource_limit"))
            val bytes = res.body?.bytes()
                ?: throw PluginCallException(WireError("公共下载响应为空", code = "network"))
            if (bytes.size > remaining) throw PluginCallException(WireError("公共下载超过资源总量上限", code = "plugin_resource_limit"))
            val mime = when (res.header("content-type")?.substringBefore(';')?.trim()) {
                "image/png", "image/jpeg", "image/webp" -> res.header("content-type")!!.substringBefore(';').trim()
                else -> "application/octet-stream"
            }
            val id = "blob_" + java.util.UUID.randomUUID().toString().replace("-", "")
            val blob = Blob(mime)
            blob.out.write(bytes)
            blob.sealed = true
            blobs[id] = blob
            blobBytes += bytes.size
            buildJsonObject {
                put("id", id)
                put("size", bytes.size)
                put("mime", mime)
            }
        }
    }

    private fun hostArchitecture(): String = when (android.os.Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a" -> "aarch64"
        "armeabi-v7a", "armeabi" -> "arm"
        "x86_64" -> "x86_64"
        "x86" -> "x86"
        else -> "aarch64"
    }

    private fun clientFingerprint(): String {
        val raw = context?.let {
            runCatching {
                android.provider.Settings.Secure.getString(it.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            }.getOrNull()
        }
            ?.takeIf { it.isNotBlank() }
            ?: throw PluginCallException(WireError("客户端标识来源不可用", code = "unsupported"))
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(("agent2api:$raw").toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private companion object {
        const val TAG = "WasmPluginHost"
        const val MAX_RESOURCES = 16
        const val MAX_RESOURCE_BYTES = 128L * 1024 * 1024
        val ALLOWED_MIME = setOf("image/png", "image/jpeg", "image/webp", "application/octet-stream")
    }
}
