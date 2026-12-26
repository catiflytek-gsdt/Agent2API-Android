package com.agent2api.http

import com.agent2api.core.AccountSelector
import com.agent2api.core.GatewayError
import com.agent2api.core.ResolvedModel
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.UpstreamErrorClass
import com.agent2api.provider.UpstreamException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * 「原样透传型」入口共用的账号调度骨架（`/v1/embeddings`、`/v1/rerank`、`/v1/images/generations` 等）。
 *
 * 与 [GatewayPipeline] 的对话转发语义一致：优先级选号 → 上游 429 记冷却换号 → 401 刷新凭证
 * 重试一次 → 其它错误原样透传。区别只有两点：
 *  1. 没有流式，也没有「中性化重试」（嵌入/重排请求里没有可中性化的对话提示词）；
 *  2. 成功结果是**上游原始 JSON 体**，不做协议翻译。
 *
 * 入口自己只负责：校验请求、解析模型、记账。转发细节都在这里，避免每个入口复制一遍
 * failover 逻辑。
 */
internal class PassthroughForwarder(
    private val deps: GatewayDeps,
    private val config: ServerConfig,
    private val pipeline: GatewayPipeline,
) {

    private val selector = AccountSelector(deps.accounts, deps.cooldowns)

    suspend fun <T> forward(
        payload: JsonObject,
        resolved: ResolvedModel,
        requestId: String,
        nowMs: Long,
        tracker: AttemptTracker,
        label: String,
        supports: (ProviderAdapter, ProviderConfig) -> Boolean,
        send: suspend (ProviderAdapter, ProviderContext, JsonObject) -> T,
    ): T {
        var unsupported: GatewayError? = null
        var lastExhausted: GatewayError? = null

        for (target in resolved.targets) {
            val adapter = deps.providers.byId(target.provider)
                ?: throw GatewayError.providerUnavailable(target.provider)
            val providerConfig = deps.configs.get(target.provider)
            if (!providerConfig.enabled) throw GatewayError.providerUnavailable(target.provider)

            if (!supports(adapter, providerConfig)) {
                unsupported = GatewayError(
                    501,
                    "模型 '${resolved.model}' 的 Provider「${target.provider}」不支持${label}接口",
                    code = "not_implemented",
                )
                continue
            }

            val excluded = mutableSetOf<Long>()
            var attempted = false
            var tokenRefreshed = false
            var attemptError: GatewayError? = null

            while (true) {
                val candidate = selector.candidates(target.provider, target.upstreamModel, excluded, nowMs).firstOrNull()
                if (candidate == null) {
                    lastExhausted = pipeline.exhaustedError(target.provider, attempted = attempted, nowMs = nowMs)
                    break
                }

                tracker.provider = adapter.metadata.id.value
                tracker.accountId = candidate.id
                tracker.attempts += 1
                attempted = true

                val ctx = ProviderContext(
                    accountId = candidate.id,
                    credentials = ProviderCredentials(candidate.account.credentials),
                    config = providerConfig,
                    upstreamModel = target.upstreamModel,
                    requestId = requestId,
                    nowMs = nowMs,
                )

                try {
                    return try {
                        withTimeout(config.nonStreamTimeoutMillis) { send(adapter, ctx, payload) }
                    } catch (_: TimeoutCancellationException) {
                        throw GatewayError(504, "非流式响应超时（${config.nonStreamTimeoutMillis / 1000} 秒）")
                    }
                } catch (upstream: UpstreamException) {
                    val classified = adapter.classifyError(upstream.status, upstream.body, upstream.headers)
                    val message = classified.messageOf()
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

                        // 没有可重试的「中性化」改写：内容拦截与致命错误都原样透传。
                        is UpstreamErrorClass.ContentBlocked -> throw attemptError
                        is UpstreamErrorClass.Fatal -> throw attemptError
                    }
                }
            }
        }

        throw unsupported ?: lastExhausted ?: GatewayError.noAccounts()
    }

    private fun UpstreamErrorClass.messageOf(): String? = when (this) {
        is UpstreamErrorClass.QuotaLimited -> message
        is UpstreamErrorClass.TokenExpired -> message
        is UpstreamErrorClass.ContentBlocked -> message
        is UpstreamErrorClass.Fatal -> message
    }

    private fun UpstreamErrorClass.upstreamCode(): Long? = when (this) {
        is UpstreamErrorClass.QuotaLimited -> upstreamCode
        is UpstreamErrorClass.ContentBlocked -> upstreamCode
        is UpstreamErrorClass.Fatal -> upstreamCode
        is UpstreamErrorClass.TokenExpired -> null
    }
}
