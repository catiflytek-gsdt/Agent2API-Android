package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 网关统一错误：与源项目 `errors.rs` 的 OpenAI 风格 `{ "error": { message, type, ... } }` 对齐。
 *
 * 分类规则照抄源项目，不做「顺手修复」：
 *  - 429 或上游业务码 6004 → `rate_limit_exceeded`（可附 reset_at / reset_at_text）
 *  - 401 → `authentication_error`（鉴权中间件自己的 401 走 [unauthorizedPayload]，是 `invalid_api_key`）
 *  - status < 500 → `invalid_request_error`
 *  - 其余（含 5xx） → `proxy_error`
 */
data class GatewayError(
    val status: Int,
    override val message: String,
    val code: String? = null,
    val reason: String? = null,
    val retryAfterSeconds: Long? = null,
    val upstreamCode: Long? = null,
    val resetAt: Long? = null,
) : Exception(message) {

    val isQuotaLimit: Boolean
        get() = status == 429 || upstreamCode == QUOTA_LIMIT_CODE

    val errorType: String
        get() = when {
            isQuotaLimit -> "rate_limit_exceeded"
            status == 401 -> "authentication_error"
            status < 500 -> "invalid_request_error"
            else -> "proxy_error"
        }

    val safeStatus: Int
        get() = if (status in 100..599) status else 500

    /** 只有能算出恢复时刻且大于 0 时才给出 reset_at / reset_at_text。 */
    fun effectiveResetAt(nowMs: Long = System.currentTimeMillis()): Long? {
        if (!isQuotaLimit) return null
        resetAt?.takeIf { it > nowMs }?.let { return it }
        val retry = retryAfterSeconds ?: return null
        return if (retry > 0) nowMs + retry * 1000 else null
    }

    fun payload(nowMs: Long = System.currentTimeMillis()): JsonObject = buildJsonObject {
        put("error", buildJsonObject {
            put("message", message)
            put("type", errorType)
            code?.let { put("code", it) }
            reason?.let {
                put("reason", it)
                retryAfterSeconds?.takeIf { seconds -> seconds > 0 }?.let { seconds -> put("retry_after", seconds) }
            }
            upstreamCode?.let { put("upstream_code", it) }
            if (isQuotaLimit) {
                val reset = effectiveResetAt(nowMs)
                if (reset != null) {
                    put("reset_at", reset)
                    put("reset_at_text", formatResetAtText(reset))
                }
            }
        })
    }

    /** Retry-After 头：0 秒不发，算不出恢复时长不发。 */
    fun retryAfterHeader(): String? = retryAfterSeconds?.takeIf { it > 0 }?.toString()

    companion object {
        const val QUOTA_LIMIT_CODE = 6004L

        private val RESET_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

        fun formatResetAtText(resetAtMs: Long): String =
            RESET_FORMATTER.format(Instant.ofEpochMilli(resetAtMs)) + " UTC"

        fun badRequest(message: String): GatewayError = GatewayError(400, message)

        fun notFound(message: String, code: String? = null): GatewayError = GatewayError(404, message, code = code)

        fun modelNotFound(model: String): GatewayError =
            GatewayError(404, "模型不存在: $model。完整列表见 GET /v1/models", code = "model_not_found")

        fun modelDisabled(model: String): GatewayError =
            GatewayError(404, "模型已在网关中关闭: $model。完整列表见 GET /v1/models", code = "model_not_found")

        fun modelNotAllowed(model: String): GatewayError =
            GatewayError(
                404,
                "模型 '$model' 不可用：已被这把网关 Key 的模型名单限制",
                code = "model_not_found",
            )

        fun noAccounts(): GatewayError =
            GatewayError(503, "没有可用账号，无账号可转发：请在账号页添加并启用账号")

        fun noAccountsForProvider(provider: String): GatewayError =
            GatewayError(503, "$provider 没有可用账号，无账号可转发：请在账号页添加并启用账号")

        fun providerUnavailable(provider: String): GatewayError =
            GatewayError(503, "提供商 $provider 不可用：未找到对应的 Provider 适配器")

        /** 鉴权中间件的 401（源 `errors::unauthorized_response`，type 是 invalid_api_key 而非 authentication_error）。 */
        fun unauthorizedPayload(): JsonObject = buildJsonObject {
            put("error", buildJsonObject {
                put("message", "Unauthorized: invalid or missing API key")
                put("type", "invalid_api_key")
            })
        }
    }
}
