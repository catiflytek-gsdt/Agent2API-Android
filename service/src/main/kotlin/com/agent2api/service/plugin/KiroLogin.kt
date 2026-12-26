package com.agent2api.service.plugin

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import kotlinx.coroutines.flow.fold
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64

/**
 * Kiro 两阶段 PKCE 登录的宿主侧实现（对应桌面端 login/managed/kiro 下的子模块）。
 *
 * 与桌面端一致：插件只负责把真实授权链接交给宿主展示，宿主负责
 * 1. 校验授权链接的来源、state、PKCE challenge 与回调地址；
 * 2. 用本机回环收到的回调拼出「原本次回调」证明，拒绝插件伪造的候选正文；
 * 3. 用真实的授权码换取令牌、查询固定用户信息，归一化出账号 JSON。
 *
 * 本文件只做纯逻辑与上游请求，不持有会话状态；会话由 [PluginLoginHost] 持有。
 */
object KiroLogin {

    const val PORTAL_PROFILE = "kiro.portal.v1"
    const val AWS_PROFILE = "kiro.aws.v1"
    const val PORTAL_ORIGIN = "https://app.kiro.dev"
    const val SOCIAL_TOKEN_ENDPOINT = "https://prod.us-east-1.auth.desktop.kiro.dev/oauth/token"
    private const val BUILDER_PROFILE = "arn:aws:codewhisperer:us-east-1:638616132270:profile/AAAACCCCXXXX"
    private const val US_BASE = "https://management.us-east-1.kiro.dev"
    private const val EU_BASE = "https://management.eu-central-1.kiro.dev"
    private const val TOKEN_LIMIT = 128 * 1024
    private const val PROFILE_LIMIT = 2 * 1024 * 1024
    private const val MAX_TOKEN = 8192
    private const val MAX_PROFILE = 2048
    private const val MAX_EMAIL = 400
    private const val MAX_PLAN = 200

    /** `aws_oidc::REGIONS` 与 `ORIGINS` 一一对应。 */
    private val AWS_REGIONS = listOf(
        "us-east-1", "eu-central-1", "af-south-1", "ap-east-1", "ap-east-2",
        "ap-northeast-1", "ap-northeast-2", "ap-northeast-3", "ap-south-1", "ap-south-2",
        "ap-southeast-1", "ap-southeast-2", "ap-southeast-3", "ap-southeast-4", "ap-southeast-5",
        "ap-southeast-6", "ap-southeast-7", "ca-central-1", "ca-west-1", "eu-central-2",
        "eu-north-1", "eu-south-1", "eu-south-2", "eu-west-1", "eu-west-2", "eu-west-3",
        "il-central-1", "me-central-1", "me-south-1", "mx-central-1", "sa-east-1",
        "us-east-2", "us-west-1", "us-west-2",
    )

    val AWS_ORIGINS: List<String> = AWS_REGIONS.map { "https://oidc.$it.amazonaws.com" }

    fun tokenRegion(endpoint: String): String? {
        val origin = endpoint.removeSuffix("/token")
        val index = AWS_ORIGINS.indexOf(origin)
        return if (index >= 0) AWS_REGIONS[index] else null
    }

    fun originForRegion(region: String): String? {
        val index = AWS_REGIONS.indexOf(region)
        return if (index >= 0) AWS_ORIGINS[index] else null
    }

    enum class Phase(val path: String, val host: String, val callbackPaths: List<String>) {
        PORTAL("/signin", "localhost", listOf("/signin/callback", "/oauth/callback")),
        AWS("/authorize", "127.0.0.1", listOf("/oauth/callback")),
    }

    enum class Outcome { SOCIAL, AWS }

    class KiroLoginException(message: String, val code: String = "kiro_login_invalid") : Exception(message)

    private fun invalid(message: String, code: String = "kiro_login_invalid"): Nothing =
        throw KiroLoginException(message, code)

    /** 32 字节随机串，用作 Kiro 授权链接里的 state（与流程围栏 `expected` 分开）。 */
    fun nonce(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun phaseOf(profile: String): Phase? = when (profile) {
        PORTAL_PROFILE -> Phase.PORTAL
        AWS_PROFILE -> Phase.AWS
        else -> null
    }

    data class Publication(val origin: String, val challenge: String, val clientId: String?)

    data class TerminalProof(
        val outcome: Outcome,
        val code: String,
        val challenge: String,
        val authorizationOrigin: String,
        val loginProvider: String,
        val clientId: String?,
        val redirect: String,
        val endpoint: String,
    )

    sealed interface CallbackFacts {
        /** 授权方明确拒绝。 */
        data class Refused(val loginProvider: String?) : CallbackFacts

        /** 拿到授权码，可进入兑换。 */
        data class Code(val proof: TerminalProof) : CallbackFacts

        /** 门户阶段还需要再跳一次真正的身份提供方。 */
        data class Choice(val loginProvider: String, val nextOrigin: String) : CallbackFacts
    }

    // ---- URL 校验 ----

    private fun parseUrl(raw: String): URI {
        if (raw.isEmpty() || raw.length > 8192 || raw.contains('\\') ||
            raw.any { it.isISOControl() || it.isWhitespace() }
        ) {
            invalid("授权地址无效")
        }
        var index = 0
        val bytes = raw.toByteArray(Charsets.UTF_8)
        while (index < bytes.size) {
            if (bytes[index] == '%'.code.toByte()) {
                if (index + 2 >= bytes.size ||
                    !bytes[index + 1].toInt().toChar().isHexDigit() ||
                    !bytes[index + 2].toInt().toChar().isHexDigit()
                ) {
                    invalid("授权地址编码无效")
                }
                index += 3
            } else {
                index += 1
            }
        }
        val uri = runCatching { URI(raw) }.getOrElse { invalid("授权地址无效") }
        if (uri.userInfo != null || uri.fragment != null) invalid("授权地址不允许携带用户信息或片段")
        return uri
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun originOf(uri: URI): String {
        val scheme = uri.scheme ?: return ""
        val host = uri.host ?: return ""
        val port = uri.port
        return if (port == -1 || port == 443) "$scheme://$host" else "$scheme://$host:$port"
    }

    private fun queryOf(raw: String): Map<String, String> {
        val at = raw.indexOf('?')
        if (at < 0) invalid("授权地址缺少查询参数")
        val fields = LinkedHashMap<String, String>()
        raw.substring(at + 1).split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val eq = pair.indexOf('=')
            val key = URLDecoder.decode(if (eq < 0) pair else pair.substring(0, eq), "UTF-8")
            val value = if (eq < 0) "" else URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            if (fields.size >= 32 || key.isEmpty() || key.length > 128 || value.length > 8192 ||
                key.any { it.isISOControl() } || value.any { it.isISOControl() }
            ) {
                invalid("授权地址查询参数无效")
            }
            if (fields.put(key, value) != null) invalid("授权地址查询参数重复")
        }
        return fields
    }

    private fun required(fields: Map<String, String>, key: String, limit: Int): String =
        fields[key]?.takeIf { it.isNotEmpty() && it.length <= limit && it.none { ch -> ch.isISOControl() || ch.isWhitespace() } }
            ?: invalid("授权地址缺少 $key")

    private fun allowed(fields: Map<String, String>, names: List<String>) {
        if (fields.keys.any { it !in names }) invalid("授权地址携带了未知参数")
    }

    /** 校验插件交来的授权链接，产出本次登录的固定来源与 challenge。 */
    fun authorization(raw: String, phase: Phase, port: Int, state: String): Publication {
        val uri = parseUrl(raw)
        if (uri.scheme != "https" || (uri.port != -1 && uri.port != 443)) invalid("授权地址必须是 HTTPS")
        val origin = originOf(uri)
        val allowedOrigin = when (phase) {
            Phase.PORTAL -> origin == PORTAL_ORIGIN
            Phase.AWS -> origin in AWS_ORIGINS
        }
        if (!allowedOrigin) invalid("授权地址来源不被信任")
        if (uri.path != phase.path) invalid("授权地址路径不符合阶段要求")
        if (raw.substringBefore('?') != origin + uri.path) invalid("授权地址来源与正文不一致")

        val fields = queryOf(raw)
        if (required(fields, "state", 4096) != state) invalid("授权地址 state 与本次登录不一致")
        if (required(fields, "redirect_uri", 8192) != redirectFor(phase, port)) invalid("授权地址回调地址不一致")
        if (required(fields, "code_challenge_method", 32) != "S256") invalid("只接受 S256 PKCE")
        val challenge = required(fields, "code_challenge", 43)
        if (challenge.length != 43 || challenge.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) {
            invalid("code_challenge 格式无效")
        }
        val clientId = when (phase) {
            Phase.PORTAL -> {
                allowed(fields, listOf("state", "redirect_uri", "code_challenge", "code_challenge_method", "redirect_from"))
                if (required(fields, "redirect_from", 32) != "KiroIDE") invalid("门户授权缺少 KiroIDE 来源")
                null
            }
            Phase.AWS -> {
                allowed(fields, listOf("response_type", "client_id", "redirect_uri", "scopes", "state", "code_challenge", "code_challenge_method"))
                if (required(fields, "response_type", 16) != "code") invalid("AWS 授权只接受 authorization code")
                required(fields, "client_id", 4096)
                required(fields, "scopes", 8192)
                required(fields, "client_id", 4096)
            }
        }
        return Publication(origin = origin, challenge = challenge, clientId = clientId)
    }

    /** 授权链接的 `redirect_uri`。门户阶段是根地址，AWS 阶段是回环回调。 */
    fun redirectFor(phase: Phase, port: Int): String = when (phase) {
        Phase.PORTAL -> "http://localhost:$port"
        Phase.AWS -> "http://127.0.0.1:$port/oauth/callback"
    }

    /** 该阶段需要接收的本机回调地址。 */
    fun callbacksFor(phase: Phase, port: Int): List<String> = when (phase) {
        Phase.PORTAL -> listOf(
            "http://localhost:$port/signin/callback",
            "http://localhost:$port/oauth/callback",
        )
        Phase.AWS -> listOf("http://127.0.0.1:$port/oauth/callback")
    }

    fun callbackFor(phase: Phase, port: Int): String = callbacksFor(phase, port).first()

    /** 解析本机回环收到的回调，按阶段产出证明或下一步。 */
    fun callbackFacts(
        phase: Phase,
        port: Int,
        raw: String,
        expectedState: String,
        awsLoginProvider: String?,
        publication: Publication?,
    ): CallbackFacts {
        val uri = parseUrl(raw)
        if (uri.scheme != "http" || uri.port != port) invalid("回调来源不是本次回环")
        if (uri.host != phase.host) invalid("回调来源主机不符合阶段要求")
        if (!phase.callbackPaths.any { it == uri.path }) invalid("回调路径不符合阶段要求")
        val fields = queryOf(raw)
        if (required(fields, "state", 4096) != expectedState) invalid("回调 state 与本次登录不一致")

        if (fields.containsKey("error")) {
            allowed(fields, listOf("state", "error", "error_description", "error_uri", "login_option"))
            required(fields, "error", 256)
            val option = fields["login_option"]
            if (option != null && option !in listOf("google", "github", "builderid", "awsidc", "internal")) {
                invalid("回调携带了未知登录方式")
            }
            if (phase == Phase.AWS && option != null) invalid("AWS 阶段不接受 login_option")
            return CallbackFacts.Refused(option)
        }

        return when (phase) {
            Phase.AWS -> {
                allowed(fields, listOf("state", "code"))
                val code = required(fields, "code", 4096)
                val provider = awsLoginProvider?.takeIf { it in listOf("builderid", "enterprise", "internal") }
                    ?: invalid("AWS 阶段缺少登录方式")
                val pub = publication ?: invalid("回调早于授权链接")
                CallbackFacts.Code(
                    TerminalProof(
                        outcome = Outcome.AWS,
                        code = code,
                        challenge = pub.challenge,
                        authorizationOrigin = pub.origin,
                        loginProvider = provider,
                        clientId = pub.clientId ?: invalid("AWS 阶段缺少 client_id"),
                        redirect = "http://127.0.0.1:$port/oauth/callback",
                        endpoint = "${pub.origin}/token",
                    ),
                )
            }
            Phase.PORTAL -> when (val option = required(fields, "login_option", 32)) {
                "google", "github" -> {
                    allowed(fields, listOf("state", "login_option", "code"))
                    val code = required(fields, "code", 4096)
                    val provider = if (option == "google") "google" else "github"
                    val pub = publication ?: invalid("回调早于授权链接")
                    CallbackFacts.Code(
                        TerminalProof(
                            outcome = Outcome.SOCIAL,
                            code = code,
                            challenge = pub.challenge,
                            authorizationOrigin = pub.origin,
                            loginProvider = provider,
                            clientId = null,
                            redirect = redirectFor(Phase.PORTAL, port),
                            endpoint = SOCIAL_TOKEN_ENDPOINT,
                        ),
                    )
                }
                "builderid", "awsidc", "internal" -> {
                    allowed(fields, listOf("state", "login_option", "issuer_url", "idc_region"))
                    val region = required(fields, "idc_region", 32)
                    val nextOrigin = originForRegion(region) ?: invalid("未知的认证目录区域")
                    val issuer = parseUrl(required(fields, "issuer_url", 4096))
                    if (issuer.scheme != "https" || issuer.host.isNullOrEmpty() ||
                        (issuer.port != -1 && issuer.port != 443) || issuer.rawQuery != null
                    ) {
                        invalid("issuer_url 无效")
                    }
                    val provider = when (option) {
                        "builderid" -> "builderid"
                        "awsidc" -> "enterprise"
                        else -> "internal"
                    }
                    CallbackFacts.Choice(provider, nextOrigin)
                }
                else -> invalid("门户回调携带了未知登录方式")
            }
        }
    }

    // ---- 兑换输入校验 ----

    data class PreparedExchange(
        val body: String,
        val endpoint: String,
        val code: String,
        val verifier: String,
        val challenge: String,
        val loginProvider: String,
        val clientId: String?,
        val clientSecret: String?,
        val deadlineAtMs: Long,
    )

    /**
     * 校验插件交来的兑换正文：字段集合必须与本次证明完全一致，且 verifier 的 S256 结果必须等于
     * 授权链接里的 challenge。任何不一致都不发送授权码。
     */
    fun prepare(body: String, proof: TerminalProof, deadlineAtMs: Long): PreparedExchange {
        if (body.isEmpty() || body.length > TOKEN_LIMIT) invalid("兑换正文为空或过大")
        if (System.currentTimeMillis() >= deadlineAtMs) invalid("本次登录已过期")
        val fields = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject }
            .getOrElse { invalid("兑换正文不是 JSON 对象") }
        val expected = when (proof.outcome) {
            Outcome.SOCIAL -> listOf("code", "code_verifier", "redirect_uri")
            Outcome.AWS -> listOf("clientId", "clientSecret", "grantType", "redirectUri", "code", "codeVerifier")
        }
        if (fields.keys != expected.toSet()) invalid("兑换正文字段与本次授权不一致")
        if (text(fields, "code", 4096) != proof.code) invalid("兑换正文授权码与本次回调不一致")

        val (verifierName, redirectName) = when (proof.outcome) {
            Outcome.SOCIAL -> "code_verifier" to "redirect_uri"
            Outcome.AWS -> "codeVerifier" to "redirectUri"
        }
        val verifier = text(fields, verifierName, 128)
        if (verifier.length < 43 || verifier.any { !(it.isLetterOrDigit() || it in "-._~") }) {
            invalid("PKCE verifier 格式无效")
        }
        if (s256(verifier) != proof.challenge) invalid("PKCE verifier 与授权链接的 challenge 不一致")
        if (text(fields, redirectName, 8192) != proof.redirect) invalid("兑换回调地址与本次授权不一致")

        val clientSecret = if (proof.outcome == Outcome.AWS) {
            if (text(fields, "clientId", 4096) != (proof.clientId ?: invalid("缺少 clientId"))) {
                invalid("clientId 与本次授权不一致")
            }
            if (text(fields, "grantType", 32) != "authorization_code") invalid("只接受 authorization_code")
            text(fields, "clientSecret", 8192)
        } else {
            null
        }
        return PreparedExchange(
            body = body,
            endpoint = proof.endpoint,
            code = proof.code,
            verifier = verifier,
            challenge = proof.challenge,
            loginProvider = proof.loginProvider,
            clientId = proof.clientId,
            clientSecret = clientSecret,
            deadlineAtMs = deadlineAtMs,
        )
    }

    private fun text(fields: JsonObject, name: String, limit: Int): String =
        fields[name]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotEmpty() && it.length <= limit && it.none { ch -> ch.isISOControl() || ch.isWhitespace() } }
            ?: invalid("兑换正文字段 $name 无效")

    private val JsonPrimitive.contentOrNull: String?
        get() = if (this is JsonPrimitive && this.isString) content else null

    fun s256(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))

    /** 桌面端用 `KiroIDE-1.1.70-<64 位 hex>` 作为 UA，安卓侧用固定指纹派生同形状的标识。 */
    val USER_AGENT: String = "KiroIDE-1.1.70-" + MessageDigest.getInstance("SHA-256")
        .digest("agent2api-android".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    // ---- 上游兑换与账号归一化 ----

    suspend fun exchange(http: UpstreamHttp, prepared: PreparedExchange): JsonObject {
        if (prepared.endpoint != SOCIAL_TOKEN_ENDPOINT && tokenRegion(prepared.endpoint) == null) {
            invalid("令牌地址不被信任")
        }
        val tokenBytes = send(
            http = http,
            request = OutboundRequest(
                method = "POST",
                url = prepared.endpoint,
                headers = mapOf(
                    "accept" to "application/json",
                    "content-type" to "application/json",
                    "user-agent" to USER_AGENT,
                ),
                body = prepared.body,
                timeoutMs = 25_000,
            ),
            limit = TOKEN_LIMIT,
            expected = prepared.endpoint,
        )
        val token = parseToken(tokenBytes.first, tokenBytes.second)

        val region = profileRegion(prepared, token)
        val profileArn = profileArnOf(prepared, token, region)
        val base = if (region == "eu-central-1") EU_BASE else US_BASE
        var url = "$base/Get-Usage-Limits?origin=KIRO_CLI&resourceType=CREDIT&isEmailRequired=true"
        if (profileArn.isNotEmpty()) url += "&profileArn=" + encodeQuery(profileArn)
        if (containsSecret(url, prepared, token)) invalid("用户信息查询地址泄露了凭据")

        val profileBytes = send(
            http = http,
            request = OutboundRequest(
                method = "GET",
                url = url,
                headers = mapOf(
                    "accept" to "application/json",
                    "content-type" to "application/json",
                    "authorization" to "Bearer ${token.access}",
                ),
                timeoutMs = 15_000,
            ),
            limit = PROFILE_LIMIT,
            expected = url,
        )
        val profile = parseProfile(profileBytes.first, profileBytes.second, token)
        return account(prepared, token, profile, region, profileArn)
    }

    private suspend fun send(
        http: UpstreamHttp,
        request: OutboundRequest,
        limit: Int,
        expected: String,
    ): Pair<Int, ByteArray> {
        val response = runCatching { http.execute(request) }
            .getOrElse { throw KiroLoginException("Kiro 上游不可达：${it.message}", "kiro_network_error") }
        if (response.headers.entries.any { it.key.equals("location", ignoreCase = true) }) {
            invalid("Kiro 上游返回了重定向")
        }
        val contentType = response.headers.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value
        if (contentType != null && (contentType.contains("text/html") || contentType.contains("application/xhtml+xml"))) {
            invalid("Kiro 上游返回了网页而不是 JSON")
        }
        var total = 0
        val bytes = response.body.fold(ByteArray(0)) { acc, chunk ->
            total += chunk.size
            if (total > limit) invalid("Kiro 上游响应超出大小限制")
            acc + chunk
        }
        return response.status to bytes
    }

    data class Token(
        val access: String,
        val refresh: String?,
        val expiresAtMs: Long?,
        val profile: String?,
    )

    fun parseToken(status: Int, raw: ByteArray): Token {
        if (status !in 200..299) invalid("Kiro 令牌响应状态异常", "kiro_token_response_invalid")
        val root = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw.decodeToString()).jsonObject }
            .getOrElse { invalid("Kiro 令牌响应不是 JSON", "kiro_token_response_invalid") }
        if (!root["error"].isAbsentOrNull) invalid("Kiro 令牌响应带有错误", "kiro_token_response_invalid")
        val access = tokenAlias(root, listOf("accessToken", "access_token"), required = true)
            ?: invalid("Kiro 令牌响应缺少访问令牌", "kiro_token_response_invalid")
        if (access.startsWith("ksk_")) invalid("Kiro 令牌响应不是可兑换的访问令牌", "kiro_token_response_invalid")
        val refresh = tokenAlias(root, listOf("refreshToken", "refresh_token"), required = false)
        val expires = expiry(root)
        val profile = profileAlias(root)
        val token = Token(access, refresh, expires, profile)
        if (profile != null && token.containsSecret(profile)) {
            invalid("Kiro 令牌响应把凭据写进了 profileArn", "kiro_token_response_invalid")
        }
        return token
    }

    data class Profile(val email: String, val plan: String?)

    fun parseProfile(status: Int, raw: ByteArray, token: Token): Profile {
        if (status !in 200..299) invalid("Kiro 用户信息响应状态异常", "kiro_profile_response_invalid")
        val root = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw.decodeToString()).jsonObject }
            .getOrElse { invalid("Kiro 用户信息响应不是 JSON", "kiro_profile_response_invalid") }
        if (!root["error"].isAbsentOrNull) invalid("Kiro 用户信息响应带有错误", "kiro_profile_response_invalid")
        val user = root["userInfo"] as? JsonObject
            ?: invalid("Kiro 用户信息响应缺少 userInfo", "kiro_profile_response_invalid")
        val email = (user["email"] as? JsonPrimitive)?.contentOrNull?.takeIf { validEmail(it) }
            ?: invalid("Kiro 用户信息响应缺少有效邮箱", "kiro_profile_response_invalid")
        if (token.containsSecret(email)) invalid("Kiro 用户信息把凭据写进了邮箱", "kiro_profile_response_invalid")
        return Profile(email, plan(root, token))
    }

    private fun plan(root: JsonObject, token: Token): String? {
        val subscription = root["subscriptionInfo"] ?: return null
        if (subscription is JsonNull) return null
        if (subscription !is JsonObject) invalid("Kiro 订阅信息无效", "kiro_profile_response_invalid")
        val titleElement = subscription["subscriptionTitle"] ?: return null
        if (titleElement is JsonNull) return null
        val title = (titleElement as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.length <= MAX_PLAN && it.none { ch -> ch.isISOControl() } }
            ?: invalid("Kiro 订阅标题无效", "kiro_profile_response_invalid")
        if (token.containsSecret(title)) invalid("Kiro 订阅标题泄露了凭据", "kiro_profile_response_invalid")
        val normalized = title.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString(" ") { word ->
                if (word.equals("kiro", ignoreCase = true)) "Kiro"
                else word[0].uppercase() + word.substring(1)
            }
        if (normalized.length > MAX_PLAN || token.containsSecret(normalized)) {
            invalid("Kiro 套餐名无效", "kiro_profile_response_invalid")
        }
        return normalized.ifEmpty { null }
    }

    private fun profileRegion(prepared: PreparedExchange, token: Token): String {
        if (prepared.endpoint == SOCIAL_TOKEN_ENDPOINT) return "us-east-1"
        val region = tokenRegion(prepared.endpoint) ?: invalid("令牌地址不被信任")
        return if (region.startsWith("eu-")) "eu-central-1" else "us-east-1"
    }

    private fun profileArnOf(prepared: PreparedExchange, token: Token, region: String): String {
        var effective = region
        val profile = token.profile.orEmpty()
        if (containsSecret(profile, prepared, token)) invalid("profileArn 泄露了凭据")
        if (profile.isNotEmpty()) {
            val parts = profile.split(':')
            if (parts.size != 6 || parts[0] != "arn" || parts[1] != "aws" || parts[2] != "codewhisperer" ||
                parts[3] !in listOf("us-east-1", "eu-central-1") || parts[4].isEmpty() ||
                !parts[5].startsWith("profile/") || parts[5].length <= 8
            ) {
                invalid("profileArn 格式无效")
            }
            effective = parts[3]
        } else if (prepared.loginProvider == "builderid") {
            return BUILDER_PROFILE
        }
        return if (effective == region) profile else profile
    }

    fun account(
        prepared: PreparedExchange,
        token: Token,
        profile: Profile,
        region: String,
        profileArn: String,
    ): JsonObject {
        val channel = prepared.loginProvider
        if (channel !in listOf("google", "github", "builderid", "enterprise", "internal")) {
            invalid("不支持的登录方式")
        }
        if (region !in listOf("us-east-1", "eu-central-1")) invalid("不支持的 Kiro 业务区域")
        token.expiresAtMs?.let { if (it <= System.currentTimeMillis()) invalid("上游令牌已过期") }
        val method = if (prepared.clientId != null) "idc" else "social"
        val authRegion = if (method == "idc") {
            tokenRegion(prepared.endpoint) ?: invalid("令牌地址不被信任")
        } else {
            region
        }
        if ((method == "social") != (channel == "google" || channel == "github")) {
            invalid("登录方式与兑换通道不一致")
        }
        val identity = "kiro:${profile.email.lowercase()}:$channel"
        if (identity.length > 512) invalid("账号标识过长")
        val name = "${profile.email} ($channel)".take(100)
        val tail = token.access.takeLast(4)

        val secret = buildJsonObject {
            put("method", method)
            put("access", token.access)
            put("refresh", token.refresh.orEmpty())
            token.expiresAtMs?.let { put("expires", it) }
            put("region", authRegion)
            put("profileArn", profileArn)
            put("clientId", prepared.clientId.orEmpty())
            put("clientSecret", prepared.clientSecret.orEmpty())
            put("tokenURL", "")
            put("loginProvider", channel)
            put("uid", channel)
            put("accountId", profile.email)
            put("plan", profile.plan.orEmpty())
            put("source", "")
            put("name", name)
            put("identitySeed", "")
        }
        val public = buildJsonObject {
            put("name", name)
            put("accountId", profile.email)
            put("uid", channel)
            put("hasCredentials", true)
            put("hasRefreshToken", token.refresh != null)
            put("desktop", false)
            put("available", true)
            put("tokenTail", tail)
            token.expiresAtMs?.let { put("expiresAt", it) }
            profile.plan?.let { put("plan", it) }
        }
        if (containsSecret(public.toString(), prepared, token) || containsSecret(identity, prepared, token) ||
            containsSecret(name, prepared, token) || containsSecret(profile.email, prepared, token) ||
            profile.plan?.let { containsSecret(it, prepared, token) } == true
        ) {
            invalid("账号公开信息泄露了凭据")
        }
        return buildJsonObject {
            put("identity", identity)
            put("desktop", false)
            put("secret", secret)
            put("public", public)
        }
    }

    private fun containsSecret(text: String, prepared: PreparedExchange, token: Token): Boolean {
        val lower = text.lowercase()
        val candidates = buildList {
            add(token.access)
            token.refresh?.let { add(it) }
            prepared.clientSecret?.let { add(it) }
            add(prepared.code)
            add(prepared.verifier)
            add(prepared.challenge)
        }
        return candidates.any { secret ->
            if (secret.isEmpty()) return@any false
            lower.contains(secret.lowercase()) || lower.contains(encodeQuery(secret).lowercase())
        }
    }

    private fun encodeQuery(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    private fun tokenAlias(root: JsonObject, aliases: List<String>, required: Boolean): String? {
        var found: String? = null
        aliases.forEach { alias ->
            val element = root[alias] ?: return@forEach
            val text = (element as? JsonPrimitive)?.contentOrNull?.takeIf { validToken(it) }
                ?: invalid("Kiro 令牌字段 $alias 无效", "kiro_token_response_invalid")
            if (found != null && found != text) invalid("Kiro 令牌字段别名冲突", "kiro_token_response_invalid")
            found = text
        }
        if (required && found == null) invalid("Kiro 令牌响应缺少必需字段", "kiro_token_response_invalid")
        return found
    }

    private fun expiry(root: JsonObject): Long? {
        var seconds: Long? = null
        var sawNull = false
        listOf("expiresIn", "expires_in").forEach { alias ->
            val element = root[alias] ?: return@forEach
            if (element is JsonNull) {
                sawNull = true
                return@forEach
            }
            val value = (element as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it > 0 }
                ?: invalid("Kiro 令牌期限无效", "kiro_token_response_invalid")
            if (seconds != null && seconds != value) invalid("Kiro 令牌期限冲突", "kiro_token_response_invalid")
            seconds = value
        }
        if (sawNull && seconds != null) invalid("Kiro 令牌期限冲突", "kiro_token_response_invalid")
        val value = seconds ?: return null
        val now = System.currentTimeMillis()
        val expires = value * 1000 + now
        if (expires <= now) invalid("Kiro 令牌期限无效", "kiro_token_response_invalid")
        return expires
    }

    private fun profileAlias(root: JsonObject): String? {
        var found: String? = null
        var sawNull = false
        listOf("profileArn", "profile_arn").forEach { alias ->
            val element = root[alias] ?: return@forEach
            if (element is JsonNull) {
                sawNull = true
                return@forEach
            }
            val text = (element as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.length <= MAX_PROFILE && it.none { ch -> ch.isISOControl() || ch.isWhitespace() } }
                ?: invalid("Kiro profileArn 无效", "kiro_token_response_invalid")
            if (found != null && found != text) invalid("Kiro profileArn 冲突", "kiro_token_response_invalid")
            found = text
        }
        if (sawNull && found != null) invalid("Kiro profileArn 冲突", "kiro_token_response_invalid")
        return found
    }

    private fun validToken(text: String): Boolean =
        text.isNotEmpty() && text.length <= MAX_TOKEN && text.lowercase() != "bearer" &&
            text.none { it.isISOControl() || it.isWhitespace() }

    private fun validEmail(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_EMAIL || text.any { it.isISOControl() || it.isWhitespace() }) return false
        val at = text.indexOf('@')
        if (at <= 0 || at == text.length - 1) return false
        return text.indexOf('@', at + 1) < 0
    }

    private fun Token.containsSecret(text: String): Boolean =
        listOfNotNull(access, refresh).any { secret ->
            secret.isNotEmpty() && (text.lowercase().contains(secret.lowercase()) ||
                text.lowercase().contains(encodeQuery(secret).lowercase()))
        }

    private val JsonElement?.isAbsentOrNull: Boolean
        get() = this == null || this is JsonNull
}
