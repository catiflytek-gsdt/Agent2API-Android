package com.agent2api.http

import com.agent2api.core.GatewayJson
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `/v1/responses` WebSocket 传输的外壳与单连接历史。 */
class ResponsesWebSocketTest {

    @Test
    fun plainGetReturnsUpgradeRequired() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }

        val response = client.get("/v1/responses")

        assertEquals(HttpStatusCode.UpgradeRequired, response.status)
        assertTrue(response.bodyAsText().contains("需要 WebSocket 升级请求"))
    }

    @Test
    fun messageLimitIsSixteenMebibytes() = testApplication {
        application { gatewayModule(testDeps(), ServerConfig()) }
        // 构造超过上限的字符串：不握手也能验证限制工具本身。
        val ws = ResponsesWebSocket(testDeps(), ChatEndpoints(testDeps(), ServerConfig()))
        assertFalse(ws.exceedsLimit("x"))
        assertTrue(ws.exceedsLimit("x".repeat(16 * 1024 * 1024 + 1)))
    }

    @Test
    fun historyOnlyMatchesLastResponseId() {
        val history = ResponsesWsHistory()
        val user = buildJsonObject {
            put("role", "user")
            put("content", JsonPrimitive("你好"))
        }
        history.commit(emptyList(), listOf(user), emptyList(), "resp_1")

        assertTrue(history.matches("resp_1"))
        assertFalse(history.matches("resp_0"))
        assertFalse(history.matches(""))

        val assistant = buildJsonObject {
            put("type", "message")
            put("role", "assistant")
            put("content", JsonArray(listOf(buildJsonObject {
                put("type", "output_text")
                put("text", "收到")
            })))
        }
        history.commit(history.snapshot(), listOf(user), listOf(assistant), "resp_2")

        assertTrue(history.matches("resp_2"))
        assertFalse(history.matches("resp_1"))
        assertEquals(3, history.size())
    }

    @Test
    fun historyCapsItemCount() {
        val history = ResponsesWsHistory(maxItems = 3)
        val items = (1..5).map { buildJsonObject { put("role", "user"); put("content", JsonPrimitive("m$it")) } }
        history.commit(emptyList(), items, emptyList(), "resp_x")

        assertEquals(3, history.size())
        assertEquals("m1", ((history.snapshot()[0] as JsonObject)["content"] as JsonPrimitive).content)
        assertEquals("m3", ((history.snapshot()[2] as JsonObject)["content"] as JsonPrimitive).content)
    }

    @Test
    fun historyCapsByteSize() {
        val history = ResponsesWsHistory(maxBytes = 64)
        val big = buildJsonObject {
            put("role", "user")
            put("content", JsonPrimitive("x".repeat(100)))
        }
        history.commit(emptyList(), listOf(big), emptyList(), "resp_big")

        assertEquals(0, history.size())
    }
}
