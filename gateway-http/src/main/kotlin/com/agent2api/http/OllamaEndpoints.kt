package com.agent2api.http

import com.agent2api.core.ClientProtocol
import com.agent2api.core.GatewayError
import com.agent2api.core.GatewayJson
import com.agent2api.core.ProtocolTranslator
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.mergeUsage
import com.agent2api.core.str
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Ollama 兼容端点（源 `api/ollama.rs`）：
 *
 *  - `GET /api/version` → `{"version":"0.12.0"}`
 *  - `GET /api/tags`    → 可用模型清单（带 Key 时按模型白名单过滤）
 *  - `GET /api/ps`      → `{"models":[]}`（没有「已加载模型」概念）
 *  - `POST /api/show`   → 模型详情 + capabilities / model_info
 *  - `POST /api/chat`   → Ollama 原生对话：请求转 OpenAI 口径复用 [GatewayPipeline]，
 *    响应按 Ollama 规范回（非流式 JSON / 流式 NDJSON）
 *
 * 探针三个端点都是**非强制鉴权**：没带 Key 看全量目录，带了就按 Key 的模型名单过滤，
 * 与 `/v1/models` 同一口径（源项目 `optional_key_scope`）。`/api/chat` 与对话入口同口径强制鉴权。
 */
class OllamaEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val pipeline = GatewayPipeline(deps, config)

    // ───────────────────────── 探针 ─────────────────────────

    suspend fun version(call: ApplicationCall) {
        call.applyCors()
        call.respondJson(200, buildJsonObject { put("version", COMPAT_VERSION) })
    }

    suspend fun ps(call: ApplicationCall) {
        call.applyCors()
        call.respondJson(200, buildJsonObject { put("models", JsonArray(emptyList())) })
    }

    suspend fun tags(call: ApplicationCall) {
        call.applyCors()
        val scope = optionalScope(call)
        val models = buildJsonArray {
            visibleModelIds(scope).forEach { id -> add(tagItem(id)) }
        }
        call.respondJson(200, buildJsonObject { put("models", models) })
    }

    suspend fun show(call: ApplicationCall) {
        call.applyCors()
        val parsed = try {
            parseJsonBody(call.receiveBodyText())
        } catch (error: GatewayError) {
            return call.respondGatewayError(error)
        }
        if (parsed !is JsonObject) {
            return call.respondGatewayError(GatewayError.badRequest("请求体必须是 JSON 对象"))
        }
        val requested = (parsed["model"] ?: parsed["name"])
            ?.let { (it as? JsonPrimitive)?.content }
            ?.trim()
            .orEmpty()
        if (requested.isEmpty()) {
            return call.respondGatewayError(GatewayError.badRequest("model is required"))
        }

        val scope = optionalScope(call)
        val visible = visibleModelIds(scope)
        val matched = visible.firstOrNull { it.equals(requested, ignoreCase = true) }
            ?: visible.firstOrNull { it.substringBeforeLast(':').equals(requested.substringBeforeLast(':'), ignoreCase = true) }
        val family = inferFamily(requested)
        val capabilities = buildJsonArray {
            add(JsonPrimitive("completion"))
            add(JsonPrimitive("tools"))
            if (looksVision(requested)) add(JsonPrimitive("vision"))
            if (looksThinking(requested)) add(JsonPrimitive("thinking"))
        }

        call.respondJson(
            200,
            buildJsonObject {
                put("modelfile", "FROM $requested")
                put("parameters", "")
                put("template", "{{ .Prompt }}")
                putJsonObject("details") {
                    put("parent_model", "")
                    put("format", "gguf")
                    put("family", family)
                    putJsonArray("families") { add(JsonPrimitive(family)) }
                    put("parameter_size", "unknown")
                    put("quantization_level", "unknown")
                }
                putJsonObject("model_info") {
                    put("general.architecture", family)
                    put("general.basename", requested)
                    put("$family.context_length", DEFAULT_CONTEXT_LENGTH)
                }
                put("capabilities", capabilities)
                // 便于客户端判断是否为网关目录里的模型（源项目用 catalog 命中与否决定能力位）
                put("gateway_model", matched != null)
            },
        )
    }

    // ───────────────────────── 原生对话 ─────────────────────────

    /**
     * `POST /api/chat`：Ollama 规范里 `stream` 缺省为 **true**（与 OpenAI 相反）。
     * 请求转成 OpenAI Chat 口径后完全复用主转发链路（账号轮转、冷却、failover），
     * 响应再翻译回 Ollama 形状。
     */
    suspend fun chat(call: ApplicationCall) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var stream = true
        var auth: AuthContext? = null

        try {
            val authContext = call.authenticate(deps).also { auth = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            if (parsed !is JsonObject) throw GatewayError.badRequest("请求体必须是 JSON 对象")
            stream = (parsed["stream"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true

            val body = ProtocolTranslator.validateChatBody(ollamaToChat(parsed, stream))
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val outcome = pipeline.forward(
                request = ChatRequest(payload = body, model = resolved.model, stream = stream),
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
            )

            when (outcome) {
                is ChatOutcome.NonStream -> {
                    call.respondJson(200, ollamaResponse(outcome.model, outcome.response))
                    record(requestId, startedAt, model, stream, tracker, true, 200, outcome.response.usage, null, auth)
                }

                is ChatOutcome.Stream -> call.respondNdjson(outcome, requestId, startedAt, tracker, model, auth)
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, stream, tracker, false, error.safeStatus, null, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, stream, tracker, false, 499, null, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, stream, tracker, false, 500, null, error, auth)
            call.respondGatewayError(error)
        }
    }

    /**
     * `POST /api/generate`：Ollama 单轮补全接口（`stream` 缺省同样是 true）。
     * 请求转成「system? + user(prompt, images?)」的 OpenAI Chat 口径后走主转发链路，
     * 响应再翻译回 Ollama generate 形状（`response` 字段，而非 `message`）。
     */
    suspend fun generate(call: ApplicationCall) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var stream = true
        var auth: AuthContext? = null

        try {
            val authContext = call.authenticate(deps).also { auth = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            if (parsed !is JsonObject) throw GatewayError.badRequest("请求体必须是 JSON 对象")
            stream = (parsed["stream"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
            if ((parsed["prompt"] as? JsonPrimitive)?.content?.isBlank() != false) {
                throw GatewayError.badRequest("prompt is required")
            }

            val body = ProtocolTranslator.validateChatBody(ollamaGenerateToChat(parsed, stream))
            val resolved = deps.catalogProvider.current().resolve(body.str("model"))
            ProtocolTranslator.checkModelLength(resolved.model)
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val outcome = pipeline.forward(
                request = ChatRequest(payload = body, model = resolved.model, stream = stream),
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
            )

            when (outcome) {
                is ChatOutcome.NonStream -> {
                    call.respondJson(200, ollamaGenerateResponse(outcome.model, outcome.response))
                    record(requestId, startedAt, model, stream, tracker, true, 200, outcome.response.usage, null, auth)
                }

                is ChatOutcome.Stream -> call.respondGenerateNdjson(outcome, requestId, startedAt, tracker, model, auth)
            }
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, stream, tracker, false, error.safeStatus, null, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, stream, tracker, false, 499, null, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, stream, tracker, false, 500, null, error, auth)
            call.respondGatewayError(error)
        }
    }

    /** 流式：把 provider chunk 流写成 generate 形状的 NDJSON（`response` / `thinking` 字段）。 */
    private suspend fun ApplicationCall.respondGenerateNdjson(
        outcome: ChatOutcome.Stream,
        requestId: String,
        startedAt: Long,
        tracker: AttemptTracker,
        model: String,
        auth: AuthContext?,
    ) {
        response.header("cache-control", "no-cache")
        response.header("connection", "keep-alive")
        respondBytesWriter(contentType = NDJSON_CONTENT_TYPE) {
            var usage: ProviderUsage? = null
            var failure: GatewayError? = null
            var finishReason: String? = null
            try {
                outcome.chunks.collect { chunk ->
                    when (chunk) {
                        is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
                        is ProviderChunk.Finish -> finishReason = chunk.reason
                        is ProviderChunk.ToolCallDelta -> Unit
                        is ProviderChunk.Text -> if (chunk.text.isNotEmpty()) writeLine(generateNdjsonFrame(model, response = chunk.text))
                        is ProviderChunk.Reasoning -> if (chunk.text.isNotEmpty()) writeLine(generateNdjsonFrame(model, thinking = chunk.text))
                    }
                }
                writeLine(
                    generateNdjsonFrame(
                        model = model,
                        done = true,
                        doneReason = finishReason ?: "stop",
                        promptTokens = usage?.promptTokens,
                        completionTokens = usage?.completionTokens,
                    ),
                )
            } catch (interrupted: Throwable) {
                if (interrupted is CancellationException) throw interrupted
                failure = GatewayError(500, "上游流式传输中断：${interrupted.message ?: interrupted.javaClass.simpleName}")
                runCatching { writeLine(generateNdjsonFrame(model, done = true, doneReason = "error", errorMessage = failure!!.message)) }
            } finally {
                val error = failure
                record(
                    requestId, startedAt, model, stream = true, tracker,
                    success = error == null,
                    status = if (error == null) 200 else 500,
                    usage = usage,
                    error = error,
                    auth = auth,
                )
            }
        }
    }

    /** 流式：把 provider chunk 流写成 NDJSON（每行一个 Ollama 帧）。 */
    private suspend fun ApplicationCall.respondNdjson(
        outcome: ChatOutcome.Stream,
        requestId: String,
        startedAt: Long,
        tracker: AttemptTracker,
        model: String,
        auth: AuthContext?,
    ) {
        response.header("cache-control", "no-cache")
        response.header("connection", "keep-alive")
        respondBytesWriter(contentType = NDJSON_CONTENT_TYPE) {
            var usage: ProviderUsage? = null
            var failure: GatewayError? = null
            val pendingTools = sortedMapOf<Int, ToolAccumulator>()
            var finishReason: String? = null
            try {
                outcome.chunks.collect { chunk ->
                    when (chunk) {
                        is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
                        is ProviderChunk.Finish -> finishReason = chunk.reason
                        is ProviderChunk.ToolCallDelta -> {
                            val entry = pendingTools.getOrPut(chunk.index) { ToolAccumulator() }
                            chunk.name?.let { entry.name += it }
                            chunk.argumentsDelta?.let { entry.arguments += it }
                        }
                        is ProviderChunk.Text -> if (chunk.text.isNotEmpty()) writeLine(ndjsonFrame(model, content = chunk.text))
                        is ProviderChunk.Reasoning -> if (chunk.text.isNotEmpty()) writeLine(ndjsonFrame(model, thinking = chunk.text))
                    }
                }
                if (pendingTools.isNotEmpty()) {
                    writeLine(ndjsonFrame(model, toolCalls = pendingTools.values.map { it.toJson() }))
                }
                writeLine(
                    ndjsonFrame(
                        model = model,
                        done = true,
                        doneReason = finishReason ?: "stop",
                        promptTokens = usage?.promptTokens,
                        completionTokens = usage?.completionTokens,
                    ),
                )
            } catch (interrupted: Throwable) {
                if (interrupted is CancellationException) throw interrupted
                failure = GatewayError(500, "上游流式传输中断：${interrupted.message ?: interrupted.javaClass.simpleName}")
                runCatching { writeLine(ndjsonFrame(model, done = true, doneReason = "error", errorMessage = failure!!.message)) }
            } finally {
                val error = failure
                record(
                    requestId, startedAt, model, stream = true, tracker,
                    success = error == null,
                    status = if (error == null) 200 else 500,
                    usage = usage,
                    error = error,
                    auth = auth,
                )
            }
        }
    }

    private suspend fun io.ktor.utils.io.ByteWriteChannel.writeLine(line: String) {
        writeString(line)
        flush()
    }

    // ───────────────────────── 请求翻译 ─────────────────────────

    /** Ollama 请求体 → OpenAI Chat 请求体（源 `ollama_chat_to_openai`）。 */
    fun ollamaToChat(req: JsonObject, stream: Boolean): JsonObject = buildJsonObject {
        req.str("model")?.let { put("model", it) }
        put("stream", stream)
        if (stream) putJsonObject("stream_options") { put("include_usage", true) }

        // 源项目只在请求带 messages 时才放进 OpenAI 请求体，缺 messages 交给
        // `validate_chat_request` 统一回 400（这里同样只透传、不补空数组）。
        (req["messages"] as? JsonArray)?.let { messages ->
            put("messages", JsonArray(messages.map { element -> convertMessage(element as? JsonObject ?: JsonObject(emptyMap())) }))
        }
        (req["tools"] as? JsonArray)?.let { tools -> put("tools", tools) }

        val options = req["options"] as? JsonObject
        if (options != null) {
            options["temperature"]?.let { put("temperature", it) }
            options["top_p"]?.let { put("top_p", it) }
            options["num_predict"]?.let { put("max_tokens", it) }
            options["stop"]?.let { put("stop", it) }
        }
    }

    /** Ollama generate 请求体 → OpenAI Chat 请求体（`prompt` + `system` + `images` → messages）。 */
    fun ollamaGenerateToChat(req: JsonObject, stream: Boolean): JsonObject = buildJsonObject {
        req.str("model")?.let { put("model", it) }
        put("stream", stream)
        if (stream) putJsonObject("stream_options") { put("include_usage", true) }

        val prompt = req.str("prompt").orEmpty()
        val images = (req["images"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        put("messages", buildJsonArray {
            req.str("system")?.takeIf { it.isNotEmpty() }?.let { system ->
                add(buildJsonObject { put("role", "system"); put("content", system) })
            }
            add(
                buildJsonObject {
                    put("role", "user")
                    if (images.isNotEmpty()) {
                        put("content", buildJsonArray {
                            if (prompt.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", prompt) })
                            images.forEach { b64 ->
                                val url = if (b64.startsWith("data:")) b64 else "data:image/png;base64,$b64"
                                add(
                                    buildJsonObject {
                                        put("type", "image_url")
                                        putJsonObject("image_url") { put("url", url) }
                                    },
                                )
                            }
                        })
                    } else {
                        put("content", prompt)
                    }
                },
            )
        })

        when (val format = req["format"]) {
            is JsonPrimitive -> if (format.isString && format.content == "json") {
                putJsonObject("response_format") { put("type", "json_object") }
            }
            is JsonObject -> putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "response")
                    put("schema", format)
                }
            }
            else -> Unit
        }

        val options = req["options"] as? JsonObject
        if (options != null) {
            options["temperature"]?.let { put("temperature", it) }
            options["top_p"]?.let { put("top_p", it) }
            options["num_predict"]?.let { put("max_tokens", it) }
            options["stop"]?.let { put("stop", it) }
        }
    }

    private fun convertMessage(msg: JsonObject): JsonObject = buildJsonObject {
        put("role", msg.str("role") ?: "user")
        val text = msg.str("content").orEmpty()
        val images = (msg["images"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (images.isNotEmpty()) {
            put("content", buildJsonArray {
                if (text.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", text) })
                images.forEach { b64 ->
                    val url = if (b64.startsWith("data:")) b64 else "data:image/png;base64,$b64"
                    add(
                        buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", url) }
                        },
                    )
                }
            })
        } else {
            put("content", text)
        }

        (msg["tool_calls"] as? JsonArray)?.let { calls ->
            put("tool_calls", buildJsonArray {
                calls.forEachIndexed { index, element ->
                    val call = element as? JsonObject ?: return@forEachIndexed
                    val function = call["function"] as? JsonObject
                    add(
                        buildJsonObject {
                            put("id", call.str("id") ?: "call_$index")
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", function?.str("name").orEmpty())
                                put("arguments", function?.get("arguments")?.toString().orEmpty().ifBlank { "{}" })
                            }
                        },
                    )
                }
            })
        }
        msg["tool_call_id"]?.let { put("tool_call_id", it) }
    }

    // ───────────────────────── 响应翻译 ─────────────────────────

    /** 非流式 Ollama 响应（源 `openai_to_ollama_non_stream`）。 */
    fun ollamaResponse(model: String, response: ProviderResponse): JsonObject = buildJsonObject {
        put("model", model)
        put("created_at", timestamp(deps.clock()))
        putJsonObject("message") {
            put("role", "assistant")
            put("content", response.content ?: "")
            response.reasoning?.takeIf { it.isNotEmpty() }?.let { put("thinking", it) }
            if (response.toolCalls.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    response.toolCalls.forEach { call ->
                        add(
                            buildJsonObject {
                                putJsonObject("function") {
                                    put("name", call.name)
                                    put("arguments", parseArguments(call.arguments))
                                }
                            },
                        )
                    }
                })
            }
        }
        put("done", true)
        put("done_reason", response.finishReason ?: "stop")
        put("prompt_eval_count", response.usage?.promptTokens ?: 0)
        put("eval_count", response.usage?.completionTokens ?: 0)
    }

    /** 非流式 Ollama generate 响应：`response` 为正文，`thinking` 为思考内容。 */
    fun ollamaGenerateResponse(model: String, response: ProviderResponse): JsonObject = buildJsonObject {
        put("model", model)
        put("created_at", timestamp(deps.clock()))
        put("response", response.content ?: "")
        response.reasoning?.takeIf { it.isNotEmpty() }?.let { put("thinking", it) }
        put("done", true)
        put("done_reason", response.finishReason ?: "stop")
        put("prompt_eval_count", response.usage?.promptTokens ?: 0)
        put("eval_count", response.usage?.completionTokens ?: 0)
    }

    private fun generateNdjsonFrame(
        model: String,
        response: String? = null,
        thinking: String? = null,
        done: Boolean = false,
        doneReason: String? = null,
        promptTokens: Int? = null,
        completionTokens: Int? = null,
        errorMessage: String? = null,
    ): String {
        val frame = buildJsonObject {
            put("model", model)
            put("created_at", timestamp(deps.clock()))
            put("response", response ?: "")
            thinking?.let { put("thinking", it) }
            put("done", done)
            doneReason?.let { put("done_reason", it) }
            promptTokens?.let { put("prompt_eval_count", it) }
            completionTokens?.let { put("eval_count", it) }
            errorMessage?.let { put("error", it) }
        }
        return frame.toString() + "\n"
    }

    private fun ndjsonFrame(
        model: String,
        content: String? = null,
        thinking: String? = null,
        toolCalls: List<JsonObject>? = null,
        done: Boolean = false,
        doneReason: String? = null,
        promptTokens: Int? = null,
        completionTokens: Int? = null,
        errorMessage: String? = null,
    ): String {
        val frame = buildJsonObject {
            put("model", model)
            put("created_at", timestamp(deps.clock()))
            putJsonObject("message") {
                put("role", "assistant")
                put("content", content ?: "")
                thinking?.let { put("thinking", it) }
                toolCalls?.takeIf { it.isNotEmpty() }?.let { calls -> put("tool_calls", JsonArray(calls)) }
            }
            put("done", done)
            doneReason?.let { put("done_reason", it) }
            promptTokens?.let { put("prompt_eval_count", it) }
            completionTokens?.let { put("eval_count", it) }
            errorMessage?.let { put("error", it) }
        }
        return frame.toString() + "\n"
    }

    private class ToolAccumulator {
        var name: String = ""
        var arguments: String = ""
        fun toJson(): JsonObject = buildJsonObject {
            putJsonObject("function") {
                put("name", name)
                put("arguments", parseArguments(arguments))
            }
        }
    }

    // ───────────────────────── 公共小工具 ─────────────────────────

    private fun visibleModelIds(scope: List<String>?): List<String> =
        deps.catalogProvider.current().openModelIds.filter { scope == null || scope.contains(it) }

    private fun tagItem(id: String) = buildJsonObject {
        val family = inferFamily(id)
        put("name", id)
        put("model", id)
        put("modified_at", MODIFIED_AT)
        put("size", 0)
        put("digest", "")
        putJsonObject("details") {
            put("parent_model", "")
            put("format", "gguf")
            put("family", family)
            putJsonArray("families") { add(JsonPrimitive(family)) }
            put("parameter_size", "unknown")
            put("quantization_level", "unknown")
        }
    }

    /** 鉴权可选：没带 / 带错 Key 都按「不限模型」处理，与 `/v1/models` 一致。 */
    private suspend fun optionalScope(call: ApplicationCall): List<String>? =
        runCatching { call.authenticate(deps) }.getOrNull()?.scopeModels

    private fun record(
        requestId: String,
        startedAt: Long,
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
                    protocol = "ollama_chat",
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

    companion object {
        const val COMPAT_VERSION = "0.12.0"
        const val DEFAULT_CONTEXT_LENGTH = 128_000L
        private const val MODIFIED_AT = "1970-01-01T00:00:00Z"
        private val NDJSON_CONTENT_TYPE: ContentType = ContentType.parse("application/x-ndjson")

        /** 源 `infer_family`：按模型名猜一个 Ollama 家族名（纯展示用）。 */
        fun inferFamily(modelId: String): String {
            val lower = modelId.lowercase()
            return when {
                lower.contains("claude") -> "claude"
                lower.contains("gpt") || lower.contains("o1") || lower.contains("o3") || lower.contains("o4") -> "gpt"
                lower.contains("gemini") -> "gemini"
                lower.contains("deepseek") -> "deepseek"
                lower.contains("qwen") -> "qwen2"
                lower.contains("glm") -> "glm"
                else -> "llama"
            }
        }

        /** 工具参数在 Ollama 侧是对象而不是字符串：能解析就解析，否则给 `{}`。 */
        internal fun parseArguments(raw: String): kotlinx.serialization.json.JsonElement {
            if (raw.isBlank()) return JsonObject(emptyMap())
            return runCatching { GatewayJson.parseToJsonElement(raw) }.getOrDefault(JsonObject(emptyMap()))
        }

        internal fun timestamp(epochMs: Long): String {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date(epochMs))
        }

        private fun looksVision(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return listOf("vision", "-vl", "vl-", "4o", "gemini", "claude-3", "claude-4").any { lower.contains(it) }
        }

        private fun looksThinking(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return listOf("thinking", "reason", "deepseek-r1", "o1", "o3", "o4").any { lower.contains(it) }
        }
    }
}
