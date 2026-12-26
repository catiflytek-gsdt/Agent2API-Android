package com.agent2api.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import com.agent2api.provider.ProviderUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** HTTP 外观（路由表、鉴权、错误体、SSE 头部）与源网关对齐。 */
class GatewayHttpSurfaceTest {

    private fun json(body: String) = body.trimIndent()

    @Test
    fun chatRequiresApiKey() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/chat/completions") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","messages":[]}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("model_api_key_required"))
    }

    @Test
    fun chatWithBearerKeyReturnsCompletion() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/chat/completions") {
            header(HttpHeaders.Authorization, "Bearer sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("chat.completion"))
        assertTrue(body.contains("hello"))
        assertTrue(response.headers["x-request-id"] != null)
    }

    @Test
    fun streamResponseIsSseFramed() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/chat/completions") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()?.match(ContentType.Text.EventStream) == true)
        val body = response.bodyAsText()
        assertTrue(body.contains("chat.completion.chunk"))
        assertTrue(body.contains("[DONE]"))
    }

    /** 上游缓存读数：客户端 usage 得看得到 cached_tokens，请求统计也记下来供报表算命中率。 */
    @Test
    fun chatUsageCarriesCacheReadIntoClientBodyAndRequestStat() = testApplication {
        val provider = FakeProvider().apply {
            chatUsage = ProviderUsage(
                promptTokens = 100,
                completionTokens = 5,
                totalTokens = 105,
                cacheReadTokens = 80,
                cacheCreationTokens = 20,
            )
        }
        val stats = RecordingStats()
        application { gatewayModule(testDeps(provider = provider, stats = stats), ServerConfig()) }

        val response = client.post("/v1/chat/completions") {
            header(HttpHeaders.Authorization, "Bearer sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"cached_tokens\":80"))
        val stat = stats.stats.single()
        assertEquals(80, stat.cacheReadTokens)
        assertEquals(20, stat.cacheCreationTokens)
        assertEquals(100, stat.promptTokens)
    }

    @Test
    fun unknownPathReturnsNotFoundLikeSource() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1/does-not-exist") { header("x-api-key", "sk-test") }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("Not found: GET /v1/does-not-exist"))
    }

    @Test
    fun staleSourceRoutesReturnNotFound() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        // 源项目 3.6.11-beta.1 中不存在这些路径（此前登记为 501 占位，已移除）。
        val paths = listOf(
            "/v1/audio/realtime" to HttpMethod.Post,
            "/v1/realtime/ws" to HttpMethod.Get,
            "/v1/gateway/requests" to HttpMethod.Get,
            "/v1/metrics" to HttpMethod.Get,
            "/v1/session/compact" to HttpMethod.Post,
            "/v1/internal/usage" to HttpMethod.Post,
        )
        for ((path, method) in paths) {
            val response = client.request(path) {
                this.method = method
                header("x-api-key", "sk-test")
                if (method == HttpMethod.Post) {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
            }
            assertEquals("$path 应落 404 兜底", HttpStatusCode.NotFound, response.status)
            assertTrue(response.bodyAsText().contains("type\":\"not_found"))
        }
    }

    @Test
    fun modelsListIsOpenAndAnthropicViewSwitches() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val openai = client.get("/v1/models") { header("x-api-key", "sk-test") }
        assertEquals(HttpStatusCode.OK, openai.status)
        assertTrue(openai.bodyAsText().contains("gpt-test"))

        // 不带 Key 也能列（源项目行为）。
        val anonymous = client.get("/v1/models")
        assertEquals(HttpStatusCode.OK, anonymous.status)

        val anthropic = client.get("/v1/models") { header("anthropic-version", "2023-06-01") }
        assertEquals(HttpStatusCode.OK, anthropic.status)
        assertTrue(anthropic.bodyAsText().contains("\"type\":\"model\""))
    }

    @Test
    fun keyScopeBlocksUnlistedModel() = testApplication {
        val scoped = testDeps(keys = listOf(ApiKeyRecord(id = 1, name = "受限", key = "sk-test", scopeModels = listOf("other"))))
        application { gatewayModule(scoped, ServerConfig()) }

        val response = client.post("/v1/chat/completions") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"gpt-test","messages":[]}""")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(response.bodyAsText().contains("model_not_found"))
    }

    @Test
    fun anthropicCountTokensReturnsEstimate() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.post("/v1/messages/count_tokens") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody(
                json(
                    """
                    {"model":"gpt-test","system":"be brief","messages":[{"role":"user","content":"hello world"}]}
                    """,
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("input_tokens"))
        assertTrue(body.contains("\"estimated\":true"))
    }

    @Test
    fun preflightReturnsCorsHeaders() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.options("/v1/chat/completions")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("*", response.headers["access-control-allow-origin"])
    }
}
