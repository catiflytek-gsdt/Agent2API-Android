package com.agent2api.provider.openai

import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicUpstreamTest {

    private fun chatBody(): JsonObject = buildJsonObject {
        put("model", "claude-3-5-sonnet")
        put("stream", true)
        put("messages", JsonArray(listOf(
            buildJsonObject { put("role", "system"); put("content", "你是助手") },
            buildJsonObject {
                put("role", "user")
                put("content", JsonArray(listOf(
                    buildJsonObject { put("type", "text"); put("text", "你好") },
                    buildJsonObject { put("type", "image"); put("source", JsonObject(emptyMap())) },
                )))
            },
            buildJsonObject { put("role", "assistant"); put("content", "在的") },
            buildJsonObject { put("role", "system"); put("content", "补充规则") },
        )))
        put("stop", "END")
        put("temperature", 0.2)
    }

    @Test
    fun translatesChatBodyToMessagesRequest() {
        val body = AnthropicUpstream.requestBody(chatBody())
        assertEquals("你是助手\n\n补充规则", body["system"]?.let { (it as JsonPrimitive).content })
        assertEquals(4096, body["max_tokens"]?.let { (it as JsonPrimitive).content.toInt() })
        assertEquals("END", body["stop_sequences"]!!.jsonArray[0].let { (it as JsonPrimitive).content })
        assertEquals(true, body["stream"]?.let { (it as JsonPrimitive).content.toBoolean() })
        val messages = body["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("你好", messages[0].jsonObject["content"]!!.let { (it as JsonPrimitive).content })
        assertEquals("assistant", messages[1].jsonObject["role"]!!.let { (it as JsonPrimitive).content })
    }

    @Test
    fun usesProvidedMaxTokens() {
        val body = AnthropicUpstream.requestBody(
            buildJsonObject {
                put("messages", JsonArray(emptyList()))
                put("max_tokens", 128)
            },
        )
        assertEquals(128, body["max_tokens"]?.let { (it as JsonPrimitive).content.toInt() })
    }

    @Test
    fun parsesNonStreamResponse() {
        val response = AnthropicUpstream.parseResponse(
            """
            {"type":"message","stop_reason":"tool_use","content":[
              {"type":"thinking","thinking":"想一想"},
              {"type":"text","text":"好的"},
              {"type":"tool_use","id":"toolu_1","name":"search","input":{"q":"x"}}],
             "usage":{"input_tokens":10,"output_tokens":4}}
            """.trimIndent(),
        )
        assertEquals("好的", response.content)
        assertEquals("想一想", response.reasoning)
        assertEquals("tool_calls", response.finishReason)
        assertEquals(1, response.toolCalls.size)
        assertEquals("search", response.toolCalls[0].name)
        assertEquals("{\"q\":\"x\"}", response.toolCalls[0].arguments)
        assertEquals(14, response.usage?.totalTokens)
    }

    @Test
    fun decodesSseFrames() {
        val decoder = AnthropicUpstream.StreamDecoder()
        assertTrue(decoder.decode("message_start", """{"type":"message_start","message":{"usage":{"input_tokens":7}}}""").isEmpty())
        val text = decoder.decode("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"嗨"}}""")
        assertEquals(ProviderChunk.Text("嗨"), text.single())
        decoder.decode("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""")
        val tail = decoder.decode("message_stop", """{"type":"message_stop"}""")
        assertEquals(ProviderChunk.Usage(7, 2, 9), tail[0])
        assertEquals(ProviderChunk.Finish("stop"), tail[1])
        assertTrue(decoder.closing().isEmpty())
    }

    @Test
    fun closingEmitsFinishWhenStreamTruncated() {
        val decoder = AnthropicUpstream.StreamDecoder()
        decoder.decode("message_start", """{"type":"message_start","message":{"usage":{"input_tokens":1}}}""")
        val tail = decoder.closing()
        assertEquals(ProviderChunk.Finish("stop"), tail.last())
    }

    @Test
    fun endpointHandlesVersionSuffix() {
        assertEquals("https://api.anthropic.com/v1/messages", AnthropicUpstream.endpoint(null))
        assertEquals("https://proxy.example/v1/messages", AnthropicUpstream.endpoint("https://proxy.example/v1/"))
        assertEquals("https://proxy.example/v1/messages", AnthropicUpstream.endpoint("https://proxy.example"))
    }

    @Test
    fun buildChatRequestRoutesToMessagesWhenAnthropic() = runTest {
        val provider = OpenAiCompatProvider(object : com.agent2api.provider.UpstreamHttp {
            override suspend fun execute(request: com.agent2api.provider.OutboundRequest): com.agent2api.provider.UpstreamHttpResponse =
                error("不发起网络请求")
        })
        val plan = provider.buildChatRequest(
            ChatRequest(payload = chatBody(), model = "claude-3-5-sonnet", stream = true),
            ProviderContext(
                accountId = 0,
                credentials = ProviderCredentials(buildJsonObject { put("apiKey", "sk-ant") }),
                config = ProviderConfig(providerId = "anthropic", baseUrl = "https://api.anthropic.com", settings = buildJsonObject { put("upstreamProtocol", "anthropic") }),
                upstreamModel = "claude-3-5-sonnet",
                requestId = "test",
            ),
        )
        assertEquals("https://api.anthropic.com/v1/messages", plan.url)
        assertEquals("sk-ant", plan.headers["x-api-key"])
        assertEquals(AnthropicUpstream.API_VERSION, plan.headers["anthropic-version"])
        assertNull((plan.body as JsonObject)["messages"]?.jsonArray?.get(0)?.jsonObject?.get("images"))
        assertEquals(4096, (plan.body as JsonObject)["max_tokens"]?.let { (it as JsonPrimitive).content.toInt() })
    }
}
