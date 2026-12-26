package com.agent2api.provider.openai

import com.agent2api.core.SseFrame
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.EmbeddingsRequest
import com.agent2api.provider.ImageEditRequest
import com.agent2api.provider.ImageGenerationRequest
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.RerankRequest
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
        assertEquals(null, usage.cacheReadTokens)
        assertEquals(null, usage.cacheCreationTokens)
    }

    @Test
    fun streamChatCollectsCacheUsageAliases() = runTest {
        val sse = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n")
            append(
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":100," +
                    "\"completion_tokens\":5,\"total_tokens\":105,\"prompt_tokens_details\":{\"cached_tokens\":0}," +
                    "\"cache_read_input_tokens\":4800,\"cache_creation_input_tokens\":50}}\n\n",
            )
        }
        val provider = OpenAiCompatProvider(
            FakeHttp { response(body = sse, headers = mapOf("Content-Type" to "text/event-stream")) },
        )

        val usage = provider.streamChat(request(stream = true), context()).toList()
            .filterIsInstance<ProviderChunk.Usage>().single()

        assertEquals(100, usage.promptTokens)
        assertEquals(4800, usage.cacheReadTokens)
        assertEquals(50, usage.cacheCreationTokens)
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
        assertEquals(0, parsed.usage!!.cacheReadTokens)
        assertEquals(0, parsed.usage!!.cacheCreationTokens)
        assertEquals("tool_calls", parsed.finishReason)
    }

    @Test
    fun chatCompletionParsesCacheUsage() = runTest {
        val provider = OpenAiCompatProvider(
            FakeHttp {
                response(
                    body = """{"choices":[{"message":{"content":"a"},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":4,"total_tokens":24,"prompt_tokens_details":{"cached_tokens":16},"cache_creation_input_tokens":3}}""",
                    headers = mapOf("Content-Type" to "application/json"),
                )
            },
        )

        val parsed = provider.chatCompletion(request(), context())

        assertEquals(16, parsed.usage!!.cacheReadTokens)
        assertEquals(3, parsed.usage!!.cacheCreationTokens)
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

    // ── Embeddings ──

    @Test
    fun embeddingsPostsToEmbeddingsEndpointAndRewritesModel() = runTest {
        val http = FakeHttp {
            response(body = """{"object":"list","data":[{"embedding":[0.1,0.2]}],"usage":{"prompt_tokens":2,"total_tokens":2}}""")
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "hi")
        }

        val result = provider.embeddings(EmbeddingsRequest(payload, "real-model"), context())

        assertEquals(1, (result["data"] as kotlinx.serialization.json.JsonArray).size)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.example.com/v1/embeddings", sent.url)
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
        assertTrue(sent.body!!.contains("\"model\":\"real-model\""))
        assertTrue(sent.body!!.contains("\"input\":\"hi\""))
    }

    @Test
    fun embeddingsSupportedOnlyForOpenAiProtocol() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        assertTrue(provider.supportsEmbeddings(ProviderConfig(providerId = "p")))
        assertTrue(
            !provider.supportsEmbeddings(
                ProviderConfig(providerId = "p", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
            ),
        )
    }

    // ── Rerank ──

    @Test
    fun rerankPostsToRerankEndpointAndRewritesModel() = runTest {
        val http = FakeHttp {
            response(body = """{"results":[{"index":0,"relevance_score":0.9}],"usage":{"prompt_tokens":2,"total_tokens":2}}""")
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("query", "hi")
            putJsonArray("documents") { add(JsonPrimitive("doc")) }
        }

        val result = provider.rerank(RerankRequest(payload, "real-model"), context())

        assertEquals(1, (result["results"] as kotlinx.serialization.json.JsonArray).size)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.example.com/v1/rerank", sent.url)
        assertTrue(sent.body!!.contains("\"model\":\"real-model\""))
        assertTrue(sent.body!!.contains("\"query\":\"hi\""))
    }

    @Test
    fun rerankSupportedOnlyForOpenAiProtocol() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        assertTrue(provider.supportsRerank(ProviderConfig(providerId = "p")))
        assertTrue(
            !provider.supportsRerank(
                ProviderConfig(providerId = "p", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
            ),
        )
    }

    // ── Images ──

    @Test
    fun imagesPostsToGenerationsEndpointAndRewritesModel() = runTest {
        val http = FakeHttp {
            response(body = """{"created":1,"data":[{"b64_json":"AAA"}]}""")
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("prompt", "一只猫")
        }

        val result = provider.generateImages(ImageGenerationRequest(payload, "real-model"), context())

        assertEquals(1, (result["data"] as kotlinx.serialization.json.JsonArray).size)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.example.com/v1/images/generations", sent.url)
        assertTrue(sent.body!!.contains("\"model\":\"real-model\""))
        assertTrue(sent.body!!.contains("\"prompt\":\"一只猫\""))
    }

    @Test
    fun imageGenerationSupportedOnlyForOpenAiProtocol() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        assertTrue(provider.supportsImageGeneration(ProviderConfig(providerId = "p")))
        assertTrue(
            !provider.supportsImageGeneration(
                ProviderConfig(providerId = "p", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
            ),
        )
    }

    @Test
    fun imagesEditPostsMultipartWithDataUrlFile() = runTest {
        val http = FakeHttp {
            response(body = """{"created":1,"data":[{"b64_json":"AAA"}]}""")
        }
        val provider = OpenAiCompatProvider(http)
        val inline = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val payload = buildJsonObject {
            put("model", "public-model")
            put("prompt", "把背景换成蓝色")
            put("n", 1)
            putJsonArray("images") {
                add(buildJsonObject { put("image_url", inline) })
            }
        }

        val result = provider.editImages(ImageEditRequest(payload, "real-model"), context())

        assertEquals(1, (result["data"] as kotlinx.serialization.json.JsonArray).size)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.example.com/v1/images/edits", sent.url)
        assertTrue(sent.headers["Content-Type"]!!.startsWith("multipart/form-data; boundary="))
        val multipart = String(sent.bodyBytes!!, Charsets.ISO_8859_1)
        assertTrue(multipart.contains("name=\"image\"; filename=\"image0.png\""))
        assertTrue(multipart.contains("name=\"model\"") && multipart.contains("real-model"))
        assertTrue(multipart.contains("name=\"prompt\""))
        assertTrue(multipart.contains("name=\"n\""))
    }

    @Test
    fun imageEditingSupportedOnlyForOpenAiProtocol() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        assertTrue(provider.supportsImageEditing(ProviderConfig(providerId = "p")))
        assertTrue(
            !provider.supportsImageEditing(
                ProviderConfig(providerId = "p", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
            ),
        )
    }

    @Test
    fun speechPostsJsonAndReturnsBytesWithContentType() = runTest {
        val bytes = byteArrayOf(0x49, 0x44, 0x33, 0x07)
        val http = FakeHttp {
            UpstreamHttpResponse(200, mapOf("content-type" to "audio/mpeg; charset=binary"), flowOf(bytes))
        }
        val provider = OpenAiCompatProvider(http)
        val payload = buildJsonObject {
            put("model", "public-model")
            put("input", "你好")
            put("voice", "alloy")
            put("response_format", "mp3")
        }

        val audio = provider.speech(SpeechRequest(payload, "real-model"), context())

        org.junit.Assert.assertArrayEquals(bytes, audio.bytes)
        assertEquals("audio/mpeg; charset=binary", audio.contentType)
        val sent = http.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.example.com/v1/audio/speech", sent.url)
        assertTrue(sent.body!!.contains("\"model\":\"real-model\""))
        assertTrue(sent.body!!.contains("\"voice\":\"alloy\""))
        assertEquals("Bearer sk-upstream", sent.headers["Authorization"])
    }

    @Test
    fun speechThrowsUpstreamExceptionOnError() = runTest {
        val http = FakeHttp { response(status = 400, body = """{"error":{"message":"bad voice"}}""") }
        val provider = OpenAiCompatProvider(http)

        try {
            provider.speech(
                SpeechRequest(buildJsonObject { put("model", "m"); put("input", "x"); put("voice", "v") }, "real-model"),
                context(),
            )
            fail("应当抛 UpstreamException")
        } catch (error: UpstreamException) {
            assertEquals(400, error.status)
            assertTrue(error.body.contains("bad voice"))
        }
    }

    @Test
    fun speechSupportedOnlyForOpenAiProtocol() {
        val provider = OpenAiCompatProvider(FakeHttp { error("no http expected") })
        assertTrue(provider.supportsSpeech(ProviderConfig(providerId = "p")))
        assertTrue(
            !provider.supportsSpeech(
                ProviderConfig(providerId = "p", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
            ),
        )
    }
}
