package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协议转换与错误协议的金标准（对照源项目 chat.rs / responses.rs / anthropic 转换逻辑）。
 *
 * 断言用「解析后结构相等」而不是原始字节，避免字段顺序带来的假失败；
 * 需要逐字节一致的地方（SSE 帧）由 gateway-http 的流式测试覆盖。
 */
class ProtocolTranslatorTest {

    private fun json(text: String) = Json.parseToJsonElement(text.trimIndent())

    private fun gatewayError(block: () -> Unit): GatewayError {
        try {
            block()
        } catch (error: GatewayError) {
            return error
        }
        throw AssertionError("预期抛出 GatewayError")
    }

    @Test
    fun validateChatBodyRejectsNonObjectAndMissingMessages() {
        val notObject = gatewayError { ProtocolTranslator.validateChatBody(JsonPrimitive("x")) }
        assertEquals(400, notObject.status)
        assertEquals("请求体必须是 JSON 对象", notObject.message)

        val missing = gatewayError {
            ProtocolTranslator.validateChatBody(json("""{"model":"gpt-test"}"""))
        }
        assertEquals(400, missing.status)
        assertEquals("缺少 messages 数组", missing.message)

        val ok = ProtocolTranslator.validateChatBody(json("""{"messages":[]}"""))
        assertTrue(ok.containsKey("messages"))
    }

    @Test
    fun modelLengthLimitIs256Characters() {
        ProtocolTranslator.checkModelLength("a".repeat(256))
        val error = gatewayError { ProtocolTranslator.checkModelLength("a".repeat(257)) }
        assertEquals(400, error.status)
        assertTrue(error.message.contains("256"))
    }

    @Test
    fun responsesToChatGolden() {
        val source = json(
            """
            {
              "model": "gpt-test",
              "instructions": "be brief",
              "input": "hi",
              "stream": true,
              "max_output_tokens": 128,
              "reasoning": {"effort": "low"},
              "text": {"format": {"type": "json_object"}}
            }
            """,
        ) as JsonObject

        val chat = ProtocolTranslator.responsesToChat(source)

        val expected = json(
            """
            {
              "messages": [
                {"role": "system", "content": "be brief"},
                {"role": "user", "content": "hi"}
              ],
              "model": "gpt-test",
              "stream": true,
              "max_tokens": 128,
              "reasoning_effort": "low",
              "response_format": {"type": "json_object"}
            }
            """,
        )
        assertEquals(expected, chat)
    }

    @Test
    fun responsesToChatRejectsUnconvertibleInput() {
        val error = gatewayError {
            ProtocolTranslator.responsesToChat(json("""{"model":"gpt-test","input":[]}""") as JsonObject)
        }
        assertEquals(400, error.status)
        assertEquals("input 必须能转换成对话消息", error.message)
    }

    @Test
    fun anthropicToChatGolden() {
        val source = json(
            """
            {
              "model": "gpt-test",
              "system": [{"type": "text", "text": "你是助手"}, {"type": "text", "text": "保持简短"}],
              "messages": [
                {"role": "user", "content": [{"type": "text", "text": "你好"}]}
              ],
              "max_tokens": 64,
              "temperature": 0.2,
              "stop_sequences": ["END"],
              "metadata": {"user_id": "u-1"}
            }
            """,
        ) as JsonObject

        val chat = ProtocolTranslator.anthropicToChat(source)

        val expected = json(
            """
            {
              "messages": [
                {"role": "system", "content": "你是助手\n保持简短"},
                {"role": "user", "content": "你好"}
              ],
              "model": "gpt-test",
              "max_tokens": 64,
              "temperature": 0.2,
              "stop": ["END"],
              "user": "u-1"
            }
            """,
        )
        assertEquals(expected, chat)
    }

    @Test
    fun anthropicToolUseAndResultBecomeChatToolCalls() {
        val source = json(
            """
            {
              "model": "gpt-test",
              "messages": [
                {"role": "user", "content": "查一下天气"},
                {"role": "assistant", "content": [
                  {"type": "text", "text": "我调用工具"},
                  {"type": "tool_use", "id": "toolu_1", "name": "get_weather", "input": {"city": "上海"}}
                ]},
                {"role": "user", "content": [
                  {"type": "tool_result", "tool_use_id": "toolu_1", "content": "晴 25℃"}
                ]}
              ],
              "max_tokens": 32
            }
            """,
        ) as JsonObject

        val chat = ProtocolTranslator.anthropicToChat(source)
        val messages = chat.arr("messages")!!

        assertEquals(3, messages.size)

        val assistant = messages[1] as JsonObject
        assertEquals("assistant", assistant.str("role"))
        assertEquals("我调用工具", assistant.str("content"))
        val call = assistant.arr("tool_calls")!![0] as JsonObject
        assertEquals("toolu_1", call.str("id"))
        assertEquals("get_weather", call.obj("function")!!.str("name"))
        assertEquals("""{"city":"上海"}""", call.obj("function")!!.str("arguments"))

        val toolMessage = messages[2] as JsonObject
        assertEquals("tool", toolMessage.str("role"))
        assertEquals("toolu_1", toolMessage.str("tool_call_id"))
        assertEquals("晴 25℃", toolMessage.str("content"))
    }

    @Test
    fun countTokensResponseUsesEstimatorPerProtocol() {
        val chatBody = json(
            """{"model":"gpt-test","messages":[{"role":"user","content":"hi"}]}""",
        ) as JsonObject
        val chatCount = ProtocolTranslator.countTokensResponse(chatBody, ClientProtocol.CHAT)
        assertEquals(ProtocolTranslator.estimateInputTokens(chatBody), chatCount.int("input_tokens"))
        assertEquals(true, chatCount.bool("estimated"))

        val anthropicBody = json(
            """{"model":"gpt-test","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}""",
        ) as JsonObject
        val anthropicChat = ProtocolTranslator.anthropicToChat(anthropicBody)
        val anthropicCount = ProtocolTranslator.countTokensResponse(anthropicBody, ClientProtocol.ANTHROPIC)
        assertEquals(ProtocolTranslator.estimateInputTokens(anthropicChat), anthropicCount.int("input_tokens"))

        // 估算只会随内容变多而变大（同结构下加长 content）。
        val longer = ProtocolTranslator.estimateInputTokens(
            json("""{"model":"gpt-test","messages":[{"role":"user","content":"hi hi hi hi hi"}]}""") as JsonObject,
        )
        assertTrue(longer > ProtocolTranslator.estimateInputTokens(chatBody))
    }

    @Test
    fun errorPayloadShapesFollowClientProtocol() {
        val error = GatewayError.badRequest("坏请求")

        val chat = ClientProtocol.CHAT.errorPayload(error, nowMs = 1_000_000L)
        assertEquals(
            json("""{"error":{"message":"坏请求","type":"invalid_request_error"}}"""),
            chat,
        )

        val anthropic = ClientProtocol.ANTHROPIC.errorPayload(error, nowMs = 1_000_000L)
        assertEquals(
            json("""{"type":"error","error":{"type":"invalid_request_error","message":"坏请求"}}"""),
            anthropic,
        )
    }

    @Test
    fun quotaErrorCarriesResetInfo() {
        val quota = GatewayError(status = 429, message = "额度用尽", retryAfterSeconds = 60)
        val payload = quota.payload(nowMs = 1_000_000L).obj("error")!!
        assertEquals("rate_limit_exceeded", payload.str("type"))
        assertEquals(1_060_000L, payload.long("reset_at"))
        assertTrue(payload.str("reset_at_text")!!.contains("UTC"))
        assertEquals("60", quota.retryAfterHeader())

        val zero = GatewayError(status = 429, message = "x", retryAfterSeconds = 0)
        assertNull(zero.retryAfterHeader())
        assertNull(zero.effectiveResetAt(1_000_000L))
    }

    @Test
    fun anthropicErrorTypeMapping() {
        assertEquals("rate_limit_error", anthropicErrorType(GatewayError(429, "x")))
        assertEquals("authentication_error", anthropicErrorType(GatewayError(401, "x")))
        assertEquals("permission_error", anthropicErrorType(GatewayError(403, "x")))
        assertEquals("not_found_error", anthropicErrorType(GatewayError(404, "x")))
        assertEquals("invalid_request_error", anthropicErrorType(GatewayError(400, "x")))
        assertEquals("overloaded_error", anthropicErrorType(GatewayError(503, "x")))
        assertEquals("api_error", anthropicErrorType(GatewayError(502, "x")))
    }
}
