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
import kotlinx.serialization.json.put

/**
 * OpenAI Responses API（`/v1/responses`）上游适配。
 *
 * 门面侧的请求体仍是 chat-completions 形状；这里把它翻译成 Responses 请求体，
 * 并把非流式 JSON / SSE 事件还原成统一的 [ProviderChunk] / [ProviderResponse]。
 */
object ResponsesUpstream {

    const val PROTOCOL = "responses"

    private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

    /** Responses 端点：`https://api.openai.com/v1` → `…/v1/responses`。 */
    fun endpoint(baseUrl: String?): String {
        val base = (baseUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL).trimEnd('/')
        return if (base.endsWith("/responses")) base else "$base/responses"
    }

    /** 把 chat-completions 请求体翻译成 Responses 请求体（保留 model / stream / 生成参数 / 工具）。 */
    fun requestBody(chatBody: JsonObject): JsonObject {
        val messages = chatBody["messages"] as? JsonArray ?: JsonArray(emptyList())
        val instructions = mutableListOf<String>()
        val input = mutableListOf<JsonElement>()
        for (message in messages) {
            val obj = message as? JsonObject ?: continue
            when (obj.field("role")) {
                "system", "developer" -> textOf(obj["content"])?.takeIf { it.isNotEmpty() }?.let { instructions += it }
                "user", "assistant" -> {
                    val role = obj.field("role")!!
                    val parts = inputParts(obj["content"], assistant = role == "assistant")
                    if (parts.isNotEmpty()) {
                        input += buildJsonObject {
                            put("type", "message")
                            put("role", role)
                            put("content", JsonArray(parts))
                        }
                    }
                    if (role == "assistant") {
                        (obj["tool_calls"] as? JsonArray)?.forEach { call ->
                            val callObj = call as? JsonObject ?: return@forEach
                            val fn = callObj["function"] as? JsonObject ?: return@forEach
                            input += buildJsonObject {
                                put("type", "function_call")
                                put("call_id", callObj.field("id") ?: "")
                                put("name", fn.field("name") ?: "")
                                put("arguments", fn.field("arguments") ?: "{}")
                            }
                        }
                    }
                }
                "tool" -> input += buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", obj.field("tool_call_id") ?: "")
                    put("output", textOf(obj["content"]) ?: "")
                }
            }
        }
        return buildJsonObject {
            chatBody.field("model")?.let { put("model", it) }
            put("input", JsonArray(input))
            if (instructions.isNotEmpty()) put("instructions", instructions.joinToString("\n"))
            chatBody["stream"]?.let { put("stream", it) }
            (chatBody.field("max_tokens") ?: chatBody.field("max_completion_tokens"))
                ?.toIntOrNull()?.let { put("max_output_tokens", it) }
            chatBody["temperature"]?.let { put("temperature", it) }
            chatBody["top_p"]?.let { put("top_p", it) }
            chatBody["parallel_tool_calls"]?.let { put("parallel_tool_calls", it) }
            toolsOf(chatBody["tools"])?.let { put("tools", it) }
            chatBody["tool_choice"]?.let { put("tool_choice", it) }
        }
    }

    /** chat 的 `tools`（`{"type":"function","function":{…}}`）→ Responses 的扁平工具定义。 */
    private fun toolsOf(tools: JsonElement?): JsonArray? {
        val array = tools as? JsonArray ?: return null
        val mapped = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val fn = obj["function"] as? JsonObject ?: return@mapNotNull obj
            buildJsonObject {
                put("type", "function")
                put("name", fn.field("name") ?: "")
                fn.field("description")?.let { put("description", it) }
                fn["parameters"]?.let { put("parameters", it) }
                fn["strict"]?.let { put("strict", it) }
            }
        }
        return if (mapped.isEmpty()) null else JsonArray(mapped)
    }

    private fun inputParts(content: JsonElement?, assistant: Boolean): List<JsonElement> {
        val textType = if (assistant) "output_text" else "input_text"
        return when (content) {
            null -> emptyList()
            is JsonPrimitive -> content.contentOrNull?.takeIf { it.isNotEmpty() }
                ?.let { listOf(buildJsonObject { put("type", textType); put("text", it) }) }
                ?: emptyList()
            is JsonArray -> content.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                when (obj.field("type")) {
                    "text", "input_text", "output_text" ->
                        obj.field("text")?.takeIf { it.isNotEmpty() }
                            ?.let { buildJsonObject { put("type", textType); put("text", it) } }
                    "image_url" -> {
                        val url = (obj["image_url"] as? JsonObject)?.field("url")
                            ?: (obj["image_url"] as? JsonPrimitive)?.contentOrNull
                        url?.let { buildJsonObject { put("type", "input_image"); put("image_url", it) } }
                    }
                    else -> null
                }
            }
            else -> emptyList()
        }
    }

    /** 非流式响应 → 统一响应体。 */
    fun parseResponse(text: String): ProviderResponse {
        val root = runCatching { GatewayJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw UpstreamException(502, text, emptyMap(), null)
        if (root["error"] != null) throw UpstreamException(400, text, emptyMap(), null)
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        val output = root["output"] as? JsonArray ?: JsonArray(emptyList())
        for ((index, item) in output.withIndex()) {
            val obj = item as? JsonObject ?: continue
            when (obj.field("type")) {
                "message" -> (obj["content"] as? JsonArray)?.forEach { part ->
                    val partObj = part as? JsonObject ?: return@forEach
                    if (partObj.field("type") == "output_text") content.append(partObj.field("text") ?: "")
                }
                "reasoning" -> (obj["summary"] as? JsonArray)?.forEach { part ->
                    val partObj = part as? JsonObject ?: return@forEach
                    if (partObj.field("type") == "summary_text") reasoning.append(partObj.field("text") ?: "")
                }
                "function_call" -> toolCalls += ToolCall(
                    id = obj.field("call_id") ?: "",
                    name = obj.field("name") ?: "",
                    arguments = obj.field("arguments") ?: "{}",
                    index = index,
                )
            }
        }
        val finish = when {
            toolCalls.isNotEmpty() -> "tool_calls"
            root.field("status") == "incomplete" -> "length"
            else -> "stop"
        }
        return ProviderResponse(
            content = content.toString().ifEmpty { null },
            reasoning = reasoning.toString().ifEmpty { null },
            toolCalls = toolCalls,
            finishReason = finish,
            usage = usageOf(root["usage"]),
        )
    }

    private fun usageOf(element: JsonElement?): ProviderUsage? {
        val obj = element as? JsonObject ?: return null
        val prompt = obj.field("input_tokens")?.toIntOrNull() ?: 0
        val completion = obj.field("output_tokens")?.toIntOrNull() ?: 0
        if (prompt == 0 && completion == 0) return null
        return ProviderUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = obj.field("total_tokens")?.toIntOrNull() ?: (prompt + completion),
            cacheReadTokens = UsageFields.cacheRead(obj),
            cacheCreationTokens = UsageFields.cacheCreation(obj),
        )
    }

    /** content 字段（字符串或 parts 数组）压平成纯文本。 */
    private fun textOf(element: JsonElement?): String? = when (element) {
        null -> null
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.mapNotNull { (it as? JsonObject)?.field("text") }
            .joinToString("").ifEmpty { null }
        else -> null
    }

    /** 逐帧解码 Responses SSE 事件（`event:` 可空，仅 `data:` 也能识别）。 */
    class StreamDecoder {
        private var finished = false
        private val slots = mutableMapOf<Int, Int>()
        private var nextSlot = 0

        private fun slotOf(outputIndex: Int): Int = slots.getOrPut(outputIndex) { nextSlot++ }

        fun decode(event: String?, data: String): List<ProviderChunk> {
            if (data.isBlank()) return emptyList()
            val root = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: return emptyList()
            val type = event?.takeIf { it.isNotBlank() } ?: root.field("type") ?: return emptyList()
            val outputIndex = root.field("output_index")?.toIntOrNull()
            return when (type) {
                "response.output_text.delta" ->
                    root.field("delta")?.takeIf { it.isNotEmpty() }
                        ?.let { listOf(ProviderChunk.Text(it)) } ?: emptyList()
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    root.field("delta")?.takeIf { it.isNotEmpty() }
                        ?.let { listOf(ProviderChunk.Reasoning(it)) } ?: emptyList()
                "response.output_item.added" -> {
                    val item = root["item"] as? JsonObject ?: return emptyList()
                    if (item.field("type") != "function_call") return emptyList()
                    val slot = slotOf(outputIndex ?: nextSlot)
                    listOf(
                        ProviderChunk.ToolCallDelta(
                            index = slot,
                            id = item.field("call_id") ?: "",
                            name = item.field("name") ?: "",
                            argumentsDelta = "",
                        ),
                    )
                }
                "response.function_call_arguments.delta" ->
                    root.field("delta")?.takeIf { it.isNotEmpty() }?.let {
                        listOf(
                            ProviderChunk.ToolCallDelta(
                                index = slotOf(outputIndex ?: 0),
                                id = null,
                                name = null,
                                argumentsDelta = it,
                            ),
                        )
                    } ?: emptyList()
                "response.completed", "response.incomplete" -> {
                    val response = root["response"] as? JsonObject ?: root
                    val chunks = mutableListOf<ProviderChunk>()
                    usageOf(response["usage"])?.let {
                        chunks += it.asChunk()
                    }
                    chunks += ProviderChunk.Finish(
                        if (response.field("status") == "incomplete") "length" else "stop",
                    )
                    finished = true
                    chunks
                }
                "response.failed" -> {
                    finished = true
                    val message = ((root["response"] as? JsonObject)?.get("error") as? JsonObject)
                        ?.field("message")
                    throw UpstreamException(502, message ?: "上游 Responses 流失败", emptyMap(), null)
                }
                "error" -> throw UpstreamException(400, root.field("message") ?: "上游返回错误", emptyMap(), null)
                else -> emptyList()
            }
        }

        fun closing(): List<ProviderChunk> = emptyList()
    }
}
