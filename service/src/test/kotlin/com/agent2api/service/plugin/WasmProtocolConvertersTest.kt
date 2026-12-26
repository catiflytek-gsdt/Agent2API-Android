package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** `protocol.convert.v1`：chat 请求 → Anthropic 请求、Anthropic SSE → chat SSE。 */
class WasmProtocolConvertersTest {

    private val sse = listOf(
        "event: message_start",
        "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}",
        "",
        "event: content_block_delta",
        "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}",
        "",
        "event: message_delta",
        "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}",
        "",
        "event: message_stop",
        "data: {\"type\":\"message_stop\"}",
        "",
        "",
    ).joinToString("\n")

    @Test
    fun requestConvertsChatBodyToAnthropicMessages() {
        val converters = WasmProtocolConverters()
        val body = buildJsonObject {
            put("model", JsonPrimitive("orig"))
            put("stream", JsonPrimitive(true))
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive("sys")) })
                    add(buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive("hi")) })
                },
            )
        }
        val params = buildJsonObject {
            put("protocol", JsonPrimitive("anthropic"))
            put("body", body)
            put("model", JsonPrimitive("claude-x"))
        }
        val out = converters.request(params) as JsonObject
        assertEquals("claude-x", out["model"]!!.jsonPrimitive.content)
        assertEquals("sys", out["system"]!!.jsonPrimitive.content)
        assertEquals(1, (out["messages"] as JsonArray).size)
        assertEquals("hi", (out["messages"] as JsonArray)[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(4096, out["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertTrue(out["stream"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun requestRejectsUnknownFieldsAndUnsupportedProtocol() {
        val converters = WasmProtocolConverters()
        val body = buildJsonObject { put("messages", buildJsonArray {}) }
        val unknown = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("anthropic"))
                    put("body", body)
                    put("model", JsonPrimitive("m"))
                    put("extra", JsonPrimitive(1))
                },
            )
        }
        assertEquals("bad_params", unknown.error.code)

        val unsupported = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("gemini"))
                    put("body", body)
                    put("model", JsonPrimitive("m"))
                },
            )
        }
        assertEquals("unsupported", unsupported.error.code)

        val badBody = assertThrows(PluginCallException::class.java) {
            converters.request(
                buildJsonObject {
                    put("protocol", JsonPrimitive("anthropic"))
                    put("body", buildJsonObject { put("messages", JsonPrimitive("oops")) })
                    put("model", JsonPrimitive("m"))
                },
            )
        }
        assertEquals("bad_params", badBody.error.code)
    }

    @Test
    fun streamConvertsAnthropicSseToChatSseWithUsageAndDone() {
        val converters = WasmProtocolConverters()
        val id = (converters.open(
            buildJsonObject { put("protocol", JsonPrimitive("anthropic")); put("model", JsonPrimitive("claude-x")) },
        ) as JsonObject)["id"]!!.jsonPrimitive.content

        val first = converters.push(pushParams(id, sse.toByteArray(), finish = false)) as JsonObject
        val second = converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject
        val text = decode(first) + decode(second)

        val dataLines = text.split("\n").filter { it.startsWith("data: ") }.map { it.removePrefix("data: ").trim() }
        assertEquals("[DONE]", dataLines.last())
        assertTrue(dataLines.any { it.contains("\"content\":\"Hello\"") })
        val usageLine = dataLines.first { it.contains("\"usage\"") }
        assertTrue(usageLine.contains("\"prompt_tokens\":10"))
        assertTrue(usageLine.contains("\"completion_tokens\":3"))
        assertTrue(usageLine.contains("\"total_tokens\":13"))
        // finish=true 后句柄释放，再推同一 id 应被拒绝。
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
    }

    @Test
    fun streamEmitsProxyErrorOnUpstreamErrorAndBadBase64() {
        val converters = WasmProtocolConverters()
        val id = (converters.open(
            buildJsonObject { put("protocol", JsonPrimitive("anthropic")); put("model", JsonPrimitive("claude-x")) },
        ) as JsonObject)["id"]!!.jsonPrimitive.content
        val errorSse = "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}\n\n"
        val first = converters.push(pushParams(id, errorSse.toByteArray(), finish = false)) as JsonObject
        val second = converters.push(pushParams(id, ByteArray(0), finish = true)) as JsonObject
        val out = decode(first) + decode(second)
        assertTrue(out.contains("proxy_error"))
        assertTrue(out.contains("[DONE]"))

        val broken = assertThrows(PluginCallException::class.java) {
            converters.push(
                buildJsonObject {
                    put("id", JsonPrimitive("missing"))
                    put("data", JsonPrimitive("!!!"))
                    put("finish", JsonPrimitive(false))
                },
            )
        }
        assertEquals("bad_params", broken.error.code)
    }

    @Test
    fun closeReleasesHandleSilently() {
        val converters = WasmProtocolConverters()
        val id = (converters.open(
            buildJsonObject { put("protocol", JsonPrimitive("anthropic")); put("model", JsonPrimitive("m")) },
        ) as JsonObject)["id"]!!.jsonPrimitive.content
        converters.close(buildJsonObject { put("id", JsonPrimitive(id)) })
        val gone = assertThrows(PluginCallException::class.java) {
            converters.push(pushParams(id, ByteArray(0), finish = true))
        }
        assertEquals("forbidden", gone.error.code)
    }

    private fun pushParams(id: String, bytes: ByteArray, finish: Boolean): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("data", JsonPrimitive(Base64.getEncoder().encodeToString(bytes)))
        put("finish", JsonPrimitive(finish))
    }

    private fun decode(obj: JsonObject): String =
        String(Base64.getDecoder().decode(obj["data"]!!.jsonPrimitive.content), Charsets.UTF_8)
}
