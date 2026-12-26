package com.agent2api.provider.openai

import com.agent2api.core.SseFrame
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 通用 OpenAI 兼容适配器：请求构造、SSE 解析、错误分类。 */
class OpenAiCompatProviderTest {

    private class FakeHttp(private val handler: (OutboundRequest) -> UpstreamHttpResponse) : UpstreamHttp {
        val requests = ArrayList<OutboundRequest>()

        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
            requests.add(request)
            return handler(request)
        }
    }

    private fun response(status: Int = 200, body: String, headers: Map<String, String> = emptyMap()) =
        UpstreamHttpResponse(status, headers, flowOf(body.toByteArray()))

    private fun context(
        config: ProviderConfig = ProviderConfig(providerId = "openai", baseUrl = "https://api.example.com/v1"),
        upstreamModel: String = "real-model",
        apiKey: String = "sk-upstream",
    ) = ProviderContext(
        accountId = 1,
        credentials = ProviderCredentials(buildJsonObject { put("apiKey", apiKey) }),
        config = config,
        upstreamModel = upstreamModel,
        requestId = "req-1",
    )

    private fun request(stream: Boolean = false): ChatRequest = ChatRequest(
        payload = buildJsonObject {
            put("model", "public-model")
            put("stream", stream)
            put("temperature", 0.5)
            put("messages", kotlinx.serialization.json.JsonArray(emptyList()))
        },
        model = "public-model",
        stream = stream,
    )

    @Test
    fun listModelsSendsAuthAndParsesData() = runTest {
        val http = FakeHttp {
            response(
                body = """{"data":[{"id":"m1","owned_by":"o","created":1700000000},{"id":"m2"}]}""",
            )
        }
        val provider = OpenAiCompatProvider(http)

        val models = provider.listModels(context())

        assertEquals(listOf("m1", "m2"), models.map { it.id })
        assertEquals("o", models.first().ownedBy)
        assertEquals(1700000000L, models.first().created)
        val sent = http.requests.single()
        assertEquals("GET", sent.method)
        assertEquals("https://api.example.com/v1/models", sent.url)
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
    }

    @Test
    fun baseUrlGetsV1OnlyWhenMissing() = runTest {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        val cases = mapOf(
            "https://a.com" to "https://a.com/v1",
            "https://a.com/" to "https://a.com/v1",
            "https://a.com/v1" to "https://a.com/v1",
            "https://a.com/api" to "https://a.com/api/v1",
            "https://a.com/v1beta" to "https://a.com/v1beta",
        )
        for ((base, expected) in cases) {
            assertEquals(expected, provider.apiRoot(ProviderConfig(providerId = "p", baseUrl = base)))
        }
    }

    @Test
    fun buildChatRequestRewritesModelAndStream() = runTest {
        val http = FakeHttp { error("no http expected") }
        val provider = OpenAiCompatProvider(http)

        val plan = provider.buildChatRequest(request(stream = true), context())

        val body = plan.body as JsonObject
        assertEquals("real-model", body["model"]?.jsonPrimitive?.content)
        assertEquals(true, body["stream"]?.jsonPrimitive?.content!!.toBoolean())
        assertEquals("0.5", body["temperature"]?.jsonPrimitive?.content)
        assertEquals("text/event-stream", plan.headers["Accept"])
        assertEquals("application/json", plan.headers["Content-Type"])
        assertEquals("https://api.example.com/v1/chat/completions", plan.url)
    }

    @Test
    fun streamChatParsesSseDeltas() = runTest {
        val sse = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"he\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"think\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"llo\"},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val provider = OpenAiCompatProvider(
            FakeHttp { response(body = sse, headers = mapOf("Content-Type" to "text/event-stream")) },
        )

        val chunks = provider.streamChat(request(stream = true), context()).toList()

        assertEquals(
            listOf(
                ProviderChunk.Text("he"),
                ProviderChunk.Reasoning("think"),
                ProviderChunk.Text("llo"),
                ProviderChunk.Finish("stop"),
            ),
            chunks,
        )
    }

    @Test
    fun streamChatSynthesizesFinishWhenUpstreamOmitsIt() = runTest {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
        val provider = OpenAiCompatProvider(
            FakeHttp { response(body = sse, headers = mapOf("Content-Type" to "text/event-stream")) },
        )

        val chunks = provider.streamChat(request(stream = true), context()).toList()

        assertEquals(ProviderChunk.Text("hi"), chunks.first())
        assertEquals(ProviderChunk.Finish("stop"), chunks.last())
    }

    @Test
    fun streamChatCollectsUsageFrame() = runTest {
        val sse = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}\n\n")
        }
        val provider = OpenAiCompatProvider(
            FakeHttp { response(body = sse, headers = mapOf("Content-Type" to "text/event-stream")) },
        )

        val chunks = provider.streamChat(request(stream = true), context()).toList()

        val usage = chunks.filterIsInstance<ProviderChunk.Usage>().single()
        assertEquals(3, usage.promptTokens)
        assertEquals(5, usage.completionTokens)
        assertEquals(8, usage.totalTokens)
    }

    @Test
    fun streamChatFallsBackToJsonWhenUpstreamIgnoresStream() = runTest {
        val provider = OpenAiCompatProvider(
            FakeHttp {
                response(
                    body = """{"choices":[{"message":{"content":"whole"},"finish_reason":"length"}],"usage":{"prompt_tokens":1,"completion_tokens":2}}""",
                    headers = mapOf("Content-Type" to "application/json"),
                )
            },
        )

        val chunks = provider.streamChat(request(stream = true), context()).toList()

        assertEquals(ProviderChunk.Text("whole"), chunks.first())
        assertTrue(chunks.any { it is ProviderChunk.Usage })
        assertEquals(ProviderChunk.Finish("length"), chunks.last())
    }

    @Test
    fun non2xxResponseThrowsWithRetryAfter() = runTest {
        val provider = OpenAiCompatProvider(
            FakeHttp {
                response(
                    status = 429,
                    body = """{"error":{"message":"rate limit","type":"rate_limit_error"}}""",
                    headers = mapOf("Retry-After" to "30"),
                )
            },
        )

        try {
            provider.chatCompletion(request(), context())
            fail("应当抛出 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(429, error.status)
            assertEquals(30L, error.retryAfterSeconds)
        }
    }

    @Test
    fun chatCompletionParsesContentReasoningToolCallsAndUsage() = runTest {
        val body = """
            {"choices":[{"message":{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}],
            "reasoning_content":"why",
            "tool_calls":[{"id":"c1","function":{"name":"f","arguments":"{\"x\":1}"}}]},
            "finish_reason":"tool_calls"}],
            "usage":{"prompt_tokens":10,"completion_tokens":4}}
        """.trimIndent()
        val provider = OpenAiCompatProvider(FakeHttp { response(body = body) })

        val parsed = provider.chatCompletion(request(), context())

        assertEquals("ab", parsed.content)
        assertEquals("why", parsed.reasoning)
        assertEquals("f", parsed.toolCalls.single().name)
        assertNotNull(parsed.usage)
        assertEquals(10, parsed.usage!!.promptTokens)
        assertEquals(14, parsed.usage!!.totalTokens)
        assertEquals("tool_calls", parsed.finishReason)
    }

    @Test
    fun classifyErrorMapsUpstreamStatuses() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })

        val quota = provider.classifyError(
            429,
            """{"error":{"message":"quota","code":"insufficient_quota","reset_at":1700000900000}}""",
            mapOf("retry-after" to "12"),
        ) as UpstreamErrorClass.QuotaLimited
        assertEquals(12L, quota.retryAfterSeconds)
        assertEquals(1700000900000L, quota.resetAt)

        val byCode = provider.classifyError(400, """{"error":{"code":6004,"message":"限流"}}""")
        assertTrue(byCode is UpstreamErrorClass.QuotaLimited)

        val expired = provider.classifyError(401, """{"error":{"message":"token expired"}}""")
        assertTrue(expired is UpstreamErrorClass.TokenExpired)

        val blocked = provider.classifyError(400, """{"error":{"code":"content_filter","message":"blocked"}}""")
        assertTrue(blocked is UpstreamErrorClass.ContentBlocked)

        val fatal = provider.classifyError(500, """{"error":{"message":"boom"}}""")
        assertTrue(fatal is UpstreamErrorClass.Fatal)
        assertEquals(500, (fatal as UpstreamErrorClass.Fatal).status)
    }

    @Test
    fun errorFrameInsideStreamThrows() = runTest {
        val frame = SseFrame(event = null, data = """{"error":{"message":"mid-stream"}}""")
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })

        try {
            provider.parseSseFrame(frame, 200, emptyMap())
            fail("应当抛出 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(200, error.status)
        }
    }

    @Test
    fun neutralizeForRetryReplacesMessagesWithNeutralPrompt() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })

        val neutralized = provider.neutralizeForRetry(request())!!

        val messages = neutralized.payload["messages"]!!.let { it as kotlinx.serialization.json.JsonArray }
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("0.5", neutralized.payload["temperature"]?.jsonPrimitive?.content)
    }

    @Test
    fun validateCredentialsRejectsBlankKey() = runTest {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })

        val result = provider.validateCredentials(
            ProviderCredentials(buildJsonObject { }),
            ProviderConfig(providerId = "p"),
        )

        assertTrue(!result.ok)
        assertTrue(result.message!!.contains("API Key"))
    }

    @Test
    fun customHeadersAndOrganizationAreApplied() = runTest {
        val http = FakeHttp { response(body = """{"data":[]}""") }
        val provider = OpenAiCompatProvider(http)
        val config = ProviderConfig(
            providerId = "p",
            baseUrl = "https://a.com/v1",
            settings = buildJsonObject {
                put("organization", "org-1")
                put(
                    "extraHeaders",
                    buildJsonObject { put("X-Custom", "yes") },
                )
            },
        )

        provider.listModels(context(config = config))

        val headers = http.requests.single().headers
        assertEquals("org-1", headers["OpenAI-Organization"])
        assertEquals("yes", headers["X-Custom"])
    }

    /** 上游给 `[[DONE]]` 之后不再有帧，也不应补出第二个 Finish。 */
    @Test
    fun doneMarkerDoesNotEmitChunk() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        val frames: List<ProviderChunk> = provider.parseSseFrame(SseFrame(null, "[DONE]"), 200, emptyMap())
        assertTrue(frames.isEmpty())
    }
}
