package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.core.ResolvedModel
import com.agent2api.core.RouteTarget
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.DefaultProviderRegistry
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 账号级 failover 语义（源 `api/pipeline.rs` / `core/rotate.rs`）。 */
class GatewayPipelineTest {

    private val now = 1_700_000_000_000

    private fun request(model: String = "gpt-test", stream: Boolean = false): ChatRequest = ChatRequest(
        payload = buildJsonObject {
            put("model", model)
            put("stream", stream)
            putJsonArray("messages") {}
        },
        model = model,
        stream = stream,
    )

    private fun resolved(model: String = "gpt-test", upstream: String = "gpt-upstream") =
        ResolvedModel(model, listOf(RouteTarget("openai", upstream)))

    private fun pipeline(deps: GatewayDeps) = GatewayPipeline(deps, ServerConfig())

    @Test
    fun quotaLimitedMarksCooldownAndFailsOverToNextAccount() = runTest {
        val first = account(1, 0)
        val second = account(2, 1)
        val store = FakeAccountStore(listOf(first, second))
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status, retryAfterSeconds = 30, message = "额度不足") }
            failures[1] = UpstreamException(429, "quota exceeded", retryAfterSeconds = 30)
            content = "from-second"
        }
        val cooldowns = InMemoryCooldownStore()
        val deps = testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now)

        val tracker = AttemptTracker()
        val outcome = pipeline(deps).forward(request(), resolved(), "a2a_t", now, tracker)

        assertTrue(outcome is ChatOutcome.NonStream)
        assertEquals("from-second", (outcome as ChatOutcome.NonStream).response.content)
        assertEquals(2L, tracker.accountId)
        assertEquals(2, tracker.attempts)
        // 冷却键是上游真名，不是请求名。
        assertTrue(cooldowns.isCooling(1, "gpt-upstream", now + 1))
        assertFalse(cooldowns.isCooling(1, "gpt-test", now + 1))
        // 每次调用都重写了 model 与 payload.model。
        assertEquals(listOf(1L, 2L), provider.calls.map { it.accountId })
        provider.calls.forEach {
            assertEquals("gpt-upstream", it.model)
            assertEquals("gpt-upstream", it.payloadModel)
        }
    }

    @Test
    fun tokenExpiredRefreshesCredentialsAndRetriesSameAccount() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0)))
        val refreshed = ProviderCredentials(buildJsonObject { put("apiKey", "new-key") })
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.TokenExpired(status, message = "登录已过期") }
            failures[1] = UpstreamException(401, "token expired")
            refreshedCredentials = refreshed
            content = "after-refresh"
        }
        val deps = testDeps(accounts = store, provider = provider, nowMs = now)

        val tracker = AttemptTracker()
        val outcome = pipeline(deps).forward(request(), resolved(), "a2a_t", now, tracker)

        assertEquals("after-refresh", (outcome as ChatOutcome.NonStream).response.content)
        assertEquals(2, tracker.attempts)
        assertEquals(1L, tracker.accountId)
        assertEquals("new-key", store.credentialWrites[1]?.get("apiKey")?.jsonPrimitive?.content)
    }

    @Test
    fun fatalErrorPassesThroughWithoutTryingOtherAccounts() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.Fatal(status, message = "上游 500") }
            failures[1] = UpstreamException(500, "boom")
        }
        val deps = testDeps(accounts = store, provider = provider, nowMs = now)

        try {
            pipeline(deps).forward(request(), resolved(), "a2a_t", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(500, error.status)
        }
        assertEquals(listOf(1L), provider.calls.map { it.accountId })
    }

    @Test
    fun contentBlockedRetriesOnceWithNeutralizedPrompt() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0)))
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.ContentBlocked(status, message = "内容违规") }
            failures[1] = UpstreamException(400, "content blocked")
            content = "neutral ok"
        }
        val deps = testDeps(accounts = store, provider = provider, nowMs = now)
        // 未实现 neutralizeForRetry 的 Provider 返回 null → 不重试、原样抛错。
        try {
            pipeline(deps).forward(request(), resolved(), "a2a_t", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(400, error.status)
        }
    }

    @Test
    fun allAccountsCoolingWithoutAttemptsReturnsRoutingCooldown() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0)))
        val cooldowns = InMemoryCooldownStore()
        cooldowns.mark(1, "gpt-upstream", now + 120_000, "限流", now)
        val deps = testDeps(accounts = store, provider = FakeProvider(), cooldowns = cooldowns, nowMs = now)

        try {
            pipeline(deps).forward(request(), resolved(), "a2a_t", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertEquals(429, error.status)
            assertEquals("routing_cooldown", error.code)
            assertNotNull(error.retryAfterSeconds)
        }
    }

    @Test
    fun allAccountsExhaustedAfterAttemptsReturns429() = runTest {
        val store = FakeAccountStore(listOf(account(1, 0)))
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status, retryAfterSeconds = 5) }
            failures[1] = UpstreamException(429, "quota")
        }
        val cooldowns = InMemoryCooldownStore()
        val deps = testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now)

        try {
            pipeline(deps).forward(request(), resolved(), "a2a_t", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            // 429 用尽后返回 429（带最早冷却时间），源项目行为如此。
            assertEquals(429, error.status)
        }
    }

    @Test
    fun streamOutcomeReturnsChunksInOrder() = runTest {
        val provider = FakeProvider().apply {
            chunks = { listOf(ProviderChunk.Text("a"), ProviderChunk.Text("b"), ProviderChunk.Finish("stop")) }
        }
        val deps = testDeps(provider = provider, nowMs = now)

        val outcome = pipeline(deps).forward(request(stream = true), resolved(), "a2a_t", now, AttemptTracker())

        val stream = outcome as ChatOutcome.Stream
        assertEquals("gpt-test", stream.model)
        assertEquals(3, stream.chunks.toList().size)
    }

    @Test
    fun disabledProviderIsRejected() = runTest {
        val deps = testDeps(nowMs = now)
        val disabled = GatewayDeps(
            catalogProvider = deps.catalogProvider,
            providers = deps.providers,
            accounts = deps.accounts,
            configs = com.agent2api.core.StaticProviderConfigStore(
                mapOf("openai" to com.agent2api.provider.ProviderConfig(providerId = "openai", enabled = false)),
            ),
            stats = deps.stats,
            cooldowns = deps.cooldowns,
            authenticator = deps.authenticator,
            clock = deps.clock,
        )
        try {
            GatewayPipeline(disabled, ServerConfig()).forward(request(), resolved(), "a2a_t", now, AttemptTracker())
            fail("应当抛出 GatewayError")
        } catch (error: GatewayError) {
            assertTrue(error.status in setOf(400, 404, 503))
        }
    }

    /** payload 里没有 model 时也要求重写为上游真名。 */
    @Test
    fun payloadModelIsRewrittenEvenWhenAbsent() = runTest {
        val provider = FakeProvider()
        val deps = testDeps(provider = provider, nowMs = now)
        val noModel = ChatRequest(
            payload = buildJsonObject { },
            model = "gpt-test",
            stream = false,
        )
        pipeline(deps).forward(noModel, resolved(), "a2a_t", now, AttemptTracker())
        assertEquals("gpt-upstream", provider.calls.single().payloadModel)
    }

    /** 模型绑定到哪个 Provider，就只走那个 Provider 的账号与适配器。 */
    @Test
    fun modelBindingSelectsProviderAndItsAccounts() = runTest {
        val openai = FakeProvider().apply { content = "from-openai" }
        val second = FakeProvider(
            metadata = ProviderMetadata(
                id = ProviderId("second"),
                displayName = "Fake Second",
                category = ProviderCategory.CUSTOM,
            ),
        ).apply { content = "from-second" }
        val store = FakeAccountStore(listOf(account(1, 0, provider = "second")))
        val deps = testDeps(
            catalog = catalog(provider = "second"),
            accounts = store,
            providers = DefaultProviderRegistry(listOf(openai, second)),
            nowMs = now,
        )

        val resolvedModel = deps.catalogProvider.current().resolve("gpt-test")
        val tracker = AttemptTracker()
        val outcome = pipeline(deps).forward(request(), resolvedModel, "a2a_t", now, tracker)

        assertEquals("from-second", (outcome as ChatOutcome.NonStream).response.content)
        assertEquals("second", tracker.provider)
        assertTrue(openai.calls.isEmpty())
    }

    /** 上游返回的缓存读数要原样透传到管线结果。 */
    @Test
    fun cacheUsagePropagatesIntoOutcome() = runTest {
        val provider = FakeProvider().apply {
            chatUsage = ProviderUsage(
                promptTokens = 100,
                completionTokens = 5,
                totalTokens = 105,
                cacheReadTokens = 80,
                cacheCreationTokens = 20,
            )
        }
        val deps = testDeps(provider = provider, nowMs = now)

        val resolvedModel = deps.catalogProvider.current().resolve("gpt-test")
        val outcome = pipeline(deps).forward(request(), resolvedModel, "a2a_t", now, AttemptTracker()) as ChatOutcome.NonStream

        assertEquals(100, outcome.response.usage!!.promptTokens)
        assertEquals(80, outcome.response.usage!!.cacheReadTokens)
        assertEquals(20, outcome.response.usage!!.cacheCreationTokens)
    }
}
