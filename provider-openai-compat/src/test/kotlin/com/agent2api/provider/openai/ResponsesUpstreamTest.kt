package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.provider.ProviderChunk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesUpstreamTest {

    private fun json(text: String): JsonObject = GatewayJson.parseToJsonElement(text).jsonObject

    @Test
    fun `endpoint appends responses and keeps version suffix`() {
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint("https://api.openai.com/v1/"))
        assertEquals("https://gateway.example/responses", ResponsesUpstream.endpoint("https://gateway.example/responses"))
        assertEquals("https://api.openai.com/v1/responses", ResponsesUpstream.endpoint(null))
    }

    @Test
    fun `requestBody translates messages instructions and parameters`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"gpt-5","stream":true,"max_tokens":1024,"temperature":0.3,
                 "messages":[
                   {"role":"system","content":"你是助手"},
                   {"role":"user","content":[{"type":"text","text":"你好"}]}
                 ]}
                """.trimIndent(),
            ),
        )
        assertEquals("gpt-5", body["model"]?.toString()?.trim('"'))
        assertEquals("你是助手", body["instructions"]?.toString()?.trim('"'))
        assertEquals(true, body["stream"]?.toString()?.toBoolean())
        assertEquals(1024, body["max_output_tokens"]?.toString()?.toInt())
        val input = body["input"]!!.jsonArray
        assertEquals(1, input.size)
        val message = input[0].jsonObject
        assertEquals("user", message["role"]?.toString()?.trim('"'))
        val part = message["content"]!!.jsonArray[0].jsonObject
        assertEquals("input_text", part["type"]?.toString()?.trim('"'))
        assertEquals("你好", part["text"]?.toString()?.trim('"'))
        assertNull(body["max_tokens"])
    }

    @Test
    fun `requestBody flattens chat tools and tool history`() {
        val body = ResponsesUpstream.requestBody(
            json(
                """
                {"model":"gpt-5","messages":[
                   {"role":"user","content":"查天气"},
                   {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                      "function":{"name":"weather","arguments":"{\"city\":\"上海\"}"}}]},
                   {"role":"tool","tool_call_id":"call_1","content":"晴 26 度"}
                 ],
                 "tools":[{"type":"function","function":{"name":"weather","description":"查天气",
                   "parameters":{"type":"object","properties":{}}}}]}
                """.trimIndent(),
            ),
        )
        val tools = body["tools"]!!.jsonArray
        assertEquals(1, tools.size)
        val tool = tools[0].jsonObject
        assertEquals("function", tool["type"]?.toString()?.trim('"'))
        assertEquals("weather", tool["name"]?.toString()?.trim('"'))
        assertTrue(tool.containsKey("parameters"))
        val input = body["input"]!!.jsonArray
        assertEquals(3, input.size)
        assertEquals("function_call", input[1].jsonObject["type"]?.toString()?.trim('"'))
        assertEquals("call_1", input[1].jsonObject["call_id"]?.toString()?.trim('"'))
        assertEquals("function_call_output", input[2].jsonObject["type"]?.toString()?.trim('"'))
        assertEquals("晴 26 度", input[2].jsonObject["output"]?.toString()?.trim('"'))
    }

    @Test
    fun `parseResponse collects text reasoning tools and usage`() {
        val parsed = ResponsesUpstream.parseResponse(
            """
            {"id":"resp_1","status":"completed",
             "output":[
               {"type":"reasoning","summary":[{"type":"summary_text","text":"先想一下"}]},
               {"type":"message","role":"assistant","content":[{"type":"output_text","text":"你好"}]},
               {"type":"function_call","call_id":"call_9","name":"weather","arguments":"{\"city\":\"北京\"}"}
             ],
             "usage":{"input_tokens":12,"output_tokens":34,"total_tokens":46}}
            """.trimIndent(),
        )
        assertEquals("你好", parsed.content)
        assertEquals("先想一下", parsed.reasoning)
        assertEquals(1, parsed.toolCalls.size)
        assertEquals("call_9", parsed.toolCalls[0].id)
        assertEquals("weather", parsed.toolCalls[0].name)
        assertEquals("tool_calls", parsed.finishReason)
        assertEquals(12, parsed.usage!!.promptTokens)
        assertEquals(46, parsed.usage!!.totalTokens)
    }

    @Test
    fun `parseResponse maps incomplete to length`() {
        val parsed = ResponsesUpstream.parseResponse(
            """{"status":"incomplete","output":[{"type":"message","content":[{"type":"output_text","text":"半句"}]}]}""",
        )
        assertEquals("length", parsed.finishReason)
        assertEquals("半句", parsed.content)
        assertNull(parsed.usage)
    }

    @Test
    fun `stream decoder emits text tool deltas and finish`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = mutableListOf<ProviderChunk>()
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"你"}""")
        chunks += decoder.decode("response.output_text.delta", """{"type":"response.output_text.delta","delta":"好"}""")
        chunks += decoder.decode(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_2","name":"weather"}}""",
        )
        chunks += decoder.decode(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"city\":"}""",
        )
        chunks += decoder.decode(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":5,"output_tokens":7,"total_tokens":12}}}""",
        )
        val texts = chunks.filterIsInstance<ProviderChunk.Text>().map { it.text }
        assertEquals(listOf("你", "好"), texts)
        val tool = chunks.filterIsInstance<ProviderChunk.ToolCallDelta>()
        assertEquals("call_2", tool[0].id)
        assertEquals("weather", tool[0].name)
        assertEquals(0, tool[0].index)
        assertEquals("{\"city\":", tool[1].argumentsDelta)
        assertEquals(0, tool[1].index)
        val usage = chunks.filterIsInstance<ProviderChunk.Usage>().single()
        assertEquals(12, usage.totalTokens)
        assertEquals("stop", chunks.filterIsInstance<ProviderChunk.Finish>().single().reason)
    }

    @Test
    fun `stream decoder reads event type from payload when event line missing`() {
        val decoder = ResponsesUpstream.StreamDecoder()
        val chunks = decoder.decode(null, """{"type":"response.reasoning_text.delta","delta":"想"}""")
        assertEquals("想", chunks.filterIsInstance<ProviderChunk.Reasoning>().single().text)
        assertTrue(decoder.decode(null, "").isEmpty())
    }
}
