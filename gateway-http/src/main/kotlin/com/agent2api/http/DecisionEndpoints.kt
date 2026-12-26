package com.agent2api.http

import com.agent2api.core.DecisionProtocolCodec
import com.agent2api.core.DecisionProtocolException
import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.int
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.provider.DecisionProtocol
import com.agent2api.provider.DecisionRequest
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * 决策模型入口（源 `api/decisions.rs`）：`POST /v1/decisions` 与 `POST /v1/systemone`。
 *
 * 客户端协议由路由决定；上游协议由 Provider 配置（`upstreamProtocol`）决定。
 * 两者不一致时由适配器做双向协议翻译，网关层只负责校验、选号、透传与记账。
 */
class DecisionEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    /** `POST /v1/decisions`。 */
    suspend fun createDecisions(call: ApplicationCall) = handle(call, DecisionProtocol.DECISIONS)

    /** `POST /v1/systemone`。 */
    suspend fun createSystemOne(call: ApplicationCall) = handle(call, DecisionProtocol.SYSTEM_ONE)

    private suspend fun handle(call: ApplicationCall, clientProtocol: DecisionProtocol) {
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
            val payload = validate(clientProtocol, parsed)

            val resolved = deps.catalogProvider.current().resolve(payload.str("model"))
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val label = when (clientProtocol) {
                DecisionProtocol.DECISIONS -> "决策（Decisions）"
                DecisionProtocol.SYSTEM_ONE -> "决策（System One）"
            }
            val body = forwarder.forward(
                payload = payload,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = label,
                supports = { adapter, providerConfig -> adapter.supportsDecisions(providerConfig) },
                send = { adapter, ctx, p ->
                    adapter.decisions(DecisionRequest(p, ctx.upstreamModel, clientProtocol), ctx)
                },
            )
            call.respondJson(200, body)
            record(requestId, startedAt, model, clientProtocol, tracker, true, 200, body, null, auth)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, clientProtocol, tracker, false, error.safeStatus, null, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, clientProtocol, tracker, false, 499, null, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, clientProtocol, tracker, false, 500, null, error, auth)
            call.respondGatewayError(error)
        }
    }

    /** 校验并入位规范化请求体（对齐源 `protocol/decisions.rs::validate`）。 */
    internal fun validate(protocol: DecisionProtocol, payload: JsonObject): JsonObject = try {
        DecisionProtocolCodec.validate(protocol, payload)
    } catch (error: DecisionProtocolException) {
        throw GatewayError.badRequest(error.message ?: "决策请求校验失败")
    }

    private fun record(
        requestId: String,
        startedAt: Long,
        model: String,
        clientProtocol: DecisionProtocol,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        body: JsonObject?,
        error: GatewayError?,
        auth: AuthContext?,
    ) {
        val usage = body?.obj("usage")
        val input = usage?.int("input_tokens") ?: usage?.int("prompt_tokens") ?: 0
        val output = usage?.int("output_tokens") ?: usage?.int("completion_tokens") ?: 0
        val total = usage?.int("total_tokens") ?: (input + output)
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = clientProtocol.wire,
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = false,
                    success = success,
                    status = status,
                    promptTokens = input,
                    totalTokens = total,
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
}
