package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 客户端协议出口。 */
enum class ClientProtocol { CHAT, RESPONSES, ANTHROPIC }

/**
 * 入站协议 → 网关标准口径（OpenAI Chat Completions JSON）的转换。
 *
 * 与源项目 `core/protocol/{responses,anthropic}.rs` 同向：Chat 是内部标准，
 * Responses / Anthropic 的请求在进入管线前转成 Chat，响应再转回去。
 */
object ProtocolTranslator {

    private const val MAX_MODEL_CHARS = 256

    // ───────────────────────── 校验 ─────────────────────────

    /** Chat 入口校验（源 chat.rs）：① 必须是 JSON 对象 ② 必须有 messages 数组。 */
    fun validateChatBody(body: JsonElement?): JsonObject {
        val obj = body as? JsonObject ?: throw GatewayError.badRequest("请求体必须是 JSON 对象")
        if (obj["messages"] !is JsonArray) throw GatewayError.badRequest("缺少 messages 数组")
        return obj
    }

    /** 模型名长度上限（源 request_stats::MAX_MODEL_CHARS = 256）。 */
    fun checkModelLength(model: String) {
        if (model.length > MAX_MODEL_CHARS) {
            throw GatewayError.badRequest("模型名过长：最多 $MAX_MODEL_CHARS 个字符")
        }
    }

    // ───────────────────────── Responses → Chat ─────────────────────────

    /**
     * Responses 请求体 → Chat 请求体。
     * 源要求：input 为空或无法转成对话消息时 400「input 必须能转换成对话消息」。
     */
    fun responsesToChat(body: JsonObject): JsonObject {
        val messages = ArrayList<JsonElement>()

        body.str("instructions")?.takeIf { it.isNotEmpty() }?.let {
            messages.add(buildJsonObject {
                put("role", "system")
                put("content", it)
            })
        }

        val input = body["input"]
        val inputMessages = when (input) {
            is JsonPrimitive -> if (input.isString && input.content.isNotBlank()) {
                listOf<JsonElement>(buildJsonObject {
                    put("role", "user")
                    put("content", input.content)
                })
            } else emptyList()
            is JsonArray -> responsesInputItemsToMessages(input)
            else -> emptyList()
        }
        messages.addAll(inputMessages)
        if (messages.isEmpty()) throw GatewayError.badRequest("input 必须能转换成对话消息")

        val out = LinkedHashMap<String, JsonElement>()
        out["messages"] = JsonArray(messages)
        body.str("model")?.let { out["model"] = JsonPrimitive(it) }
        body["stream"]?.let { out["stream"] = it }
        body["temperature"]?.let { out["temperature"] = it }
        body["top_p"]?.let { out["top_p"] = it }
        body["parallel_tool_calls"]?.let { out["parallel_tool_calls"] = it }
        body["user"]?.let { out["user"] = it }
        body.long("max_output_tokens")?.let { out["max_tokens"] = JsonPrimitive(it) }
        body.obj("reasoning")?.str("effort")?.let { out["reasoning_effort"] = JsonPrimitive(it) }
        body.str("text_format")?.let { out["response_format"] = JsonPrimitive(it) }
        body.obj("text")?.obj("format")?.let { format -> out["response_format"] = responsesFormatToChat(format) }

        val tools = body.arr("tools")
        if (tools != null && tools.isNotEmpty()) {
            out["tools"] = JsonArray(tools.mapNotNull { responsesToolToChat(it) })
        }
        body["tool_choice"]?.let { choice ->
            val converted = responsesToolChoiceToChat(choice)
            if (converted != null) out["tool_choice"] = converted
        }
        body.long("max_tool_calls")?.let { /* Chat 无对应字段，忽略 */ }
        return JsonObject(out)
    }

    private fun responsesInputItemsToMessages(items: JsonArray): List<JsonElement> {
        val out = ArrayList<JsonElement>()
        val pendingToolCalls = ArrayList<JsonElement>()

        fun flushToolCalls() {
            if (pendingToolCalls.isNotEmpty()) {
                out.add(buildJsonObject {
                    put("role", "assistant")
                    put("content", JsonNull)
                    put("tool_calls", JsonArray(pendingToolCalls.toList()))
                })
                pendingToolCalls.clear()
            }
        }

        for (item in items) {
            val obj = item as? JsonObject ?: continue
            val type = obj.str("type")
            when {
                type == "function_call" || (type == null && obj.str("name") != null && obj.str("arguments") != null && obj.str("role") == null) -> {
                    val callId = obj.str("call_id") ?: obj.str("id") ?: "call_${out.size}"
                    pendingToolCalls.add(buildJsonObject {
                        put("id", callId)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", obj.str("name") ?: "")
                            put("arguments", obj.str("arguments") ?: "{}")
                        })
                    })
                    continue
                }
                type == "function_call_output" -> {
                    flushToolCalls()
                    val output = obj["output"]
                    val text = when (output) {
                        is JsonPrimitive -> output.content
                        is JsonObject -> output.str("content") ?: output.toString()
                        is JsonArray -> output.joinToString("\n") { part ->
                            when (part) {
                                is JsonPrimitive -> part.content
                                is JsonObject -> part.str("text") ?: part.toString()
                                else -> part.toString()
                            }
                        }
                        else -> ""
                    }
                    out.add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", obj.str("call_id") ?: obj.str("id") ?: "")
                        put("content", text)
                    })
                    continue
                }
                type == "reasoning" -> continue
            }
            flushToolCalls()
            val role = when (val r = obj.str("role")) {
                null, "user" -> "user"
                "developer", "system" -> "system"
                "assistant" -> "assistant"
                else -> r
            }
            val content = responsesContentToChat(obj["content"])
            if (content == null) continue
            out.add(buildJsonObject {
                put("role", role)
                put("content", content)
            })
        }
        flushToolCalls()
        return out
    }

    private fun responsesContentToChat(content: JsonElement?): JsonElement? = when (content) {
        is JsonPrimitive -> if (content.isString) JsonPrimitive(content.content) else null
        is JsonArray -> {
            val parts = content.mapNotNull { part ->
                val obj = part as? JsonObject ?: (part as? JsonPrimitive)?.takeIf { it.isString }?.let {
                    buildJsonObject { put("type", "text"); put("text", it.content) }
                } ?: return@mapNotNull null
                when (obj.str("type")) {
                    "input_text", "output_text", "text", null -> buildJsonObject {
                        put("type", "text")
                        put("text", obj.str("text") ?: "")
                    }
                    "input_image" -> {
                        val url = obj.str("url") ?: obj.str("image_url")
                        if (url == null) null else buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", url) })
                        }
                    }
                    "refusal" -> buildJsonObject {
                        put("type", "text")
                        put("text", obj.str("refusal") ?: "")
                    }
                    else -> null
                }
            }
            if (parts.isEmpty()) null
            else if (parts.all { it is JsonObject && (it as JsonObject).str("type") == "text" }) {
                JsonPrimitive(parts.joinToString("") { ((it as JsonObject).str("text") ?: "") })
            } else JsonArray(parts)
        }
        else -> null
    }

    private fun responsesToolToChat(tool: JsonElement): JsonElement? {
        val obj = tool as? JsonObject ?: return null
        if (obj.str("type") != "function") return null
        val fn = obj.obj("function")
        return if (fn != null) obj else buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", obj.str("name") ?: "")
                obj.str("description")?.let { put("description", it) }
                (obj["parameters"] as? JsonObject)?.let { put("parameters", it) }
                obj["strict"]?.let { put("strict", it) }
            })
        }
    }

    private fun responsesToolChoiceToChat(choice: JsonElement): JsonElement? = when (choice) {
        is JsonPrimitive -> choice
        is JsonObject -> when (choice.str("type")) {
            "function" -> choice.str("name")?.let {
                buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject { put("name", it) })
                }
            }
            "auto", "none", "required" -> JsonPrimitive(choice.str("type")!!)
            else -> null
        }
        else -> null
    }

    private fun responsesFormatToChat(format: JsonObject): JsonElement = when (format.str("type")) {
        "json_schema" -> buildJsonObject {
            put("type", "json_schema")
            put("json_schema", buildJsonObject {
                format.str("name")?.let { put("name", it) }
                format["schema"]?.let { put("schema", it) }
                format["strict"]?.let { put("strict", it) }
            })
        }
        "json_object" -> buildJsonObject { put("type", "json_object") }
        else -> buildJsonObject { put("type", "text") }
    }

    // ───────────────────────── Anthropic → Chat ─────────────────────────

    fun anthropicToChat(body: JsonObject): JsonObject {
        val messages = ArrayList<JsonElement>()

        when (val system = body["system"]) {
            is JsonPrimitive -> if (system.isString && system.content.isNotEmpty()) {
                messages.add(buildJsonObject { put("role", "system"); put("content", system.content) })
            }
            is JsonArray -> {
                val text = system.joinToString("\n") { part ->
                    (part as? JsonObject)?.str("text") ?: (part as? JsonPrimitive)?.content ?: ""
                }.trim()
                if (text.isNotEmpty()) {
                    messages.add(buildJsonObject { put("role", "system"); put("content", text) })
                }
            }
            else -> Unit
        }

        val rawMessages = body.arr("messages")
            ?: throw GatewayError.badRequest("缺少 messages 数组")
        for (rawMessage in rawMessages) {
            val msg = rawMessage as? JsonObject ?: continue
            val role = msg.str("role") ?: "user"
            when (val content = msg["content"]) {
                is JsonPrimitive -> messages.add(buildJsonObject {
                    put("role", role)
                    put("content", content.content)
                })
                is JsonArray -> appendAnthropicBlocks(messages, role, content)
                else -> messages.add(buildJsonObject {
                    put("role", role)
                    put("content", "")
                })
            }
        }

        val out = LinkedHashMap<String, JsonElement>()
        out["messages"] = JsonArray(messages)
        body.str("model")?.let { out["model"] = JsonPrimitive(it) }
        body["stream"]?.let { out["stream"] = it }
        body.long("max_tokens")?.let { out["max_tokens"] = JsonPrimitive(it) }
        body["temperature"]?.let { out["temperature"] = it }
        body["top_p"]?.let { out["top_p"] = it }
        body["top_k"]?.let { out["top_k"] = it }
        body.arr("stop_sequences")?.let { if (it.isNotEmpty()) out["stop"] = it }
        body["metadata"]?.let { meta ->
            (meta as? JsonObject)?.str("user_id")?.let { out["user"] = JsonPrimitive(it) }
        }
        val tools = body.arr("tools")
        if (tools != null && tools.isNotEmpty()) {
            out["tools"] = JsonArray(tools.mapNotNull { anthropicToolToChat(it) })
        }
        body["tool_choice"]?.let { choice ->
            anthropicToolChoiceToChat(choice)?.let { out["tool_choice"] = it }
        }
        return JsonObject(out)
    }

    private fun appendAnthropicBlocks(out: MutableList<JsonElement>, role: String, blocks: JsonArray) {
        val toolResults = ArrayList<JsonElement>()
        val textParts = ArrayList<JsonElement>()
        val toolUses = ArrayList<JsonElement>()
        val plainTexts = ArrayList<String>()

        for (block in blocks) {
            val obj = block as? JsonObject ?: continue
            when (obj.str("type")) {
                "text" -> {
                    val text = obj.str("text") ?: ""
                    plainTexts.add(text)
                    textParts.add(buildJsonObject { put("type", "text"); put("text", text) })
                }
                "thinking", "redacted_thinking" -> Unit
                "image" -> {
                    val source = obj.obj("source")
                    val url = when {
                        source == null -> null
                        source.str("type") == "base64" ->
                            "data:${source.str("media_type") ?: "image/png"};base64,${source.str("data") ?: ""}"
                        source.str("type") == "url" -> source.str("url")
                        else -> null
                    }
                    if (url != null) {
                        textParts.add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", url) })
                        })
                    }
                }
                "tool_use" -> {
                    toolUses.add(buildJsonObject {
                        put("id", obj.str("id") ?: "toolu_${toolUses.size}")
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", obj.str("name") ?: "")
                            put("arguments", obj["input"]?.let { compactJson(it) } ?: "{}")
                        })
                    })
                }
                "tool_result" -> {
                    val toolResultId = obj.str("tool_use_id") ?: ""
                    val resultContent = when (val c = obj["content"]) {
                        is JsonPrimitive -> c.content
                        is JsonArray -> c.joinToString("\n") { part ->
                            (part as? JsonObject)?.str("text") ?: (part as? JsonPrimitive)?.content ?: ""
                        }
                        else -> ""
                    }
                    toolResults.add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", toolResultId)
                        put("content", resultContent)
                    })
                }
                else -> Unit
            }
        }

        if (role == "assistant" && toolUses.isNotEmpty()) {
            val text = if (plainTexts.isEmpty()) "" else plainTexts.joinToString("")
            out.add(buildJsonObject {
                put("role", "assistant")
                if (text.isEmpty()) put("content", JsonNull) else put("content", text)
                put("tool_calls", JsonArray(toolUses))
            })
        } else if (textParts.isEmpty() && plainTexts.isNotEmpty()) {
            out.add(buildJsonObject {
                put("role", role)
                put("content", plainTexts.joinToString(""))
            })
        } else if (textParts.isNotEmpty()) {
            val content: JsonElement =
                if (textParts.all { (it as JsonObject).str("type") == "text" }) {
                    JsonPrimitive(plainTexts.joinToString(""))
                } else JsonArray(textParts)
            out.add(buildJsonObject {
                put("role", role)
                put("content", content)
            })
        }
        out.addAll(toolResults)
    }

    private fun anthropicToolToChat(tool: JsonElement): JsonElement? {
        val obj = tool as? JsonObject ?: return null
        if (obj.str("type") != null && obj.str("type") != "custom") return null
        return buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", obj.str("name") ?: "")
                obj.str("description")?.let { put("description", it) }
                (obj["input_schema"] as? JsonObject)?.let { put("parameters", it) }
            })
        }
    }

    private fun anthropicToolChoiceToChat(choice: JsonElement): JsonElement? {
        val obj = choice as? JsonObject ?: return null
        return when (obj.str("type")) {
            "auto" -> JsonPrimitive("auto")
            "any" -> JsonPrimitive("required")
            "none" -> JsonPrimitive("none")
            "tool" -> obj.str("name")?.let {
                buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject { put("name", it) })
                }
            }
            else -> null
        }
    }

    // ───────────────────────── count_tokens ─────────────────────────

    /**
     * 源 `estimate_tokens_for_text`：对转成 chat 后的 JSON 文本按 chars/3.5 向上取整，
     * 至少 1。返回的 JSON 固定带 `"estimated": true`。
     */
    fun estimateInputTokens(chatPayload: JsonObject): Int {
        val chars = compactJson(chatPayload).length
        val estimate = kotlin.math.ceil(chars / 3.5).toInt().coerceAtLeast(1)
        return estimate
    }

    fun countTokensResponse(body: JsonObject, protocol: ClientProtocol): JsonObject {
        val chat = when (protocol) {
            ClientProtocol.ANTHROPIC -> anthropicToChat(body)
            ClientProtocol.RESPONSES -> responsesToChat(body)
            ClientProtocol.CHAT -> body
        }
        return buildJsonObject {
            put("input_tokens", estimateInputTokens(chat))
            put("estimated", true)
        }
    }

    fun compactJson(element: JsonElement): String = element.toString()
}

fun ClientProtocol.errorPayload(error: GatewayError, nowMs: Long = System.currentTimeMillis()): JsonObject =
    when (this) {
        ClientProtocol.CHAT, ClientProtocol.RESPONSES -> error.payload(nowMs)
        ClientProtocol.ANTHROPIC -> buildJsonObject {
            put("type", "error")
            put("error", buildJsonObject {
                put("type", anthropicErrorType(error))
                put("message", error.message)
            })
        }
    }

fun anthropicErrorType(error: GatewayError): String = when {
    error.isQuotaLimit -> "rate_limit_error"
    error.status == 401 -> "authentication_error"
    error.status == 403 -> "permission_error"
    error.status == 404 -> "not_found_error"
    error.status == 400 || error.status == 422 -> "invalid_request_error"
    error.status == 503 || error.status == 529 -> "overloaded_error"
    else -> "api_error"
}
