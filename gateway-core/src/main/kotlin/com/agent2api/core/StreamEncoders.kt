package com.agent2api.core

import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 三种协议出口的流式编码器 + 非流式响应构造器。
 *
 * 不变量（与源项目一致）：
 *  - Chat：`data: {...}` + 末尾 `data: [DONE]`；错误帧 `data: {"error":{...}}` 后补 `[DONE]`。
 *  - Anthropic：`event: message_start` … `message_stop`；错误为 `event: error`。
 *  - Responses：`response.created` … `response.completed`；错误为 `event: error` + `response.failed`。
 *  - 流中途失败：若尚未发出终止帧，在流内补错误帧 + 对应终止帧（Chat 为 `[DONE]`），
 *    已发出终止帧则不重复补。
 */
interface ClientStreamEncoder {
    val protocol: ClientProtocol
    fun start(model: String, id: String, createdSeconds: Long): List<SseFrame>
    fun onChunk(chunk: ProviderChunk): List<SseFrame>
    /** 正常结束（上游流已到末尾）：收尾 usage + 终止帧。 */
    fun onCompleted(usage: ProviderUsage?, finishReason: String?): List<SseFrame>
    /** 上游中途失败：补错误帧 + 终止信号。 */
    fun onError(error: GatewayError): List<SseFrame>
}

fun encoderFor(protocol: ClientProtocol): ClientStreamEncoder = when (protocol) {
    ClientProtocol.CHAT -> ChatStreamEncoder()
    ClientProtocol.ANTHROPIC -> AnthropicStreamEncoder()
    ClientProtocol.RESPONSES -> ResponsesStreamEncoder()
}

fun normalizeFinishReason(reason: String?): String {
    val r = reason?.trim()?.lowercase() ?: return "stop"
    return when (r) {
        "stop", "end_turn", "stop_sequence", "content_filter", "length", "max_tokens", "tool_calls", "tool_use", "function_call" -> when (r) {
            "end_turn", "stop_sequence" -> "stop"
            "max_tokens" -> "length"
            "tool_use", "function_call" -> "tool_calls"
            else -> r
        }
        else -> if (r.contains("length") || r.contains("max_token")) "length" else "stop"
    }
}

// ───────────────────────────── Chat ─────────────────────────────

class ChatStreamEncoder : ClientStreamEncoder {
    override val protocol = ClientProtocol.CHAT
    private lateinit var id: String
    private lateinit var model: String
    private var created: Long = 0
    private var roleSent = false
    private var finishSent = false
    private var finished = false
    private var finishReason: String? = null

    private fun chunk(delta: JsonObject, finishReason: JsonElement = JsonNull): SseFrame {
        val obj = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", delta)
                    put("finish_reason", finishReason)
                })
            })
        }
        return SseFrame(null, obj.toString())
    }

    override fun start(model: String, id: String, createdSeconds: Long): List<SseFrame> {
        this.model = model
        this.id = id
        this.created = createdSeconds
        roleSent = true
        return listOf(chunk(buildJsonObject { put("role", "assistant") }))
    }

    override fun onChunk(chunk: ProviderChunk): List<SseFrame> {
        if (finished) return emptyList()
        return when (chunk) {
            is ProviderChunk.Text -> if (chunk.text.isEmpty()) emptyList() else listOf(chunk(buildJsonObject { put("content", chunk.text) }))
            is ProviderChunk.Reasoning -> if (chunk.text.isEmpty()) emptyList() else listOf(chunk(buildJsonObject { put("reasoning_content", chunk.text) }))
            is ProviderChunk.ToolCallDelta -> {
                val toolCall = buildJsonObject {
                    put("index", chunk.index)
                    chunk.id?.let { put("id", it) }
                    put("type", "function")
                    put("function", buildJsonObject {
                        chunk.name?.let { put("name", it) }
                        put("arguments", chunk.argumentsDelta ?: "")
                    })
                }
                listOf(chunk(buildJsonObject { put("tool_calls", buildJsonArray { add(toolCall) }) }))
            }
            is ProviderChunk.Finish -> {
                finishReason = normalizeFinishReason(chunk.reason)
                if (finishSent) emptyList() else {
                    finishSent = true
                    val frame = chunk(buildJsonObject { }, JsonPrimitive(finishReason!!))
                    finished = true
                    listOf(frame)
                }
            }
            is ProviderChunk.Usage -> emptyList() // usage 在 onCompleted 里发
        }
    }

    override fun onCompleted(usage: ProviderUsage?, finishReason: String?): List<SseFrame> {
        if (finished) return listOf(SseFrame(null, "[DONE]"))
        val out = ArrayList<SseFrame>()
        val reason = normalizeFinishReason(finishReason ?: this.finishReason)
        out.add(chunk(buildJsonObject { }, JsonPrimitive(reason)))
        if (usage != null) {
            out.add(usageFrame(usage))
        }
        out.add(SseFrame(null, "[DONE]"))
        finished = true
        return out
    }

    private fun usageFrame(usage: ProviderUsage): SseFrame {
        val obj = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            put("choices", JsonArray(emptyList()))
            put("usage", buildJsonObject {
                put("prompt_tokens", usage.promptTokens)
                put("completion_tokens", usage.completionTokens)
                put("total_tokens", usage.totalTokens)
                if (usage.cacheReadTokens > 0) {
                    put("prompt_tokens_details", buildJsonObject { put("cached_tokens", usage.cacheReadTokens) })
                }
            })
        }
        return SseFrame(null, obj.toString())
    }

    override fun onError(error: GatewayError): List<SseFrame> {
        if (finished) return emptyList()
        finished = true
        return listOf(
            SseFrame(null, error.payload().toString()),
            SseFrame(null, "[DONE]"),
        )
    }
}

// ───────────────────────────── Anthropic ─────────────────────────────

class AnthropicStreamEncoder : ClientStreamEncoder {
    override val protocol = ClientProtocol.ANTHROPIC
    private lateinit var id: String
    private lateinit var model: String

    private var nextBlockIndex = 0
    private var currentBlock: String? = null // "text" | "thinking" | "tool_use"
    private var currentBlockIndex = -1
    private var currentToolIndex = -1
    private var started = false
    private var finished = false
    private var sawUsage: ProviderUsage? = null
    private var sawFinishReason: String? = null

    private fun frame(event: String, payload: JsonObject): SseFrame = SseFrame(event, payload.toString())

    private fun closeCurrentBlock(): List<SseFrame> {
        val index = currentBlockIndex
        if (index < 0) return emptyList()
        currentBlock = null
        currentBlockIndex = -1
        return listOf(frame("content_block_stop", buildJsonObject {
            put("type", "content_block_stop")
            put("index", index)
        }))
    }

    private fun openBlock(kind: String, block: JsonObject): Pair<Int, List<SseFrame>> {
        val index = nextBlockIndex++
        currentBlock = kind
        currentBlockIndex = index
        val out = ArrayList<SseFrame>()
        out.add(frame("content_block_start", buildJsonObject {
            put("type", "content_block_start")
            put("index", index)
            put("content_block", buildJsonObject {
                put("type", kind)
                when (kind) {
                    "text" -> put("text", "")
                    "thinking" -> put("thinking", "")
                    else -> Unit
                }
                block.forEach { (k, v) -> put(k, v) }
            })
        }))
        return index to out
    }

    override fun start(model: String, id: String, createdSeconds: Long): List<SseFrame> {
        this.model = model
        this.id = id
        started = true
        return listOf(frame("message_start", buildJsonObject {
            put("type", "message_start")
            put("message", buildJsonObject {
                put("id", id)
                put("type", "message")
                put("role", "assistant")
                put("model", model)
                put("content", JsonArray(emptyList()))
                put("stop_reason", JsonNull)
                put("stop_sequence", JsonNull)
                put("usage", buildJsonObject {
                    put("input_tokens", 0)
                    put("output_tokens", 0)
                })
            })
        }))
    }

    override fun onChunk(chunk: ProviderChunk): List<SseFrame> {
        if (finished) return emptyList()
        val out = ArrayList<SseFrame>()
        when (chunk) {
            is ProviderChunk.Text -> {
                if (chunk.text.isEmpty()) return emptyList()
                if (currentBlock != "text") {
                    out.addAll(closeCurrentBlock())
                    val (_, frames) = openBlock("text", JsonObject(emptyMap()))
                    out.addAll(frames)
                }
                out.add(frame("content_block_delta", buildJsonObject {
                    put("type", "content_block_delta")
                    put("index", currentBlockIndex)
                    put("delta", buildJsonObject { put("type", "text_delta"); put("text", chunk.text) })
                }))
            }
            is ProviderChunk.Reasoning -> {
                if (chunk.text.isEmpty()) return emptyList()
                if (currentBlock != "thinking") {
                    out.addAll(closeCurrentBlock())
                    val (_, frames) = openBlock("thinking", JsonObject(emptyMap()))
                    out.addAll(frames)
                }
                out.add(frame("content_block_delta", buildJsonObject {
                    put("type", "content_block_delta")
                    put("index", currentBlockIndex)
                    put("delta", buildJsonObject { put("type", "thinking_delta"); put("thinking", chunk.text) })
                }))
            }
            is ProviderChunk.ToolCallDelta -> {
                if (currentToolIndex != chunk.index) {
                    out.addAll(closeCurrentBlock())
                    currentToolIndex = chunk.index
                    val (_, frames) = openBlock("tool_use", buildJsonObject {
                        put("id", chunk.id ?: "toolu_${chunk.index}")
                        put("name", chunk.name ?: "")
                        put("input", JsonObject(emptyMap()))
                    })
                    out.addAll(frames)
                }
                val delta = chunk.argumentsDelta
                if (!delta.isNullOrEmpty()) {
                    out.add(frame("content_block_delta", buildJsonObject {
                        put("type", "content_block_delta")
                        put("index", currentBlockIndex)
                        put("delta", buildJsonObject { put("type", "input_json_delta"); put("partial_json", delta) })
                    }))
                }
            }
            is ProviderChunk.Usage -> sawUsage = mergeUsage(sawUsage, chunk)
            is ProviderChunk.Finish -> sawFinishReason = chunk.reason
        }
        return out
    }

    private fun anthropicStopReason(reason: String?): String = when (normalizeFinishReason(reason)) {
        "tool_calls" -> "tool_use"
        "length" -> "max_tokens"
        else -> "end_turn"
    }

    override fun onCompleted(usage: ProviderUsage?, finishReason: String?): List<SseFrame> {
        if (finished) return emptyList()
        val out = ArrayList<SseFrame>()
        out.addAll(closeCurrentBlock())
        val merged = usage ?: sawUsage
        out.add(frame("message_delta", buildJsonObject {
            put("type", "message_delta")
            put("delta", buildJsonObject {
                put("stop_reason", anthropicStopReason(finishReason ?: sawFinishReason))
                put("stop_sequence", JsonNull)
            })
            put("usage", buildJsonObject {
                put("input_tokens", merged?.promptTokens ?: 0)
                put("output_tokens", merged?.completionTokens ?: 0)
            })
        }))
        out.add(frame("message_stop", buildJsonObject { put("type", "message_stop") }))
        finished = true
        return out
    }

    override fun onError(error: GatewayError): List<SseFrame> {
        if (finished) return emptyList()
        finished = true
        return listOf(frame("error", buildJsonObject {
            put("type", "error")
            put("error", buildJsonObject {
                put("type", anthropicErrorType(error))
                put("message", error.message)
            })
        }))
    }
}

// ───────────────────────────── Responses ─────────────────────────────

class ResponsesStreamEncoder : ClientStreamEncoder {
    override val protocol = ClientProtocol.RESPONSES
    private lateinit var id: String
    private lateinit var model: String
    private var created: Long = 0

    private var sequence = 0
    private var finished = false
    private var startedOutput = false

    private var messageItemId: String = ""
    private var messageOutputIndex = -1
    private var messageText = StringBuilder()
    private var messageOpen = false
    private val messageDoneFrames = ArrayList<SseFrame>()

    private var toolCallCount = 0
    private var toolCallOutputIndex = -1
    private var toolCallItemId: String = ""
    private var toolCallCallId: String = ""
    private var toolCallName: String = ""
    private var toolCallArguments = StringBuilder()
    private var toolCallOpen = false
    private val toolCallDoneFrames = ArrayList<SseFrame>()

    private val completedOutputItems = ArrayList<JsonElement>()
    private var usage: ProviderUsage? = null

    private fun frame(event: String, payload: JsonObject): SseFrame {
        val obj = LinkedHashMap<String, JsonElement>()
        obj["type"] = JsonPrimitive(event)
        obj["sequence_number"] = JsonPrimitive(sequence++)
        payload.forEach { (k, v) -> obj[k] = v }
        return SseFrame(event, JsonObject(obj).toString())
    }

    override fun start(model: String, id: String, createdSeconds: Long): List<SseFrame> {
        this.model = model
        this.id = id
        this.created = createdSeconds
        return listOf(frame("response.created", buildJsonObject {
            put("response", responseObject("in_progress", JsonArray(emptyList()), null))
        }))
    }

    private fun responseObject(status: String, output: JsonArray, error: JsonObject?): JsonObject =
        buildJsonObject {
            put("id", id)
            put("object", "response")
            put("created_at", created)
            put("status", status)
            put("model", model)
            put("output", output)
            put("error", error ?: JsonNull)
            usage?.let { u ->
                put("usage", buildJsonObject {
                    put("input_tokens", u.promptTokens)
                    put("output_tokens", u.completionTokens)
                    put("total_tokens", u.totalTokens)
                    if (u.cacheReadTokens > 0) {
                        put("input_tokens_details", buildJsonObject { put("cached_tokens", u.cacheReadTokens) })
                    }
                })
            }
        }

    private fun finishMessageIfOpen(): List<SseFrame> {
        if (!messageOpen) return emptyList()
        messageOpen = false
        messageDoneFrames.clear()
        messageDoneFrames.add(frame("response.output_text.done", buildJsonObject {
            put("item_id", messageItemId)
            put("output_index", messageOutputIndex)
            put("content_index", 0)
            put("text", messageText.toString())
        }))
        messageDoneFrames.add(frame("response.content_part.done", buildJsonObject {
            put("item_id", messageItemId)
            put("output_index", messageOutputIndex)
            put("content_index", 0)
            put("part", buildJsonObject {
                put("type", "output_text")
                put("text", messageText.toString())
                put("annotations", JsonArray(emptyList()))
            })
        }))
        messageDoneFrames.add(frame("response.output_item.done", buildJsonObject {
            put("output_index", messageOutputIndex)
            put("item", messageItem())
        }))
        completedOutputItems.add(messageItem())
        return messageDoneFrames.toList()
    }

    private fun messageItem(): JsonObject = buildJsonObject {
        put("id", messageItemId)
        put("type", "message")
        put("status", "completed")
        put("role", "assistant")
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "output_text")
                put("text", messageText.toString())
                put("annotations", JsonArray(emptyList()))
            })
        })
    }

    private fun finishToolCallIfOpen(): List<SseFrame> {
        if (!toolCallOpen) return emptyList()
        toolCallOpen = false
        toolCallDoneFrames.clear()
        val item = functionCallItem("completed")
        toolCallDoneFrames.add(frame("response.function_call_arguments.done", buildJsonObject {
            put("item_id", toolCallItemId)
            put("output_index", toolCallOutputIndex)
            put("arguments", toolCallArguments.toString())
        }))
        toolCallDoneFrames.add(frame("response.output_item.done", buildJsonObject {
            put("output_index", toolCallOutputIndex)
            put("item", item)
        }))
        completedOutputItems.add(item)
        return toolCallDoneFrames.toList()
    }

    private fun functionCallItem(status: String): JsonObject = buildJsonObject {
        put("id", toolCallItemId)
        put("type", "function_call")
        put("status", status)
        put("call_id", toolCallCallId)
        put("name", toolCallName)
        put("arguments", toolCallArguments.toString())
    }

    private fun openMessage(): List<SseFrame> {
        val out = ArrayList<SseFrame>()
        messageOpen = true
        messageOutputIndex = if (messageOutputIndex < 0) nextOutputIndex() else messageOutputIndex
        messageItemId = "msg_${id.removePrefix("resp_")}_${messageOutputIndex}"
        messageText = StringBuilder()
        startedOutput = true
        out.add(frame("response.output_item.added", buildJsonObject {
            put("output_index", messageOutputIndex)
            put("item", buildJsonObject {
                put("id", messageItemId)
                put("type", "message")
                put("status", "in_progress")
                put("role", "assistant")
                put("content", JsonArray(emptyList()))
            })
        }))
        out.add(frame("response.content_part.added", buildJsonObject {
            put("item_id", messageItemId)
            put("output_index", messageOutputIndex)
            put("content_index", 0)
            put("part", buildJsonObject {
                put("type", "output_text")
                put("text", "")
                put("annotations", JsonArray(emptyList()))
            })
        }))
        return out
    }

    private var outputCounter = 0
    private fun nextOutputIndex(): Int = outputCounter++

    private fun openToolCall(chunk: ProviderChunk.ToolCallDelta): List<SseFrame> {
        val out = ArrayList<SseFrame>()
        toolCallOpen = true
        toolCallOutputIndex = nextOutputIndex()
        toolCallItemId = "fc_${id.removePrefix("resp_")}_${toolCallOutputIndex}"
        toolCallCallId = chunk.id ?: "call_${toolCallCount++}"
        toolCallName = chunk.name ?: ""
        toolCallArguments = StringBuilder()
        startedOutput = true
        out.add(frame("response.output_item.added", buildJsonObject {
            put("output_index", toolCallOutputIndex)
            put("item", buildJsonObject {
                put("id", toolCallItemId)
                put("type", "function_call")
                put("status", "in_progress")
                put("call_id", toolCallCallId)
                put("name", toolCallName)
                put("arguments", "")
            })
        }))
        return out
    }

    override fun onChunk(chunk: ProviderChunk): List<SseFrame> {
        if (finished) return emptyList()
        val out = ArrayList<SseFrame>()
        when (chunk) {
            is ProviderChunk.Text -> {
                if (chunk.text.isEmpty()) return emptyList()
                out.addAll(finishToolCallIfOpen())
                if (!messageOpen) out.addAll(openMessage())
                messageText.append(chunk.text)
                out.add(frame("response.output_text.delta", buildJsonObject {
                    put("item_id", messageItemId)
                    put("output_index", messageOutputIndex)
                    put("content_index", 0)
                    put("delta", chunk.text)
                }))
            }
            is ProviderChunk.Reasoning -> {
                if (chunk.text.isEmpty()) return emptyList()
                // Responses 的 reasoning item 较复杂；以 output_text.delta 形式承载会破坏结构，
                // 这里作为 message 文本前缀不直观，故丢弃 reasoning（非阻塞差异，记录在文档）。
            }
            is ProviderChunk.ToolCallDelta -> {
                val switchingTool = toolCallOpen && chunk.id != null && toolCallCallId != chunk.id
                if (switchingTool) out.addAll(finishToolCallIfOpen())
                if (!toolCallOpen) {
                    out.addAll(finishMessageIfOpen())
                    out.addAll(openToolCall(chunk))
                }
                val delta = chunk.argumentsDelta ?: ""
                if (delta.isNotEmpty()) {
                    toolCallArguments.append(delta)
                    out.add(frame("response.function_call_arguments.delta", buildJsonObject {
                        put("item_id", toolCallItemId)
                        put("output_index", toolCallOutputIndex)
                        put("delta", delta)
                    }))
                }
                val chunkName = chunk.name
                val chunkId = chunk.id
                if (!chunkName.isNullOrEmpty() && toolCallOpen && chunkId != null && toolCallCallId == chunkId && toolCallName.isEmpty()) {
                    toolCallName = chunkName
                }
            }
            is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
            is ProviderChunk.Finish -> Unit
        }
        return out
    }

    override fun onCompleted(usage: ProviderUsage?, finishReason: String?): List<SseFrame> {
        if (finished) return emptyList()
        val out = ArrayList<SseFrame>()
        out.addAll(finishToolCallIfOpen())
        out.addAll(finishMessageIfOpen())
        this.usage = usage ?: this.usage
        val output = JsonArray(completedOutputItems.toList())
        out.add(frame("response.completed", buildJsonObject {
            put("response", responseObject("completed", output, null))
        }))
        finished = true
        return out
    }

    override fun onError(error: GatewayError): List<SseFrame> {
        if (finished) return emptyList()
        finished = true
        val out = ArrayList<SseFrame>()
        val errorObj = buildJsonObject {
            put("code", error.code ?: error.errorType)
            put("message", error.message)
            put("param", JsonNull)
        }
        out.add(frame("error", buildJsonObject {
            put("code", error.code ?: error.errorType)
            put("message", error.message)
            put("param", JsonNull)
        }))
        out.add(frame("response.failed", buildJsonObject {
            put("response", responseObject("failed", JsonArray(emptyList()), errorObj))
        }))
        return out
    }
}

fun mergeUsage(current: ProviderUsage?, chunk: ProviderChunk.Usage): ProviderUsage {
    val prompt = chunk.promptTokens ?: current?.promptTokens ?: 0
    val completion = chunk.completionTokens ?: current?.completionTokens ?: 0
    val total = chunk.totalTokens ?: current?.totalTokens ?: (prompt + completion)
    val cacheRead = chunk.cacheReadTokens ?: current?.cacheReadTokens ?: 0
    val cacheCreation = chunk.cacheCreationTokens ?: current?.cacheCreationTokens ?: 0
    return ProviderUsage(prompt, completion, total, cacheRead, cacheCreation)
}

// ───────────────────────────── 非流式 ─────────────────────────────

object NonStreamResponses {

    fun build(protocol: ClientProtocol, model: String, id: String, createdSeconds: Long, response: ProviderResponse): JsonObject =
        when (protocol) {
            ClientProtocol.CHAT -> chatCompletion(model, id, createdSeconds, response)
            ClientProtocol.ANTHROPIC -> anthropicMessage(model, id, response)
            ClientProtocol.RESPONSES -> responsesObject(model, id, createdSeconds, response)
        }

    fun chatCompletion(model: String, id: String, createdSeconds: Long, response: ProviderResponse): JsonObject {
        val toolCalls = response.toolCalls
        val content: JsonElement = when {
            response.content != null -> JsonPrimitive(response.content)
            toolCalls.isNotEmpty() -> JsonNull
            else -> JsonPrimitive("")
        }
        return buildJsonObject {
            put("id", id)
            put("object", "chat.completion")
            put("created", createdSeconds)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        put("content", content)
                        response.reasoning?.takeIf { it.isNotEmpty() }?.let { put("reasoning_content", it) }
                        if (toolCalls.isNotEmpty()) {
                            put("tool_calls", buildJsonArray {
                                toolCalls.forEachIndexed { i, call ->
                                    add(buildJsonObject {
                                        put("id", call.id)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", call.name)
                                            put("arguments", call.arguments)
                                        })
                                        put("index", i)
                                    })
                                }
                            })
                        }
                    })
                    put("finish_reason", normalizeFinishReason(response.finishReason ?: if (toolCalls.isNotEmpty()) "tool_calls" else "stop"))
                })
            })
            response.usage?.let { u ->
                put("usage", buildJsonObject {
                    put("prompt_tokens", u.promptTokens)
                    put("completion_tokens", u.completionTokens)
                    put("total_tokens", u.totalTokens)
                    if (u.cacheReadTokens > 0) {
                        put("prompt_tokens_details", buildJsonObject { put("cached_tokens", u.cacheReadTokens) })
                    }
                })
            }
        }
    }

    fun anthropicMessage(model: String, id: String, response: ProviderResponse): JsonObject {
        val content = buildJsonArray {
            response.reasoning?.takeIf { it.isNotEmpty() }?.let { reasoning ->
                add(buildJsonObject {
                    put("type", "thinking")
                    put("thinking", reasoning)
                })
            }
            response.content?.takeIf { it.isNotEmpty() }?.let { text ->
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            }
            response.toolCalls.forEach { call ->
                add(buildJsonObject {
                    put("type", "tool_use")
                    put("id", call.id)
                    put("name", call.name)
                    put("input", parseToolInput(call.arguments))
                })
            }
        }
        val stopReason = when (normalizeFinishReason(response.finishReason ?: if (response.toolCalls.isNotEmpty()) "tool_calls" else "stop")) {
            "tool_calls" -> "tool_use"
            "length" -> "max_tokens"
            else -> "end_turn"
        }
        val usage = response.usage ?: ProviderUsage()
        return buildJsonObject {
            put("id", id)
            put("type", "message")
            put("role", "assistant")
            put("model", model)
            put("content", content)
            put("stop_reason", stopReason)
            put("stop_sequence", JsonNull)
            put("usage", buildJsonObject {
                put("input_tokens", usage.promptTokens)
                put("output_tokens", usage.completionTokens)
            })
        }
    }

    private fun parseToolInput(arguments: String): JsonElement {
        if (arguments.isBlank()) return JsonObject(emptyMap())
        return try {
            val parsed = GatewayJson.parseToJsonElement(arguments)
            if (parsed is JsonObject) parsed else buildJsonObject { put("value", parsed) }
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }
    }

    fun responsesObject(model: String, id: String, createdSeconds: Long, response: ProviderResponse): JsonObject {
        val output = ArrayList<JsonElement>()
        val text = response.content
        if (!text.isNullOrEmpty()) {
            output.add(buildJsonObject {
                put("id", "msg_${id.removePrefix("resp_")}_0")
                put("type", "message")
                put("status", "completed")
                put("role", "assistant")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "output_text")
                        put("text", text)
                        put("annotations", JsonArray(emptyList()))
                    })
                })
            })
        }
        response.toolCalls.forEachIndexed { i, call ->
            output.add(buildJsonObject {
                put("id", "fc_${id.removePrefix("resp_")}_$i")
                put("type", "function_call")
                put("status", "completed")
                put("call_id", call.id)
                put("name", call.name)
                put("arguments", call.arguments)
            })
        }
        val usage = response.usage
        return buildJsonObject {
            put("id", id)
            put("object", "response")
            put("created_at", createdSeconds)
            put("status", "completed")
            put("model", model)
            put("output", JsonArray(output))
            put("error", JsonNull)
            usage?.let { u ->
                put("usage", buildJsonObject {
                    put("input_tokens", u.promptTokens)
                    put("output_tokens", u.completionTokens)
                    put("total_tokens", u.totalTokens)
                    if (u.cacheReadTokens > 0) {
                        put("input_tokens_details", buildJsonObject { put("cached_tokens", u.cacheReadTokens) })
                    }
                })
            }
        }
    }
}
