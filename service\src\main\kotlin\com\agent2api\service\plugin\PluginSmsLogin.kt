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

    /**
     * 短信登录目标：插件提供商的某个登录方法（默认 0）。
     *
     * `capabilities` 用来按桌面端 `host.rs` 的规则校验插件下发的人机验证 challenge：
     * alicom4 需要声明过 `login.sms.alicom4.v1` 或 `login.captcha.alicom4.v1`，
     * 阿里云滑块需要 `login.captcha.aliyun.v1`，极验需要 `login.captcha.geetest.v1`。
     */
    data class Target(
        val providerId: String,
        val methodIndex: Long = 0L,
        val capabilities: Set<String> = emptySet(),
    )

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
        if (status == "captcha") return challenge(target, obj)
        if (status == "sent" || action == "login.sms.send") {
            return Result.Sent(obj["ticket"] ?: JsonNull)
        }
        return Result.Failed(obj.string("message") ?: "插件没有返回登录结果")
    }

    /** 按插件声明的人机验证能力校验 `status=captcha` 回包，不满足时给出明确的失败原因。 */
    private fun challenge(target: Target, obj: JsonObject): Result {
        val payload = obj["challenge"] ?: obj["captcha"] ?: obj
        val type = ((payload as? JsonObject)?.get("type") ?: (payload as? JsonObject)?.get("engine"))
            ?.let { (it as? JsonPrimitive)?.content }?.lowercase()
        val allowed = when (type) {
            "geetest" -> "login.captcha.geetest.v1" in target.capabilities
            "alicom4" ->
                "login.sms.alicom4.v1" in target.capabilities ||
                    "login.captcha.alicom4.v1" in target.capabilities
            "aliyun" -> "login.captcha.aliyun.v1" in target.capabilities
            // 桌面端会按插件声明的 origins 打开外部验证页；安卓端没有这条外部浏览器通道。
            "external" -> return Result.Failed("插件要求外部验证链接，安卓端暂不支持")
            // 未知类型交给界面解析（`parseLoginCaptcha` 不认识时会提示具体错误）。
            else -> true
        }
        if (!allowed) return Result.Failed("插件未声明人机验证能力，无法完成短信登录")
        return Result.Challenge(payload)
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content
}
