package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.int
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.provider.EmbeddingsRequest
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * OpenAI Embeddings 入口（源 `api/embeddings.rs`）：`POST /v1/embeddings`。
 *
 * 职责只有三件事：**校验请求**（源 `validate` 的同一套规则）、**按目录选账号**（复用
 * [PassthroughForwarder] 的优先级 + 冷却 + failover）、**原样透传上游响应体**。
 * 协议翻译一律不做 —— 嵌入响应里 `data[].embedding` 可能是 float 数组也可能是 base64，
 * 重写反而会破坏 `encoding_format` 语义。
 */
class EmbeddingEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    suspend fun create(call: ApplicationCall) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var auth: AuthContext? = null

        try {
            val authContext = call.authenticate(deps).also { auth = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            if (parsed !is JsonObject) throw GatewayError.badRequest("请求体必须是 JSON 对象")
            // 校验会就地规范化 model（去空白），与源项目一致。
            val payload = validate(parsed)

            val resolved = deps.catalogProvider.current().resolve(payload.str("model"))
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val body = forwarder.forward(
                payload = payload,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = "嵌入（Embeddings）",
                supports = { adapter, providerConfig -> adapter.supportsEmbeddings(providerConfig) },
                send = { adapter, ctx, p -> adapter.embeddings(EmbeddingsRequest(p, ctx.upstreamModel), ctx) },
            )
            call.respondJson(200, body)
            record(requestId, startedAt, model, tracker, true, 200, body, null, auth)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, tracker, false, error.safeStatus, null, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, tracker, false, 499, null, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, tracker, false, 500, null, error, auth)
            call.respondGatewayError(error)
        }
    }

    // ───────────────────────── 请求校验（对齐源 embeddings.rs::validate） ─────────────────────────

    /** 校验并入位规范化的 `model`（去首尾空白），规则与源项目逐条一致。 */
    internal fun validate(payload: JsonObject): JsonObject {
        val normalizedModel = payload.str("model")?.trim().orEmpty()
        if (normalizedModel.isEmpty()) throw GatewayError.badRequest("model 必须是非空字符串")
        if (normalizedModel.length > MAX_MODEL_CHARS) {
            throw GatewayError.badRequest("model 最多 $MAX_MODEL_CHARS 个字符")
        }

        when (val input = payload["input"]) {
            is JsonPrimitive -> if (input.isString) {
                if (input.content.isEmpty()) throw GatewayError.badRequest("input 不能为空字符串")
            } else {
                throw GatewayError.badRequest("input 必须是非空字符串、多模态对象或非空数组")
            }

            is JsonObject -> if (input.isEmpty()) throw GatewayError.badRequest("input 对象不能为空")

            is JsonArray -> {
                if (input.isEmpty()) throw GatewayError.badRequest("input 数组不能为空")
                input.forEach { validateInputItem(it) }
            }

            else -> throw GatewayError.badRequest("input 必须是非空字符串、多模态对象或非空数组")
        }

        val format = payload["encoding_format"]
        if (format != null && format !is JsonNull) {
            val text = (format as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (text !in ENCODING_FORMATS) throw GatewayError.badRequest("encoding_format 必须是 float 或 base64")
        }

        val dimensions = payload["dimensions"]
        if (dimensions != null && dimensions !is JsonNull) {
            val value = (dimensions as? JsonPrimitive)?.content?.toIntOrNull()
            if (value == null || value < 1) throw GatewayError.badRequest("dimensions 必须是正整数")
        }

        val user = payload["user"]
        if (user != null && user !is JsonNull && (user as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("user 必须是字符串")
        }

        return payload.copyWith("model", JsonPrimitive(normalizedModel))
    }

    private fun validateInputItem(item: JsonElement) {
        when (item) {
            is JsonPrimitive -> {
                if (item.isString) {
                    if (item.content.isEmpty()) throw GatewayError.badRequest("input 数组中的文本项不能为空")
                    return
                }
                if (item.intOrNull() != null) return
                throw GatewayError.badRequest("input 数组元素必须是有效字符串、多模态对象或 token 整数")
            }

            is JsonObject -> {
                if (item.isEmpty()) throw GatewayError.badRequest("input 数组中的对象项不能为空")
                return
            }

            is JsonArray -> {
                if (item.isEmpty() || item.any { (it as? JsonPrimitive)?.intOrNull() == null }) {
                    throw GatewayError.badRequest("input 数组元素必须是有效字符串、多模态对象或 token 整数")
                }
                return
            }

            else -> throw GatewayError.badRequest("input 数组元素必须是有效字符串、多模态对象或 token 整数")
        }
    }

    // ───────────────────────── 记账 ─────────────────────────

    private fun record(
        requestId: String,
        startedAt: Long,
        model: String,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        body: JsonObject?,
        error: GatewayError?,
        auth: AuthContext?,
    ) {
        val usage = body?.obj("usage")
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = "embeddings",
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = false,
                    success = success,
                    status = status,
                    promptTokens = usage?.int("prompt_tokens") ?: 0,
                    totalTokens = usage?.int("total_tokens") ?: (usage?.int("prompt_tokens") ?: 0),
                    durationMs = (deps.clock() - startedAt).coerceAtLeast(0),
                    errorType = error?.errorType,
                    errorMessage = error?.message,
                    attempts = tracker.attempts.coerceAtLeast(1),
                    apiKeyId = auth?.keyId ?: 0,
                    apiKeyName = auth?.keyName ?: "",
                ).normalized(),
            )
        }
    }

    private fun JsonElement.intOrNull(): Int? = (this as? JsonPrimitive)?.content?.toIntOrNull()

    companion object {
        const val MAX_MODEL_CHARS = 256
        private val ENCODING_FORMATS = setOf("float", "base64")
    }
}
