package com.agent2api.core

import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.TreeMap

/**
 * 内部 `ProviderChunk` 流 → Gemini `GenerateContentResponse` 帧（源 `protocol/gemini/response.rs`
 * 的 `GeminiStream`，无 `event:` 行，每帧 `data: <json>`，由调用方的 SSE / JSON 数组写出器落盘）。
 *
 * 与源项目对齐的语义：
 *  - 每个文本 / 思考帧立即输出：`candidates[0].content.parts` 里思考为 `{text, thought:true}`、正文为 `{text}`；
 *    帧上带 `modelVersion` 与 `responseId`，不带 `finishReason`。
 *  - 工具调用按 `index` 缓冲到流结束，统一在终止帧里变成 `functionCall` part（参数拼成 JSON 对象，
 *    空参为 `{}`，解析不了包成 `{"raw": "..."}`，缺名称回落为 `unknown`）。
 *  - 终止帧：`finishReason`（`length`→`MAX_TOKENS`、`content_filter`→`SAFETY`，其余 `STOP`）、
 *    `usageMetadata`；全程没有输出过文本/思考/工具时补一个 `{text:""}` 的 part。
 *  - 中途失败：输出一帧 Gemini 错误信封 `{"error":{code,message,status}}`。
 */
class GeminiStreamEncoder(private val model: String, private val responseId: String) {

    private class ToolBuffer {
        var id: String = ""
        var name: String = ""
        val arguments: StringBuilder = StringBuilder()
    }

    private val tools = TreeMap<Int, ToolBuffer>()
    private var emittedAny = false
    private var rawFinishReason: String? = null
    private var internalUsage: ProviderUsage? = null
    private var finished = false

    /** 流开始：Gemini 没有前置帧，返回空列表。 */
    fun start(): List<SseFrame> = emptyList()

    fun onChunk(chunk: ProviderChunk): List<SseFrame> {
        if (finished) return emptyList()
        return when (chunk) {
            is ProviderChunk.Text -> if (chunk.text.isEmpty()) emptyList() else emitParts(
                listOf(buildJsonObject { put("text", JsonPrimitive(chunk.text)) }),
            )
            is ProviderChunk.Reasoning -> if (chunk.text.isEmpty()) emptyList() else emitParts(
                listOf(buildJsonObject {
                    put("text", JsonPrimitive(chunk.text))
                    put("thought", JsonPrimitive(true))
                }),
            )
            is ProviderChunk.ToolCallDelta -> {
                val buffer = tools.getOrPut(chunk.index) { ToolBuffer() }
                val id = chunk.id
                val name = chunk.name
                val delta = chunk.argumentsDelta
                if (!id.isNullOrEmpty()) buffer.id = id
                if (!name.isNullOrEmpty()) buffer.name = name
                if (delta != null) buffer.arguments.append(delta)
                emptyList()
            }
            is ProviderChunk.Usage -> {
                internalUsage = mergeUsage(internalUsage, chunk)
                emptyList()
            }
            is ProviderChunk.Finish -> {
                rawFinishReason = chunk.reason
                emptyList()
            }
        }
    }

    /**
     * 正常结束：输出终止帧（工具 part + `finishReason` + `usageMetadata`）。
     *
     * @param usage 调用方累计的用量（为空时用流内采集到的）
     * @param finishReason 上游 finish_reason（为空时用流里最后一个 Finish chunk）
     */
    fun onCompleted(usage: ProviderUsage?, finishReason: String?): List<SseFrame> {
        if (finished) return emptyList()
        finished = true
        val parts = ArrayList<JsonElement>()
        tools.values.forEach { parts += functionCallPart(it) }
        if (parts.isEmpty() && !emittedAny) {
            parts += buildJsonObject { put("text", JsonPrimitive("")) }
        }
        val finish = GeminiProtocol.finishReason(normalizeFinishReason(finishReason ?: rawFinishReason))
        val frame = buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("content", buildJsonObject {
                        put("role", JsonPrimitive("model"))
                        put("parts", JsonArray(parts))
                    })
                    put("finishReason", JsonPrimitive(finish))
                    put("index", JsonPrimitive(0))
                })
            })
            put("usageMetadata", GeminiProtocol.usageMetadata(usage ?: internalUsage))
            put("modelVersion", JsonPrimitive(model))
            put("responseId", JsonPrimitive(responseId))
        }
        return listOf(SseFrame(null, frame.toString()))
    }

    /** 上游中途失败：输出一帧 Gemini 错误信封（源 `GeminiStream::consume` 的 error 帧）。 */
    fun onError(error: GatewayError): List<SseFrame> {
        if (finished) return emptyList()
        finished = true
        return listOf(SseFrame(null, GeminiProtocol.errorBody(error.safeStatus, error.message).toString()))
    }

    private fun emitParts(parts: List<JsonObject>): List<SseFrame> {
        emittedAny = true
        val frame = buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("content", buildJsonObject {
                        put("role", JsonPrimitive("model"))
                        put("parts", JsonArray(parts))
                    })
                    put("index", JsonPrimitive(0))
                })
            })
            put("modelVersion", JsonPrimitive(model))
            put("responseId", JsonPrimitive(responseId))
        }
        return listOf(SseFrame(null, frame.toString()))
    }

    private fun functionCallPart(buffer: ToolBuffer): JsonObject = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", JsonPrimitive(buffer.name.ifEmpty { "unknown" }))
            put("args", argsObject(buffer.arguments.toString()))
            if (buffer.id.isNotEmpty()) put("id", JsonPrimitive(buffer.id))
        })
    }

    /** 参数串 → JSON 对象：空串为 `{}`，解析成对象就用它，否则包成 `{"raw": "..."}`（源 `parse_json_object`）。 */
    private fun argsObject(raw: String): JsonObject {
        if (raw.isEmpty()) return JsonObject(emptyMap())
        val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
        return parsed as? JsonObject ?: JsonObject(mapOf("raw" to JsonPrimitive(raw)))
    }
}
