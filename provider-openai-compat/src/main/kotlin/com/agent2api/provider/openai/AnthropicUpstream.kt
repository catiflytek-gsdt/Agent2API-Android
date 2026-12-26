package com.agent2api.provider.openai

import com.agent2api.core.GatewayJson
import com.agent2api.core.UsageFields
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 上游协议 `anthropic`：把 OpenAI Chat 请求体翻译成 `/v1/messages` 请求，
 * 再把 Anthropic 的 JSON / SSE 响应翻译回中立的 [ProviderResponse] / [ProviderChunk]。
 *
 * 覆盖文本、thinking、tool_use、用量与 stop_reason；图片等多模态内容当前只保留文本部分。
 */
object AnthropicUpstream {

    const val PROTOCOL = "anthropic"
    const val API_VERSION = "2023-06-01"
    private const val DEFAULT_MAX_TOKENS = 4096

    fun endpoint(baseUrl: String?): String {
        val base = (baseUrl?.takeIf { it.isNotBlank() } ?: "https://api.anthropic.com").trim().trimEnd('/')
        val root = if (base.endsWith("/v1")) base.dropLast(3) else base
        return "$root/v1/messages"
    }

    fun requestBody(chatBody: JsonObject): JsonObject {
        val system = StringBuilder()
        val messages = ArrayList<JsonElement>()
        (chatBody["messages"] as? JsonArray)?.forEach { item ->
            val obj = item as? JsonObject ?: return@forEach
            val role = obj.field("role") ?: return@forEach
            val text = textOf(obj["content"])
            when (role) {
                "system", "developer" -> {
                    if (system.isNotEmpty()) system.append("\n\n")
                    system.append(text)
                }
                "user", "assistant" -> messages += buildJsonObject {
                    put("role", JsonPrimitive(role!!))
                    put("content", JsonPrimitive(text))
                }
            }
        }
        return buildJsonObject {
            put("model", chatBody["model"] ?: JsonPrimitive(""))
            if (system.isNotEmpty()) put("system", JsonPrimitive(system.toString()))
            put("messages", JsonArray(messages))
            put(
                "max_tokens",
                chatBody["max_tokens"] ?: chatBody["max_completion_tokens"] ?: JsonPrimitive(DEFAULT_MAX_TOKENS),
            )
            chatBody["temperature"]?.let { put("temperature", it) }
            chatBody["top_p"]?.let { put("top_p", it) }
            chatBody["stop"]?.let { stop ->
                put("stop_sequences", if (stop is JsonPrimitive && stop.isString) JsonArray(listOf(stop)) else stop)
            }
            put("stream", chatBody["stream"] ?: JsonPrimitive(false))
        }
    }

    fun parseResponse(text: String): ProviderResponse {
        val root = parseObject(text)
        if (root.field("type") == "error") throw UpstreamException(400, text, emptyMap(), null)
        val blocks = root["content"] as? JsonArray ?: JsonArray(emptyList())
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = ArrayList<ToolCall>()
        blocks.forEach { item ->
            val block = item as? JsonObject ?: return@forEach
            when (block.field("type")) {
                "text" -> content.append(block.field("text").orEmpty())
                "thinking" -> reasoning.append(block.field("thinking").orEmpty())
                "tool_use" -> toolCalls += ToolCall(
                    id = block.field("id").orEmpty(),
                    name = block.field("name").orEmpty(),
                    arguments = (block["input"] ?: JsonObject(emptyMap())).toString(),
                    index = toolCalls.size,
                )
            }
        }
        val usage = (root["usage"] as? JsonObject)?.let { u ->
            val input = u["input_tokens"]?.jsonInt()
            val output = u["output_tokens"]?.jsonInt()
            ProviderUsage(
                promptTokens = input ?: 0,
                completionTokens = output ?: 0,
                totalTokens = (input ?: 0) + (output ?: 0),
                cacheReadTokens = UsageFields.cacheRead(u),
                cacheCreationTokens = UsageFields.cacheCreation(u),
            )
        }
        return ProviderResponse(
            content = content.toString().ifEmpty { null },
            reasoning = reasoning.toString().ifEmpty { null },
            toolCalls = toolCalls,
            finishReason = finishReason(root.field("stop_reason")),
            usage = usage,
        )
    }

    fun finishReason(stopReason: String?): String? = when (stopReason) {
        null -> null
        "end_turn", "stop_sequence" -> "stop"
        "max_tokens" -> "length"
        "tool_use" -> "tool_calls"
        "refusal" -> "content_filter"
        else -> stopReason
    }

    private fun parseObject(text: String): JsonObject =
        runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, text, emptyMap(), null)

    /** 把 content 字段（字符串或 content blocks）压平成纯文本。 */
    fun textOf(content: JsonElement?): String = when (content) {
        null -> ""
        is JsonPrimitive -> content.contentOrNull ?: content.toString()
        is JsonArray -> content.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if (obj.field("type") == "text") obj.field("text") ?: "" else null
        }.joinToString("\n")
        else -> ""
    }

    /** 逐帧解码 Anthropic SSE；`event` 可空（兼容只发 data 的上游）。 */
    class StreamDecoder {
        private var inputTokens: Int = 0
        private var outputTokens: Int = 0
        private var cacheReadTokens: Int = 0
        private var cacheCreationTokens: Int = 0
        private var finished = false
        private var stopReason: String? = null

        private fun absorbCache(usage: JsonObject?) {
            if (usage == null) return
            UsageFields.cacheRead(usage).takeIf { it > 0 }?.let { cacheReadTokens = it }
            UsageFields.cacheCreation(usage).takeIf { it > 0 }?.let { cacheCreationTokens = it }
        }

        fun decode(event: String?, data: String): List<ProviderChunk> {
            val root = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: return emptyList()
            val type = root.field("type") ?: event
            return when (type) {
                "message_start" -> {
                    val usage = ((root["message"] as? JsonObject)?.get("usage") as? JsonObject)
                    inputTokens = usage?.get("input_tokens")?.jsonInt() ?: inputTokens
                    absorbCache(usage)
                    emptyList()
                }
                "content_block_start" -> {
                    val block = root["content_block"] as? JsonObject
                    if (block?.field("type") == "tool_use") {
                        listOf(
                            ProviderChunk.ToolCallDelta(
                                index = root["index"]?.jsonInt() ?: 0,
                                id = block.field("id"),
                                name = block.field("name"),
                                argumentsDelta = null,
                            ),
                        )
                    } else {
                        emptyList()
                    }
                }
                "content_block_delta" -> {
                    val delta = root["delta"] as? JsonObject ?: return emptyList()
                    when (delta.field("type")) {
                        "text_delta" -> listOf(ProviderChunk.Text(delta.field("text").orEmpty()))
                        "thinking_delta" -> listOf(ProviderChunk.Reasoning(delta.field("thinking").orEmpty()))
                        "input_json_delta" -> listOf(
                            ProviderChunk.ToolCallDelta(
                                index = root["index"]?.jsonInt() ?: 0,
                                id = null,
                                name = null,
                                argumentsDelta = delta.field("partial_json"),
                            ),
                        )
                        else -> emptyList()
                    }
                }
                "message_delta" -> {
                    val usage = root["usage"] as? JsonObject
                    usage?.get("output_tokens")?.jsonInt()?.let { outputTokens = it }
                    absorbCache(usage)
                    (root["delta"] as? JsonObject)?.field("stop_reason")?.let { stopReason = it }
                    emptyList()
                }
                "message_stop" -> {
                    finished = true
                    listOf(
                        ProviderChunk.Usage(
                            promptTokens = inputTokens,
                            completionTokens = outputTokens,
                            totalTokens = inputTokens + outputTokens,
                            cacheReadTokens = cacheReadTokens.takeIf { it > 0 },
                            cacheCreationTokens = cacheCreationTokens.takeIf { it > 0 },
                        ),
                        ProviderChunk.Finish(finishReason(stopReason) ?: "stop"),
                    )
                }
                "error" -> throw UpstreamException(400, data, emptyMap(), null)
                else -> emptyList()
            }
        }

        /** 流结束仍没收到 message_stop 时补一个收尾（用量可能有值）。 */
        fun closing(): List<ProviderChunk> = if (finished) {
            emptyList()
        } else {
            finished = true
            listOf(
                ProviderChunk.Usage(
                    inputTokens,
                    outputTokens,
                    inputTokens + outputTokens,
                    cacheReadTokens = cacheReadTokens.takeIf { it > 0 },
                    cacheCreationTokens = cacheCreationTokens.takeIf { it > 0 },
                ),
                ProviderChunk.Finish("stop"),
            )
        }
    }
}

private fun JsonElement.jsonInt(): Int? = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

/** 读取字符串字段（非字符串/缺省都返回 null）。 */
internal fun JsonObject.field(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
