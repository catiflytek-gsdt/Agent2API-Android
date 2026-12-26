package com.agent2api.http

import com.agent2api.core.AccountSelector
import com.agent2api.core.GatewayError
import com.agent2api.core.GatewayJson
import com.agent2api.core.ResolvedModel
import com.agent2api.core.copyWith
import com.agent2api.core.str
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ProviderChunk
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ProviderResponse
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 一次转发成功的结果：非流式拿到完整响应，流式拿到尚未开始收集的 chunk 流。 */
sealed interface ChatOutcome {
    data class NonStream(val model: String, val response: ProviderResponse) : ChatOutcome

    /**
     * 流式结果。
     *
     * [chunks] 是**已建立上游连接、状态码已判定为 2xx** 的冷流（见 [com.agent2api.provider.ProviderAdapter.streamChat]
     * 契约）；错误帧只会在流中途出现，此时响应头已经发出，无法再 failover。
     */
    data class Stream(val model: String, val chunks: Flow<ProviderChunk>) : ChatOutcome
}

/** 一次转发过程的可观测信息，供请求日志使用。 */
class AttemptTracker {
    var provider: String = ""
    var accountId: Long = 0L
    var attempts: Int = 0
}

/**
 * 账号级 failover 流水线（源 `core/rotate.rs` + `api/pipeline.rs`）。
 *
 * 顺序：候选账号按 priority 选 → 调 provider → 按上游错误分类处理：
 *  - `QuotaLimited`：对该 (账号, 上游真名) 记冷却、排除该账号、换下一个；
 *  - `TokenExpired`：刷新凭证（落库）后同账号重试一次，失败再排除；
 *  - `ContentBlocked`：换该 provider 的最小中性提示词、同账号重发一次；
 *  - `Fatal`：原样透传，不再尝试其它账号。
 * 一个 target 的账号全部用尽时换下一个 target；全部 target 用尽后抛 429/503。
 */
class GatewayPipeline(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val selector = AccountSelector(deps.accounts, deps.cooldowns)

    suspend fun forward(
        request: ChatRequest,
        resolved: ResolvedModel,
        requestId: String,
        nowMs: Long,
        tracker: AttemptTracker,
    ): ChatOutcome {
        var lastExhausted: GatewayError? = null

        for (target in resolved.targets) {
            val adapter = deps.providers.byId(target.provider)
                ?: throw GatewayError.providerUnavailable(target.provider)
            val providerConfig = deps.configs.get(target.provider)
            if (!providerConfig.enabled) throw GatewayError.providerUnavailable(target.provider)

            var current = request.copy(
                model = target.upstreamModel,
                payload = request.payload.copyWith("model", JsonPrimitive(target.upstreamModel)),
            )
            val excluded = mutableSetOf<Long>()
            var tokenRefreshed = false
            var neutralized = false
            var attemptError: GatewayError? = null

            while (true) {
                val candidate = selector.candidates(target.provider, target.upstreamModel, excluded, nowMs).firstOrNull()
                if (candidate == null) {
                    lastExhausted = exhaustedError(target.provider, attempted = excluded.isNotEmpty(), nowMs = nowMs)
                    break
                }

                tracker.provider = adapter.metadata.id.value
                tracker.accountId = candidate.id
                tracker.attempts += 1

                val ctx = ProviderContext(
                    accountId = candidate.id,
                    credentials = ProviderCredentials(candidate.account.credentials),
                    config = providerConfig,
                    upstreamModel = target.upstreamModel,
                    requestId = requestId,
                    nowMs = nowMs,
                )

                try {
                    return if (current.stream) {
                        ChatOutcome.Stream(resolved.model, adapter.streamChat(current, ctx))
                    } else {
                        val response = try {
                            withTimeout(config.nonStreamTimeoutMillis) { adapter.chatCompletion(current, ctx) }
                        } catch (_: TimeoutCancellationException) {
                            throw GatewayError(504, "非流式响应超时（${config.nonStreamTimeoutMillis / 1000} 秒）")
                        }
                        ChatOutcome.NonStream(resolved.model, response)
                    }
                } catch (upstream: UpstreamException) {
                    val classified = adapter.classifyError(upstream.status, upstream.body, upstream.headers)
                    val classifiedMessage = when (classified) {
                        is UpstreamErrorClass.QuotaLimited -> classified.message
                        is UpstreamErrorClass.TokenExpired -> classified.message
                        is UpstreamErrorClass.ContentBlocked -> classified.message
                        is UpstreamErrorClass.Fatal -> classified.message
                    }
                    val message = classifiedMessage
                        ?: providerErrorMessage(upstream.body)
                        ?: upstream.message?.takeIf { it.isNotBlank() }
                        ?: "upstream error (${upstream.status})"
                    attemptError = GatewayError(
                        status = upstream.status,
                        message = message,
                        retryAfterSeconds = upstream.retryAfterSeconds,
                        upstreamCode = classified.upstreamCode(),
                    )

                    when (classified) {
                        is UpstreamErrorClass.QuotaLimited -> {
                            val retryMs = classified.retryAfterSeconds?.times(1000)
                                ?: classified.resetAt?.let { it - nowMs }
                            selector.markCooldown(candidate.id, target.upstreamModel, retryMs, message, nowMs)
                            excluded += candidate.id
                        }

                        is UpstreamErrorClass.TokenExpired -> {
                            val refreshed = if (tokenRefreshed) null else {
                                try {
                                    adapter.refreshCredentials(ctx.credentials, providerConfig)
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            if (refreshed != null) {
                                tokenRefreshed = true
                                deps.accounts.updateCredentials(candidate.id, refreshed.fields)
                            } else {
                                excluded += candidate.id
                            }
                        }

                        is UpstreamErrorClass.ContentBlocked -> {
                            val neutral = if (neutralized) null else adapter.neutralizeForRetry(current)
                            if (neutral != null) {
                                neutralized = true
                                current = neutral
                            } else {
                                throw attemptError
                            }
                        }

                        is UpstreamErrorClass.Fatal -> throw attemptError
                    }
                }
            }
        }

        throw lastExhausted ?: GatewayError.noAccounts()
    }

    /**
     * 账号用尽时的错误。
     *
     * 文案与源 `rotate.rs` 对齐：
     *  - 还在尝试前的「全账号冷却」→ 429 `routing_cooldown`「当前路由对象处于冷却期，最早 … 恢复；未提前重发」；
     *  - 尝试后全部 429 → 429「所有账号均已禁用，无账号可转发：请在账号页启用至少一个账号」；
     *  - 没有任何账号 / 全被禁用 → 503。
     */
    /** 供其它入口（如 Embeddings）复用同一套「账号用尽」文案。 */
    internal fun exhaustedError(provider: String, attempted: Boolean, nowMs: Long): GatewayError {
        val all = deps.accounts.listAccounts()
        val providerAccounts = all.filter { it.provider.equals(provider, ignoreCase = true) }
        if (providerAccounts.isEmpty()) {
            return if (all.isEmpty()) GatewayError.noAccounts() else GatewayError.noAccountsForProvider(provider)
        }
        val enabled = providerAccounts.filter { it.enabled }
        if (enabled.isEmpty()) return GatewayError.noAccounts()

        val earliest = deps.cooldowns.active(nowMs)
            .filter { entry -> enabled.any { it.id == entry.accountId } }
            .minOfOrNull { it.untilMs }
            ?: (nowMs + AccountSelector.DEFAULT_COOLDOWN_MS)
        val retrySeconds = ((earliest - nowMs).coerceAtLeast(1L) + 999) / 1000

        return if (!attempted) {
            GatewayError(
                429,
                "当前路由对象处于冷却期，最早 ${GatewayError.formatResetAtText(earliest)} 恢复；未提前重发",
                code = "routing_cooldown",
                retryAfterSeconds = retrySeconds,
            )
        } else {
            GatewayError(
                429,
                "所有账号均已禁用，无账号可转发：请在账号页启用至少一个账号",
                code = "routing_cooldown",
                retryAfterSeconds = retrySeconds,
            )
        }
    }

    private fun UpstreamErrorClass.upstreamCode(): Long? = when (this) {
        is UpstreamErrorClass.QuotaLimited -> upstreamCode
        is UpstreamErrorClass.ContentBlocked -> upstreamCode
        is UpstreamErrorClass.Fatal -> upstreamCode
        is UpstreamErrorClass.TokenExpired -> null
    }

    private fun providerErrorMessage(body: String): String? {
        val root = runCatching { GatewayJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val error = root["error"] as? JsonObject ?: root
        return error.str("message")
    }
}
