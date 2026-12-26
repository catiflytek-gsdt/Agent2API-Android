package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 一次托管登录的宿主上下文，对应插件 SDK 的 `login.context`。
 */
data class PluginManagedLoginFlow(
    val provider: String,
    val flow: String,
    val methodIndex: Long,
    val interaction: String,
    val expiresAt: Long,
    val authorizationOrigins: List<String> = emptyList(),
)

/**
 * 托管登录（`login.managed.v1`）与本机回调（`login.loopback.v1`）的宿主侧实现。
 *
 * 与桌面不同的是，这里没有浏览器自动化：宿主只负责
 * 1. 起一个 `127.0.0.1` 上的临时 HTTP 监听收集回调（手机浏览器直连本机回环同样可达）；
 * 2. 保管一次性用户材料，供插件 `login.input.take` 取走；
 * 3. 保存插件发布的登录步骤（授权链接、提示文案），交给 UI 展示。
 *
 * 插件自己负责授权码/设备码的换取与续期；这些私有流程仍由插件实现。
 */
object PluginLoginHost {

    class Lease(
        val leaseId: String,
        val callbackUrl: String,
        val expected: String,
        val expiresAt: Long,
        val phase: KiroLogin.Phase? = null,
        val port: Int = 0,
        val callbacks: List<String> = emptyList(),
        val awsProvider: String? = null,
        /** Kiro 授权链接里的 state；与流程围栏 [expected] 分开，由宿主生成。 */
        val oauthState: String = expected,
        internal val server: ServerSocket,
    ) {
        @Volatile
        var publication: KiroLogin.Publication? = null
    }

    private class State {
        @Volatile
        var flow: PluginManagedLoginFlow? = null
        val input = AtomicReference<JsonElement?>(null)
        @Volatile
        var step: JsonObject? = null
        val leases = ConcurrentHashMap<String, Lease>()
        val arrived = ConcurrentHashMap<String, AtomicReference<String?>>()
        val signals = ConcurrentHashMap<String, CountDownLatch>()
    }

    private val states = ConcurrentHashMap<String, State>()

    private fun state(provider: String): State = states.getOrPut(provider) { State() }

    fun begin(flow: PluginManagedLoginFlow) {
        val state = state(flow.provider)
        state.flow = flow
        state.input.set(null)
        state.step = null
    }

    fun end(provider: String) {
        val state = states[provider] ?: return
        state.flow = null
        state.input.set(null)
        state.step = null
        state.leases.values.forEach { runCatching { it.server.close() } }
        state.leases.clear()
        state.arrived.clear()
        state.signals.clear()
    }

    /** 插件发布的登录步骤，供 UI 轮询。 */
    fun step(provider: String): JsonObject? = states[provider]?.step

    fun active(provider: String): PluginManagedLoginFlow? = states[provider]?.flow

    fun context(provider: String): JsonElement {
        val flow = state(provider).flow
            ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        return buildJsonObject {
            put("provider", flow.provider)
            put("flow", flow.flow)
            put("methodIndex", flow.methodIndex)
            put("interaction", flow.interaction)
            put("expiresAt", flow.expiresAt)
            put("remainingMs", (flow.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            put("authorizationOrigins", JsonArray(flow.authorizationOrigins.map { JsonPrimitive(it) }))
        }
    }

    fun offerInput(provider: String, input: JsonElement) {
        state(provider).input.set(input)
    }

    fun takeInput(provider: String): JsonElement {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        return state.input.getAndSet(null)
            ?: throw PluginCallException(WireError("当前登录输入已被读取，不能重复使用", code = "conflict", status = 409))
    }

    fun publishStep(provider: String, step: JsonObject) {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        val browser = step["browser"] as? JsonObject
        val leaseId = (browser?.get("leaseId") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val lease = state.leases[leaseId]
        if (lease?.phase != null) {
            val url = (browser!!["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (url.isEmpty()) throw PluginCallException(WireError("授权步骤缺少地址", code = "invalid"))
            // 只有真正打开本机回环、拿到租约的那次登录才能挂上授权步骤，
            // 后续兑换也只认这里解析出的 origin/PKCE，插件拿到也改不了。
            lease.publication = KiroLogin.authorization(url, lease.phase, lease.port, lease.oauthState)
        }
        state.step = step
    }

    /** 插件最近一次发布的登录步骤（宿主保存，供界面展示授权按钮/提示）。 */
    fun latestStep(provider: String): JsonObject? = states[provider]?.step

    /** 租约已经收到的回调地址。 */
    fun arrivedUrl(lease: Lease): String? = states.values
        .firstOrNull { it.leases.containsKey(lease.leaseId) }
        ?.arrived?.get(lease.leaseId)?.get()

    /**
     * Kiro 门户→AWS 推进（`login.loopback.kiro.advance`）：只认已经收到 choice 回调的门户租约，
     * 换一个 AWS 阶段的新租约（新端口、新 state），旧租约随旧回调作废。
     */
    fun advanceKiro(provider: String, leaseId: String, expected: String): Lease {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        val old = state.leases[leaseId]
            ?: throw PluginCallException(WireError("登录租约已失效", code = "conflict", status = 409))
        if (old.phase != KiroLogin.Phase.PORTAL || old.expected != expected) {
            throw PluginCallException(WireError("登录租约不属于门户阶段", code = "invalid"))
        }
        val url = arrivedUrl(old)
            ?: throw PluginCallException(WireError("尚未收到门户回调", code = "conflict", status = 409))
        val facts = KiroLogin.callbackFacts(
            KiroLogin.Phase.PORTAL, old.port, url, old.oauthState, null, old.publication,
        )
        val choice = when (facts) {
            is KiroLogin.CallbackFacts.Choice -> facts.loginProvider
            else -> throw PluginCallException(WireError("门户回调不是 AWS 登录方式选择", code = "invalid"))
        }
        closeLoopback(old.leaseId)
        return openLoopback(provider, KiroLogin.AWS_PROFILE, expected, choice)
    }

    /** 与桌面 `kiro::response` 同形的租约回包（插件据此拼授权链接）。 */
    fun leaseResponse(lease: Lease): JsonObject = buildJsonObject {
        put("leaseId", lease.leaseId)
        put("callbackUrl", lease.callbackUrl)
        putJsonArray("callbackUrls") { lease.callbacks.forEach { add(it) } }
        put("redirectUri", lease.phase?.let { KiroLogin.redirectFor(it, lease.port) } ?: lease.callbackUrl)
        put("port", lease.port)
        if (lease.phase != null) put("oauthState", lease.oauthState)
        put("expiresAt", lease.expiresAt)
    }

    /** 最近一次打开且已收到回调的租约。 */
    fun arrivedLease(provider: String): Lease? {
        val state = states[provider] ?: return null
        return state.leases.values.lastOrNull { state.arrived[it.leaseId]?.get() != null }
    }

    /** 用本机实际收到的回调产出兑换证明：state、阶段路径、PKCE 全部按租约校验。 */
    fun evidence(lease: Lease): KiroLogin.TerminalProof {
        val phase = lease.phase ?: throw PluginCallException(WireError("该租约不是 Kiro 登录", code = "unsupported"))
        val state = states.values.firstOrNull { it.leases.containsKey(lease.leaseId) }
        val raw = state?.arrived?.get(lease.leaseId)?.get()
            ?: throw PluginCallException(WireError("尚未收到本机回调", code = "conflict", status = 409))
        return when (
            val facts = KiroLogin.callbackFacts(phase, lease.port, raw, lease.oauthState, lease.awsProvider, lease.publication)
        ) {
            is KiroLogin.CallbackFacts.Code -> facts.proof
            is KiroLogin.CallbackFacts.Refused ->
                throw PluginCallException(WireError("授权方拒绝了本次登录", code = "login_refused", status = 403))
            is KiroLogin.CallbackFacts.Choice ->
                throw PluginCallException(WireError("门户回调还需要推进到 AWS 授权阶段", code = "kiro_advance_required", status = 409))
        }
    }

    fun openLoopback(provider: String, profile: String, expected: String, choice: String? = null): Lease {
        val state = state(provider)
        state.flow ?: throw PluginCallException(WireError("当前没有进行中的托管登录", code = "unsupported"))
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val phase = KiroLogin.phaseOf(profile)
        val awsProvider = when {
            phase != KiroLogin.Phase.AWS -> null
            choice == "builderid" -> "builderid"
            choice == "enterprise" -> "enterprise"
            choice == "internal" -> "internal"
            else -> null
        }
        val callbacks = phase?.let { KiroLogin.callbacksFor(it, port) } ?: listOf("http://127.0.0.1:$port/callback")
        val leaseId = Base64.getUrlEncoder().withoutPadding().encodeToString(
            (provider + ":" + profile + ":" + expected + ":" + System.nanoTime()).toByteArray(),
        ).take(22)
        val lease = Lease(
            leaseId = leaseId,
            callbackUrl = phase?.let { KiroLogin.callbackFor(it, port) } ?: "http://127.0.0.1:$port/callback",
            expected = expected,
            expiresAt = System.currentTimeMillis() + LOOPBACK_TTL_MS,
            phase = phase,
            port = port,
            callbacks = callbacks,
            awsProvider = awsProvider,
            oauthState = if (phase != null) KiroLogin.nonce() else expected,
            server = server,
        )
        val arrived = AtomicReference<String?>(null)
        val signal = CountDownLatch(1)
        state.leases[leaseId] = lease
        state.arrived[leaseId] = arrived
        state.signals[leaseId] = signal
        Thread({ serve(lease, arrived, signal) }, "a2a-login-loopback-$leaseId").apply { isDaemon = true }.start()
        return lease
    }

    fun closeLoopback(leaseId: String): Boolean {
        var closed = false
        states.values.forEach { state ->
            state.leases.remove(leaseId)?.let { lease ->
                runCatching { lease.server.close() }
                closed = true
            }
            state.arrived.remove(leaseId)
            state.signals.remove(leaseId)?.let { it.countDown() }
        }
        return closed
    }

    fun awaitCallback(provider: String, leaseId: String, timeoutMs: Long): String? {
        val state = state(provider) ?: return null
        val signal = state.signals[leaseId] ?: return null
        signal.await(timeoutMs, TimeUnit.MILLISECONDS)
        return state.arrived[leaseId]?.get()
    }

    /** 取消某家的全部回调租约（UI 关闭对话框时调用）。 */
    fun cancel(provider: String) = end(provider)

    private fun serve(lease: Lease, arrived: AtomicReference<String?>, signal: CountDownLatch) {
        try {
            lease.server.soTimeout = 60_000
            while (!lease.server.isClosed) {
                val socket = runCatching { lease.server.accept() }.getOrNull() ?: break
                val url = socket.use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine().orEmpty()
                    drainHeaders(reader)
                    val resolved = resolveCallback(lease, requestLine)
                    // 先登记到达再回 200：客户端拿到响应就可能立刻读 arrived，
                    // 顺序反过来会在高负载下出现「回调已到但宿主还没记下」的竞态。
                    if (resolved != null) {
                        arrived.set(resolved)
                        signal.countDown()
                    }
                    respond(client.getOutputStream(), if (resolved != null) 200 else 400)
                    resolved
                }
                if (url != null) {
                    break
                }
            }
        } finally {
            runCatching { lease.server.close() }
        }
    }

    private fun resolveCallback(lease: Lease, requestLine: String): String? {
        val parts = requestLine.split(' ')
        if (parts.size < 2 || !parts[0].equals("GET", ignoreCase = true)) return null
        val target = parts[1]
        val path = target.substringBefore('?')
        val matched = lease.callbacks.firstOrNull { runCatching { java.net.URI(it).path }.getOrNull() == path }
        val isLegacy = lease.phase == null && path == "/callback"
        if (matched == null && !isLegacy) return null
        val query = target.substringAfter('?', "")
        val state = query.split('&').firstOrNull { it.startsWith("state=") }
            ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") }
        if (lease.expected.isNotEmpty() && state != lease.oauthState) return null
        val base = matched ?: lease.callbackUrl
        return base + (if (query.isEmpty()) "" else "?$query")
    }

    private fun drainHeaders(reader: BufferedReader) {
        while (true) {
            val line = reader.readLine() ?: return
            if (line.isEmpty()) return
        }
    }

    private fun respond(stream: OutputStream, status: Int) {
        val body = if (status == 200) {
            "<!doctype html><meta charset=\"utf-8\"><title>登录完成</title><p>登录已完成，请返回 Agent2API。"
        } else {
            "<!doctype html><meta charset=\"utf-8\"><title>登录失败</title><p>回调参数无效，请重新登录。"
        }
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Bad Request"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
            "Connection: close\r\n\r\n"
        stream.write(head.toByteArray(Charsets.UTF_8))
        stream.write(body.toByteArray(Charsets.UTF_8))
        stream.flush()
    }

    private const val LOOPBACK_TTL_MS = 10 * 60 * 1000L
}
