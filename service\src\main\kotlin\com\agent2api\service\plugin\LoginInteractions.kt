package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** 登录交互声明或提交不合规时抛出；消息直接面向用户。 */
class LoginInteractionException(message: String) : Exception(message)

/**
 * 交互式登录（`login.interaction.v1`）的宿主侧登记与校验。
 *
 * 与桌面 `plugin_host/wasm/login.rs` 的 `Interactions` 对齐：插件在 `login.start/poll/callback/submit`
 * 的返回里声明 `interaction`（表单/验证码/扫码），宿主记住；UI 取 `login.interaction` 拿到快照；
 * 提交时宿主校验字段与验证码结果，避免插件替用户伪造输入。插件声明的能力（`login.interaction.v1`、
 * `login.captcha.*`）决定哪些声明被接受。
 *
 * 与桌面的差异：这里不做浏览器自动化，验证码由界面里的 WebView 渲染第三方组件后把结果交回来。
 */
object LoginInteractions {

    private const val MAX_PENDING = 64
    private const val MAX_INPUT_BYTES = 8192
    private val pending = ConcurrentHashMap<String, JsonObject>()

    fun remove(flow: String) {
        if (flow.isNotEmpty()) pending.remove(flow)
    }

    fun snapshot(flow: String): JsonObject? = pending[flow]

    /** 校验并记住插件返回里的 `interaction`；`null`/结束时清除旧步骤（与桌面 `remember` 一致）。 */
    fun remember(flow: String, value: JsonElement, capabilities: Set<String>) {
        val payload = value as? JsonObject
        val interaction = payload?.get("interaction")
        if (interaction == null || interaction is JsonNull) {
            val state = payload?.text("state").orEmpty()
            if (payload == null || payload.containsKey("interaction") || state == "done" || state == "failed") remove(flow)
            return
        }
        if ("login.interaction.v1" !in capabilities) {
            throw LoginInteractionException("插件未声明交互式登录能力")
        }
        val step = interaction as? JsonObject ?: throw LoginInteractionException("登录交互声明无效")
        validate(step, capabilities)
        if (pending.size >= MAX_PENDING && !pending.containsKey(flow)) {
            throw LoginInteractionException("登录交互数量超过上限")
        }
        if (flow.isNotEmpty()) pending[flow] = step
    }

    /** 提交前校验（`login.submit`）：步骤归属、字段完整性与人机验证结果。 */
    fun check(flow: String, params: JsonObject) {
        val interaction = pending[flow] ?: throw LoginInteractionException("登录交互已过期")
        val id = interaction.text("id")
        if (params.text("interaction") != id) throw LoginInteractionException("登录步骤已变化，请重新读取")
        val fields = interaction.objects("fields")
        val inputs = params["inputs"] as? JsonObject
            ?: if (params["inputs"] is JsonNull || params["inputs"] == null) JsonObject(emptyMap())
            else throw LoginInteractionException("登录输入必须是文本字段")
        for ((key, value) in inputs) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw LoginInteractionException("登录输入必须是文本字段")
            if (text.length > MAX_INPUT_BYTES) throw LoginInteractionException("登录输入超过限制")
            if (fields.none { it.text("key") == key }) {
                throw LoginInteractionException("登录输入包含未申报字段或超过限制")
            }
        }
        for (field in fields) {
            val key = field.text("key")
            val value = (inputs[key] as? JsonPrimitive)?.content.orEmpty()
            val optional = (field["optional"] as? JsonPrimitive)?.content == "true"
            if (!optional && value.trim().isEmpty()) throw LoginInteractionException("请完整填写当前登录步骤")
            if (field.text("type") == "select" && value.isNotEmpty() &&
                field.objects("options").none { it.text("value") == value }
            ) {
                throw LoginInteractionException("请完整填写当前登录步骤")
            }
        }
        val captcha = interaction["captcha"]
        val reply = params["captcha"]
        when {
            captcha is JsonObject && captcha.text("engine") == "aliyun" -> if (!checkAliyun(reply)) {
                throw LoginInteractionException("请完成当前步骤的阿里云人机验证")
            }
            captcha is JsonObject && captcha.text("engine") == "alicom4" -> if (!checkAlicom4(reply)) {
                throw LoginInteractionException("请完成当前步骤的人机验证")
            }
            captcha is JsonObject -> if (!checkGeetest(captcha, reply)) {
                throw LoginInteractionException("请完成当前步骤的人机验证")
            }
            reply != null && reply !is JsonNull -> throw LoginInteractionException("当前步骤不接受验证码结果")
        }
    }

    /** 提交被接受后清除该步骤（与桌面 `accepted` 一致）。 */
    fun accepted(flow: String, params: JsonObject) {
        val interaction = pending[flow] ?: return
        if (params.text("interaction") == interaction.text("id")) pending.remove(flow)
    }

    private fun validate(interaction: JsonObject, capabilities: Set<String>) {
        val id = interaction.text("id")
        if (id.isEmpty() || id.length > 128 || id.contains('\u0000')) throw invalid()
        if (interaction.text("title").length > 256) throw invalid()
        if (interaction.text("message").length > 8192) throw invalid()
        val fields = interaction.objects("fields")
        if (fields.size > 16) throw invalid()
        val keys = mutableSetOf<String>()
        for (field in fields) {
            val key = field.text("key")
            if (key.isEmpty() || key.length > 64 ||
                !key.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' } ||
                key in setOf("__proto__", "constructor", "prototype") || !keys.add(key)
            ) {
                throw invalid()
            }
            val kind = field.text("type")
            if (kind != "text" && kind != "select") throw invalid()
            if (field.text("label").length > 256) throw invalid()
            val options = field.objects("options")
            if (options.size > 64) throw invalid()
            if (kind == "select" && options.isEmpty()) throw invalid()
            if (options.any { it.text("value").length > 1024 || it.text("label").length > 256 }) throw invalid()
        }
        val captcha = interaction["captcha"]
        if (captcha != null && captcha !is JsonNull) {
            val captcha = captcha as? JsonObject ?: throw invalid()
            val engine = captcha.text("engine")
            when {
                engine == "aliyun" -> {
                    if ("login.captcha.aliyun.v1" !in capabilities ||
                        !validAliyunConfig(
                            captcha.optionalText("protocol"),
                            captcha.text("prefix"),
                            captcha.text("sceneId"),
                            captcha.text("region"),
                        )
                    ) {
                        throw LoginInteractionException("阿里云登录验证码声明无效")
                    }
                }
                engine == "alicom4" -> {
                    if ("login.captcha.alicom4.v1" !in capabilities || !validAlicom4Id(captcha.text("captchaId"))) {
                        throw LoginInteractionException("登录验证码声明无效")
                    }
                }
                else -> {
                    if ("login.captcha.geetest.v1" !in capabilities ||
                        captcha.text("gt").isEmpty() || captcha.text("gt").length > 128 ||
                        captcha.text("challenge").isEmpty() || captcha.text("challenge").length > 256
                    ) {
                        throw LoginInteractionException("登录验证码声明无效")
                    }
                }
            }
            if (fields.any { it.text("key") == "captcha" }) {
                throw LoginInteractionException("登录输入字段不能与验证码结果重名")
            }
        }
    }

    private fun checkGeetest(config: JsonObject, reply: JsonElement?): Boolean {
        val obj = reply as? JsonObject ?: return false
        if (obj.size != 3) return false
        val challenge = config.text("challenge")
        val value = obj.text("geetest_challenge")
        if (value.isEmpty() || value.length > 512 || !value.startsWith(challenge)) return false
        return listOf("geetest_validate", "geetest_seccode").all { key ->
            val text = obj.text(key)
            text.isNotEmpty() && text.length <= 1024
        }
    }

    private fun checkAlicom4(reply: JsonElement?): Boolean {
        val obj = reply as? JsonObject ?: return false
        val keys = listOf("lot_number", "captcha_output", "pass_token", "gen_time")
        if (obj.size != keys.size) return false
        return obj.all { (key, value) ->
            key in keys && (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                it.isNotEmpty() && it.length <= 8192 && it.none { ch -> ch.isISOControl() }
            } == true
        }
    }

    private fun checkAliyun(reply: JsonElement?): Boolean {
        val obj = reply as? JsonObject ?: return false
        if (obj.size != 2 || obj.text("engine") != "aliyun") return false
        val param = obj.text("param")
        return param.isNotEmpty() && param.length <= 32 * 1024 && param == param.trim() &&
            param.none { ch -> ch.isISOControl() }
    }

    private fun validAlicom4Id(id: String): Boolean =
        id.isNotEmpty() && id.length <= 128 && id.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }

    private fun validAliyunConfig(protocol: String?, prefix: String, sceneId: String, region: String): Boolean {
        if (protocol != null && protocol != "v2" && protocol != "v3") return false
        fun ok(value: String, max: Int) =
            value.isNotEmpty() && value.length <= max && value.none { it.isISOControl() || it.isWhitespace() }
        return ok(prefix, 256) && ok(sceneId, 256) && ok(region, 32)
    }

    private fun invalid() = LoginInteractionException("登录交互声明超过限制")

    private fun JsonObject.text(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun JsonObject.optionalText(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.objects(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
}
