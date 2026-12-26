package com.agent2api.http

import com.agent2api.core.InMemoryCooldownStore
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenAI Embeddings：校验规则、透传、账号 failover 与 501 回退。 */
class EmbeddingsEndpointsTest {

    @Test
    fun embeddingsPassThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"embedding\":[0.1,0.2]"))
        assertEquals("embeddings", stats.stats.single().protocol)
        assertEquals(4, stats.stats.single().promptTokens)
    }

    @Test
    fun modelIsTrimmedAndRewrittenToUpstreamName() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","input":["a","b"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val call = provider.calls.single()
        // 冷却键口径用上游真名；请求体里的 model 由适配器在网络层再改写，这里只断言已去空白。
        assertEquals("gpt-upstream", call.model)
        assertEquals("gpt-test", call.payloadModel)
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"","input":"hi"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":{}}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":["ok",""]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"hi","encoding_format":"int8"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"hi","dimensions":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","input":"hi","user":5}"""))
    }

    @Test
    fun acceptsTokenAndMultimodalInputs() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val tokens = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":[[15496,995],[318,257]],"encoding_format":"float","dimensions":8}""")
        }
        assertEquals(HttpStatusCode.OK, tokens.status)

        val multimodal = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":[{"text":"hi"},{"image":"https://example.com/a.png"}]}""")
        }
        assertEquals(HttpStatusCode.OK, multimodal.status)
        assertEquals(2, provider.calls.size)
    }

    @Test
    fun scopeLimitedKeyIsRejected() = testApplication {
        val deps = testDeps(
            keys = listOf(ApiKeyRecord(id = 7, name = "限定 Key", key = "sk-scope", scopeModels = listOf("other-model"))),
        )
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-scope")
            setBody("""{"model":"gpt-test","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("不在这把网关 Key 的允许访问范围内"))
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { embeddingsSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("不支持嵌入（Embeddings）接口"))
    }

    @Test
    fun quotaLimitedFailsOverToNextAccount() = testApplication {
        val now = 1_700_000_000_000
        val store = FakeAccountStore(listOf(account(1, 0), account(2, 1)))
        val cooldowns = InMemoryCooldownStore()
        val provider = FakeProvider().apply {
            classify = { status, _ -> UpstreamErrorClass.QuotaLimited(status, retryAfterSeconds = 30, message = "额度不足") }
            failures[1] = UpstreamException(429, "quota exceeded", retryAfterSeconds = 30)
        }
        application { gatewayModule(testDeps(accounts = store, provider = provider, cooldowns = cooldowns, nowMs = now), ServerConfig()) }

        val response = client.post("/v1/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":"hello"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.embeddingAccounts)
        val active = cooldowns.active(now)
        assertEquals(1, active.size)
        assertEquals(1L, active.single().accountId)
    }

    // ── Ollama 嵌入入口：/api/embed 与 /api/embeddings ──

    @Test
    fun ollamaEmbedReturnsEmbeddingsArray() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/embed") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":["a","b"]}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"embeddings\":[[0.1,0.2]]"))
        assertTrue(body.contains("\"prompt_eval_count\":4"))
        assertTrue(body.contains("\"model\":\"gpt-test\""))
    }

    @Test
    fun ollamaLegacyEmbeddingsReturnsSingleVector() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/embeddings") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","prompt":"hi"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"embedding\":[0.1,0.2]"))
        assertFalse(body.contains("\"embeddings\""))
    }

    @Test
    fun ollamaEmbedOrdersVectorsByIndex() = testApplication {
        val provider = FakeProvider()
        provider.embeddingsResponse = Json.parseToJsonElement(
            """{"object":"list","data":[{"index":1,"embedding":[3.0]},{"index":0,"embedding":[1.0]}],"usage":{"prompt_tokens":2,"total_tokens":2}}""",
        ).jsonObject
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }
        val response = client.post("/api/embed") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","input":["a","b"]}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"embeddings\":[[1.0],[3.0]]"))
    }

    @Test
    fun ollamaEmbedValidatesInputAndModel() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        suspend fun status(path: String, body: String): HttpStatusCode = client.post(path) {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status
        assertEquals(HttpStatusCode.BadRequest, status("/api/embed", """{"model":"gpt-test"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("/api/embed", """{"model":"gpt-test","input":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("/api/embed", """{"input":"hi"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("/api/embeddings", """{"model":"gpt-test"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("/api/embeddings", """{"model":"gpt-test","prompt":""}"""))
    }

    @Test
    fun ollamaEmbedRequiresApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        val response = client.post("/api/embed") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","input":"hi"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }
}
