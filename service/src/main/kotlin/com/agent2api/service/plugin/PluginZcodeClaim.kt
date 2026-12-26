package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `zcode` / `zcode-intl` 插件的每日签到套餐领取（手动领取）：对插件 `admin.action` 的薄封装。
 *
 * - `claim.preview`：读取当前账号可领取/已领取的套餐（联网，不消耗验证码）；
 * - `claim.captcha-config`：经 [PluginModelCaptcha.configuration] 获取 / 刷新验证配置；
 * - `claim.claim`：带验证码结果手动领取一个套餐。插件侧 `supplied` 分支只做同步校验与消耗，
 *   不进入桌面端的 `claim.verification.poll/complete` 等待式验证，所以安卓端不需要自动领取界面。
 *
 * 请求与回包口径对齐桌面 `api/zcode_claim.rs` 与 `zcode_claim_binding`：
 * 领取请求必须绑定当前账号的 `provider/accountId/configId` 与 `planId`，回包必须是
 * `ok` 布尔且 `planId`（如有）与请求一致；未知字段忽略。
 */
class PluginZcodeClaim(
    private val invoker: PluginInvoker,
    private val captcha: PluginModelCaptcha = PluginModelCaptcha(invoker),
) {

    data class Plan(
        val planId: String,
        val name: String,
        val description: String?,
        val startsAt: Long?,
        val endsAt: Long?,
        val claimed: Boolean,
        val claimState: String,
        val claimMessage: String?,
        val claimStartsAt: Long?,
        val claimEndsAt: Long?,
    ) {
        val claimable: Boolean get() = claimState == STATE_CLAIMABLE && !claimed
        val stateLabel: String
            get() = when (claimState) {
                STATE_CLAIMED -> "已领取"
                STATE_CLAIMABLE -> "可领取"
                STATE_INELIGIBLE -> "不可领取"
                else -> "状态未知"
            }
    }

    data class Preview(
        val deployed: Boolean,
        val plans: List<Plan>,
        val activated: Boolean?,
        val activationError: String?,
        val previewError: String?,
        val marketingError: String?,
        val catalogError: String?,
        val ownershipError: String?,
        val ledgerError: String?,
    ) {
        val errors: List<String>
            get() = listOf(
                previewError,
                marketingError,
                catalogError,
                ownershipError,
                ledgerError,
                activationError,
            ).filterNotNull().filter { it.isNotBlank() }
    }

    data class ClaimResult(
        val ok: Boolean,
        val failure: String?,
        val failureLabel: String?,
        val message: String?,
        val planId: String?,
        val claimedAt: Long?,
    ) {
        val alreadyClaimed: Boolean get() = !ok && failure == FAILURE_ALREADY_CLAIMED
        val summary: String
            get() = when {
                ok -> "领取成功"
                alreadyClaimed -> "该套餐此前已领取过"
                !message.isNullOrBlank() -> message
                !failureLabel.isNullOrBlank() -> failureLabel
                !failure.isNullOrBlank() -> "领取未成功（$failure）"
                else -> "领取结果未确认，请刷新套餐列表查看"
            }
    }

    /** 读取可领取套餐。 */
    suspend fun preview(providerId: String, accountId: Long): Preview {
        val reply = invoke(providerId, "claim.preview", JsonNull, accountId)
        return parsePreview(reply)
    }

    /** 获取（或刷新）领取用的验证配置；与模型验证码池共用插件里的同一份缓存配置。 */
    suspend fun configuration(providerId: String, accountId: Long): PluginModelCaptcha.Config =
        captcha.configuration(providerId, accountId)

    /**
     * 手动领取一个套餐。`param` 为阿里云滑块返回的 `param`；配置未启用验证时传空串。
     */
    suspend fun claim(
        providerId: String,
        accountId: Long,
        config: PluginModelCaptcha.Config,
        planId: String,
        param: String,
    ): ClaimResult {
        val id = planId.trim()
        require(id.isNotEmpty() && id.length <= 256 && !id.hasControl()) { "套餐标识无效" }
        if (config.provider != providerId || config.accountId != accountId.toString()) {
            throw IllegalStateException("验证配置与当前账号不一致，请重新获取配置")
        }
        val proof = param.trim()
        if (config.enabled) {
            require(proof.isNotEmpty()) { "请先完成领取验证" }
        }
        require(proof.length <= 16_384 && !proof.hasControl()) { "验证码结果为空或格式无效" }
        val payload = buildJsonObject {
            put("provider", config.provider)
            put("accountId", config.accountId)
            put("configId", config.configId)
            put("engine", config.engine)
            put("planId", id)
            put("captchaVerifyParam", proof)
            put("captchaRegion", config.region)
        }
        val reply = invoke(providerId, "claim.claim", payload, accountId)
        return parseClaim(reply, id)
    }

    private suspend fun invoke(providerId: String, action: String, payload: JsonElement, accountId: Long): JsonElement {
        val params = buildJsonObject {
            put("provider", providerId)
            put("account", "")
            put("action", action)
            put("payload", payload)
        }
        return invoker.invoke(providerId, "admin.action", params, accountId)
    }

    private fun parsePreview(reply: JsonElement): Preview {
        val value = reply as? JsonObject ?: throw IllegalStateException("插件返回的套餐列表无效")
        val plans = (value["plans"] as? JsonArray)?.mapNotNull { parsePlan(it) } ?: emptyList()
        return Preview(
            deployed = value.bool("deployed") ?: false,
            plans = plans,
            activated = value.bool("activated"),
            activationError = value.text("activationError", 512),
            previewError = value.text("previewError", 512),
            marketingError = value.text("marketingError", 512),
            catalogError = value.text("catalogError", 512),
            ownershipError = value.text("ownershipError", 512),
            ledgerError = value.text("ledgerError", 512),
        )
    }

    private fun parsePlan(raw: JsonElement): Plan? {
        val value = raw as? JsonObject ?: return null
        val planId = value.text("planId", 256)?.takeIf { it.isNotBlank() } ?: return null
        val claimed = value.bool("claimed") ?: false
        val state = value.text("claimState", 32)?.takeIf { it in CLAIM_STATES } ?: if (claimed) STATE_CLAIMED else STATE_CLAIMABLE
        return Plan(
            planId = planId,
            name = value.text("name", 512)?.takeIf { it.isNotBlank() } ?: planId,
            description = value.text("description", 2048)?.takeIf { it.isNotBlank() },
            startsAt = value.number("startsAt"),
            endsAt = value.number("endsAt"),
            claimed = claimed || state == STATE_CLAIMED,
            claimState = state,
            claimMessage = value.text("claimMessage", 1024)?.takeIf { it.isNotBlank() },
            claimStartsAt = value.number("claimStartsAt"),
            claimEndsAt = value.number("claimEndsAt"),
        )
    }

    private fun parseClaim(reply: JsonElement, planId: String): ClaimResult {
        val value = reply as? JsonObject ?: throw IllegalStateException("插件返回的领取结果无效")
        val ok = value.bool("ok") ?: throw IllegalStateException("插件返回的领取结果缺少 ok")
        val replyPlan = value.text("planId", 256)
        if (!replyPlan.isNullOrBlank() && replyPlan != planId) {
            throw IllegalStateException("领取结果与请求的套餐不一致")
        }
        val claimedAt = value.number("claimedAt")?.takeIf { it > 0 }
        return ClaimResult(
            ok = ok,
            failure = value.text("failure", 128)?.takeIf { it.isNotBlank() },
            failureLabel = value.text("failureLabel", 512)?.takeIf { it.isNotBlank() },
            message = value.text("message", 1024)?.takeIf { it.isNotBlank() },
            planId = replyPlan?.takeIf { it.isNotBlank() },
            claimedAt = claimedAt,
        )
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.text(key: String, limit: Int): String? {
        val raw = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (raw.length > limit || raw.hasControl()) return null
        return raw
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val raw = this[key] as? JsonPrimitive ?: return null
        if (raw.isString) return null
        return raw.booleanOrNull
    }

    private fun JsonObject.number(key: String): Long? {
        val raw = this[key] as? JsonPrimitive ?: return null
        if (raw.isString) return null
        return raw.longOrNull
    }

    private fun String.hasControl(): Boolean = any { it < ' ' || it == '\u007f' }

    companion object {
        const val STATE_CLAIMABLE = "claimable"
        const val STATE_CLAIMED = "claimed"
        const val STATE_UNKNOWN = "unknown"
        const val STATE_INELIGIBLE = "ineligible"
        const val FAILURE_ALREADY_CLAIMED = "already_claimed"
        val CLAIM_STATES = setOf(STATE_CLAIMABLE, STATE_CLAIMED, STATE_UNKNOWN, STATE_INELIGIBLE)
        const val CAPABILITY = "verification.claim.v1"
        const val CAPABILITY_PROOF = "verification.account.v1"
    }
}