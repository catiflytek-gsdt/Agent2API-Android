package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 插件短信验证码登录（`login.sms.v1`）。
 *
 * 桌面端由主程序代发短信并管理手机号/重发冷却/人机验证 ticket；安卓端只做最小闭环：
 * 宿主把 `login.sms.send` / `login.sms.verify` 转给插件的 `admin.action`，
 * 手机号校验、ticket 与冷却全部由插件自己负责（插件拿到的 `ticket` 由上一次回包透传）。
 *
 * 这是**实验性**实现：真实插件（如 autoclaw/loomy）尚未在安卓端实测，
 * 界面入口只对声明了 `login.sms.v1` 的插件显示。
 */
class PluginSmsLogin(private val invoker: PluginInvoker) {

    /** 短信登录目标：插件提供商的某个登录方法（默认 0）。 */
    data class Target(val providerId: String, val methodIndex: Long = 0L)

    sealed interface Result {
        /** 验证码已发出。 */
        data class Sent(val ticket: JsonElement) : Result

        /** 插件要求先过人机验证；`challenge` 原样交给界面/后续 `captcha` 字段。 */
        data class Challenge(val challenge: JsonElement) : Result

        /** 登录完成，回包里的账号（`NormalizedAccount`）。 */
        data class Done(val account: JsonObject) : Result

        data class Failed(val message: String) : Result
    }

    /** 发送验证码。`ticket` 默认透传上一次回包里的票据（首次为 null）。 */
    suspend fun send(
        target: Target,
        phone: String,
        countryCode: String,
        ticket: JsonElement? = null,
        captcha: JsonElement? = null,
    ): Result = call(
        target = target,
        action = "login.sms.send",
        payload = buildJsonObject {
            put("methodIndex", target.methodIndex)
            put("phone", phone)
            put("countryCode", countryCode)
            put("ticket", ticket ?: JsonNull)
            put("captcha", captcha ?: JsonNull)
        },
    )

    /** 提交验证码。 */
    suspend fun verify(
        target: Target,
        phone: String,
        countryCode: String,
        code: String,
        ticket: JsonElement? = null,
        captcha: JsonElement? = null,
    ): Result = call(
        target = target,
        action = "login.sms.verify",
        payload = buildJsonObject {
            put("methodIndex", target.methodIndex)
            put("phone", phone)
            put("countryCode", countryCode)
            put("code", code)
            put("ticket", ticket ?: JsonNull)
            put("captcha", captcha ?: JsonNull)
        },
    )

    private suspend fun call(target: Target, action: String, payload: JsonObject): Result {
        val params = buildJsonObject {
            put("provider", target.providerId)
            put("account", "")
            put("action", action)
            put("payload", payload)
        }
        val reply = try {
            invoker.invoke(target.providerId, "admin.action", params, 0L)
        } catch (error: Throwable) {
            return Result.Failed(error.message ?: "插件调用失败")
        }
        val obj = reply as? JsonObject ?: return Result.Failed("插件返回的短信登录结果无效")
        val status = (obj["status"] as? JsonPrimitive)?.content?.lowercase()
        obj.objectOrNull("account")?.let { return Result.Done(it) }
        obj.objectOrNull("session")?.let { return Result.Done(it) }
        if (status == "failed" || status == "error") {
            return Result.Failed(obj.string("message") ?: "短信登录失败")
        }
        obj.string("error")?.let { return Result.Failed(it) }
        if (status == "captcha") {
            return Result.Challenge(obj["captcha"] ?: obj)
        }
        if (status == "sent" || action == "login.sms.send") {
            return Result.Sent(obj["ticket"] ?: JsonNull)
        }
        return Result.Failed(obj.string("message") ?: "插件没有返回登录结果")
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content
}
