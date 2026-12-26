package com.agent2api.core

import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini 协议转换：错误映射、模型视图、入站请求翻译、出站响应还原。 */
class GeminiProtocolTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun mapsHttpStatusToRpcStatus() {
        assertEquals("INVALID_ARGUMENT", GeminiProtocol.errorStatus(400))
        assertEquals("UNAUTHENTICATED", GeminiProtocol.errorStatus(401))
        assertEquals("PERMISSION_DENIED", GeminiProtocol.errorStatus(403))
        assertEquals("NOT_FOUND", GeminiProtocol.errorStatus(404))
        assertEquals("INVALID_ARGUMENT", GeminiProtocol.errorStatus(413))
        assertEquals("RESOURCE_EXHAUSTED", GeminiProtocol.errorStatus(429))
        assertEquals("INTERNAL", GeminiProtocol.errorStatus(500))
        assertEquals("UNAVAILABLE", GeminiProtocol.errorStatus(503))
        assertEquals("DEADLINE_EXCEEDED", GeminiProtocol.errorStatus(504))
        assertEquals("INVALID_ARGUMENT", GeminiProtocol.errorStatus(418))
    }

    @Test
    fun errorBodyCarriesCodeMessageAndStatus() {
        val body = GeminiProtocol.errorBody(404, "模型不存在")
        val error = body["error"]!!.jsonObject
        assertEquals(404, error["code"]!!.jsonPrimitive.int)
        assertEquals("模型不存在", error["message"]!!.jsonPrimitive.content)
        assertEquals("NOT_FOUND", error["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun stripsOnlyLeadingModelsPrefix() {
        assertEquals("gemini-2.5-pro", GeminiProtocol.stripModelsPrefix("models/gemini-2.5-pro"))
        assertEquals("gemini-2.5-pro", GeminiProtocol.stripModelsPrefix("gemini-2.5-pro"))
        assertEquals("a/models/x", GeminiProtocol.stripModelsPrefix("a/models/x"))
    }

    @Test
    fun modelViewPrefixesNameAndLimitsMethods() {
        val view = GeminiProtocol.modelView(json("""{"id":"gpt-test","owned_by":"openai"}"""))
        assertEquals("models/gpt-test", view["name"]!!.jsonPrimitive.content)
        assertEquals("gpt-test", view["baseModelId"]!!.jsonPrimitive.content)
        val methods = view["supportedGenerationMethods"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(methods.contains("generateContent"))
        assertTrue(methods.contains("countTokens"))
        assertTrue(methods.contains("streamGenerateContent"))
        assertEquals(1048576, view["inputTokenLimit"]!!.jsonPrimitive.int)
        assertEquals(65536, view["outputTokenLimit"]!!.jsonPrimitive.int)
    }

    @Test
    fun translatesContentsToolsAndGenerationConfig() {
        val request = json(
            """
            {
              "systemInstruction": {"parts": [{"text": "你是助手"}, {"text": "请简洁"}]},
              "contents": [
                {"role": "user", "parts": [{"text": "你好"}]},
                {"role": "model", "parts": [{"functionCall": {"name": "search", "args": {"q": "a2a"}}}]},
                {"role": "user", "parts": [{"functionResponse": {"name": "search", "response": {"ok": true}}}]}
              ],
              "tools": [{"functionDeclarations": [{"name": "search", "description": "搜一下", "parameters": {"type": "object"}}]}],
              "toolConfig": {"functionCallingConfig": {"mode": "ANY", "allowedFunctionNames": ["search"]}},
              "generationConfig": {"temperature": 0.2, "maxOutputTokens": 64, "stopSequences": ["END"]}
            }
            """.trimIndent(),
        )

        val chat = GeminiProtocol.chatFromGemini(request, "gpt-test")
        val messages = chat["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(4, messages.size)
        assertEquals("system", messages[0]["role"]!!.jsonPrimitive.content)
        assertEquals("你是助手\n\n请简洁", messages[0]["content"]!!.jsonPrimitive.content)
        assertEquals("user", messages[1]["role"]!!.jsonPrimitive.content)
        assertEquals("你好", messages[1]["content"]!!.jsonPrimitive.content)
        assertEquals("assistant", messages[2]["role"]!!.jsonPrimitive.content)
        val assistantCall = messages[2]["tool_calls"]!!.jsonArray.single().jsonObject
        assertEquals("search", assistantCall["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val callId = assistantCall["id"]!!.jsonPrimitive.content
        assertEquals("tool", messages[3]["role"]!!.jsonPrimitive.content)
        assertEquals(callId, messages[3]["tool_call_id"]!!.jsonPrimitive.content)
        assertEquals("{\"ok\":true}", messages[3]["content"]!!.jsonPrimitive.content)

        val tool = chat["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", tool["type"]!!.jsonPrimitive.content)
        assertEquals("search", tool["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val choice = chat["tool_choice"]!!.jsonObject
        assertEquals("function", choice["type"]!!.jsonPrimitive.content)
        assertEquals("search", choice["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(0.2, chat["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(64, chat["max_tokens"]!!.jsonPrimitive.int)
        assertEquals("END", chat["stop"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("gpt-test", chat["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun mapsInlineImageAndTextParts() {
        val request = json(
            """
            {
              "contents": [
                {"role": "user", "parts": [
                  {"text": "图里是什么"},
                  {"inlineData": {"mimeType": "image/png", "data": "QUJD"}},
                  {"fileData": {"mimeType": "text/plain", "fileUri": "gs://x/y.txt"}}
                ]}
              ]
            }
            """.trimIndent(),
        )

        val messages = GeminiProtocol.chatFromGemini(request, "gpt-test")["messages"]!!.jsonArray.map { it.jsonObject }
        val parts = messages.single()["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals("图里是什么", parts[0]["text"]!!.jsonPrimitive.content)
        assertEquals("image_url", parts[1]["type"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,QUJD", parts[1]["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("[file: gs://x/y.txt]", parts[2]["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiJsonMimeTypeMapsToResponseFormat() {
        val request = json("""{"contents":[{"role":"user","parts":[{"text":"{}"}]}],"generationConfig":{"responseMimeType":"application/json"}}""")
        val chat = GeminiProtocol.chatFromGemini(request, "gpt-test")
        assertEquals("json_object", chat["response_format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun responseToGeminiCarriesThoughtPartsAndUsage() {
        val response = ProviderResponse(
            content = "你好",
            reasoning = "先想想",
            toolCalls = listOf(ToolCall(id = "call_1", name = "search", arguments = """{"q":"a"}""")),
            finishReason = "length",
            usage = ProviderUsage(promptTokens = 11, completionTokens = 5),
        )

        val body = GeminiProtocol.fromResponse(response, "gpt-test", "resp_abc")
        val candidate = body["candidates"]!!.jsonArray.single().jsonObject
        assertEquals("model", candidate["content"]!!.jsonObject["role"]!!.jsonPrimitive.content)
        val parts = candidate["content"]!!.jsonObject["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals("先想想", parts[0]["text"]!!.jsonPrimitive.content)
        assertEquals(true, parts[0]["thought"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("你好", parts[1]["text"]!!.jsonPrimitive.content)
        assertEquals("search", parts[2]["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("MAX_TOKENS", candidate["finishReason"]!!.jsonPrimitive.content)
        val usage = body["usageMetadata"]!!.jsonObject
        assertEquals(11, usage["promptTokenCount"]!!.jsonPrimitive.int)
        assertEquals(5, usage["candidatesTokenCount"]!!.jsonPrimitive.int)
        assertEquals(16, usage["totalTokenCount"]!!.jsonPrimitive.int)
        assertEquals("resp_abc", body["responseId"]!!.jsonPrimitive.content)
        assertEquals("gpt-test", body["modelVersion"]!!.jsonPrimitive.content)
    }

    @Test
    fun responseWithoutPartsStillEmitsEmptyTextPart() {
        val body = GeminiProtocol.fromResponse(ProviderResponse(content = null), "gpt-test", "resp_x")
        val parts = body["candidates"]!!.jsonArray.single().jsonObject["content"]!!.jsonObject["parts"]!!.jsonArray
        assertEquals(1, parts.size)
        assertEquals("", parts.single().jsonObject["text"]!!.jsonPrimitive.content)
    }
}
