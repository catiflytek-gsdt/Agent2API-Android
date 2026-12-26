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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rerank 重排：校验规则、透传、账号 failover 与 501 回退。 */
class RerankEndpointsTest {

    @Test
    fun rerankPassThroughUpstreamBody() = testApplication {
        val stats = RecordingStats()
        application { gatewayModule(testDeps(stats = stats), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"什么是 Agent2API","documents":["甲","乙"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"relevance_score\":0.9"))
        assertEquals("rerank", stats.stats.single().protocol)
        assertEquals(5, stats.stats.single().promptTokens)
    }

    @Test
    fun modelIsTrimmedAndRewrittenToUpstreamName() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"  gpt-test  ","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val call = provider.calls.single()
        assertEquals("gpt-upstream", call.model)
        assertEquals("gpt-test", call.payloadModel)
    }

    @Test
    fun rejectsInvalidFields() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        suspend fun status(body: String): HttpStatusCode = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(body)
        }.status

        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"","query":"q","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"","documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":{},"documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":[],"documents":["d"]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[""]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":[[]]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"top_n":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"return_documents":"yes"}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"instruction":1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"max_chunks_per_doc":0}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"overlap_tokens":-1}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"rank_fields":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"rank_fields":[" "]}"""))
        assertEquals(HttpStatusCode.BadRequest, status("""{"model":"gpt-test","query":"q","documents":["d"],"user":7}"""))
    }

    @Test
    fun acceptsMultimodalQueryAndDocuments() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody(
                """{"model":"gpt-test","query":[{"text":"图里是什么"}],""" +
                    """"documents":[["文字块",{"image":"https://example.com/a.png"}],{"title":"标题"}],""" +
                    """"top_n":1,"return_documents":true,"instruction":"按相关度排序","max_chunks_per_doc":2,"overlap_tokens":0,"rank_fields":["title"]}""",
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, provider.calls.size)
    }

    @Test
    fun scopeLimitedKeyIsRejected() = testApplication {
        val deps = testDeps(
            keys = listOf(ApiKeyRecord(id = 7, name = "限定 Key", key = "sk-scope", scopeModels = listOf("other-model"))),
        )
        application { gatewayModule(deps, ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-scope")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("不在这把网关 Key 的允许访问范围内"))
    }

    @Test
    fun unsupportedProviderReturns501() = testApplication {
        val provider = FakeProvider().apply { rerankSupported = false }
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertTrue(response.bodyAsText().contains("不支持重排（Rerank）接口"))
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

        val response = client.post("/v1/rerank") {
            contentType(ContentType.Application.Json)
            header("x-api-key", "sk-test")
            setBody("""{"model":"gpt-test","query":"q","documents":["d"]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(1L, 2L), provider.rerankAccounts)
        val active = cooldowns.active(now)
        assertEquals(1, active.size)
        assertEquals(1L, active.single().accountId)
    }
}
