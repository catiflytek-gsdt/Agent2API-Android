package com.agent2api.http

import com.agent2api.core.ClientProtocol
import com.agent2api.core.GatewayError
import com.agent2api.core.NonStreamResponses
import com.agent2api.core.ProtocolTranslator
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.bool
import com.agent2api.core.encoderFor
import com.agent2api.core.mergeUsage
import com.agent2api.core.str
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Chat / Responses / Anthropic Messages 三种入口的统一实现。
 *
 * 入口差异只在「请求体 → 内部 Chat 口径」的翻译；转发、failover、出口编码完全共用。
 * 源项目对应 `api/chat.rs::chat_completions`、`api/responses.rs`、`api/anthropic.rs`。
 */
class ChatEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val pipeline = GatewayPipeline(deps, config)

    suspend fun chat(call: ApplicationCall, protocol: ClientProtocol) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var stream = false

        try {
            val auth = call.authenticate(deps)
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val body = translate(protocol, parseJsonBody(call.receiveBodyText(config.maxBodyBytes)))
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
                    record(requestId, startedAt, protocol, model, stream, tracker, true, 200, outcome.response.usage, null)
                }

                is ChatOutcome.Stream -> call.respondSse(protocol, outcome, requestId, startedAt, tracker, model, stream)
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, protocol, model, stream, tracker, false, error.safeStatus, null, error)
            call.respondGatewayError(error, protocol, startedAt)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, protocol, model, stream, tracker, false, 499, null, null)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, protocol, model, stream, tracker, false, 500, null, error)
            call.respondGatewayError(error, protocol, startedAt)
        }
    }

    suspend fun countTokens(call: ApplicationCall, protocol: ClientProtocol) {
        call.applyCors()
        try {
            val auth = call.authenticate(deps)
            val body = translate(protocol, parseJsonBody(call.receiveBodyText(config.maxBodyBytes)))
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
                )
            }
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
                    durationMs = (deps.clock() - startedAt).coerceAtLeast(0),
                    errorType = error?.errorType,
                    errorMessage = error?.message,
                    attempts = tracker.attempts.coerceAtLeast(1),
                ).normalized(),
            )
        }
    }
}
