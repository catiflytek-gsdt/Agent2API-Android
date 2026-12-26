package com.agent2api.service.plugin

import com.agent2api.core.GatewayJson
import com.agent2api.core.UsageFields
import com.agent2api.core.mergeUsage
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ChatRequestPlan
import com.agent2api.provider.ModelDescriptor
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderCapabilities
import com.agent2api.provider.ProviderCategory
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderId
import com.agent2api.provider.ProviderMetadata
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.ProviderUsage
import com.agent2api.provider.ToolCall
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import com.agent2api.provider.ValidationResult
import dev.agent2api.provider.wasm.PluginCallException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把 WASM 提供商插件包装成网关的 [ProviderAdapter]。
 *
 * 请求构造、鉴权与上游传输全部由插件完成；宿主只提供 `http.*` / `store.*` 等能力与流式接收端。
 * 插件回传的是**上游原始字节**，本适配器支持 OpenAI Chat SSE（`data: {...}` 帧）与一次性 JSON 两种形态。
 */
class WasmProviderAdapter(
    private val providerId: String,
    private val label: String,
    private val manager: PluginManager,
) : ProviderAdapter {

    override val metadata: ProviderMetadata = ProviderMetadata(
        id = ProviderId(providerId),
        displayName = label,
        category = ProviderCategory.AGENT,
        capabilities = ProviderCapabilities(
            streaming = true,
            tools = true,
            vision = true,
            reasoning = true,
            usage = true,
            webLogin = true,
        ),
    )

    override suspend fun listModels(ctx: ProviderContext): List<ModelDescriptor> =
        parseModels(
            manager.invoke(
                providerId,
                "models.list",
                buildJsonObject {
                    put("provider", providerId)
                    put("account", ctx.accountId.toString())
                },
                ctx.accountId,
            ),
        )

    override suspend fun validateCredentials(credentials: ProviderCredentials, config: ProviderConfig): ValidationResult =
        ValidationResult(true)

    override suspend fun buildChatRequest(req: ChatRequest, ctx: ProviderContext): ChatRequestPlan =
        throw UnsupportedOperationException("WASM 插件的请求由插件自行构造")

    override suspend fun streamChat(req: ChatRequest, ctx: ProviderContext): Flow<ProviderChunk> {
        val opened = open(req, ctx)
        return channelFlow {
            opened.buffered.forEach { send(it) }
            for (chunk in opened.chunks) send(chunk)
        }
    }

    override suspend fun chatCompletion(req: ChatRequest, ctx: ProviderContext): ProviderResponse {
        val opened = open(req, ctx)
        val aggregator = ChatAggregator()
        opened.buffered.forEach(aggregator::accept)
        for (chunk in opened.chunks) aggregator.accept(chunk)
        return aggregator.response()
    }

    override fun classifyError(status: Int, body: String, headers: Map<String, String>): UpstreamErrorClass = when {
        status == 429 -> UpstreamErrorClass.QuotaLimited(status = 429, message = messageOf(body))
        status == 401 || status == 403 -> UpstreamErrorClass.TokenExpired(status = status, message = messageOf(body))
        else -> UpstreamErrorClass.Fatal(status = status, message = messageOf(body))
    }

    private fun messageOf(body: String): String? = runCatching {
        val root = GatewayJson.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
        val error = root["error"] as? JsonObject ?: root
        (error["message"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()

    // ── 一次插件调用的启动：等首帧/首字节或错误到达，再返回 ─────────────

    private inner class Opened(
        val buffered: List<ProviderChunk>,
        val chunks: Channel<ProviderChunk>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callCounter = AtomicInteger()

    private suspend fun open(req: ChatRequest, ctx: ProviderContext): Opened {
        val queue = Channel<ProviderChunk>(Channel.UNLIMITED)
        val signal = CompletableDeferred<Throwable?>()
        val buffered = ArrayList<ProviderChunk>()
        val bodyText = StringBuilder()
        val status = AtomicInteger(200)
        val sink = object : PluginStreamSink {
            override fun onHead(statusCode: Int, headers: Map<String, String>) {
                status.set(statusCode)
                if (!signal.isCompleted) signal.complete(null)
            }

            override fun onBytes(bytes: ByteArray) {
                if (!signal.isCompleted) signal.complete(null)
                if (status.get() >= 400) {
                    bodyText.append(String(bytes, Charsets.UTF_8))
                    return
                }
                val parsed = ChatSseParser.parse(String(bytes, Charsets.UTF_8))
                for (chunk in parsed.chunks) {
                    if (signal.isCompleted) queue.trySend(chunk) else buffered += chunk
                }
            }
        }

        val params = buildJsonObject {
            put("provider", providerId)
            put("account", "")
            put("body", req.payload)
            putJsonObject("headers") { put("content-type", "application/json") }
            put("stream", true)
            put("wire_model", req.model)
            put("reasoning", "")
        }

        scope.launch {
            try {
                manager.invoke(providerId, "chat", params, ctx.accountId, sink)
                if (!signal.isCompleted) signal.complete(null)
                queue.close()
            } catch (error: Throwable) {
                if (!signal.isCompleted) signal.complete(error)
                queue.close(error)
            }
        }

        val timeout = withTimeoutOrNull(120_000L) { signal.await() }
        if (timeout == null && !signal.isCompleted) {
            throw UpstreamException(504, "插件上游响应超时（120 秒）")
        }
        signal.await()?.let { throw toUpstream(it) }

        val current = status.get()
        if (current >= 400) {
            // 上游错误：先把响应正文收齐再分类（与源 `upstream` 的错误分类路径一致）。
            withTimeoutOrNull(60_000L) {
                for (ignored in queue) {
                    if (bodyText.length > 256 * 1024) break
                }
            }
            throw UpstreamException(current, bodyText.toString())
        }
        return Opened(buffered.toList(), queue)
    }

    private fun toUpstream(error: Throwable): UpstreamException {
        if (error is PluginCallException) {
            val wire = error.error
            val status = wire.status ?: if (wire.code == "unsupported") 501 else 502
            return UpstreamException(
                status = status,
                body = GatewayJson.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        putJsonObject("error") {
                            put("message", wire.message)
                            wire.code?.let { put("code", it) }
                        }
                    },
                ),
                retryAfterSeconds = wire.resetAt?.let { reset ->
                    ((reset - System.currentTimeMillis()).coerceAtLeast(0L) + 999) / 1000
                },
            )
        }
        return UpstreamException(502, error.message ?: error.javaClass.simpleName)
    }

    private fun parseModels(result: JsonElement): List<ModelDescriptor> {
        val container = (result as? JsonObject)
            ?.let { it["models"] ?: it["data"] }
        val items: JsonArray = when {
            result is JsonArray -> result
            container is JsonArray -> container
            container is JsonObject -> (container["models"] as? JsonArray ?: JsonArray(emptyList()))
            else -> JsonArray(emptyList())
        }
        return items.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] ?: obj["model"] ?: obj["name"])?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            ModelDescriptor(
                id = id,
                upstreamId = (obj["wire_model"] as? JsonPrimitive)?.contentOrNull ?: id,
                displayName = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: id,
            )
        }
    }
}

/** 把上游 Chat SSE 累积成网关的 [ProviderChunk] 序列。 */
internal object ChatSseParser {

    class Result(val chunks: List<ProviderChunk>)

    fun parse(text: String): Result {
        val result = ArrayList<ProviderChunk>()
        for (raw in text.split("\n")) {
            val line = raw.trimEnd('\r').trim()
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val obj = runCatching { GatewayJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
            (obj["usage"] as? JsonObject)?.let { usage ->
                result += ProviderChunk.Usage(
                    promptTokens = (usage["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                    completionTokens = (usage["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                    totalTokens = (usage["total_tokens"] as? JsonPrimitive)?.intOrNull,
                    cacheReadTokens = UsageFields.cacheRead(usage).takeIf { it > 0 },
                    cacheCreationTokens = UsageFields.cacheCreation(usage).takeIf { it > 0 },
                )
            }
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            (choice["delta"] as? JsonObject)?.let { delta ->
                ((delta["reasoning_content"] ?: delta["reasoning"]) as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?.let { result += ProviderChunk.Reasoning(it) }
                (delta["content"] as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotEmpty() }
                    ?.let { result += ProviderChunk.Text(it) }
                (delta["tool_calls"] as? JsonArray)?.forEach { call ->
                    val item = call as? JsonObject ?: return@forEach
                    val function = item["function"] as? JsonObject
                    result += ProviderChunk.ToolCallDelta(
                        index = (item["index"] as? JsonPrimitive)?.intOrNull ?: 0,
                        id = (item["id"] as? JsonPrimitive)?.contentOrNull,
                        name = (function?.get("name") as? JsonPrimitive)?.contentOrNull,
                        argumentsDelta = (function?.get("arguments") as? JsonPrimitive)?.contentOrNull,
                    )
                }
            }
            (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.let {
                result += ProviderChunk.Finish(it)
            }
        }
        return Result(result)
    }
}

/** 把 chunk 序列聚合成一次非流式响应。 */
internal class ChatAggregator {
    private val content = StringBuilder()
    private val reasoning = StringBuilder()
    private val tools = TreeMap<Int, MutableToolCall>()
    private var finishReason: String? = null
    private var usage: ProviderUsage? = null

    private class MutableToolCall {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    fun accept(chunk: ProviderChunk) {
        when (chunk) {
            is ProviderChunk.Text -> content.append(chunk.text)
            is ProviderChunk.Reasoning -> reasoning.append(chunk.text)
            is ProviderChunk.ToolCallDelta -> {
                val call = tools.getOrPut(chunk.index) { MutableToolCall() }
                chunk.id?.let { call.id = it }
                chunk.name?.let { call.name = it }
                chunk.argumentsDelta?.let { call.arguments.append(it) }
            }
            is ProviderChunk.Usage -> usage = mergeUsage(usage, chunk)
            is ProviderChunk.Finish -> finishReason = chunk.reason
        }
    }

    fun response(): ProviderResponse = ProviderResponse(
        content = content.toString().takeIf { it.isNotEmpty() },
        reasoning = reasoning.toString().takeIf { it.isNotEmpty() },
        toolCalls = tools.entries.map { (index, call) ->
            ToolCall(id = call.id, name = call.name, arguments = call.arguments.toString(), index = index)
        },
        finishReason = finishReason,
        usage = usage,
    )
}
