package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.core.DecisionProtocolCodec
import com.agent2api.core.SseFrame
import com.agent2api.core.UsageFields
import com.agent2api.core.arr
import com.agent2api.core.collectText
import com.agent2api.core.collectBytes
import com.agent2api.core.int
import com.agent2api.core.long
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.core.toSseFrames
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
import com.agent2api.provider.DecisionProtocol
import com.agent2api.provider.DecisionRequest
import com.agent2api.provider.EmbeddingsRequest
import com.agent2api.provider.ImageEditRequest
import com.agent2api.provider.ImageGenerationRequest
import com.agent2api.provider.ModelDescriptor
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderCapabilities
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.RequestPolicy
import com.agent2api.provider.RerankRequest
import com.agent2api.provider.SpeechAudio
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.TranscriptionRequest
import com.agent2api.provider.TranscriptionResult
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamResponseKind
import com.agent2api.provider.ValidationResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 通用 OpenAI 兼容 Provider（对应源项目 `custom` 适配器 + 内置 OpenAI 协议类上游）。
 *
 * 配置项（[ProviderConfig]）：
 *  - `baseUrl`：上游地址，如 `https://api.example.com/v1`（缺省 `https://api.openai.com/v1`）；
 *  - `settings` 可带 `organization` / `extraHeaders`（JSON 对象）。
 *
 * 凭证（[ProviderCredentials]）：`apiKey`。
 *
 * 上游响应形态：OpenAI Chat Completions（SSE 或非流式 JSON）。
 */
class OpenAiCompatProvider(
    private val http: UpstreamHttp,
    override val metadata: ProviderMetadata = defaultMetadata(),
) : ProviderAdapter {

    override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> {
        val response = http.execute(
            OutboundRequest(
                method = "GET",
                url = apiRoot(ctx.config) + "/models",
                headers = authHeaders(ctx.credentials, ctx.config),
            )
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        val root = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptyList()
        val data = root["data"] as? JsonArray ?: return emptyList()
        return data.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            ModelDescriptor(id = id, upstreamId = id, ownedBy = obj.str("owned_by"), created = obj.long("created"))
        }
    }

    override suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult {
        if (credentials.apiKey.isNullOrBlank()) return ValidationResult(false, "缺少 API Key")
        return try {
            val ctx = ProviderContext(accountId = 0, credentials = credentials, config = config, upstreamModel = "", requestId = "validate")
            val models = listModels(ctx)
            ValidationResult(true, "可用，上游返回 ${models.size} 个模型")
        } catch (e: UpstreamException) {
            ValidationResult(false, "校验失败（HTTP ${e.status}）：${e.body.take(200)}")
        } catch (e: Exception) {
            ValidationResult(false, "校验失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan {
        val body = buildJsonObject {
            req.payload.forEach { (k, v) ->
                if (k != "stream" && k != "model") put(k, v)
            }
            put("model", ctx.upstreamModel)
            put("stream", req.stream)
        }
        if (protocolOf(ctx.config) == AnthropicUpstream.PROTOCOL) {
            val headers = anthropicHeaders(ctx.credentials, ctx.config).toMutableMap()
            headers["Content-Type"] = "application/json"
            headers["Accept"] = if (req.stream) "text/event-stream" else "application/json"
            return ChatRequestPlan(
                url = AnthropicUpstream.endpoint(ctx.config.baseUrl ?: ctx.config.settingString("baseUrl")),
                headers = headers,
                body = AnthropicUpstream.requestBody(body),
                responseKind = UpstreamResponseKind.CHAT,
                policy = RequestPolicy(),
            )
        }
        if (protocolOf(ctx.config) == ResponsesUpstream.PROTOCOL) {
            val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
            headers["Content-Type"] = "application/json"
            headers["Accept"] = if (req.stream) "text/event-stream" else "application/json"
            return ChatRequestPlan(
                url = ResponsesUpstream.endpoint(ctx.config.baseUrl ?: ctx.config.settingString("baseUrl")),
                headers = headers,
                body = ResponsesUpstream.requestBody(body),
                responseKind = UpstreamResponseKind.CHAT,
                policy = RequestPolicy(),
            )
        }
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = if (req.stream) "text/event-stream" else "application/json"
        return ChatRequestPlan(
            url = apiRoot(ctx.config) + "/chat/completions",
            headers = headers,
            body = body,
            responseKind = UpstreamResponseKind.CHAT,
            policy = RequestPolicy(),
        )
    }

    override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): Flow<ProviderChunk> = flow {
        val plan = buildChatRequest(req, ctx)
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = plan.url,
                headers = plan.headers,
                body = plan.body.toString(),
            )
        )
        val contentType = response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value.orEmpty()
        if (response.status !in 200..299) {
            val text = response.body.collectText()
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        if (protocolOf(ctx.config) == AnthropicUpstream.PROTOCOL) {
            if (contentType.isNotBlank() && !contentType.contains("text/event-stream", ignoreCase = true)) {
                val parsed = AnthropicUpstream.parseResponse(response.body.collectText())
                parsed.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Reasoning(it)) }
                parsed.content?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Text(it)) }
                parsed.toolCalls.forEachIndexed { index, call ->
                    emit(ProviderChunk.ToolCallDelta(index, call.id, call.name, call.arguments))
                }
                parsed.usage?.let { emit(it.asChunk()) }
                emit(ProviderChunk.Finish(parsed.finishReason ?: "stop"))
                return@flow
            }
            val decoder = AnthropicUpstream.StreamDecoder()
            var sawFinish = false
            response.body.toSseFrames().collect { frame ->
                for (chunk in decoder.decode(frame.event, frame.data)) {
                    if (chunk is ProviderChunk.Finish) sawFinish = true
                    emit(chunk)
                }
            }
            if (!sawFinish) decoder.closing().forEach { emit(it) }
            return@flow
        }
        if (protocolOf(ctx.config) == ResponsesUpstream.PROTOCOL) {
            if (contentType.isNotBlank() && !contentType.contains("text/event-stream", ignoreCase = true)) {
                val parsed = ResponsesUpstream.parseResponse(response.body.collectText())
                parsed.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Reasoning(it)) }
                parsed.content?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Text(it)) }
                parsed.toolCalls.forEach { call ->
                    emit(ProviderChunk.ToolCallDelta(call.index, call.id, call.name, call.arguments))
                }
                parsed.usage?.let { emit(it.asChunk()) }
                emit(ProviderChunk.Finish(parsed.finishReason ?: "stop"))
                return@flow
            }
            val decoder = ResponsesUpstream.StreamDecoder()
            var sawFinish = false
            response.body.toSseFrames().collect { frame ->
                for (chunk in decoder.decode(frame.event, frame.data)) {
                    if (chunk is ProviderChunk.Finish) sawFinish = true
                    emit(chunk)
                }
            }
            if (!sawFinish) emit(ProviderChunk.Finish("stop"))
            return@flow
        }
        if (contentType.isNotBlank() && !contentType.contains("text/event-stream", ignoreCase = true)) {
            // 上游忽略 stream 参数返回普通 JSON：按非流式响应拆成 chunk。
            val parsed = parseCompletionJson(response.body.collectText())
            parsed.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Reasoning(it)) }
            parsed.content?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Text(it)) }
            parsed.toolCalls.forEachIndexed { index, call ->
                emit(ProviderChunk.ToolCallDelta(index, call.id, call.name, call.arguments))
            }
            parsed.usage?.let { emit(it.asChunk()) }
            emit(ProviderChunk.Finish(parsed.finishReason ?: if (parsed.toolCalls.isNotEmpty()) "tool_calls" else "stop"))
            return@flow
        }
        var sawFinish = false
        response.body.toSseFrames().collect { frame ->
            for (chunk in parseSseFrame(frame, response.status, response.headers)) {
                if (chunk is ProviderChunk.Finish) sawFinish = true
                emit(chunk)
            }
        }
        if (!sawFinish) emit(ProviderChunk.Finish("stop"))
    }

    override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
        val plan = buildChatRequest(req.copy(stream = false), ctx)
        val response = http.execute(OutboundRequest(method = "POST", url = plan.url, headers = plan.headers, body = plan.body.toString()))
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        if (protocolOf(ctx.config) == AnthropicUpstream.PROTOCOL) return AnthropicUpstream.parseResponse(text)
        if (protocolOf(ctx.config) == ResponsesUpstream.PROTOCOL) return ResponsesUpstream.parseResponse(text)
        return parseCompletionJson(text)
    }

    /**
     * `POST {apiRoot}/embeddings`：只支持 OpenAI 协议的上游。
     *
     * Anthropic / Responses 协议没有嵌入端点，直接声明不支持（网关层回 501），
     * 避免把它们当成 OpenAI 端点硬打一个 404 回来。
     */
    override fun supportsEmbeddings(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    override suspend fun embeddings(req: EmbeddingsRequest, ctx: ProviderContext): JsonObject {
        val body = buildJsonObject {
            req.payload.forEach { (k, v) -> if (k != "model") put(k, v) }
            put("model", ctx.upstreamModel)
        }
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/embeddings",
                headers = headers,
                body = body.toString(),
            ),
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        return runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, "上游返回的不是 JSON 对象：${text.take(200)}")
    }

    /** 重排端点同样是 OpenAI 兼容族（`/rerank`，Jina/Cohere 风格），Anthropic/Responses 协议不支持。 */
    override fun supportsRerank(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    override suspend fun rerank(req: RerankRequest, ctx: ProviderContext): JsonObject {
        val body = buildJsonObject {
            req.payload.forEach { (k, v) -> if (k != "model") put(k, v) }
            put("model", ctx.upstreamModel)
        }
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/rerank",
                headers = headers,
                body = body.toString(),
            ),
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        return runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, "上游返回的不是 JSON 对象：${text.take(200)}")
    }

    /**
     * 决策模型（Decisions / System One）走自定义上游的 `/decisions` 或 `/systemone` 端点，
     * 与重排一样只支持 OpenAI 兼容族（Anthropic / Responses 协议不支持）。
     */
    override fun supportsDecisions(config: ProviderConfig): Boolean =
        DecisionProtocol.fromCustomProtocol(protocolOf(config)) != null

    override suspend fun decisions(req: DecisionRequest, ctx: ProviderContext): JsonObject {
        val upstreamProtocol = DecisionProtocol.fromCustomProtocol(protocolOf(ctx.config))
            ?: throw UpstreamException(501, "上游协议 ${protocolOf(ctx.config)} 不支持决策接口")
        val requestedModel = (req.payload["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val translated = DecisionProtocolCodec.translateRequest(
            body = req.payload,
            client = req.clientProtocol,
            upstream = upstreamProtocol,
            wireModel = ctx.upstreamModel,
        )
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        if (upstreamProtocol == DecisionProtocol.SYSTEM_ONE) {
            val base = DecisionUpstream.decisionBase(ctx.config).lowercase()
            if (DecisionUpstream.isVolcengineArk(base, ctx.config)) {
                headers["ark-beta-systemone-api"] = "true"
            }
        }
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = DecisionUpstream.endpointUrl(ctx.config, upstreamProtocol),
                headers = headers,
                body = translated.payload.toString(),
            ),
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        val body = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, "上游返回的不是 JSON 对象：${text.take(200)}")
        if (body["error"] != null && body["error"] !is JsonNull) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        return runCatching {
            DecisionProtocolCodec.translateResponse(body, translated.context, requestedModel)
        }.getOrElse { error ->
            throw UpstreamException(502, error.message ?: "上游决策响应解析失败")
        }
    }

    /** 图片生成走 OpenAI 兼容的 `/images/generations`；Anthropic/Responses 协议不支持。 */
    override fun supportsImageGeneration(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    override suspend fun generateImages(req: ImageGenerationRequest, ctx: ProviderContext): JsonObject {
        val body = buildJsonObject {
            req.payload.forEach { (k, v) -> if (k != "model") put(k, v) }
            put("model", ctx.upstreamModel)
        }
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/images/generations",
                headers = headers,
                body = body.toString(),
            ),
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        return runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, "上游返回的不是 JSON 对象：${text.take(200)}")
    }

    /** 图片编辑走 OpenAI 兼容的 multipart `/images/edits`；Anthropic/Responses 协议不支持。 */
    override fun supportsImageEditing(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    /** 语音合成走 OpenAI 兼容的 `/audio/speech`（返回二进制音频）；Anthropic/Responses 协议不支持。 */
    override fun supportsSpeech(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    override suspend fun speech(req: SpeechRequest, ctx: ProviderContext): SpeechAudio {
        val body = buildJsonObject {
            req.payload.forEach { (k, v) -> if (k != "model") put(k, v) }
            put("model", ctx.upstreamModel)
        }
        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "audio/*"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/audio/speech",
                headers = headers,
                body = body.toString(),
            ),
        )
        if (response.status !in 200..299) {
            val text = response.body.collectText()
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        val bytes = response.body.collectBytes()
        if (bytes.isEmpty()) throw UpstreamException(502, "上游返回了空的音频响应")
        return SpeechAudio(bytes, response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value)
    }

    /** 语音转写走 OpenAI 兼容的 multipart `/audio/transcriptions`；Anthropic/Responses 协议不支持。 */
    override fun supportsTranscription(config: ProviderConfig): Boolean = protocolOf(config) == "openai"

    override suspend fun transcribe(req: TranscriptionRequest, ctx: ProviderContext): TranscriptionResult {
        val boundary = "----agent2api" + java.util.UUID.randomUUID().toString().replace("-", "")
        val out = java.io.ByteArrayOutputStream()
        fun line(text: String) = out.write((text + "\r\n").toByteArray(Charsets.UTF_8))
        fun textPart(name: String, value: String) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$name\"")
            line("")
            line(value)
        }

        textPart("model", ctx.upstreamModel)
        req.fields.forEach { (key, value) ->
            if (key == "model") return@forEach
            val text = (value as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                ?: value.toString()
            textPart(key, text)
        }
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"file\"; filename=\"${req.file.filename.replace("\"", "")}\"")
        line("Content-Type: ${req.file.contentType ?: "application/octet-stream"}")
        line("")
        out.write(req.file.bytes)
        line("")
        line("--$boundary--")
        line("")

        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/audio/transcriptions",
                headers = headers,
                bodyBytes = out.toByteArray(),
            ),
        )
        if (response.status !in 200..299) {
            val text = response.body.collectText()
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        val bytes = response.body.collectBytes()
        if (bytes.isEmpty()) throw UpstreamException(502, "上游返回了空的转写响应")
        return TranscriptionResult(
            bytes,
            response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value,
        )
    }

    override suspend fun editImages(req: ImageEditRequest, ctx: ProviderContext): JsonObject {
        val boundary = "----agent2api" + java.util.UUID.randomUUID().toString().replace("-", "")
        val out = java.io.ByteArrayOutputStream()
        fun line(text: String) = out.write((text + "\r\n").toByteArray(Charsets.UTF_8))
        fun field(name: String, value: String) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$name\"")
            line("")
            line(value)
        }
        fun file(name: String, filename: String, mime: String, bytes: ByteArray) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$name\"; filename=\"$filename\"")
            line("Content-Type: $mime")
            line("")
            out.write(bytes)
            line("")
        }

        val images = req.payload["images"] as? JsonArray ?: JsonArray(emptyList())
        val imageField = if (images.size > 1) "image[]" else "image"
        for ((index, element) in images.withIndex()) {
            val url = ((element as? JsonObject)?.get("image_url") as? JsonPrimitive)?.content ?: continue
            val decoded = decodeDataUrl(url)
            if (decoded == null) {
                field("images", url)
            } else {
                file(imageField, "image$index.${decoded.first}", decoded.second, decoded.third)
            }
        }
        for ((key, value) in req.payload) {
            if (key == "images") continue
            val text = if (key == "model") {
                ctx.upstreamModel
            } else {
                when (value) {
                    is JsonPrimitive -> value.content
                    else -> value.toString()
                }
            }
            field(key, text)
        }
        line("--$boundary--")

        val headers = authHeaders(ctx.credentials, ctx.config).toMutableMap()
        headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
        headers["Accept"] = "application/json"
        val response = http.execute(
            OutboundRequest(
                method = "POST",
                url = apiRoot(ctx.config) + "/images/edits",
                headers = headers,
                bodyBytes = out.toByteArray(),
            ),
        )
        val text = response.body.collectText()
        if (response.status !in 200..299) {
            throw UpstreamException(response.status, text, response.headers, retryAfter(response.headers))
        }
        return runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, "上游返回的不是 JSON 对象：${text.take(200)}")
    }

    /** `data:image/png;base64,...` → (扩展名, MIME, 字节)；非 data URL 返回 null。 */
    private fun decodeDataUrl(url: String): Triple<String, String, ByteArray>? {
        if (!url.startsWith("data:")) return null
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val meta = url.substring("data:".length, comma)
        if (!meta.endsWith(";base64")) return null
        val mime = meta.substringBefore(';').takeIf { it.startsWith("image/") } ?: return null
        val bytes = runCatching { java.util.Base64.getDecoder().decode(url.substring(comma + 1)) }.getOrNull()
            ?: return null
        val ext = mime.substringAfter('/').replace("jpeg", "jpg")
        return Triple(ext, mime, bytes)
    }

    override fun classifyError(status: Int, body: String, headers: Map<String, String>): UpstreamErrorClass {
        val root = runCatching { GatewayJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val errorObj = (root?.get("error") as? JsonObject) ?: root
        val codeText = errorObj?.str("code") ?: errorObj?.str("type")
        val code = codeText?.toLongOrNull() ?: errorObj?.long("code")
        val message = errorObj?.str("message")
        val retryAfter = retryAfter(headers)
        val resetAt = errorObj?.long("reset_at")

        if (status == 429 || code == 6004L || isQuotaCode(codeText, message)) {
            return UpstreamErrorClass.QuotaLimited(
                status = status,
                resetAt = resetAt,
                retryAfterSeconds = retryAfter,
                message = message,
                upstreamCode = code,
            )
        }
        if (status == 401 || isTokenExpiredCode(codeText, message)) {
            return UpstreamErrorClass.TokenExpired(status = status, message = message)
        }
        if (isContentBlocked(status, codeText, message)) {
            return UpstreamErrorClass.ContentBlocked(status = status, message = message, upstreamCode = code)
        }
        return UpstreamErrorClass.Fatal(status = status, message = message, upstreamCode = code)
    }

    override fun neutralizeForRetry(req: ChatRequest): ChatRequest? {
        val messages = ArrayList<JsonElement>()
        messages.add(buildJsonObject {
            put("role", "user")
            put("content", "请用中性、安全的方式回复：你好。")
        })
        val payload = buildJsonObject {
            req.payload.forEach { (k, v) -> if (k != "messages") put(k, v) }
            put("messages", JsonArray(messages))
        }
        return req.copy(payload = payload)
    }

    override suspend fun refreshCredentials(credentials: ProviderCredentials, config: ProviderConfig): ProviderCredentials? = null

    // ───────────────────────── 内部解析 ─────────────────────────

    internal fun apiRoot(config: ProviderConfig): String {
        val base = (config.baseUrl ?: config.settingString("baseUrl") ?: DEFAULT_BASE_URL).trim().trimEnd('/')
        val path = base.substringAfter("://", base).substringAfter('/', "")
        return if (Regex("^v\\d+").containsMatchIn(path)) base else "$base/v1"
    }

    /** 上游协议：`openai`（默认）或 `anthropic`。 */
    private fun protocolOf(config: ProviderConfig): String =
        (config.settingString("upstreamProtocol") ?: "openai").lowercase()

    /** Anthropic 风格的鉴权头：`x-api-key` + `anthropic-version`，再叠加用户自定义头。 */
    private fun anthropicHeaders(credentials: ProviderCredentials, config: ProviderConfig): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        credentials.apiKey?.takeIf { it.isNotBlank() }?.let { headers["x-api-key"] = it }
        headers["anthropic-version"] = AnthropicUpstream.API_VERSION
        (config.settings["extraHeaders"] as? JsonObject)?.forEach { (k, v) ->
            (v as? JsonPrimitive)?.takeIf { it.isString }?.let { headers[k] = it.content }
        }
        return headers
    }

    private fun authHeaders(credentials: ProviderCredentials, config: ProviderConfig): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        credentials.apiKey?.takeIf { it.isNotBlank() }?.let { headers["Authorization"] = "Bearer $it" }
        config.settingString("organization")?.takeIf { it.isNotBlank() }?.let { headers["OpenAI-Organization"] = it }
        (config.settings["extraHeaders"] as? JsonObject)?.forEach { (k, v) ->
            (v as? JsonPrimitive)?.takeIf { it.isString }?.let { headers[k] = it.content }
        }
        return headers
    }

    private fun retryAfter(headers: Map<String, String>): Long? =
        headers.entries.firstOrNull { it.key.equals("retry-after", ignoreCase = true) }?.value?.trim()?.toLongOrNull()

    private fun isQuotaCode(code: String?, message: String?): Boolean {
        val c = code?.lowercase().orEmpty()
        val m = message?.lowercase().orEmpty()
        return c.contains("rate_limit") || c.contains("quota") || c.contains("insufficient_quota") ||
            m.contains("rate limit") || m.contains("quota") || m.contains("too many requests") || m.contains("额度")
    }

    private fun isTokenExpiredCode(code: String?, message: String?): Boolean {
        val c = code?.lowercase().orEmpty()
        val m = message?.lowercase().orEmpty()
        return c.contains("token_expired") || c.contains("invalid_token") || c.contains("unauthorized") ||
            m.contains("token expired") || m.contains("invalid token") || m.contains("过期")
    }

    private fun isContentBlocked(status: Int, code: String?, message: String?): Boolean {
        if (status != 400 && status != 403 && status != 451) return false
        val c = code?.lowercase().orEmpty()
        val m = message?.lowercase().orEmpty()
        return c.contains("content_filter") || c.contains("content_policy") || c.contains("safety") ||
            m.contains("content filter") || m.contains("content policy") || m.contains("内容安全") || m.contains("敏感")
    }

    /** 把一帧 SSE 解析为 ProviderChunk 列表；错误帧直接抛 [UpstreamException]。 */
    internal fun parseSseFrame(frame: SseFrame, status: Int, headers: Map<String, String>): List<ProviderChunk> {
        val data = frame.data.trim()
        if (data.isEmpty() || data == "[DONE]") return emptyList()
        val obj = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return emptyList()
        if (obj["error"] != null && obj["error"] !is JsonNull) {
            throw UpstreamException(status, data, headers)
        }
        val out = ArrayList<ProviderChunk>()
        val usageObj = obj.obj("usage")
        val choice = obj.arr("choices")?.firstOrNull() as? JsonObject
        if (choice != null) {
            val delta = choice.obj("delta") ?: choice.obj("message")
            if (delta != null) {
                delta.str("reasoning_content")?.takeIf { it.isNotEmpty() }?.let { out.add(ProviderChunk.Reasoning(it)) }
                delta.str("reasoning")?.takeIf { it.isNotEmpty() }?.let { out.add(ProviderChunk.Reasoning(it)) }
                when (val content = delta["content"]) {
                    is JsonPrimitive -> content.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }?.let { out.add(ProviderChunk.Text(it)) }
                    is JsonArray -> content.forEach { part ->
                        val text = (part as? JsonObject)?.str("text")
                        if (!text.isNullOrEmpty()) out.add(ProviderChunk.Text(text))
                    }
                    else -> Unit
                }
                delta.arr("tool_calls")?.forEachIndexed { fallbackIndex, item ->
                    val call = item as? JsonObject ?: return@forEachIndexed
                    val fn = call.obj("function")
                    out.add(
                        ProviderChunk.ToolCallDelta(
                            index = call.int("index") ?: fallbackIndex,
                            id = call.str("id"),
                            name = fn?.str("name"),
                            argumentsDelta = fn?.str("arguments"),
                        )
                    )
                }
            }
            choice.str("finish_reason")?.let { out.add(ProviderChunk.Finish(it)) }
        }
        if (usageObj != null) {
            out.add(
                ProviderChunk.Usage(
                    promptTokens = usageObj.int("prompt_tokens"),
                    completionTokens = usageObj.int("completion_tokens"),
                    totalTokens = usageObj.int("total_tokens"),
                    cacheReadTokens = UsageFields.cacheRead(usageObj).takeIf { it > 0 },
                    cacheCreationTokens = UsageFields.cacheCreation(usageObj).takeIf { it > 0 },
                )
            )
        }
        return out
    }

    internal fun parseCompletionJson(text: String): ProviderResponse {
        val obj = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, text)
        val choice = obj.arr("choices")?.firstOrNull() as? JsonObject
        val message = choice?.obj("message")
        val content = when (val c = message?.get("content")) {
            is JsonPrimitive -> c.takeIf { it.isString }?.content
            is JsonArray -> c.mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("")
            else -> null
        }
        val reasoning = message?.str("reasoning_content") ?: message?.str("reasoning")
        val toolCalls = ArrayList<ToolCall>()
        message?.arr("tool_calls")?.forEachIndexed { index, item ->
            val call = item as? JsonObject ?: return@forEachIndexed
            val fn = call.obj("function")
            toolCalls.add(
                ToolCall(
                    id = call.str("id") ?: "call_$index",
                    name = fn?.str("name") ?: "",
                    arguments = fn?.str("arguments") ?: "{}",
                    index = index,
                )
            )
        }
        val usageObj = obj.obj("usage")
        val usage = usageObj?.let {
            ProviderUsage(
                promptTokens = it.int("prompt_tokens") ?: 0,
                completionTokens = it.int("completion_tokens") ?: 0,
                totalTokens = it.int("total_tokens") ?: ((it.int("prompt_tokens") ?: 0) + (it.int("completion_tokens") ?: 0)),
                cacheReadTokens = UsageFields.cacheRead(it),
                cacheCreationTokens = UsageFields.cacheCreation(it),
            )
        }
        return ProviderResponse(
            content = content,
            reasoning = reasoning,
            toolCalls = toolCalls,
            finishReason = choice?.str("finish_reason"),
            usage = usage,
        )
    }

    companion object {
        const val ID = "openai-compat"
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

        fun defaultMetadata(): ProviderMetadata = metadataFor(ID, "OpenAI 兼容上游")

        /**
         * 以任意 providerId 生成元数据：Android 端把「每个 Provider 配置」都实例化为
         * 一个 OpenAI 兼容适配器，providerId 即配置行的 id（账号按它路由）。
         */
        fun metadataFor(providerId: String, displayName: String? = null): ProviderMetadata = ProviderMetadata(
            id = ProviderId(providerId),
            displayName = displayName?.takeIf { it.isNotBlank() } ?: providerId,
            category = ProviderCategory.CUSTOM,
            capabilities = ProviderCapabilities(
                streaming = true,
                tools = true,
                vision = true,
                reasoning = true,
                usage = true,
                webLogin = false,
                refresh = false,
                modelList = true,
            ),
            origins = emptyList(),
            description = "通用 OpenAI Chat Completions 兼容上游（自定义 baseUrl + apiKey）",
        )
    }
}
