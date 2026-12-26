package com.agent2api.http

import com.agent2api.core.ClientProtocol
import com.agent2api.core.GatewayError
import com.agent2api.core.GatewayJson
import com.agent2api.core.errorPayload
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** SSE 帧与 JSON 响应共用的字符集与内容类型。 */
internal val JSON_CONTENT_TYPE: ContentType = ContentType.Application.Json
internal val SSE_CONTENT_TYPE: ContentType = ContentType.Text.EventStream.withCharset(Charsets.UTF_8)

/** 源项目 `attach_cors` 的三条头：`*` 源 + 全方法 + 固定头清单。 */
private const val CORS_METHODS = "GET, POST, PUT, PATCH, OPTIONS, DELETE"
private const val CORS_HEADERS =
    "Content-Type, Authorization, x-api-key, anthropic-version, anthropic-beta, " +
        "x-request-id, openai-organization, openai-project, x-goog-api-client, " +
        "x-stainless-os, x-stainless-lang, x-stainless-arch, x-stainless-runtime, " +
        "x-stainless-runtime-version, x-stainless-package-version, x-stainless-retry-count, " +
        "x-stainless-helper-method, x-stainless-timeout, accept, accept-encoding, user-agent"

/** 请求头读取器（屏蔽 Ktor 与测试 HeaderReader 的差异）。 */
fun ApplicationCall.headerReader(): HeaderReader = HeaderReader { name -> request.headers[name] }

/**
 * 是否以 Anthropic 视角返回 `/v1/models`。
 *
 * 源 `list_models` 的判定：带 `anthropic-version` 头，或带 `x-api-key` 头即视为
 * Anthropic 客户端（它的 `/v1/models` 结构是 `{data:[{type:"model",...}]}`）。
 */
fun ApplicationCall.wantsAnthropicView(): Boolean =
    request.headers[ServerConfig.ANTHROPIC_VERSION_HEADER] != null ||
        request.headers["x-api-key"] != null

/** 源 `attach_cors`：所有响应（含错误）都带 CORS 头，浏览器侧才能读到错误体。 */
fun ApplicationCall.applyCors() {
    response.header("access-control-allow-origin", "*")
    response.header("access-control-allow-methods", CORS_METHODS)
    response.header("access-control-allow-headers", CORS_HEADERS)
    response.header("access-control-allow-private-network", "true")
}

/** 从请求头解析网关 Key（与源 `extract_presented_key` 一致：`x-api-key` 优先）。 */
fun ApplicationCall.authenticate(deps: GatewayDeps): AuthContext =
    deps.authenticator.authenticate(headerReader())

/**
 * Gemini 原生入口的鉴权：客户端把 Key 放在 `?key=` 或 `x-goog-api-key` 头，
 * 两者都先折算成 `x-api-key` 再走统一鉴权，避免各入口各写一套 Key 解析。
 */
fun ApplicationCall.authenticateGemini(deps: GatewayDeps): AuthContext {
    val queryKey = request.queryParameters["key"]?.trim()?.takeIf { it.isNotEmpty() }
    val googKey = request.headers["x-goog-api-key"]?.trim()?.takeIf { it.isNotEmpty() }
    val resolved = googKey ?: queryKey
    val reader = HeaderReader { name ->
        if (name.equals("x-api-key", ignoreCase = true)) request.headers["x-api-key"] ?: resolved else request.headers[name]
    }
    return deps.authenticator.authenticate(reader)
}

/** 生成或沿用请求 ID（源 `capture_inbound_request_id`：客户端带了就沿用）。 */
fun ApplicationCall.resolveRequestId(deps: GatewayDeps): String {
    val inbound = request.headers[ServerConfig.REQUEST_ID_HEADER]?.trim()
    return inbound?.takeIf { it.isNotEmpty() } ?: deps.requestIdGenerator()
}

/**
 * 读取请求体文本并做大小限制。
 *
 * 先看 `Content-Length` 快速拒绝，再读实际字节二次校验（分块传输时没有长度头）。
 */
suspend fun ApplicationCall.receiveBodyText(maxBytes: Long = ServerConfig.DEFAULT_MAX_BODY_BYTES): String {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > maxBytes) throw bodyTooLarge(maxBytes)
    val bytes = receiveChannel().toByteArray()
    if (bytes.size.toLong() > maxBytes) throw bodyTooLarge(maxBytes)
    return bytes.toString(Charsets.UTF_8)
}

/** 读取原始请求体字节（multipart 等二进制入口用；上限检查口径同 [receiveBodyText]）。 */
suspend fun ApplicationCall.receiveBodyBytes(maxBytes: Long = ServerConfig.DEFAULT_MAX_BODY_BYTES): ByteArray {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > maxBytes) throw bodyTooLarge(maxBytes)
    val bytes = receiveChannel().toByteArray()
    if (bytes.size.toLong() > maxBytes) throw bodyTooLarge(maxBytes)
    return bytes
}

private fun bodyTooLarge(maxBytes: Long): GatewayError =
    GatewayError(413, "请求体过大：超过 ${maxBytes / (1024 * 1024)} MiB 上限")

/** 把请求体解析成 JSON；非法 JSON 统一 400（源 `chat_completions` 的解析失败分支）。 */
fun parseJsonBody(text: String): JsonElement =
    try {
        GatewayJson.parseToJsonElement(text)
    } catch (_: Exception) {
        throw GatewayError.badRequest("请求体必须是合法 JSON")
    }

suspend fun ApplicationCall.respondJson(status: Int, body: JsonElement) {
    applyCors()
    respondText(text = body.toString(), contentType = JSON_CONTENT_TYPE, status = HttpStatusCode.fromValue(status))
}

/** 只有状态码与 CORS 头、没有响应体（HEAD 与小写量响应）。 */
suspend fun ApplicationCall.respondHeadersOnly(status: Int = 200) {
    applyCors()
    respond(HttpStatusCode.fromValue(status))
}

suspend fun ApplicationCall.respondOptions() {
    applyCors()
    respond(HttpStatusCode.OK)
}

/**
 * 统一错误出口。
 *
 * [protocol] 非空时按协议出口格式编码：Anthropic 用 `{"type":"error","error":{...}}`，
 * 其余用 OpenAI 风格 `{"error":{...}}`（源 `ClientProtocol::error_payload`）。
 */
suspend fun ApplicationCall.respondGatewayError(error: GatewayError, protocol: ClientProtocol? = null, nowMs: Long = System.currentTimeMillis()) {
    error.retryAfterHeader()?.let { response.header(HttpHeaders.RetryAfter, it) }
    val body = protocol?.errorPayload(error, nowMs) ?: error.payload(nowMs)
    respondJson(error.safeStatus, body)
}

/** `/v1beta` 系列路由的错误统一走 Gemini 信封 `{error:{code,message,status}}`。 */
suspend fun ApplicationCall.respondGeminiError(error: GatewayError) {
    error.retryAfterHeader()?.let { response.header(HttpHeaders.RetryAfter, it) }
    respondJson(error.safeStatus, com.agent2api.core.GeminiProtocol.errorBody(error.safeStatus, error.message))
}

/**
 * 404 兜底（源 `gateway_router` 的 fallback）。
 *
 * 源文案是 `Not found: {method} {path}`，不带 error.type；这里保持同样结构，
 * 只补一个 `type:"not_found"` 方便日志检索 —— 不改变客户端可见的 message。
 */
suspend fun ApplicationCall.respondNotFound() {
    val body = buildJsonObject {
        put("error", buildJsonObject {
            put("message", "Not found: ${request.httpMethod.value} ${request.path()}")
            put("type", "not_found")
        })
    }
    respondJson(404, body)
}
