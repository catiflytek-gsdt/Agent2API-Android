package com.agent2api.service.plugin

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/**
 * 华为云 CodeArts 登录（`login.codearts.v1`）的安卓宿主实现，对应桌面端
 * `plugin_host/wasm/codearts_login` 目录下的同名模块。
 *
 * 流程与桌面一致：插件调用 `codearts.login.start` 拿到授权地址 → 用户在浏览器完成华为云
 * 登录 → 回调打到宿主在 `127.0.0.1` 上起的临时监听 → 插件轮询 `codearts.login.poll`
 * 拿回账号材料（`state: done`）。宿主全程不保存密码，只做一次性授权码/临时 ticket 的换取。
 */
object CodeArtsLogin {

    const val PROVIDER = "codearts"
    private const val ORIGIN = "https://snap-access.cn-north-4.myhuaweicloud.com"
    private const val TOKEN = "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens"
    private const val IDENTITY = "https://sts.cn-north-4.myhuaweicloud.com/v5/caller-identity"
    private const val AUTHORIZE = "https://codearts.huaweicloud.com/portal/authorize"
    private const val CLIENT_ID = "vscode-codebot"
    private const val PLUGIN_NAME = "snap_vscode"
    private const val PLUGIN_VERSION = "26.9.101"
    private const val FLOW_TTL_MS = 300_000L
    private const val MAX_FLOWS = 8
    private const val FLOW_PREFIX = "codearts_login_"
    private const val RESPONSE_LIMIT = 128 * 1024
    private const val REQUEST_TIMEOUT_MS = 30_000L

    class CodeArtsLoginException(message: String, val code: String = CODE) : Exception(message)

    private const val CODE = "codearts_login_unavailable"

    private class Progress {
        @Volatile
        var result: JsonObject? = null

        @Volatile
        var submitted = false

        @Volatile
        var ticketSecret: String? = null

        @Volatile
        var attempts = 0

        @Volatile
        var redirectedAt: Long? = null

        @Volatile
        var cancelled = false

        val incoming = LinkedBlockingQueue<JsonObject>()
    }

    private class Flow(
        val flowId: String,
        val port: Int,
        val callback: String,
        val verifier: String,
        val ticket: String,
        val key: CodeArtsKeyPair,
        val until: Long,
        val server: ServerSocket,
        val progress: Progress = Progress(),
    ) {
        val codeChallenge: String = CodeArtsSigning.s256(verifier)

        fun context(): JsonObject = buildJsonObject {
            put("client_id", CLIENT_ID)
            putJsonObject("pkce_pair") {
                put("code_verifier", verifier)
                put("code_challenge", codeChallenge)
                put("code_challenge_method", "SHA-256")
            }
            putJsonObject("dpop_key_pair") {
                putJsonObject("private_key_jwk") { key.privateJwk.forEach { (name, value) -> put(name, value) } }
                putJsonObject("public_key_jwk") { key.publicJwk.forEach { (name, value) -> put(name, value) } }
            }
        }
    }

    private val flows = ConcurrentHashMap<String, Flow>()

    // ---- 宿主方法入口 ----

    fun start(params: JsonObject): JsonObject {
        if (params.string("method") != "browser") invalid()
        val payload = params["payload"] as? JsonObject
        val index = payload?.string("methodIndex")
        if (index != null && index != "1") invalid()
        val now = System.currentTimeMillis()
        flows.entries.removeIf { it.value.until <= now || it.value.progress.cancelled || it.value.server.isClosed }
        if (flows.size >= MAX_FLOWS) invalid()
        val server = runCatching { ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) }
            .getOrElse { invalid() }
        val port = server.localPort
        val flowId = FLOW_PREFIX + CodeArtsSigning.b64u(CodeArtsSigning.randomBytes(24))
        val flow = Flow(
            flowId = flowId,
            port = port,
            callback = "http://127.0.0.1:$port/oauth/callback",
            verifier = CodeArtsSigning.randomToken(),
            ticket = CodeArtsSigning.randomToken(),
            key = CodeArtsKeyPair(),
            until = now + FLOW_TTL_MS,
            server = server,
        )
        flows[flowId] = flow
        Thread({ listen(flow) }, "a2a-codearts-$flowId").apply { isDaemon = true }.start()
        return buildJsonObject {
            put("flow", flowId)
            put("url", authorizeUrl(flow))
            put("poll_interval_ms", 1500)
            put("external_browser", false)
            put("allowed_hosts", kotlinx.serialization.json.JsonArray(emptyList()))
            put("instructions", "在华为云官方页面完成登录即可添加账号；远程访问面板时，按提示粘贴登录后的回调地址即可。")
        }
    }

    fun poll(http: UpstreamHttp, params: JsonObject): JsonObject {
        val flow = flowOf(params.string("flow"))
        return advance(http, flow)
    }

    fun callback(http: UpstreamHttp, params: JsonObject): JsonObject {
        val flow = flowOf(params.string("flow"))
        val raw = params.string("url") ?: params.string("code") ?: invalid()
        val value = parseCallback(flow, raw)
        val next = value.string("redirect")
        flow.progress.incoming.offer(value)
        if (value.string("error") != null) return advance(http, flow)
        return buildJsonObject {
            put("state", "pending")
            if (next != null) put("nextUrl", next) else put("nextUrl", JsonNull)
        }
    }

    fun cancel(params: JsonObject): JsonElement {
        val id = params.string("flow").orEmpty()
        if (!id.startsWith(FLOW_PREFIX) || id.length > 128) invalid()
        val flow = flows[id]
        flow?.progress?.cancelled = true
        runCatching { flow?.server?.close() }
        flows.remove(id)
        return JsonNull
    }

    // ---- 轮询推进 ----

    private fun flowOf(id: String?): Flow {
        if (id == null || !id.startsWith(FLOW_PREFIX) || id.length > 128) invalid()
        val flow = flows[id] ?: invalid()
        if (flow.until <= System.currentTimeMillis() || flow.progress.cancelled) invalid()
        return flow
    }

    private fun advance(http: UpstreamHttp, flow: Flow): JsonObject {
        val progress = flow.progress
        progress.result?.let { return it }
        if (progress.submitted) invalid()
        var code: String? = null
        while (true) {
            val value = progress.incoming.poll() ?: break
            if (value.string("error") != null) {
                return failed(flow, "华为云未完成本次授权，请重新发起登录；没有交换授权码或保存账号")
            }
            value.string("secret")?.takeIf { it.isNotEmpty() }?.let { if (progress.ticketSecret == null) progress.ticketSecret = it }
            if (value.string("redirect") != null && progress.redirectedAt == null) {
                progress.redirectedAt = System.currentTimeMillis()
            }
            val next = value.string("code")?.takeIf { it.isNotEmpty() }
            if (next != null) {
                code = next
                break
            }
        }
        var material: JsonObject? = null
        val granted = code
        if (granted != null) {
            progress.submitted = true
            material = runCatching { runBlocking { exchange(http, flow, granted) } }.getOrElse {
                return failed(flow, "CodeArts 本次授权结果未确认，请重新登录；不会再次交换旧授权码")
            }
        } else {
            val secret = progress.ticketSecret
            if (secret != null) {
                val redirected = progress.redirectedAt
                if (redirected != null && System.currentTimeMillis() - redirected < 45_000L) {
                    return buildJsonObject { put("state", "pending") }
                }
                if (progress.attempts >= 100) {
                    return failed(flow, "CodeArts 临时登录未完成，请重新发起登录")
                }
                progress.attempts += 1
                material = runCatching { runBlocking { ticket(http, flow, secret) } }.getOrElse {
                    return failed(flow, "CodeArts 临时登录结果未确认，请重新发起登录")
                }
            }
        }
        if (material == null) return buildJsonObject { put("state", "pending") }
        if (progress.cancelled || flow.until <= System.currentTimeMillis()) invalid()
        progress.submitted = true
        val result = buildJsonObject {
            put("state", "done")
            put("account", material)
        }
        progress.result = result
        close(flow)
        return result
    }

    private fun failed(flow: Flow, message: String): JsonObject {
        val progress = flow.progress
        progress.submitted = true
        progress.ticketSecret = null
        val result = buildJsonObject {
            put("state", "failed")
            put("message", message)
        }
        progress.result = result
        // 已失败的一次调用保留失败回执，不复用授权码或临时 ticket 材料。
        progress.cancelled = true
        close(flow)
        return result
    }

    private fun close(flow: Flow) {
        runCatching { flow.server.close() }
        flows.remove(flow.flowId)
    }

    // ---- 授权地址与 DPoP 兑换 ----

    private fun authorizeUrl(flow: Flow): String {
        val pairs = listOf(
            "theme" to "2",
            "locale" to "zh-cn",
            "uri_scheme" to CLIENT_ID,
            "client_id" to CLIENT_ID,
            "port" to flow.port.toString(),
            "code_challenge" to flow.codeChallenge,
            "code_challenge_method" to "SHA-256",
            "ticket_id" to flow.ticket,
            "auth_callback_url" to flow.callback,
            "plugin-name" to PLUGIN_NAME,
            "plugin-version" to PLUGIN_VERSION,
        )
        return AUTHORIZE + "?" + pairs.joinToString("&") { (name, value) -> "$name=" + encode(value) }
    }

    private fun dpopProof(flow: Flow): String {
        val header = buildJsonObject {
            put("alg", "ES256")
            put("typ", "dpop+jwt")
            putJsonObject("jwk") { flow.key.publicJwk.forEach { (name, value) -> put(name, value) } }
        }
        val payload = buildJsonObject {
            put("htm", "POST")
            put("htu", TOKEN)
            put("iat", System.currentTimeMillis() / 1000)
            put("jti", CodeArtsSigning.randomToken())
        }
        val input = CodeArtsSigning.b64u(header.toString().toByteArray(Charsets.UTF_8)) + "." +
            CodeArtsSigning.b64u(payload.toString().toByteArray(Charsets.UTF_8))
        val signature = flow.key.sign(input.toByteArray(Charsets.UTF_8))
        return input + "." + CodeArtsSigning.b64u(signature)
    }

    private suspend fun exchange(http: UpstreamHttp, flow: Flow, code: String): JsonObject {
        if (code.isEmpty() || code.length > 8192 || code.any { it.code < 0x20 }) invalid()
        val form = listOf(
            "client_id" to CLIENT_ID,
            "grant_type" to "authorization_code",
            "code" to code,
            "code_verifier" to flow.verifier,
            "redirect_uri" to flow.callback,
        ).joinToString("&") { (name, value) -> "$name=" + encode(value) }
        val value = send(
            http,
            OutboundRequest(
                method = "POST",
                url = TOKEN,
                headers = mapOf(
                    "content-type" to "application/x-www-form-urlencoded",
                    "accept" to "application/json",
                    "dpop" to dpopProof(flow),
                ),
                body = form,
                timeoutMs = REQUEST_TIMEOUT_MS,
            ),
        )
        val body = value.value
        val credentials = body["credentials"] as? JsonObject ?: body
        val secret = buildJsonObject {
            put("access_key_id", required(credentials, "access_key_id"))
            put("secret_access_key", required(credentials, "secret_access_key"))
            put("security_token", required(credentials, "security_token"))
            put("expires_at", required(credentials, "expiration"))
            put("refresh_token", body.string("refresh_token")?.takeIf { it.isNotEmpty() } ?: required(credentials, "refresh_token"))
            put("oauth_context", flow.context())
            put("login_type", "WEB")
        }
        return material(http, flow, secret, refreshable = true)
    }

    private suspend fun ticket(http: UpstreamHttp, flow: Flow, ticketSecret: String): JsonObject {
        val url = "$ORIGIN/snap-manager/v1/login/ticket?ticket_id=" + encode(flow.ticket) +
            "&secret=" + encode(ticketSecret)
        val response = send(http, OutboundRequest(
            method = "GET",
            url = url,
            headers = mapOf(
                "accept" to "application/json",
                "plugin-name" to PLUGIN_NAME,
                "plugin-version" to PLUGIN_VERSION,
            ),
            timeoutMs = REQUEST_TIMEOUT_MS,
        ), allowPending = true)
        if (response.status in setOf(202, 404)) return buildJsonObject { }
        val value = response.value
        val credential = value["credential"] as? JsonObject ?: invalid()
        val secret = buildJsonObject {
            put("access_key_id", required(credential, "access"))
            put("secret_access_key", required(credential, "secret"))
            put("security_token", required(credential, "securitytoken"))
            put("expires_at", required(credential, "expires_at"))
            put("domain_id", required(value, "domain_id"))
            put("user_id", required(value, "user_id"))
            put("user_name", value.string("user_name").orEmpty())
            put("login_type", "WEB")
            put("refresh_token", "")
        }
        return material(http, flow, secret, refreshable = false)
    }

    private suspend fun material(http: UpstreamHttp, flow: Flow, secret: JsonObject, refreshable: Boolean): JsonObject {
        val identity = fetchIdentity(http, secret)
        val domain = required(identity, "account_id")
        val user = required(identity, "principal_id")
        val name = identity.string("principal_urn")
            ?.split('/', ':')?.lastOrNull()?.takeIf { it.isNotEmpty() } ?: "CodeArts"
        val expires = CodeArtsSigning.rfc3339(secret.string("expires_at")) ?: invalid()
        val refreshExpires = secret.string("refresh_token")?.let { CodeArtsSigning.jwtExp(it) }
        val full = buildJsonObject {
            secret.forEach { (key, value) -> put(key, value) }
            put("domain_id", domain)
            put("user_id", user)
            put("user_name", name)
        }
        val public = buildJsonObject {
            put("name", name)
            put("userId", user)
            put("domainId", domain)
            put("expiresAt", expires)
            put("accessTokenExpiresAt", expires)
            if (refreshExpires != null) put("refreshTokenExpiresAt", refreshExpires) else put("refreshTokenExpiresAt", JsonNull)
            put("hasAccessToken", true)
            put("hasRefreshToken", refreshable)
            put("canRefresh", refreshable)
            if (refreshable) put("refreshStatus", "ready")
            else put("importWarning", "本次使用临时登录兜底，约一小时到期后需要重新登录")
        }
        return buildJsonObject {
            put("identity", "codearts-$domain-$user")
            put("secret", full)
            put("public", public)
            put("desktop", false)
        }
    }

    private suspend fun fetchIdentity(http: UpstreamHttp, secret: JsonObject): JsonObject {
        val headers = CodeArtsSigning.signSdk(
            method = "GET",
            canonicalPath = "/v5/caller-identity",
            query = "",
            body = ByteArray(0),
            accessKey = required(secret, "access_key_id"),
            secretKey = required(secret, "secret_access_key"),
            extra = mapOf(
                "accept" to "application/json",
                "content-type" to "application/json",
                "x-sdk-date" to CodeArtsSigning.sdkDate(),
                "x-security-token" to required(secret, "security_token"),
            ),
        )
        return send(http, OutboundRequest(method = "GET", url = IDENTITY, headers = headers, timeoutMs = REQUEST_TIMEOUT_MS)).value
    }

    // ---- 回调解析 ----

    private fun parseCallback(flow: Flow, raw: String): JsonObject {
        if (raw.length > 16 * 1024 || raw.contains('\\') || raw.any { it.code < 0x20 }) invalid()
        val url = runCatching { java.net.URI(raw) }.getOrElse { invalid() }
        if (!url.scheme.equals("http", true) || url.host !in setOf("127.0.0.1", "localhost", "[::1]", "::1")) invalid()
        if (url.port != flow.port || url.path != "/oauth/callback" || url.userInfo != null || url.fragment != null) invalid()
        val values = LinkedHashMap<String, String>()
        val query = url.rawQuery.orEmpty()
        for (item in query.split('&').filter { it.isNotEmpty() }) {
            val name = URLDecoder.decode(item.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(item.substringAfter('=', ""), "UTF-8")
            if (values.size >= 32 || name.length > 128 || value.length > 8192) invalid()
            if (name.any { it.code < 0x20 } || value.any { it.code < 0x20 }) invalid()
            if (values.put(name, value) != null) invalid()
        }
        val material = listOf("code", "secret").any { values[it]?.isNotEmpty() == true }
        val rejected = listOf("error", "error_code").any { values[it]?.isNotEmpty() == true } ||
            values["error_description"]?.isNotEmpty() == true
        if (!material && !rejected) invalid()
        if (rejected) return buildJsonObject { put("error", "authorization_rejected") }
        values["redirect"]?.let {
            if (it.contains('\r') || it.contains('\n') || !trusted(it)) invalid()
        }
        return buildJsonObject { values.forEach { (name, value) -> put(name, value) } }
    }

    private fun trusted(raw: String): Boolean {
        val url = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
        if (!url.scheme.equals("https", true)) return false
        if (url.userInfo != null) return false
        if (url.port != -1 && url.port != 443) return false
        val host = url.host ?: return false
        return host == "huaweicloud.com" || host.endsWith(".huaweicloud.com")
    }

    // ---- 本机回调监听 ----

    private fun listen(flow: Flow) {
        try {
            flow.server.soTimeout = 5_000
            val slots = java.util.concurrent.Semaphore(4)
            while (!flow.server.isClosed && !flow.progress.cancelled && flow.until > System.currentTimeMillis()) {
                val socket = runCatching { flow.server.accept() }.getOrNull() ?: break
                if (!socket.inetAddress.isLoopbackAddress) {
                    runCatching { socket.close() }
                    continue
                }
                if (!slots.tryAcquire()) {
                    runCatching { socket.close() }
                    continue
                }
                Thread({
                    try {
                        serve(flow, socket)
                    } finally {
                        slots.release()
                    }
                }, "a2a-codearts-cb-${flow.flowId}").apply { isDaemon = true }.start()
            }
        } finally {
            runCatching { flow.server.close() }
        }
    }

    private fun serve(flow: Flow, socket: java.net.Socket) {
        socket.use { client ->
            client.soTimeout = 5_000
            val reader = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val line = reader.readLine() ?: return
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isEmpty()) break
            }
            val parts = line.split(' ').filter { it.isNotEmpty() }
            if (parts.size < 2 || !parts[0].equals("GET", true)) return
            val path = parts[1]
            if (!path.startsWith("/oauth/callback?")) {
                respond(client, 404, null)
                return
            }
            val values = runCatching { parseCallback(flow, flow.callback.substringBefore("/oauth/callback") + path) }
                .getOrElse {
                    respond(client, 400, null)
                    return
                }
            val redirect = values.string("redirect")?.takeIf { trusted(it) }
            flow.progress.incoming.offer(values)
            if (redirect != null) respond(client, 307, redirect) else respond(client, 200, null)
        }
    }

    private fun respond(client: java.net.Socket, status: Int, location: String?) {
        val body = if (status == 200) {
            "<!doctype html><meta charset=\"utf-8\"><title>登录完成</title><p>登录已完成，请返回 Agent2API。"
        } else {
            null
        }
        val head = StringBuilder()
        head.append("HTTP/1.1 $status ").append(
            when (status) {
                307 -> "Temporary Redirect"
                404 -> "Not Found"
                400 -> "Bad Request"
                else -> "OK"
            },
        ).append("\r\n")
        if (location != null) head.append("Location: ").append(location).append("\r\n")
        if (body != null) {
            head.append("Content-Type: text/html; charset=utf-8\r\n")
            head.append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n")
        } else {
            head.append("Content-Length: 0\r\n")
        }
        head.append("Connection: close\r\n\r\n")
        val out = client.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        if (body != null) out.write(body.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    // ---- 收发 ----

    private class Response(val status: Int, val value: JsonObject)

    private suspend fun send(
        http: UpstreamHttp,
        request: OutboundRequest,
        allowPending: Boolean = false,
    ): Response {
        val response = runCatching { http.execute(request) }
            .getOrElse { throw CodeArtsLoginException("CodeArts 上游不可达：${it.message}") }
        if (response.status in setOf(202, 404) && allowPending) {
            return Response(response.status, JsonObject(emptyMap()))
        }
        var total = 0
        val bytes = response.body.fold(ByteArray(0)) { acc, chunk ->
            total += chunk.size
            if (total > RESPONSE_LIMIT) invalid()
            acc + chunk
        }
        val value = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }
            .getOrElse { invalid() }
        if (response.status !in 200..299 || value["error"] != null) invalid()
        return Response(response.status, value)
    }

    // ---- 工具 ----

    private fun required(root: JsonObject, name: String): String =
        root.string(name)?.takeIf { it.isNotEmpty() } ?: invalid()

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun invalid(): Nothing = throw CodeArtsLoginException(
        "CodeArts 登录流程失效或未完成，请重新发起；没有复用旧授权码或公开凭据",
    )
}

private fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull
