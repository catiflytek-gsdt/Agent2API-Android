package com.agent2api.http

import com.agent2api.core.AccountRecord
import com.agent2api.core.AccountStore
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
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.ValidationResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    var refreshedCredentials: ProviderCredentials? = null

    override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> = emptyList()

    override suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult =
        ValidationResult(true)

    override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan =
        ChatRequestPlan(url = "https://example.test/v1/chat/completions", headers = emptyMap(), body = req.payload)

    override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): Flow<ProviderChunk> {
        record(ctx, req, stream = true)
        throwIfScheduled(ctx)
        return flow { chunks(ctx).forEach { emit(it) } }
    }

    override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
        record(ctx, req, stream = false)
        throwIfScheduled(ctx)
        return ProviderResponse(
            content = content,
            finishReason = "stop",
            usage = ProviderUsage(promptTokens = 3, completionTokens = 5, totalTokens = 8),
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
)
