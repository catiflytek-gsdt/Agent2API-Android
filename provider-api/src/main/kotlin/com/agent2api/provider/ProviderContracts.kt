package com.agent2api.provider

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Provider 契约。
 *
 * 源项目 Agent2API 的 Provider 适配器运行在 WASM 沙箱里（wasm.json 的 `requires` /
 * `origins` + RPC 协议 `chat.stream.v1` / `accounts.cas.v1` 等）。Android 端不再运行
 * WASM，这些约定原样映射到本文件的 Kotlin 类型：
 *
 * | wasm 约定 | Kotlin 契约 |
 * |---|---|
 * | `wasm.json` 的 `id` / `providers[]` | [ProviderMetadata.id] |
 * | `origins`（精确 https 源或单级子域通配） | [ProviderMetadata.origins] + [OriginPattern.matches] |
 * | `requires: http.v1` | 通过注入的 [UpstreamHttp] 发请求（不允许自行开网络栈） |
 * | `requires: chat.stream.v1`（窗口 + credit 背压） | [ProviderAdapter.streamChat] 返回冷 [kotlinx.coroutines.flow.Flow]，由下游收集速度自然形成背压 |
 * | `requires: accounts.cas.v1` | 账号凭证由宿主读写：[ProviderContext.credentials] 为只读快照，[ProviderAdapter.refreshCredentials] 返回新凭证由宿主 CAS 落库 |
 * | `requires: catalog.v1` | [ProviderAdapter.listModels] |
 * | `requires: login.forms.v1` | [ProviderCapabilities.webLogin] + [ProviderAdapter.validateCredentials] |
 * | `requires: resources.v1` / `memory_mib` / `concurrency` | 由 Android 进程与协程调度承担；[ProviderCapabilities.maxConcurrency] 可做软限 |
 * | 插件错误结构化字段 | [UpstreamErrorClass] 四档分类 |
 *
 * 一个 Provider 一个类，实现 [ProviderAdapter]，在 [ProviderRegistry] 注册后由路由层按 id 选取。
 */
data class ProviderMetadata(
    val id: ProviderId,
    val displayName: String,
    val category: ProviderCategory,
    val capabilities: ProviderCapabilities = ProviderCapabilities(),
    val origins: List<OriginPattern> = emptyList(),
    val version: String = "1",
    val description: String = "",
)

@JvmInline
value class ProviderId(val value: String)

enum class ProviderCategory { AGENT, WEB, CUSTOM }

/**
 * `origins` 白名单条目。支持两种形态（与源项目 wasm.json 规范一致）：
 *  - 精确源：`https://api.example.com`
 *  - 单级子域通配：`https://子域.example.com`（仅匹配一层子域，不匹配多级）
 */
data class OriginPattern(val pattern: String) {

    fun matches(url: String): Boolean {
        val target = originOf(url) ?: return false
        val normalizedPattern = pattern.trim().trimEnd('/').lowercase()
        val normalizedTarget = target.lowercase()
        if (!normalizedPattern.contains(WILDCARD)) return normalizedPattern == normalizedTarget
        val prefix = normalizedPattern.substringBefore(WILDCARD)       // "https://"
        val suffix = normalizedPattern.substringAfter(WILDCARD)        // "example.com"
        if (!normalizedTarget.startsWith(prefix)) return false
        val hostPort = normalizedTarget.removePrefix(prefix)
        val host = hostPort.substringBefore('/').substringBefore(':')
        if (!host.endsWith(".$suffix")) return false
        val sub = host.removeSuffix(".$suffix")
        return sub.isNotEmpty() && !sub.contains('.')
    }

    fun allows(url: String): Boolean = matches(url)

    private fun originOf(url: String): String? {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = url.substring(0, schemeIdx).lowercase()
        val rest = url.substring(schemeIdx + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) return null
        return "$scheme://$authority"
    }

    companion object {
        private const val WILDCARD = "://*."
    }
}

/** 与 wasm.json 的 `requires` 对齐的能力声明。 */
data class ProviderCapabilities(
    val streaming: Boolean = true,
    val tools: Boolean = false,
    val vision: Boolean = false,
    val reasoning: Boolean = false,
    val usage: Boolean = true,
    val webLogin: Boolean = false,
    val refresh: Boolean = false,
    val modelList: Boolean = true,
    val imageGeneration: Boolean = false,
    val maxConcurrency: Int = 4,
)

data class ModelDescriptor(
    val id: String,
    val upstreamId: String = id,
    val displayName: String? = null,
    val ownedBy: String? = null,
    val created: Long? = null,
)

data class ValidationResult(val ok: Boolean, val message: String? = null)

/** 账号凭证快照（解密后的 JSON；字段随 Provider 而定，如 apiKey / accessToken / refreshToken）。 */
data class ProviderCredentials(val fields: JsonObject) {

    fun string(key: String): String? {
        val element = fields[key] ?: return null
        return (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    val apiKey: String? get() = string("apiKey")
    val accessToken: String? get() = string("accessToken") ?: apiKey
    val refreshToken: String? get() = string("refreshToken") ?: string("refresh_token")

    fun isEmpty(): Boolean = fields.isEmpty() || fields.values.all { it is JsonPrimitive && (it as JsonPrimitive).content.isBlank() }

    fun isBlank(): Boolean = isEmpty()

    companion object {
        val EMPTY = ProviderCredentials(JsonObject(emptyMap()))
    }
}

/** Provider 级配置（非机密：baseUrl、自定义头、模型清单等）。 */
data class ProviderConfig(
    val providerId: String,
    val displayName: String = providerId,
    val enabled: Boolean = true,
    val baseUrl: String? = null,
    val settings: JsonObject = JsonObject(emptyMap()),
) {
    fun settingString(key: String): String? {
        val value = settings[key] ?: return null
        return (value as? JsonPrimitive)?.content
    }

    fun settingBoolean(key: String, default: Boolean = false): Boolean {
        val value = settings[key] as? JsonPrimitive ?: return default
        return value.booleanOrNull ?: default
    }
}

/** 一次转发尝试的上下文：选中账号的凭证 + Provider 配置 + 上游真名。 */
data class ProviderContext(
    val accountId: Long,
    val credentials: ProviderCredentials,
    val config: ProviderConfig,
    val upstreamModel: String,
    val requestId: String,
    val nowMs: Long = System.currentTimeMillis(),
)

/**
 * 网关标准对话请求（内部口径 = OpenAI Chat Completions JSON）。
 * [model] 是已经过路由映射的**上游真名**，[payload] 中的 `model` 字段与之一致。
 */
data class ChatRequest(
    val payload: JsonObject,
    val model: String,
    val stream: Boolean,
)

/**
 * 嵌入请求（OpenAI Embeddings 口径，`POST /v1/embeddings`）。
 *
 * [payload] 是已校验过的原始请求体（`model` 仍是对外模型名），由适配器在网络层把它
 * 改写成上游真名后发出；[model] 是上游真名（冷却键口径与对话一致）。
 */
data class EmbeddingsRequest(
    val payload: JsonObject,
    val model: String,
)

/** 重排请求（`POST /v1/rerank`，Jina/Cohere 风格），[model] 为上游真名。 */
data class RerankRequest(
    val payload: JsonObject,
    val model: String,
)

/**
 * 决策请求（`POST /v1/decisions` 与 `POST /v1/systemone`）。
 *
 * [clientProtocol] 是客户端使用的协议（`decisions` / `systemone`），上游协议由 Provider 配置决定；
 * 适配器负责在必要时做双向协议翻译，返回客户端协议的响应体。
 */
data class DecisionRequest(
    val payload: JsonObject,
    val model: String,
    val clientProtocol: DecisionProtocol,
)

/** 图片生成请求（`POST /v1/images/generations`），[model] 为上游真名。 */
data class ImageGenerationRequest(
    val payload: JsonObject,
    val model: String,
)

/** 图片编辑请求（`POST /v1/images/edits`）。[payload] 里的 `images[].image_url` 已规范成 data URL。 */
data class ImageEditRequest(
    val payload: JsonObject,
    val model: String,
)

/** 语音合成请求（`POST /v1/audio/speech`），[model] 为上游真名。 */
data class SpeechRequest(
    val payload: JsonObject,
    val model: String,
)

/** 语音合成的上游结果：原始音频字节 + 上游给的 MIME（为空时由入口按 `response_format` 推断）。 */
class SpeechAudio(
    val bytes: ByteArray,
    val contentType: String? = null,
)

/** 语音转写请求里客户端上传的音频文件（`multipart/form-data` 的 `file` 部分）。 */
class AudioFilePart(
    val filename: String,
    val contentType: String?,
    val bytes: ByteArray,
)

/**
 * 语音转写请求（`POST /v1/audio/transcriptions`）。
 *
 * [fields] 是除 `file` 之外的表单字段（`model`、`language`、`prompt`、`response_format`、`temperature`），
 * 其中 `model` 仍是**客户端**看到的名字，适配器负责改写成 [ProviderContext.upstreamModel]。
 */
data class TranscriptionRequest(
    val fields: JsonObject,
    val file: AudioFilePart,
)

/** 语音转写的上游结果：原始响应字节 + 上游给的 MIME（为空时由入口按 `response_format` 推断）。 */
class TranscriptionResult(
    val bytes: ByteArray,
    val contentType: String? = null,
)

enum class UpstreamResponseKind { CHAT, RESPONSES, ANTHROPIC, AI_SDK_NDJSON, ANTIGRAVITY_GEMINI, IMAGES }

data class RequestPolicy(
    val retryOnTokenExpired: Boolean = true,
    val maxContentRetries: Int = 1,
    val retryOnQuota: Boolean = true,
)

data class ChatRequestPlan(
    val url: String,
    val headers: Map<String, String>,
    val body: JsonElement,
    val responseKind: UpstreamResponseKind = UpstreamResponseKind.CHAT,
    val policy: RequestPolicy = RequestPolicy(),
)

sealed interface ProviderChunk {
    data class Text(val text: String) : ProviderChunk
    data class Reasoning(val text: String) : ProviderChunk
    data class ToolCallDelta(val index: Int, val id: String?, val name: String?, val argumentsDelta: String?) : ProviderChunk
    data class Usage(
        val promptTokens: Int?,
        val completionTokens: Int?,
        val totalTokens: Int?,
        /** 缓存读取 tokens；null = 本帧没提，沿用之前的值。 */
        val cacheReadTokens: Int? = null,
        /** 缓存写入 tokens；null = 本帧没提，沿用之前的值。 */
        val cacheCreationTokens: Int? = null,
    ) : ProviderChunk
    data class Finish(val reason: String?) : ProviderChunk
}

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val index: Int = 0,
)

data class ProviderUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = promptTokens + completionTokens,
    /** 缓存读取（命中）tokens；对齐桌面 `cache_hit_tokens` 口径。 */
    val cacheReadTokens: Int = 0,
    /** 缓存写入 tokens，不计入命中率。 */
    val cacheCreationTokens: Int = 0,
)

data class ProviderResponse(
    val content: String?,
    val reasoning: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val finishReason: String? = null,
    val usage: ProviderUsage? = null,
)

/** 上游错误四档分类（对应源项目 `UpstreamErrorClass`）。 */
sealed interface UpstreamErrorClass {
    /** 额度/频率受限：不给账号本身判死刑，对「该模型」记冷却并换下一个账号。 */
    data class QuotaLimited(
        val status: Int = 429,
        val resetAt: Long? = null,
        val retryAfterSeconds: Long? = null,
        val message: String? = null,
        val upstreamCode: Long? = null,
    ) : UpstreamErrorClass

    /** 登录态过期：刷新凭证后同一账号重试一次。 */
    data class TokenExpired(
        val status: Int = 401,
        val message: String? = null,
    ) : UpstreamErrorClass

    /** 内容策略拦截：不罚账号；可换最小中性提示词同账号重发一次。 */
    data class ContentBlocked(
        val status: Int = 400,
        val message: String? = null,
        val upstreamCode: Long? = null,
    ) : UpstreamErrorClass

    /** 其它错误：原样透传给客户端，不再尝试其它账号。 */
    data class Fatal(
        val status: Int,
        val message: String? = null,
        val upstreamCode: Long? = null,
    ) : UpstreamErrorClass
}

data class OutboundRequest(
    val method: String = "POST",
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** 二进制请求体（multipart 等）；设置后优先于 [body]。 */
    val bodyBytes: ByteArray? = null,
    val timeoutMs: Long = 300_000,
)

/**
 * 上游 HTTP 响应。[body] 是**已建立连接后的字节流**：实现方必须在返回前完成
 * 连接与状态码判定，客户端断开 / 协程取消时关闭底层连接。
 */
class UpstreamHttpResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: kotlinx.coroutines.flow.Flow<ByteArray>,
)

/** 注入给 Provider 的唯一网络出口（对应 wasm 的 `http.v1` 宿主能力）。 */
interface UpstreamHttp {
    suspend fun execute(request: OutboundRequest): UpstreamHttpResponse
}

/** 上游返回非 2xx，或流内出现 error 帧时抛出。 */
open class UpstreamException(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val retryAfterSeconds: Long? = null,
    message: String = "upstream error ($status): ${body.take(500)}",
) : Exception(message)

/**
 * Provider 适配器。
 *
 * [streamChat] 与 [chatCompletion] 的语义：**在方法返回前完成上游 HTTP 连接并判定状态码**。
 * 非 2xx 抛出 [UpstreamException]，这样路由层在向后端写出 HTTP 响应头之前就能完成
 * failover（429 换账号 / 401 刷新重试）。
 */
interface ProviderAdapter {
    val metadata: ProviderMetadata

    /**
     * 该 Provider（按当前配置）是否支持 `POST /v1/embeddings` 转发；不支持时网关层回 501。
     *
     * 之所以带上 [ProviderConfig]：同一适配器可能按 `upstreamProtocol` 切换上游形态
     * （如 OpenAI 兼容适配器也能说 Anthropic 协议），而 Anthropic 协议没有嵌入端点。
     */
    fun supportsEmbeddings(config: ProviderConfig): Boolean = false

    suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor>

    suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult

    suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan

    suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): kotlinx.coroutines.flow.Flow<ProviderChunk>

    suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse

    /**
     * 转发一次嵌入请求，返回**上游原始 JSON 响应体**（不做字段重写，源项目同样透传）。
     * 非 2xx 抛 [UpstreamException]，让网关层按账号 failover 处理。
     */
    suspend fun embeddings(req: EmbeddingsRequest, ctx: ProviderContext): JsonObject =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持嵌入接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/rerank` 转发；不支持时网关层回 501。 */
    fun supportsRerank(config: ProviderConfig): Boolean = false

    /** 转发一次重排请求，返回上游原始 JSON 响应体；非 2xx 抛 [UpstreamException]。 */
    suspend fun rerank(req: RerankRequest, ctx: ProviderContext): JsonObject =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持重排接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/images/generations` 转发；不支持时网关层回 501。 */
    fun supportsImageGeneration(config: ProviderConfig): Boolean = false

    /** 转发一次图片生成请求，返回上游原始 JSON 响应体；非 2xx 抛 [UpstreamException]。 */
    suspend fun generateImages(req: ImageGenerationRequest, ctx: ProviderContext): JsonObject =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持图片生成接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/images/edits` 转发；不支持时网关层回 501。 */
    fun supportsImageEditing(config: ProviderConfig): Boolean = false

    /** 转发一次图片编辑（multipart）请求，返回上游原始 JSON 响应体；非 2xx 抛 [UpstreamException]。 */
    suspend fun editImages(req: ImageEditRequest, ctx: ProviderContext): JsonObject =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持图片编辑接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/decisions` / `POST /v1/systemone`；不支持时网关层回 501。 */
    fun supportsDecisions(config: ProviderConfig): Boolean = false

    /**
     * 转发一次决策请求，返回**客户端协议**的响应体（必要时由适配器做双向协议翻译）；
     * 非 2xx 抛 [UpstreamException]。
     */
    suspend fun decisions(req: DecisionRequest, ctx: ProviderContext): JsonObject =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持决策接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/audio/speech` 转发；不支持时网关层回 501。 */
    fun supportsSpeech(config: ProviderConfig): Boolean = false

    /** 转发一次语音合成请求，返回上游原始音频字节；非 2xx 抛 [UpstreamException]。 */
    suspend fun speech(req: SpeechRequest, ctx: ProviderContext): SpeechAudio =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持语音合成接口")

    /** 该 Provider（按当前配置）是否支持 `POST /v1/audio/transcriptions` 转发；不支持时网关层回 501。 */
    fun supportsTranscription(config: ProviderConfig): Boolean = false

    /** 转发一次语音转写请求（multipart），返回上游原始响应字节；非 2xx 抛 [UpstreamException]。 */
    suspend fun transcribe(req: TranscriptionRequest, ctx: ProviderContext): TranscriptionResult =
        throw UnsupportedOperationException("provider ${metadata.id.value} 不支持语音转写接口")

    fun classifyError(status: Int, body: String, headers: Map<String, String> = emptyMap()): UpstreamErrorClass

    /** 返回刷新后的凭证；无法刷新返回 null（宿主不会写库）。 */
    suspend fun refreshCredentials(credentials: ProviderCredentials, config: ProviderConfig): ProviderCredentials? = null

    /** ContentBlocked 时使用的「最小中性提示词」改写；返回 null 表示不重试。 */
    fun neutralizeForRetry(req: ChatRequest): ChatRequest? = null
}

/** 服务定位风格的 Provider 注册表（每个 Provider 一个适配器类）。 */
interface ProviderRegistry {
    fun byId(id: String): ProviderAdapter?
    fun all(): List<ProviderAdapter>
    fun register(adapter: ProviderAdapter)
}

class DefaultProviderRegistry(adapters: List<ProviderAdapter> = emptyList()) : ProviderRegistry {
    private val adapters = LinkedHashMap<String, ProviderAdapter>()

    init {
        adapters.forEach { register(it) }
    }

    override fun byId(id: String): ProviderAdapter? = adapters[id.lowercase()]

    override fun all(): List<ProviderAdapter> = adapters.values.toList()

    override fun register(adapter: ProviderAdapter) {
        adapters[adapter.metadata.id.value.lowercase()] = adapter
    }
}
