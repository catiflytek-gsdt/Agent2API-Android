package com.agent2api.http

import com.agent2api.core.ClientProtocol
import com.agent2api.core.ClaudeDesktopModels
import com.agent2api.core.GatewayError
import com.agent2api.core.GeminiProtocol
import com.agent2api.core.GeminiStreamEncoder
import com.agent2api.core.NonStreamResponses
import com.agent2api.core.ProtocolTranslator
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.bool
import com.agent2api.core.copyWith
import com.agent2api.core.encoderFor
import com.agent2api.core.mergeUsage
import com.agent2api.core.str
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Chat / Responses / Anthropic Messages 三种入口的统一实现。
 *
 * 入口差异只在「请求体 → 内部 Chat 口径」的翻译；转发、failover、出口编码完全共用。
 * 源项目对应 `api/chat.rs::chat_completions`、`api/responses.rs`、`api/anthropic.rs`。
 */
class ChatEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val pipeline = GatewayPipeline(deps, config)

    /** `/v1/responses` WebSocket 单轮：复用同一条翻译 / 账号调度 / 统计链路。 */
    suspend fun responsesWsTurn(
        body: JsonObject,
        resolved: com.agent2api.core.ResolvedModel,
        requestId: String,
        startedAt: Long,
        tracker: AttemptTracker,
    ): ChatOutcome = pipeline.forward(
        request = com.agent2api.provider.ChatRequest(payload = body, model = resolved.model, stream = true),
        resolved = resolved,
        requestId = requestId,
        nowMs = startedAt,
        tracker = tracker,
    )

    /** WS 单轮结束后的请求统计（与 HTTP 入口共用一条记录口径）。 */
    suspend fun responsesWsRecord(
        requestId: String,
        startedAt: Long,
        model: String,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        usage: ProviderUsage?,
        error: GatewayError?,
        auth: AuthContext?,
    ) = record(
        requestId = requestId,
        startedAt = startedAt,
        protocol = ClientProtocol.RESPONSES,
        model = model,
        stream = true,
        tracker = tracker,
        success = success,
        status = status,
        usage = usage,
        error = error,
        auth = auth,
    )

    suspend fun chat(call: ApplicationCall, protocol: ClientProtocol, claudeDesktop: Boolean = false) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var stream = false
        var authRecord: AuthContext? = null

        try {
            val auth = call.authenticate(deps).also { authRecord = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val inbound = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            val desktopBody = if (claudeDesktop && inbound is JsonObject) normalizeClaudeDesktopModel(inbound) else inbound
            val body = translate(protocol, desktopBody)
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            model = resolved.model
            stream = body.bool("stream") ?: false

            val outcome = pipeline.forward(
                request = com.agent2api.provider.ChatRequest(payload = body, model = resolved.model, stream = stream),
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
            )

            when (outcome) {
                is ChatOutcome.NonStream -> {
                    val payload = NonStreamResponses.build(
                        protocol = protocol,
                        model = outcome.model,
                        id = responseId(protocol, requestId),
                        createdSeconds = startedAt / 1000,
                        response = outcome.response,
                    )
                    call.respondJson(200, payload)
                    record(requestId, startedAt, protocol, model, stream, tracker, true, 200, outcome.response.usage, null, auth)
                }

                is ChatOutcome.Stream -> call.respondSse(protocol, outcome, requestId, startedAt, tracker, model, stream, auth)
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, protocol, model, stream, tracker, false, error.safeStatus, null, error, authRecord)
            call.respondGatewayError(error, protocol, startedAt)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, protocol, model, stream, tracker, false, 499, null, null, authRecord)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, protocol, model, stream, tracker, false, 500, null, error, authRecord)
            call.respondGatewayError(error, protocol, startedAt)
        }
    }

    /** `/claude-desktop/v1/messages` 的模型名归一：编码 ID 还原、剥 `[1m]`、角色名回落。 */
    private fun normalizeClaudeDesktopModel(payload: JsonObject): JsonObject {
        val catalog = deps.catalogProvider.current()
        val raw = payload.str("model") ?: return payload
        val normalized = ClaudeDesktopModels.normalizeRequestModel(raw, catalog.openModelIds, catalog.defaultModel)
        if (normalized.isEmpty() || normalized == raw) return payload
        return JsonObject(payload + ("model" to JsonPrimitive(normalized)))
    }

    suspend fun countTokens(call: ApplicationCall, protocol: ClientProtocol, claudeDesktop: Boolean = false) {
        call.applyCors()
        try {
            val auth = call.authenticate(deps)
            val inbound = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            val normalized = if (claudeDesktop) {
                normalizeClaudeDesktopModel(inbound as? JsonObject ?: throw GatewayError.badRequest("请求体必须是 JSON 对象"))
            } else {
                inbound
            }
            val body = translate(protocol, normalized)
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            // 注意：`body` 此时已是翻译后的 Chat 口径，不能再按入站协议翻译一次。
            call.respondJson(200, kotlinx.serialization.json.buildJsonObject {
                put("input_tokens", kotlinx.serialization.json.JsonPrimitive(ProtocolTranslator.estimateInputTokens(body)))
                put("estimated", kotlinx.serialization.json.JsonPrimitive(true))
            })
        } catch (error: GatewayError) {
            call.respondGatewayError(error, protocol)
        }
    }

    /**
     * `POST /v1beta/models/{model}:generateContent`：Gemini 原生入站。
     *
     * 请求体翻译见 [GeminiProtocol.chatFromGemini]，非流式结果再编码成 Gemini `GenerateContentResponse`。
     * 流式入口见 [geminiStream]。
     */
    suspend fun geminiGenerate(call: ApplicationCall, rawModel: String) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var authRecord: AuthContext? = null

        try {
            val auth = call.authenticateGemini(deps).also { authRecord = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val inbound = parseJsonBody(call.receiveBodyText(config.maxBodyBytes)) as? JsonObject
                ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
            val body = try {
                GeminiProtocol.chatFromGemini(inbound, rawModel)
            } catch (invalid: IllegalArgumentException) {
                throw GatewayError.badRequest(invalid.message ?: "请求体不合法")
            }
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            model = resolved.model

            val outcome = pipeline.forward(
                request = com.agent2api.provider.ChatRequest(payload = body, model = resolved.model, stream = false),
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
            )

            when (outcome) {
                is ChatOutcome.NonStream -> {
                    call.respondJson(200, GeminiProtocol.fromResponse(outcome.response, resolved.model, "resp_${requestId.removePrefix("a2a_")}"))
                    record(requestId, startedAt, ClientProtocol.CHAT, model, false, tracker, true, 200, outcome.response.usage, null, auth)
                }
                is ChatOutcome.Stream -> throw GatewayError(500, "Gemini 非流式入口收到流式结果")
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, ClientProtocol.CHAT, model, false, tracker, false, error.safeStatus, null, error, authRecord)
            call.respondGeminiError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, ClientProtocol.CHAT, model, false, tracker, false, 499, null, null, authRecord)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, ClientProtocol.CHAT, model, false, tracker, false, 500, null, error, authRecord)
            call.respondGeminiError(error)
        }
    }

    /**
     * `POST /v1beta/models/{model}:streamGenerateContent`：Gemini 原生流式入口。
     *
     * 上游始终按 `stream: true` 请求；[sse]（`?alt=sse`）时输出 `text/event-stream`（每帧
     * `data: <json>\n\n`），否则输出 JSON 数组流（`[\n{...},\n{...}\n]\n`，源 `gemini::json_array_stream`）。
     */
    suspend fun geminiStream(call: ApplicationCall, rawModel: String, sse: Boolean) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var authRecord: AuthContext? = null

        try {
            val auth = call.authenticateGemini(deps).also { authRecord = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val inbound = parseJsonBody(call.receiveBodyText(config.maxBodyBytes)) as? JsonObject
                ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
            val body = try {
                GeminiProtocol.chatFromGemini(inbound, rawModel)
            } catch (invalid: IllegalArgumentException) {
                throw GatewayError.badRequest(invalid.message ?: "请求体不合法")
            }
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            model = resolved.model

            val outcome = pipeline.forward(
                request = com.agent2api.provider.ChatRequest(
                    payload = body.copyWith("stream", JsonPrimitive(true)),
                    model = resolved.model,
                    stream = true,
                ),
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
            )

            when (outcome) {
                is ChatOutcome.Stream -> call.respondGeminiStream(
                    outcome = outcome,
                    responseId = "resp_${requestId.removePrefix("a2a_")}",
                    sse = sse,
                    requestId = requestId,
                    startedAt = startedAt,
                    tracker = tracker,
                    model = model,
                    auth = auth,
                )
                is ChatOutcome.NonStream -> throw GatewayError(500, "Gemini 流式入口收到非流式结果")
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, ClientProtocol.CHAT, model, true, tracker, false, error.safeStatus, null, error, authRecord)
            call.respondGeminiError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, ClientProtocol.CHAT, model, true, tracker, false, 499, null, null, authRecord)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, ClientProtocol.CHAT, model, true, tracker, false, 500, null, error, authRecord)
            call.respondGeminiError(error)
        }
    }

    /** `POST /v1beta/models/{model}:countTokens`：翻译成 Chat 口径后估 token，回 `{totalTokens}`。 */
    suspend fun geminiCountTokens(call: ApplicationCall, rawModel: String) {
        call.applyCors()
        try {
            val auth = call.authenticateGemini(deps)
            val inbound = parseJsonBody(call.receiveBodyText(config.maxBodyBytes)) as? JsonObject
                ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
            val body = try {
                GeminiProtocol.chatFromGemini(inbound, rawModel)
            } catch (invalid: IllegalArgumentException) {
                throw GatewayError.badRequest(invalid.message ?: "请求体不合法")
            }
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            val tokens = ProtocolTranslator.estimateInputTokens(body)
            call.respondJson(200, buildJsonObject { put("totalTokens", JsonPrimitive(tokens)) })
        } catch (error: GatewayError) {
            call.respondGeminiError(error)
        }
    }

    /**
     * 流式写出：先写协议起始帧，再逐帧编码上游 chunk，最后补终止帧。
     *
     * 流中途失败时在流内补错误帧 + 终止信号（源项目约定），并记一条失败日志；
     * 此时 HTTP 状态码已经是 200，无法再改成 4xx/5xx。
     */
    private suspend fun ApplicationCall.respondSse(
        protocol: ClientProtocol,
        outcome: ChatOutcome.Stream,
        requestId: String,
        startedAt: Long,
        tracker: AttemptTracker,
        model: String,
        stream: Boolean,
        auth: AuthContext,
    ) {
        val id = responseId(protocol, requestId)
        response.header(HttpHeaders.CacheControl, "no-cache")
        response.header(HttpHeaders.Connection, "keep-alive")
        respondBytesWriter(contentType = SSE_CONTENT_TYPE) {
            var failure: GatewayError? = null
            var usage: ProviderUsage? = null
            try {
                writeSse(
                    flow {
                        encoderFor(protocol).let { encoder ->
                            encoder.start(outcome.model, id, startedAt / 1000).forEach { emit(it) }
                            var finishReason: String? = null
                            try {
                                outcome.chunks.collect { chunk ->
                                    when (chunk) {
                                        is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
                                        is ProviderChunk.Finish -> finishReason = chunk.reason
                                        else -> Unit
                                    }
                                    encoder.onChunk(chunk).forEach { emit(it) }
                                }
                                encoder.onCompleted(usage, finishReason).forEach { emit(it) }
                            } catch (interrupted: Throwable) {
                                if (interrupted is CancellationException) throw interrupted
                                failure = GatewayError(
                                    500,
                                    "上游流式传输中断：${interrupted.message ?: interrupted.javaClass.simpleName}",
                                )
                                encoder.onError(failure!!).forEach { emit(it) }
                            }
                        }
                    },
                    config.keepaliveMillis,
                )
            } finally {
                val error = failure
                record(
                    requestId, startedAt, protocol, model, stream, tracker,
                    success = error == null,
                    status = if (error == null) 200 else 500,
                    usage = usage,
                    error = error,
                    auth = auth,
                )
            }
        }
    }

    /**
     * Gemini 流式写出：用 [GeminiStreamEncoder] 把 chunk 流编码成 Gemini 帧，再按 [sse] 写 SSE 或 JSON 数组。
     * 流中途失败时帧流内补一帧 Gemini 错误信封并记失败日志（HTTP 状态码此时已经是 200）。
     */
    private suspend fun ApplicationCall.respondGeminiStream(
        outcome: ChatOutcome.Stream,
        responseId: String,
        sse: Boolean,
        requestId: String,
        startedAt: Long,
        tracker: AttemptTracker,
        model: String,
        auth: AuthContext,
    ) {
        val encoder = GeminiStreamEncoder(outcome.model, responseId)
        var failure: GatewayError? = null
        var usage: ProviderUsage? = null
        val frames = flow {
            encoder.start().forEach { emit(it) }
            var finishReason: String? = null
            try {
                outcome.chunks.collect { chunk ->
                    when (chunk) {
                        is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
                        is ProviderChunk.Finish -> finishReason = chunk.reason
                        else -> Unit
                    }
                    encoder.onChunk(chunk).forEach { emit(it) }
                }
                encoder.onCompleted(usage, finishReason).forEach { emit(it) }
            } catch (interrupted: Throwable) {
                if (interrupted is CancellationException) throw interrupted
                failure = GatewayError(
                    500,
                    "上游流式传输中断：${interrupted.message ?: interrupted.javaClass.simpleName}",
                )
                encoder.onError(failure!!).forEach { emit(it) }
            }
        }
        response.header(HttpHeaders.CacheControl, "no-cache")
        try {
            if (sse) {
                response.header(HttpHeaders.Connection, "keep-alive")
                respondBytesWriter(contentType = SSE_CONTENT_TYPE) { writeSse(frames, keepaliveMillis = 0L) }
            } else {
                respondBytesWriter(contentType = ContentType.Application.Json) { writeJsonArray(frames) }
            }
        } finally {
            val error = failure
            record(
                requestId, startedAt, ClientProtocol.CHAT, model, true, tracker,
                success = error == null,
                status = if (error == null) 200 else 500,
                usage = usage,
                error = error,
                auth = auth,
            )
        }
    }

    private fun translate(protocol: ClientProtocol, body: JsonElement): JsonObject {
        val obj = body as? JsonObject ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
        return when (protocol) {
            ClientProtocol.CHAT -> ProtocolTranslator.validateChatBody(obj)
            ClientProtocol.RESPONSES -> ProtocolTranslator.responsesToChat(obj)
            ClientProtocol.ANTHROPIC -> ProtocolTranslator.anthropicToChat(obj)
        }
    }

    private fun responseId(protocol: ClientProtocol, requestId: String): String {
        val suffix = requestId.removePrefix("a2a_")
        return when (protocol) {
            ClientProtocol.CHAT -> "chatcmpl-$suffix"
            ClientProtocol.ANTHROPIC -> "msg_$suffix"
            ClientProtocol.RESPONSES -> "resp_$suffix"
        }
    }

    private fun protocolTag(protocol: ClientProtocol): String = when (protocol) {
        ClientProtocol.CHAT -> "chat_completions"
        ClientProtocol.RESPONSES -> "responses"
        ClientProtocol.ANTHROPIC -> "anthropic_messages"
    }

    private fun record(
        requestId: String,
        startedAt: Long,
        protocol: ClientProtocol,
        model: String,
        stream: Boolean,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        usage: ProviderUsage?,
        error: GatewayError?,
        auth: AuthContext?,
    ) {
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = protocolTag(protocol),
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = stream,
                    success = success,
                    status = status,
                    promptTokens = usage?.promptTokens ?: 0,
                    completionTokens = usage?.completionTokens ?: 0,
                    totalTokens = usage?.totalTokens ?: 0,
                    cacheReadTokens = usage?.cacheReadTokens ?: 0,
                    cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                    durationMs = (deps.clock() - startedAt).coerceAtLeast(0),
                    errorType = error?.errorType,
                    errorMessage = error?.message,
                    attempts = tracker.attempts.coerceAtLeast(1),
                    apiKeyId = auth?.keyId ?: 0,
                    apiKeyName = auth?.keyName ?: "",
                ).normalized(),
            )
        }
    }
}
