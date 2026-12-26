package com.agent2api.http

import com.agent2api.core.ClaudeDesktopModels
import com.agent2api.core.ModelCatalog
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Desktop 3P 入口：模型发现编码路由 ID，对话入口还原模型名。 */
class ClaudeDesktopEndpointsTest {

    private fun body(model: String): String =
        """{"model":"$model","max_tokens":16,"messages":[{"role":"user","content":"hi"}]}"""

    @Test
    fun modelsListEncodesNonClaudeIds() = testApplication {
        val catalog = ModelCatalog(
            listOf(
                com.agent2api.core.ModelBinding(model = "claude-sonnet-4-6", provider = "openai", upstreamModel = "claude-sonnet-4-6"),
                com.agent2api.core.ModelBinding(model = "deepseek-v4", provider = "openai", upstreamModel = "deepseek-v4"),
            ),
        )
        application { gatewayModule(testDeps(catalog = catalog), ServerConfig()) }

        val response = client.get("/claude-desktop/v1/models")

        assertEquals(HttpStatusCode.OK, response.status)
        val data = ((kotlinx.serialization.json.Json.parseToJsonElement(response.bodyAsText()) as JsonObject)["data"] as JsonArray)
        assertEquals(2, data.size)
        val first = (data[0] as JsonObject)["id"] as JsonPrimitive
        assertEquals("claude-sonnet-4-6", first.content)
        val second = ((data[1] as JsonObject)["id"] as JsonPrimitive).content
        assertTrue(second, ClaudeDesktopModels.isClaudeSafeModelId(second))
        assertEquals("deepseek-v4", ClaudeDesktopModels.decodeGatewayModelId(second))
    }

    @Test
    fun messagesRestoresEncodedModelBeforeForwarding() = testApplication {
        val provider = FakeProvider()
        val catalog = ModelCatalog(
            listOf(com.agent2api.core.ModelBinding(model = "deepseek-v4", provider = "openai", upstreamModel = "deepseek-v4-upstream")),
        )
        application { gatewayModule(testDeps(catalog = catalog, provider = provider), ServerConfig()) }

        val encoded = ClaudeDesktopModels.encodeGatewayModelId("deepseek-v4")
        val response = client.post("/claude-desktop/v1/messages") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody(body(encoded))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        // FakeProvider 记录的是上游模型名：说明编码 ID 已还原成网关模型并被绑定到 deepseek-v4。
        assertEquals("deepseek-v4-upstream", provider.calls.single().model)
    }

    @Test
    fun messagesStripsOneMSuffix() = testApplication {
        val provider = FakeProvider()
        val catalog = ModelCatalog(
            listOf(com.agent2api.core.ModelBinding(model = "claude-opus-5", provider = "openai", upstreamModel = "claude-opus-5")),
        )
        application { gatewayModule(testDeps(catalog = catalog, provider = provider), ServerConfig()) }

        val response = client.post("/claude-desktop/v1/messages") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody(body("claude-opus-5[1m]"))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("claude-opus-5", provider.calls.single().model)
    }

    @Test
    fun messagesRejectsUnknownEncodedModel() = testApplication {
        val provider = FakeProvider()
        application { gatewayModule(testDeps(provider = provider), ServerConfig()) }

        val encoded = ClaudeDesktopModels.encodeGatewayModelId("a-model-not-in-catalog")
        val response = client.post("/claude-desktop/v1/messages") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody(body(encoded))
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(provider.calls.isEmpty())
    }

    @Test
    fun countTokensRestoresEncodedModel() = testApplication {
        val provider = FakeProvider()
        val catalog = ModelCatalog(
            listOf(com.agent2api.core.ModelBinding(model = "deepseek-v4", provider = "openai", upstreamModel = "deepseek-v4-upstream")),
        )
        application { gatewayModule(testDeps(catalog = catalog, provider = provider), ServerConfig()) }

        val encoded = ClaudeDesktopModels.encodeGatewayModelId("deepseek-v4")
        val response = client.post("/claude-desktop/v1/messages/count_tokens") {
            header("x-api-key", "sk-test")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"$encoded","messages":[{"role":"user","content":"hello world"}]}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"estimated\":true"))
        val tokens = Regex("\"input_tokens\":(\\d+)").find(body)?.groupValues?.get(1)?.toInt() ?: 0
        assertTrue("input_tokens 应大于 0：$body", tokens > 0)
        // count_tokens 只估算，不真正调上游。
        assertTrue(provider.calls.isEmpty())
    }
}
