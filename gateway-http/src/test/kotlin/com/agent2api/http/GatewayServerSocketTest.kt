package com.agent2api.http

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import com.agent2api.provider.ProviderChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真端口冒烟：验证 CIO 引擎实际绑定、路由可达、SSE 完整写出。
 *
 * 与 `testApplication` 的区别：这里走真实 TCP，能暴露引擎绑定与流式 flush 的问题，
 * 是 Android 上没有设备时最接近真机的验证。
 */
class GatewayServerSocketTest {

    @Test
    fun bindsEphemeralPortAndServesChatAndStream() = runBlocking {
        val provider = FakeProvider().apply { content = "hello-from-socket" }
        val server = GatewayServer(
            deps = testDeps(provider = provider),
            config = ServerConfig(host = ServerConfig.LOOPBACK_HOST, port = 0, keepaliveMillis = 0),
        )
        val port = server.start()
        assertTrue("应返回真实端口", port > 0)

        try {
            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()
            val base = "http://127.0.0.1:$port"

            val health = client.send(
                HttpRequest.newBuilder(URI.create("$base/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, health.statusCode())
            assertTrue(health.body().contains("ok"))

            // 列表接口按源项目语义匿名开放；转发接口必须带 Key。
            val models = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, models.statusCode())

            val unauthenticated = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/chat/completions"))
                    .header("content-type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""",
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(401, unauthenticated.statusCode())

            val nonStream = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/chat/completions"))
                    .header("authorization", "Bearer sk-test")
                    .header("content-type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""",
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, nonStream.statusCode())
            assertTrue(nonStream.body(), nonStream.body().contains("hello-from-socket"))

            val stream = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/chat/completions"))
                    .header("authorization", "Bearer sk-test")
                    .header("content-type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"model":"gpt-test","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, stream.statusCode())
            assertTrue(stream.body(), stream.body().contains("data: "))
            assertTrue(stream.body(), stream.body().contains("[DONE]"))

            val anthropic = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/messages"))
                    .header("x-api-key", "sk-test")
                    .header("anthropic-version", "2023-06-01")
                    .header("content-type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"model":"gpt-test","max_tokens":64,"messages":[{"role":"user","content":"hi"}]}""",
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, anthropic.statusCode())
            assertTrue(anthropic.body(), anthropic.body().contains("\"type\":\"message\""))
            assertTrue(anthropic.body(), anthropic.body().contains("hello-from-socket"))

            val count = client.send(
                HttpRequest.newBuilder(URI.create("$base/v1/messages/count_tokens"))
                    .header("x-api-key", "sk-test")
                    .header("content-type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            """{"model":"gpt-test","messages":[{"role":"user","content":"你好"}]}""",
                        ),
                    )
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, count.statusCode())
            assertTrue(count.body(), count.body().contains("input_tokens"))
        } finally {
            server.close()
        }
    }

    /** `/v1/responses`：请求态转换、非流式响应对象、SSE 事件序列与 count_tokens 全部可达。 */
    @Test
    fun servesResponsesEndpoint() = runBlocking {
        val provider = FakeProvider().apply {
            content = "hello-from-responses"
            chunks = { listOf(ProviderChunk.Text("hello-from-responses"), ProviderChunk.Finish("stop")) }
        }
        val server = GatewayServer(
            deps = testDeps(provider = provider),
            config = ServerConfig(host = ServerConfig.LOOPBACK_HOST, port = 0, keepaliveMillis = 0),
        )
        val port = server.start()
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        val base = "http://127.0.0.1:$port"

        fun post(path: String, body: String): HttpResponse<String> = client.send(
            HttpRequest.newBuilder(URI.create(base + path))
                .header("authorization", "Bearer sk-test")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        try {
            val nonStream = post(
                "/v1/responses",
                """{"model":"gpt-test","input":[{"role":"user","content":[{"type":"input_text","text":"hi"}]}]}""",
            )
            assertEquals(nonStream.body(), 200, nonStream.statusCode())
            assertTrue(nonStream.body(), nonStream.body().contains("\"object\":\"response\""))
            assertTrue(nonStream.body(), nonStream.body().contains("output_text"))
            assertTrue(nonStream.body(), nonStream.body().contains("hello-from-responses"))

            val stream = post(
                "/v1/responses",
                """{"model":"gpt-test","stream":true,"input":"hi"}""",
            )
            assertEquals(stream.body(), 200, stream.statusCode())
            val body = stream.body()
            assertTrue(body, body.contains("event: response.created"))
            assertTrue(body, body.contains("event: response.output_text.delta"))
            assertTrue(body, body.contains("event: response.completed"))
            assertTrue(body, body.contains("hello-from-responses"))

            val count = post(
                "/v1/responses/count_tokens",
                """{"model":"gpt-test","input":"你好"}""",
            )
            assertEquals(count.body(), 200, count.statusCode())
            assertTrue(count.body(), count.body().contains("input_tokens"))

            val emptyInput = post("/v1/responses", """{"model":"gpt-test","input":[]}""")
            assertEquals(400, emptyInput.statusCode())
            assertTrue(emptyInput.body(), emptyInput.body().contains("input 必须能转换成对话消息"))
        } finally {
            server.close()
        }
    }

    /** `/v1/responses` WebSocket：真实握手、response.create 回合、多轮 previous_response_id 与预热。 */
    @Test
    fun servesResponsesWebSocket() = runBlocking {
        val provider = FakeProvider().apply {
            chunks = { listOf(ProviderChunk.Text("hello-ws"), ProviderChunk.Finish("stop")) }
        }
        val server = GatewayServer(
            deps = testDeps(provider = provider),
            config = ServerConfig(host = ServerConfig.LOOPBACK_HOST, port = 0, keepaliveMillis = 0),
        )
        val port = server.start()
        val base = "ws://127.0.0.1:$port/v1/responses"

        class Collector : WebSocket.Listener {
            val texts = LinkedBlockingQueue<String>()
            val completed = CountDownLatch(1)
            private val buffer = StringBuilder()

            override fun onOpen(webSocket: WebSocket) {
                webSocket.request(Long.MAX_VALUE)
            }

            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                buffer.append(data)
                if (last) {
                    val text = buffer.toString()
                    buffer.clear()
                    texts.add(text)
                    if (text.contains("\"response.completed\"")) completed.countDown()
                    webSocket.request(1)
                }
                return null
            }
        }

        val collector = Collector()
        val webSocket = HttpClient.newHttpClient().newWebSocketBuilder()
            .header("Authorization", "Bearer sk-test")
            .connectTimeout(Duration.ofSeconds(5))
            .buildAsync(URI.create(base), collector)
            .get(5, TimeUnit.SECONDS)

        try {
            webSocket.sendText(
                """{"type":"response.create","model":"gpt-test","input":"hi"}""",
                true,
            ).get(5, TimeUnit.SECONDS)
            assertTrue("应收到 response.completed", collector.completed.await(10, TimeUnit.SECONDS))
            val frames = collector.texts.toList()
            val joined = frames.joinToString("\n")
            assertTrue(joined, joined.contains("\"type\":\"response.created\""))
            assertTrue(joined, joined.contains("response.output_text.delta"))
            assertTrue(joined, joined.contains("hello-ws"))

            // previous_response_id 不在本连接历史 → 错误帧。
            collector.completed.countDown()
            webSocket.sendText(
                """{"type":"response.create","model":"gpt-test","previous_response_id":"resp_missing","input":"hi"}""",
                true,
            ).get(5, TimeUnit.SECONDS)
            Thread.sleep(300)
            assertTrue(collector.texts.joinToString("\n"), collector.texts.joinToString("\n").contains("previous_response_not_found"))

            // 预热：不打上游，只回 created + completed。
            val callsBefore = provider.calls.size
            webSocket.sendText(
                """{"type":"response.create","model":"gpt-test","generate":false,"input":"hi"}""",
                true,
            ).get(5, TimeUnit.SECONDS)
            Thread.sleep(300)
            assertEquals(callsBefore, provider.calls.size)
        } finally {
            runCatching { webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS) }
            server.close()
        }
    }
}
