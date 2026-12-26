package com.agent2api.http

import com.agent2api.core.AccountRecord
import com.agent2api.core.AccountStore
import com.agent2api.core.GatewayError
import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.core.ModelBinding
import com.agent2api.core.ModelCatalog
import com.agent2api.core.ModelCatalogProvider
import com.agent2api.core.RequestStat
import com.agent2api.core.StatsRecorder
import com.agent2api.core.StaticProviderConfigStore
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
import com.agent2api.provider.DefaultProviderRegistry
import com.agent2api.provider.DecisionRequest
import com.agent2api.provider.EmbeddingsRequest
import com.agent2api.provider.ImageGenerationRequest
import com.agent2api.provider.ImageEditRequest
import com.agent2api.provider.ProviderRegistry
import com.agent2api.provider.ModelDescriptor
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.RerankRequest
import com.agent2api.provider.SpeechAudio
import com.agent2api.provider.TranscriptionRequest
import com.agent2api.provider.TranscriptionResult
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.ValidationResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 测试夹具：内存账号库（记录凭证更新）。 */
class FakeAccountStore(accounts: List<AccountRecord>) : AccountStore {
    private val current = accounts.associateBy { it.id }.toMutableMap()
    val credentialWrites = mutableMapOf<Long, JsonObject>()

    override fun listAccounts(): List<AccountRecord> = current.values.toList().sortedBy { it.priority }

    override fun updateCredentials(accountId: Long, credentials: JsonObject) {
        credentialWrites[accountId] = credentials
        current[accountId]?.let { current[accountId] = it.copy(credentials = credentials) }
    }

    override fun getAccount(accountId: Long): AccountRecord? = current[accountId]
}

/** 测试夹具：内存统计收集器。 */
class RecordingStats : StatsRecorder {
    val stats = mutableListOf<RequestStat>()
    override fun record(stat: RequestStat) {
        stats += stat
    }
}

fun account(id: Long, priority: Int, apiKey: String = "key-$id", provider: String = "openai"): AccountRecord = AccountRecord(
    id = id,
    provider = provider,
    name = "账号 $id",
    priority = priority,
    enabled = true,
    addedAt = id,
    credentials = buildJsonObject { put("apiKey", apiKey) },
)

fun catalog(model: String = "gpt-test", upstream: String = "gpt-upstream", provider: String = "openai"): ModelCatalog =
    ModelCatalog(listOf(ModelBinding(model = model, provider = provider, upstreamModel = upstream, priority = 0)))

/**
 * 可编排的假 Provider：按账号返回预设行为，记录每次调用。
 *
 * 用假 Provider 而不是真 HTTP，是为了让 failover 语义（429 冷却、401 刷新、500 直通）可确定性断言。
 */
class FakeProvider(
    override val metadata: ProviderMetadata = ProviderMetadata(
        id = ProviderId("openai"),
        displayName = "Fake OpenAI",
        category = ProviderCategory.CUSTOM,
    ),
) : ProviderAdapter {

    data class Call(val accountId: Long, val model: String, val payloadModel: String?, val stream: Boolean)

    val calls = mutableListOf<Call>()

    /** 账号 → 第一次调用要抛的上游错误（触发一次后移除）。 */
    val failures = mutableMapOf<Long, UpstreamException>()

    /** 错误分类结果；默认 Fatal。 */
    var classify: (Int, String) -> UpstreamErrorClass = { status, _ -> UpstreamErrorClass.Fatal(status) }

    var content: String = "hello"
    var chunks: (ProviderContext) -> List<ProviderChunk> = {
        listOf(ProviderChunk.Text("hi"), ProviderChunk.Finish("stop"))
    }

    /** 非流式 `chatCompletion` 返回的 usage（默认不含缓存读数）。 */
    var chatUsage: ProviderUsage = ProviderUsage(promptTokens = 3, completionTokens = 5, totalTokens = 8)

    /** 流式中途失败：chunks 发完后抛出（模拟上游流中途断开）。 */
    var streamFailure: Throwable? = null

    var refreshedCredentials: ProviderCredentials? = null

    /** 是否声明支持嵌入；关掉后网关应回 501。 */
    var embeddingsSupported: Boolean = true

    /** 嵌入接口返回的上游原始响应体。 */
    var embeddingsResponse: JsonObject = buildJsonObject {
        put("object", "list")
        putJsonArray("data") {
            add(
                buildJsonObject {
                    put("object", "embedding")
                    put("index", 0)
                    putJsonArray("embedding") {
                        add(JsonPrimitive(0.1))
                        add(JsonPrimitive(0.2))
                    }
                },
            )
        }
        putJsonObject("usage") {
            put("prompt_tokens", 4)
            put("total_tokens", 4)
        }
    }

    /** 每次嵌入调用命中的账号（按顺序）。 */
    val embeddingAccounts = mutableListOf<Long>()

    /** 是否声明支持重排；关掉后网关应回 501。 */
    var rerankSupported: Boolean = true

    /** 重排接口返回的上游原始响应体。 */
    var rerankResponse: JsonObject = buildJsonObject {
        putJsonArray("results") {
            add(
                buildJsonObject {
                    put("index", 0)
                    put("relevance_score", 0.9)
                },
            )
        }
        putJsonObject("usage") {
            put("prompt_tokens", 5)
            put("total_tokens", 5)
        }
    }

    /** 每次重排调用命中的账号（按顺序）。 */
    val rerankAccounts = mutableListOf<Long>()

    /** 是否声明支持图片生成；关掉后网关应回 501。 */
    var imageGenerationSupported: Boolean = true

    /** 图片生成返回的上游原始响应体。 */
    var imageGenerationResponse: JsonObject = buildJsonObject {
        put("created", 1_700_000_000)
        putJsonArray("data") {
            add(
                buildJsonObject {
                    put("b64_json", TINY_PNG_BASE64)
                },
            )
        }
    }

    /** 每次图片生成命中的账号（按顺序）。 */
    val imageGenerationAccounts = mutableListOf<Long>()

    /** 最近一次图片生成收到的原始请求体（用于断言网关补的默认值）。 */
    var lastImagePayload: JsonObject? = null

    /** 是否声明支持决策接口；关掉后网关应回 501。 */
    var decisionsSupported: Boolean = true

    /** 决策接口返回的上游原始响应体。 */
    var decisionsResponse: JsonObject = buildJsonObject {
        put("model", JsonPrimitive("gpt-upstream"))
        putJsonArray("answers") {
            add(
                buildJsonObject {
                    put("type", JsonPrimitive("choice"))
                    put("name", JsonPrimitive("pick_skill"))
                    put("choice", JsonPrimitive("search_web"))
                    put("confidence", JsonPrimitive(0.91))
                },
            )
        }
        putJsonObject("usage") {
            put("input_tokens", JsonPrimitive(11))
            put("output_tokens", JsonPrimitive(3))
        }
    }

    /** 最近一次决策请求（用于断言翻译结果）。 */
    var lastDecisionRequest: DecisionRequest? = null

    override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> = emptyList()

    override fun supportsEmbeddings(config: ProviderConfig): Boolean = embeddingsSupported

    override suspend fun embeddings(req: EmbeddingsRequest, ctx: ProviderContext): JsonObject {
        embeddingAccounts += ctx.accountId
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return embeddingsResponse
    }

    override fun supportsRerank(config: ProviderConfig): Boolean = rerankSupported

    override suspend fun rerank(req: RerankRequest, ctx: ProviderContext): JsonObject {
        rerankAccounts += ctx.accountId
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return rerankResponse
    }

    override fun supportsDecisions(config: ProviderConfig): Boolean = decisionsSupported

    override suspend fun decisions(req: DecisionRequest, ctx: ProviderContext): JsonObject {
        lastDecisionRequest = req
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return decisionsResponse
    }

    override fun supportsImageGeneration(config: ProviderConfig): Boolean = imageGenerationSupported

    override suspend fun generateImages(req: ImageGenerationRequest, ctx: ProviderContext): JsonObject {
        imageGenerationAccounts += ctx.accountId
        lastImagePayload = req.payload
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return imageGenerationResponse
    }

    /** 是否声明支持图片编辑；关掉后网关应回 501。 */
    var imageEditingSupported: Boolean = true

    /** 图片编辑返回的上游原始响应体。 */
    var imageEditResponse: JsonObject = buildJsonObject {
        put("created", 1_700_000_000)
        putJsonArray("data") {
            add(
                buildJsonObject {
                    put("b64_json", TINY_PNG_BASE64)
                },
            )
        }
    }

    /** 每次图片编辑命中的账号（按顺序）。 */
    val imageEditAccounts = mutableListOf<Long>()

    /** 最近一次图片编辑收到的原始请求体（用于断言 images 已规范成 data URL）。 */
    var lastImageEditPayload: JsonObject? = null

    override fun supportsImageEditing(config: ProviderConfig): Boolean = imageEditingSupported

    /** 是否声明支持语音合成；关掉后网关应回 501。 */
    var speechSupported: Boolean = true

    /** 语音合成返回的音频字节与 MIME。 */
    var speechAudio: ByteArray = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00)
    var speechContentType: String? = "audio/mpeg"

    /** 每次语音合成命中的账号（按顺序）。 */
    val speechAccounts = mutableListOf<Long>()

    /** 最近一次语音合成收到的原始请求体（用于断言网关补的默认值、模型替换）。 */
    var lastSpeechPayload: JsonObject? = null

    override fun supportsSpeech(config: ProviderConfig): Boolean = speechSupported

    override suspend fun speech(req: SpeechRequest, ctx: ProviderContext): SpeechAudio {
        speechAccounts += ctx.accountId
        lastSpeechPayload = req.payload
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return SpeechAudio(speechAudio, speechContentType)
    }

    /** 是否声明支持语音转写；关掉后网关应回 501。 */
    var transcriptionSupported: Boolean = true

    /** 语音转写返回的响应体与 MIME。 */
    var transcriptionBytes: ByteArray = """{"text":"你好"}""".toByteArray()
    var transcriptionContentType: String? = "application/json"

    /** 每次语音转写命中的账号（按顺序）。 */
    val transcriptionAccounts = mutableListOf<Long>()

    /** 最近一次语音转写收到的请求（用于断言字段与文件透传）。 */
    var lastTranscriptionRequest: TranscriptionRequest? = null

    override fun supportsTranscription(config: ProviderConfig): Boolean = transcriptionSupported

    override suspend fun transcribe(req: TranscriptionRequest, ctx: ProviderContext): TranscriptionResult {
        transcriptionAccounts += ctx.accountId
        lastTranscriptionRequest = req
        calls += Call(ctx.accountId, (req.fields["model"] as? JsonPrimitive)?.content ?: "", ctx.upstreamModel, false)
        throwIfScheduled(ctx)
        return TranscriptionResult(transcriptionBytes, transcriptionContentType)
    }

    override suspend fun editImages(req: ImageEditRequest, ctx: ProviderContext): JsonObject {
        imageEditAccounts += ctx.accountId
        lastImageEditPayload = req.payload
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? JsonPrimitive)?.content, false)
        throwIfScheduled(ctx)
        return imageEditResponse
    }

    override suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult =
        ValidationResult(true)

    override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan =
        ChatRequestPlan(url = "https://example.test/v1/chat/completions", headers = emptyMap(), body = req.payload)

    override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): Flow<ProviderChunk> {
        record(ctx, req, stream = true)
        throwIfScheduled(ctx)
        return flow {
            chunks(ctx).forEach { emit(it) }
            streamFailure?.let { throw it }
        }
    }

    override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
        record(ctx, req, stream = false)
        throwIfScheduled(ctx)
        return ProviderResponse(
            content = content,
            finishReason = "stop",
            usage = chatUsage,
        )
    }

    override fun classifyError(status: Int, body: String, headers: Map<String, String>): UpstreamErrorClass =
        classify(status, body)

    override suspend fun refreshCredentials(credentials: ProviderCredentials, config: ProviderConfig): ProviderCredentials? =
        refreshedCredentials

    private fun record(ctx: ProviderContext, req: ChatRequest, stream: Boolean) {
        calls += Call(ctx.accountId, req.model, (req.payload["model"] as? kotlinx.serialization.json.JsonPrimitive)?.content, stream)
    }

    private fun throwIfScheduled(ctx: ProviderContext) {
        failures.remove(ctx.accountId)?.let { throw it }
    }
}

/** 可编排的参考图下载器替身：记录被请求的链接，由 [responder] 决定返回内容或抛错。 */
class FakeImageFetcher : ImageFetcher {
    val requested = mutableListOf<String>()
    var responder: suspend (String) -> ByteArray = {
        throw GatewayError(502, "未编排参考图下载结果", code = "image_generation_error")
    }

    override suspend fun fetch(url: String): ByteArray {
        requested += url
        return responder(url)
    }
}

/** 合法的 1×1 PNG（Pillow 生成）base64：图片输出归一会校验魔数与 IHDR 尺寸。 */
const val TINY_PNG_BASE64: String =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"

/** 合法的 1×1 WEBP（Pillow 生成）base64。 */
const val TINY_WEBP_BASE64: String =
    "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoBAAEAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA="

/** 组装一份最小可用的 [GatewayDeps]。 */
fun testDeps(
    catalog: ModelCatalog = catalog(),
    accounts: AccountStore = FakeAccountStore(listOf(account(1, 0))),
    provider: ProviderAdapter = FakeProvider(),
    providers: ProviderRegistry? = null,
    keys: List<ApiKeyRecord> = listOf(ApiKeyRecord(id = 1, name = "测试 Key", key = "sk-test")),
    stats: StatsRecorder = RecordingStats(),
    cooldowns: InMemoryCooldownStore = InMemoryCooldownStore(),
    nowMs: Long = 1_700_000_000_000,
    fetcher: ImageFetcher = FakeImageFetcher(),
    transcoder: ImageTranscoder? = null,
): GatewayDeps = GatewayDeps(
    catalogProvider = object : ModelCatalogProvider {
        override fun current(): ModelCatalog = catalog
    },
    providers = providers ?: DefaultProviderRegistry(listOf(provider)),
    accounts = accounts,
    configs = StaticProviderConfigStore(mapOf("openai" to ProviderConfig(providerId = "openai"))),
    stats = stats,
    cooldowns = cooldowns,
    authenticator = DefaultGatewayAuthenticator(StaticApiKeyStore(keys), envKeys = emptySet(), clock = { nowMs }),
    clock = { nowMs },
    requestIdGenerator = { "a2a_test-request" },
    imageFetcher = fetcher,
    imageTranscoder = transcoder,
)
