package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.core.SseFrame
import com.agent2api.core.arr
import com.agent2api.core.collectText
import com.agent2api.core.int
import com.agent2api.core.long
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.core.toSseFrames
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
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
        if (contentType.isNotBlank() && !contentType.contains("text/event-stream", ignoreCase = true)) {
            // 上游忽略 stream 参数返回普通 JSON：按非流式响应拆成 chunk。
            val parsed = parseCompletionJson(response.body.collectText())
            parsed.reasoning?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Reasoning(it)) }
            parsed.content?.takeIf { it.isNotEmpty() }?.let { emit(ProviderChunk.Text(it)) }
            parsed.toolCalls.forEachIndexed { index, call ->
                emit(ProviderChunk.ToolCallDelta(index, call.id, call.name, call.arguments))
            }
            parsed.usage?.let { emit(ProviderChunk.Usage(it.promptTokens, it.completionTokens, it.totalTokens)) }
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
        return parseCompletionJson(text)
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
