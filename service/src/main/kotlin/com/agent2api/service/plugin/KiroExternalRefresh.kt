package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * `credential.kiro-external-refresh.v1`：外部 IdP 账号的续期由宿主代跑。
 *
 * 与桌面端 `plugin_host/wasm/external_refresh.rs` 对齐：只使用账号里保存的 token 端点与材料，
 * 不开放任意 HTTP；端点必须是 443 端口的 https、主机名带点且不是 IP 字面量，
 * 不允许 query / fragment / 用户信息；不允许跟随重定向。
 */
object KiroExternalRefresh {

    private const val TOKEN_LIMIT = 128 * 1024
    private const val MAX_ACCESS = 8192
    private const val TIMEOUT_MS = 30_000L

    data class Result(val accessToken: String, val refreshToken: String, val expiresAt: Long?)

    fun text(secret: JsonObject, keys: List<String>): String =
        keys.firstNotNullOfOrNull { key ->
            secret[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        }.orEmpty()

    fun endpointOf(secret: JsonObject): String? {
        val raw = text(secret, listOf("tokenURL", "tokenUrl", "tokenEndpoint", "token_endpoint"))
        val url = runCatching { URI(raw) }.getOrNull() ?: return null
        if (url.scheme != "https") return null
        if (url.port != -1 && url.port != 443) return null
        if (url.userInfo != null || url.rawQuery != null || url.rawFragment != null) return null
        val host = url.host ?: return null
        if (host.isBlank() || !host.contains('.') || isIpLiteral(host)) return null
        return raw
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.startsWith("[")) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.toIntOrNull() in 0..255 }
    }

    fun stampOf(endpoint: String, refresh: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$endpoint:$refresh".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 只接受 2xx、未跳转、体积受限的 JSON；解析失败一律按无效处理。 */
    fun parse(body: ByteArray, refresh: String): Result? {
        if (body.size > TOKEN_LIMIT) return null
        val value = runCatching {
            com.agent2api.core.GatewayJson.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject
        }.getOrNull() ?: return null
        val access = (value["access_token"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (access.isEmpty() || access.length > MAX_ACCESS || access.any { it.isISOControl() }) return null
        val next = (value["refresh_token"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val expiresIn = (value["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0 }
        val expiresAt = expiresIn?.let { System.currentTimeMillis().checkedAdd(it * 1000) }
        return Result(access, next.ifEmpty { refresh }, expiresAt)
    }

    fun exchange(client: OkHttpClient, secret: JsonObject, userAgent: String = "kiro-cli"): Result {
        val endpoint = endpointOf(secret) ?: throw PluginCallException(WireError("外部续期端点无效"))
        val clientId = text(secret, listOf("clientId", "client_id"))
        val refresh = text(secret, listOf("refresh", "refreshToken", "refresh_token"))
        if (clientId.isEmpty() || refresh.isEmpty()) throw PluginCallException(WireError("外部续期凭据不完整"))
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId)
            .add("refresh_token", refresh)
            .build()
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent.ifEmpty { "kiro-cli" })
            .post(body)
            .build()
        val call = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
            .newCall(request)
        val response = call.execute()
        response.use { res ->
            if (!res.isSuccessful || res.headers["Location"] != null) {
                throw PluginCallException(WireError("外部续期请求被拒绝"))
            }
            val bytes = res.body?.byteStream()?.use { stream ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    if (buffer.size() > TOKEN_LIMIT) throw PluginCallException(WireError("外部续期响应过大"))
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            } ?: throw PluginCallException(WireError("外部续期响应为空"))
            return parse(bytes, refresh) ?: throw PluginCallException(WireError("外部续期响应无效"))
        }
    }

    private fun Long.checkedAdd(delta: Long): Long? = runCatching { Math.addExact(this, delta) }.getOrNull()
}
