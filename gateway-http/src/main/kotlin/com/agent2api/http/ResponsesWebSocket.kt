package com.agent2api.http

import com.agent2api.core.ClientProtocol
import com.agent2api.core.GatewayError
import com.agent2api.core.GatewayJson
import com.agent2api.core.checkModelScope
import com.agent2api.core.encoderFor
import com.agent2api.core.mergeUsage
import com.agent2api.core.str
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `/v1/responses` 的 WebSocket 传输（源 `api/responses_ws/mod.rs` + `turn.rs`）。
 *
 * 与 POST 入口的差别只有三处：入站是一串 `response.create` 文本帧；回程是文本帧
 * 而不是 `text/event-stream`；`previous_response_id` 只认当前连接内的历史。
 *
 * 协议翻译、账号调度、流式编码全部复用 [ChatEndpoints.responsesWsTurn]，
 * 这里只负责 WS 信封（剥 `type` / `stream_id` / `previous_response_id` / `generate`、
 * 合并本连接历史、把 SSE data 帧转成文本帧）。
 */
class ResponsesWebSocket(
    private val deps: GatewayDeps,
    private val chats: ChatEndpoints,
) {

    /** 单条入站消息上限 16 MiB（与桌面端一致，容纳大图与长上下文）。 */
    private val maxMessageBytes = 16 * 1024 * 1024

    internal fun exceedsLimit(text: String): Boolean = text.toByteArray().size > maxMessageBytes

    suspend fun handleMessage(
        session: DefaultWebSocketServerSession,
        text: String,
        appCall: ApplicationCall,
        auth: AuthContext,
        history: ResponsesWsHistory,
    ) {
        val payload = try {
            parseJsonBody(text) as? JsonObject
        } catch (_: GatewayError) {
            null
        }
        if (payload == null) {
            sendError(session, "default", 400, "invalid_request_error", null, "消息不是 JSON 对象", null)
            return
        }
        val type = payload.str("type").orEmpty()
        if (type != "response.create") {
            sendError(session, "default", 400, "invalid_request_error", null, "不支持的消息类型: $type", "type")
            return
        }
        val streamId = payload.str("stream_id") ?: "default"
        val previous = payload.str("previous_response_id")?.takeIf { it.isNotEmpty() }

        // 预热：不打上游、不扣额度，只复验 Key 后回一对空事件。
        val generate = payload["generate"] as? JsonPrimitive
        if (generate != null && generate.content == "false") {
            if (previous != null && !history.matches(previous)) {
                sendPreviousNotFound(session, streamId, previous)
                return
            }
            val model = payload.str("model").orEmpty()
            val id = "resp_" + deps.requestIdGenerator().removePrefix("a2a_")
            val base = if (previous != null) history.snapshot() else emptyList()
            val input = inputItems(payload)
            val created = deps.clock() / 1000
            sendJson(session, streamId, envelope("response.created", id, model, "in_progress", emptyList(), null, created))
            sendJson(session, streamId, envelope("response.completed", id, model, "completed", emptyList(), null, created))
            history.commit(base, input, emptyList(), id)
            return
        }

        // 逐轮实时复验 Key（停用 / 删除后立即失效）。
        try {
            appCall.authenticate(deps)
        } catch (error: GatewayError) {
            sendGatewayError(session, streamId, error)
            return
        }
        if (previous != null && !history.matches(previous)) {
            sendPreviousNotFound(session, streamId, previous)
            return
        }

        val base = if (previous != null) history.snapshot() else emptyList()
        val input = inputItems(payload)
        val combined = ArrayList<JsonElement>(base.size + input.size).apply {
            addAll(base)
            addAll(input)
        }
        val body = preparePayload(payload, combined)

        val startedAt = deps.clock()
        val requestId = appCall.resolveRequestId(deps)
        val tracker = AttemptTracker()
        var model = ""
        var usage: ProviderUsage? = null
        try {
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            com.agent2api.core.ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, auth.scopeModels)?.let { throw it }
            model = resolved.model
            when (val outcome = chats.responsesWsTurn(body, resolved, requestId, startedAt, tracker)) {
                is ChatOutcome.NonStream -> {
                    val id = responseIdFor(requestId)
                    sendJson(session, streamId, envelope("response.completed", id, model, "completed", emptyList(), null, startedAt / 1000))
                    chats.responsesWsRecord(requestId, startedAt, model, tracker, true, 200, outcome.response.usage, null, auth)
                }

                is ChatOutcome.Stream -> {
                    val id = responseIdFor(requestId)
                    val encoder = encoderFor(ClientProtocol.RESPONSES)
                    val frames = ArrayList<String>()
                    encoder.start(model, id, startedAt / 1000).forEach { frames += it.data }
                    var responseId: String? = null
                    var output: List<JsonElement> = emptyList()
                    try {
                        outcome.chunks.collect { chunk ->
                            if (chunk is ProviderChunk.Usage) usage = mergeUsage(usage, chunk)
                            encoder.onChunk(chunk).forEach { frames += it.data }
                        }
                        encoder.onCompleted(usage, null).forEach { frames += it.data }
                    } catch (interrupted: Throwable) {
                        if (interrupted is CancellationException) throw interrupted
                        encoder.onError(GatewayError(500, "上游流式传输中断：${interrupted.message ?: interrupted.javaClass.simpleName}"))
                            .forEach { frames += it.data }
                    }
                    for (data in frames) {
                        val obj = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                        if (obj.str("type") == "response.completed") {
                            val response = obj["response"] as? JsonObject
                            responseId = response?.str("id")
                            output = (response?.get("output") as? JsonArray)?.toList().orEmpty()
                        }
                        sendJson(session, streamId, obj)
                    }
                    if (responseId == null) {
                        chats.responsesWsRecord(requestId, startedAt, model, tracker, false, 500, usage, GatewayError(500, "回合未正常结束"), auth)
                    } else {
                        val initial = if (previous != null) base else emptyList()
                        history.commit(initial, input, output, responseId)
                        chats.responsesWsRecord(requestId, startedAt, model, tracker, true, 200, usage, null, auth)
                    }
                }
            }
        } catch (error: GatewayError) {
            chats.responsesWsRecord(requestId, startedAt, model, tracker, false, error.safeStatus, usage, error, auth)
            sendGatewayError(session, streamId, error)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            chats.responsesWsRecord(requestId, startedAt, model, tracker, false, 500, usage, error, auth)
            sendGatewayError(session, streamId, error)
        }
    }

    private fun responseIdFor(requestId: String) = "resp_${requestId.removePrefix("a2a_")}"

    /** 剥 WS 信封字段并写入合并后的 input（源 `prepare_http_payload`），返回新的请求体。 */
    private fun preparePayload(payload: JsonObject, combined: List<JsonElement>): JsonObject {
        val map = LinkedHashMap(payload)
        map.remove("type")
        map.remove("stream_id")
        map.remove("previous_response_id")
        map.remove("generate")
        map["stream"] = JsonPrimitive(true)
        if (combined.isNotEmpty()) map["input"] = JsonArray(combined)
        return JsonObject(map)
    }

    private fun inputItems(payload: JsonObject): List<JsonElement> = when (val input = payload["input"]) {
        is JsonArray -> input.toList()
        is JsonPrimitive -> if (input.isString) {
            listOf(buildJsonObject {
                put("role", "user")
                put("content", input.content)
            })
        } else emptyList()
        null -> emptyList()
        else -> emptyList()
    }

    private suspend fun sendJson(session: DefaultWebSocketServerSession, streamId: String, value: JsonObject) {
        val outgoing = if (streamId != "default") JsonObject(value + ("stream_id" to JsonPrimitive(streamId))) else value
        session.send(Frame.Text(outgoing.toString()))
    }

    private suspend fun sendPreviousNotFound(session: DefaultWebSocketServerSession, streamId: String, previous: String) {
        sendError(
            session,
            streamId,
            400,
            "invalid_request_error",
            "previous_response_not_found",
            "previous_response_id 不在本连接的历史中: $previous，请不带 previous_response_id 重发完整上下文",
            "previous_response_id",
        )
    }

    private suspend fun sendGatewayError(session: DefaultWebSocketServerSession, streamId: String, error: GatewayError) {
        sendError(session, streamId, error.safeStatus, errorTypeFor(error.safeStatus), error.code, error.message, null)
    }

    private suspend fun sendError(
        session: DefaultWebSocketServerSession,
        streamId: String,
        status: Int,
        errorType: String,
        code: String?,
        message: String,
        param: String?,
    ) {
        sendJson(session, streamId, buildJsonObject {
            put("type", "error")
            put("status", status)
            put("error", buildJsonObject {
                put("type", errorType)
                put("code", code)
                put("message", message)
                put("param", param)
            })
        })
    }

    private fun errorTypeFor(status: Int): String = when (status) {
        401 -> "authentication_error"
        403 -> "permission_error"
        404 -> "not_found_error"
        429 -> "rate_limit_error"
        in 400..499 -> "invalid_request_error"
        else -> "server_error"
    }

    private fun envelope(
        type: String,
        id: String,
        model: String,
        status: String,
        output: List<JsonElement>,
        error: JsonObject?,
        createdSeconds: Long,
    ): JsonObject = buildJsonObject {
        put("type", type)
        put("response", buildJsonObject {
            put("id", id)
            put("object", "response")
            put("created_at", createdSeconds)
            put("status", status)
            put("model", model)
            put("output", JsonArray(output))
            put("error", error ?: JsonNull)
        })
    }
}

/** 注册 `/v1/responses` 的 WS 入口（GET 非升级请求回 426）。 */
fun Routing.responsesWebSocket(deps: GatewayDeps, chats: ChatEndpoints) {
    val ws = ResponsesWebSocket(deps, chats)
    get("/v1/responses") {
        call.respondText("需要 WebSocket 升级请求", status = HttpStatusCode.UpgradeRequired)
    }
    webSocket("/v1/responses") {
        val appCall = this.call
        val auth = try {
            appCall.authenticate(deps)
        } catch (error: GatewayError) {
            runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, error.message)) }
            return@webSocket
        }
        val history = ResponsesWsHistory()
        try {
            for (frame in incoming) {
                val text = when (frame) {
                    is Frame.Text -> frame.readText()
                    is Frame.Binary -> String(frame.data)
                    else -> continue
                }
                if (ws.exceedsLimit(text)) {
                    runCatching { send(Frame.Text(errorFrame("default", 413, "消息体超过 16 MiB 上限"))) }
                    continue
                }
                ws.handleMessage(this, text, appCall, auth, history)
            }
        } finally {
            runCatching { close() }
        }
    }
}

private fun errorFrame(streamId: String, status: Int, message: String): String = buildJsonObject {
    put("type", "error")
    put("status", status)
    put("error", buildJsonObject {
        put("type", "invalid_request_error")
        put("code", JsonNull)
        put("message", message)
        put("param", JsonNull)
    })
}.toString()

/** 单连接内 Responses 历史：`previous_response_id` 只认本连接，且按项数与字节数封顶。 */
class ResponsesWsHistory(
    private val maxItems: Int = 64,
    private val maxBytes: Int = 512 * 1024,
) {
    private val items = ArrayList<JsonElement>()
    private var bytes = 0
    private var lastResponseId: String? = null

    fun matches(id: String): Boolean = id.isNotEmpty() && id == lastResponseId

    fun snapshot(): List<JsonElement> = items.toList()

    fun commit(base: List<JsonElement>, input: List<JsonElement>, output: List<JsonElement>, responseId: String?) {
        items.clear()
        bytes = 0
        base.forEach { add(it) }
        input.forEach { add(it) }
        output.forEach { add(it) }
        lastResponseId = responseId
    }

    private fun add(item: JsonElement) {
        val size = item.toString().toByteArray().size
        if (items.size >= maxItems || bytes + size > maxBytes) return
        items.add(item)
        bytes += size
    }

    fun size(): Int = items.size
}
