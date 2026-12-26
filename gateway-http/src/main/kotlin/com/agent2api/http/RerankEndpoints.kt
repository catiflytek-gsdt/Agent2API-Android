package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.int
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.provider.RerankRequest
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Rerank 重排入口（源 `api/rerank.rs`）：`POST /v1/rerank`。
 *
 * 与嵌入入口同构：校验 → 解析模型 → [PassthroughForwarder] 选号透传原始响应体。
 * 校验规则逐条对齐源项目 `validate`，包括多模态 `query`/`documents` 与各项可选的
 * `top_n`、`return_documents`、`instruction`、`max_chunks_per_doc`、`overlap_tokens`、
 * `rank_fields`、`user`。
 */
class RerankEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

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
                label = "重排（Rerank）",
                supports = { adapter, providerConfig -> adapter.supportsRerank(providerConfig) },
                send = { adapter, ctx, p -> adapter.rerank(RerankRequest(p, ctx.upstreamModel), ctx) },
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

    // ───────────────────────── 请求校验（对齐源 rerank.rs::validate） ─────────────────────────

    /** 校验并入位规范化的 `model`（去首尾空白）。 */
    internal fun validate(payload: JsonObject): JsonObject {
        val normalizedModel = payload.str("model")?.trim().orEmpty()
        if (normalizedModel.isEmpty()) throw GatewayError.badRequest("model 必须是非空字符串")
        if (normalizedModel.length > MAX_MODEL_CHARS) {
            throw GatewayError.badRequest("model 最多 $MAX_MODEL_CHARS 个字符")
        }

        validateQuery(payload["query"])
        validateDocuments(payload["documents"])

        val topN = payload["top_n"]?.takeIf { it !is JsonNull }
        if (topN != null && (topN.longOrNull() ?: 0) < 1) {
            throw GatewayError.badRequest("top_n 必须是大于 0 的整数")
        }

        val returnDocuments = payload["return_documents"]?.takeIf { it !is JsonNull }
        if (returnDocuments != null && (returnDocuments as? JsonPrimitive)?.isString != false) {
            throw GatewayError.badRequest("return_documents 必须是布尔值")
        }

        val instruction = payload["instruction"]?.takeIf { it !is JsonNull }
        if (instruction != null && (instruction as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("instruction 必须是字符串")
        }

        val maxChunks = payload["max_chunks_per_doc"]?.takeIf { it !is JsonNull }
        if (maxChunks != null && (maxChunks.longOrNull() ?: 0) < 1) {
            throw GatewayError.badRequest("max_chunks_per_doc 必须是大于 0 的整数")
        }

        val overlap = payload["overlap_tokens"]?.takeIf { it !is JsonNull }
        if (overlap != null && (overlap.longOrNull() ?: -1) < 0) {
            throw GatewayError.badRequest("overlap_tokens 必须是非负整数")
        }

        val rankFields = payload["rank_fields"]?.takeIf { it !is JsonNull }
        if (rankFields != null) {
            val valid = rankFields is JsonArray && rankFields.isNotEmpty() && rankFields.all { item ->
                (item as? JsonPrimitive)?.isString == true && item.content.isNotBlank()
            }
            if (!valid) throw GatewayError.badRequest("rank_fields 必须是非空字符串数组")
        }

        val user = payload["user"]?.takeIf { it !is JsonNull }
        if (user != null && (user as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("user 必须是字符串")
        }

        return payload.copyWith("model", JsonPrimitive(normalizedModel))
    }

    private fun validateQuery(query: JsonElement?) {
        when (query) {
            is JsonPrimitive -> {
                if (!query.isString) throw GatewayError.badRequest("query 必须是非空字符串、多模态对象或非空数组")
                if (query.content.isEmpty()) throw GatewayError.badRequest("query 不能为空字符串")
            }

            is JsonObject -> if (query.isEmpty()) throw GatewayError.badRequest("query 对象不能为空")

            is JsonArray -> {
                if (query.isEmpty()) throw GatewayError.badRequest("query 数组不能为空")
                query.forEach { validateBlock(it, "query") }
            }

            else -> throw GatewayError.badRequest("query 必须是非空字符串、多模态对象或非空数组")
        }
    }

    private fun validateDocuments(documents: JsonElement?) {
        if (documents !is JsonArray) throw GatewayError.badRequest("documents 必须是非空数组")
        if (documents.isEmpty()) throw GatewayError.badRequest("documents 不能为空数组")

        for (doc in documents) {
            when (doc) {
                is JsonPrimitive -> {
                    if (!doc.isString) throw GatewayError.badRequest("documents 每项必须是非空字符串、非空对象或非空内容块数组")
                    if (doc.content.isEmpty()) throw GatewayError.badRequest("documents 中的文本项不能为空")
                }

                is JsonObject -> if (doc.isEmpty()) throw GatewayError.badRequest("documents 中的对象项不能为空")

                is JsonArray -> {
                    if (doc.isEmpty()) throw GatewayError.badRequest("documents 中的多模态内容数组不能为空")
                    doc.forEach { validateBlock(it, "documents") }
                }

                else -> throw GatewayError.badRequest("documents 每项必须是非空字符串、非空对象或非空内容块数组")
            }
        }
    }

    private fun validateBlock(item: JsonElement, field: String) {
        when (item) {
            is JsonPrimitive -> {
                if (!item.isString) throw GatewayError.badRequest("$field 数组元素必须是非空字符串或非空多模态对象")
                if (item.content.isEmpty()) throw GatewayError.badRequest("$field 中的文本项不能为空")
            }

            is JsonObject -> if (item.isEmpty()) throw GatewayError.badRequest("$field 中的对象项不能为空")

            else -> throw GatewayError.badRequest("$field 数组元素必须是非空字符串或非空多模态对象")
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
                    protocol = "rerank",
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

    private fun JsonElement.longOrNull(): Long? = (this as? JsonPrimitive)?.content?.toLongOrNull()

    companion object {
        const val MAX_MODEL_CHARS = 256
    }
}
