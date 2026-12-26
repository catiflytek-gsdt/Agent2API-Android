package com.agent2api.service.plugin

import com.agent2api.core.ChatStreamEncoder
import com.agent2api.core.SseFrame
import com.agent2api.core.SseByteParser
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.openai.AnthropicUpstream
import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * `protocol.convert.v1` 的安卓实现。
 *
 * 桌面端由 JS 协议转换引擎承担（`wasm/protocol.rs` → `script::convert_request / open_stream / push_stream`），
 * 安卓没有 JS 引擎，改为复用网关现有的 Kotlin 转换器：请求体用 [AnthropicUpstream.requestBody]，
 * 流式响应用 [AnthropicUpstream.StreamDecoder] 解出中立 [ProviderChunk]，再交给 [ChatStreamEncoder] 输出
 * 标准 Chat SSE。目前只覆盖 zcode 套餐池通道实际使用的 `anthropic → chat` 方向（请求 chat→anthropic、
 * 流 anthropic SSE→chat SSE）；其它协议返回 `unsupported`，不会静默给出错误结果。
 *
 * 契约与桌面 `wasm/protocol.rs` 对齐：`protocol.request { protocol, body, model }` 返回转换后的请求体；
 * `protocol.open { protocol, model }` 返回 `{ id }`；`protocol.push { id, data(base64), finish }`
 * 返回 `{ data(base64) }`；`protocol.close { id }` 释放句柄。句柄与缓冲都归当前插件调用所有。
 */
internal class WasmProtocolConverters {

    private val streams = LinkedHashMap<String, Stream>()
    private val lock = Any()
    private var sequence = 0L

    fun request(params: JsonObject): JsonElement {
        fields(params, required = listOf("protocol", "body", "model"), optional = emptyList())
        val protocol = protocolOf(params, streaming = false)
        val model = text(params, "model", MAX_MODEL_CHARS)
        val body = params["body"] as? JsonObject
            ?: bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
        for (key in listOf("messages", "tools")) {
            val value = body[key] ?: continue
            val array = value as? JsonArray
                ?: bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
            if (array.any { it !is JsonObject }) bad("协议转换请求体必须是对象，消息和工具必须是对象数组")
        }
        val sized = JsonObject(body + ("model" to JsonPrimitive(model)))
        jsonSize(sized)
        return when (protocol) {
            "anthropic" -> AnthropicUpstream.requestBody(sized).also(::jsonSize)
            "chat" -> sized
            else -> unsupported()
        }
    }

    fun open(params: JsonObject): JsonElement {
        fields(params, required = listOf("protocol", "model"), optional = listOf("session"))
        val protocol = protocolOf(params, streaming = true)
        val model = text(params, "model", MAX_MODEL_CHARS)
        if (params.containsKey("session")) text(params, "session", 1024)
        if (protocol != "anthropic") unsupported()
        synchronized(lock) {
            if (streams.size >= MAX_CONVERTERS) limited("单次调用协议转换器超过 8 个")
            val id = "wasm-convert-${++sequence}"
            streams[id] = Stream(id, model)
            return buildJsonObject { put("id", id) }
        }
    }

    fun push(params: JsonObject): JsonElement {
        fields(params, required = listOf("id", "data", "finish"), optional = emptyList())
        val id = text(params, "id", 80)
        val finish = (params["finish"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
            ?: bad("协议转换 finish 必须是布尔值")
        val encoded = (params["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: bad("协议转换 data 必须是 base64 文本")
        if (encoded.length > MAX_CHUNK_BYTES.divCeil3Times4()) limited("协议转换输入分片超过 64 KiB")
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            bad("协议转换输入不是有效 base64")
        }
        if (bytes.size > MAX_CHUNK_BYTES) limited("协议转换输入分片超过 64 KiB")
        if (finish && bytes.isNotEmpty()) bad("协议转换收尾必须传空数据，请先提交最后一片内容")
        val stream = synchronized(lock) { streams[id] }
            ?: throw PluginCallException(WireError("协议转换器不属于当前调用或已结束", code = "forbidden"))
        val output = stream.feed(bytes, finish)
        if (output.size > MAX_OUTPUT_BYTES) limited("协议转换结果超过 4 MiB 限制")
        if (finish) synchronized(lock) { streams.remove(id) }
        return buildJsonObject { put("data", JsonPrimitive(Base64.getEncoder().encodeToString(output))) }
    }

    fun close(params: JsonObject): JsonElement {
        fields(params, required = listOf("id"), optional = emptyList())
        val id = text(params, "id", 80)
        synchronized(lock) { streams.remove(id) }
        return JsonNull
    }

    // ───────────────────────────── 校验 ─────────────────────────────

    private fun fields(params: JsonObject, required: List<String>, optional: List<String>) {
        val keys = params.keys
        if (required.any { it !in keys } || keys.any { it !in required && it !in optional }) {
            bad("协议转换缺少参数或包含未声明字段")
        }
    }

    private fun text(params: JsonObject, key: String, max: Int): String {
        val value = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (value == null || value.length > max || value.any { it.isISOControl() }) {
            bad("协议转换文本字段无效或超过长度限制")
        }
        return value
    }

    private fun protocolOf(params: JsonObject, streaming: Boolean): String {
        val value = text(params, "protocol", 32)
        val supported = value == "chat" || value == "anthropic" || value == "responses" || (streaming && value == "gemini")
        if (!supported) unsupported()
        return value
    }

    private fun jsonSize(value: JsonElement) {
        if (value.toString().toByteArray(Charsets.UTF_8).size > MAX_OUTPUT_BYTES) {
            limited("协议转换请求或结果超过 4 MiB 限制")
        }
    }

    private fun bad(message: String): Nothing =
        throw PluginCallException(WireError(message, code = "bad_params"))

    private fun limited(message: String): Nothing =
        throw PluginCallException(WireError(message, code = "plugin_resource_limit"))

    private fun unsupported(): Nothing =
        throw PluginCallException(WireError("不支持指定的协议转换", code = "unsupported"))

    private fun Int.divCeil3Times4(): Int = ((this + 2) / 3) * 4

    // ───────────────────────────── 流转换 ─────────────────────────────

    private class Stream(val id: String, val model: String) {
        private val parser = SseByteParser()
        private val decoder = AnthropicUpstream.StreamDecoder()
        private val encoder = ChatStreamEncoder()
        private val chatId = "chatcmpl-convert-$id"
        private val created = System.currentTimeMillis() / 1000
        private val out = ByteArrayOutputStream()
        private var started = false
        private var finished = false
        private var failed = false
        private var usage: ProviderUsage? = null
        private var finishReason: String? = null
        private var inputBytes = 0L

        fun feed(bytes: ByteArray, finish: Boolean): ByteArray {
            if (finished) return ByteArray(0)
            inputBytes += bytes.size
            if (inputBytes > MAX_STREAM_BYTES) fail("单个协议转换流输入超过 64 MiB 限制")
            if (!failed) decodeFrames(parser.feed(bytes))
            if (finish) {
                if (!failed) decodeFrames(parser.finish())
                complete()
            }
            return out.toByteArray()
        }

        private fun decodeFrames(frames: List<SseFrame>) {
            for (frame in frames) {
                if (finished || failed) return
                val data = frame.data.trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val chunks = try {
                    decoder.decode(frame.event, data)
                } catch (error: PluginCallException) {
                    throw error
                } catch (error: Exception) {
                    fail(error.message ?: "协议转换收到无效的上游事件")
                    return
                }
                for (chunk in chunks) {
                    if (absorb(chunk)) continue
                    ensureStarted()
                    write(encoder.onChunk(chunk))
                }
            }
        }

        private fun absorb(chunk: ProviderChunk): Boolean = when (chunk) {
            is ProviderChunk.Usage -> {
                usage = ProviderUsage(
                    promptTokens = chunk.promptTokens ?: 0,
                    completionTokens = chunk.completionTokens ?: 0,
                    totalTokens = chunk.totalTokens ?: ((chunk.promptTokens ?: 0) + (chunk.completionTokens ?: 0)),
                    cacheReadTokens = chunk.cacheReadTokens ?: 0,
                    cacheCreationTokens = chunk.cacheCreationTokens ?: 0,
                )
                true
            }
            is ProviderChunk.Finish -> {
                finishReason = chunk.reason
                true
            }
            else -> false
        }

        private fun ensureStarted() {
            if (started) return
            started = true
            write(encoder.start(model, chatId, created))
        }

        private fun complete() {
            if (finished) return
            if (!failed) {
                for (chunk in decoder.closing()) {
                    if (absorb(chunk)) continue
                    ensureStarted()
                    write(encoder.onChunk(chunk))
                }
                ensureStarted()
                write(encoder.onCompleted(usage, finishReason ?: "stop"))
            }
            finished = true
        }

        private fun fail(message: String) {
            if (failed) return
            failed = true
            ensureStarted()
            val error = SseFrame(
                null,
                buildJsonObject {
                    put(
                        "error",
                        buildJsonObject {
                            put("message", JsonPrimitive(message))
                            put("type", JsonPrimitive("proxy_error"))
                        },
                    )
                }.toString(),
            )
            write(listOf(error, SseFrame(null, "[DONE]")))
        }

        private fun write(frames: List<SseFrame>) {
            for (frame in frames) out.write(frame.encode().toByteArray(Charsets.UTF_8))
        }
    }

    companion object {
        private const val MAX_CONVERTERS = 8
        private const val MAX_MODEL_CHARS = 512
        private const val MAX_CHUNK_BYTES = 64 * 1024
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
        private const val MAX_STREAM_BYTES = 64L * 1024 * 1024
    }
}
