package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 插件模型人机验证（验证码池）的宿主侧调用：`zcode` / `zcode-intl` 在对话被官方滑块拦截前，
 * 需要用户先把阿里云滑块结果交进插件的验证码池（最多 12 个、2 分钟过期）。
 *
 * 桌面端走 `/api/zcode/captcha` 和 `claim.captcha-config` 两个管理接口；安卓端没有管理页，
 * 这里直接调插件的 `admin.action`：
 * - `claim.captcha-config`：向插件重新获取一次官方验证配置（会联网）；
 * - `captcha.stats`：读取池状态（不联网，使用插件缓存配置）；
 * - `captcha.push`：提交一个阿里云 `param`；
 * - `captcha.cancel`：清空该账号的验证码池。
 *
 * 回包按桌面 `api/zcode_captcha.rs` 的 `project_config` / `project_stats` 口径校验：
 * 只接受属于当前账号的配置与库存，未知字段忽略。
 */
class PluginModelCaptcha(private val invoker: PluginInvoker) {

    data class Config(
        val enabled: Boolean,
        val engine: String,
        val protocol: String?,
        val provider: String,
        val accountId: String,
        val configId: String,
        val prefix: String,
        val sceneId: String,
        val region: String,
        val skipModelRequest: Boolean,
    ) {
        val protocolVersion: String get() = if (protocol == "v2") "v2" else "v3"
    }

    data class Stats(
        val provider: String,
        val accountId: String,
        val ready: Int,
        val required: Boolean,
        val demandActive: Boolean,
        val minted: Long,
        val consumed: Long,
        val ttlMs: Long?,
        val lastChallengeAt: Long?,
        val error: String?,
        val config: Config?,
    )

    /** 向插件重新获取验证配置（联网）。 */
    suspend fun configuration(providerId: String, accountId: Long): Config {
        val reply = invoke(providerId, "claim.captcha-config", JsonNull, accountId)
        return parseConfig(reply, providerId, accountId.toString())
    }

    suspend fun stats(providerId: String, accountId: Long): Stats {
        val reply = invoke(providerId, "captcha.stats", JsonNull, accountId)
        return parseStats(reply, providerId, accountId.toString())
    }

    /** 把一个验证令牌（阿里云 `param`）加入验证码池；返回插件接受的数量。 */
    suspend fun push(providerId: String, accountId: Long, config: Config, param: String): Int {
        val proof = param.trim()
        require(proof.isNotEmpty() && proof.length <= 16_384 && proof.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "验证码结果为空或格式无效"
        }
        val payload = buildJsonObject {
            put("provider", config.provider)
            put("accountId", config.accountId)
            put("configId", config.configId)
            put("tokens", buildJsonArray { add(buildJsonObject { put("param", proof) }) })
        }
        val reply = invoke(providerId, "captcha.push", payload, accountId)
        val obj = (reply as? JsonObject) ?: throw IllegalStateException("插件返回的验证码提交结果无效")
        val accepted = obj.u64("accepted") ?: throw IllegalStateException("插件返回的验证码提交结果缺少 accepted")
        return accepted.coerceAtMost(MAX_TOKENS.toLong()).toInt()
    }

    /** 清空该账号的验证码池（插件侧 `captcha.cancel`）。 */
    suspend fun cancel(providerId: String, accountId: Long) {
        invoke(providerId, "captcha.cancel", JsonNull, accountId)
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

    private fun parseConfig(reply: JsonElement, providerId: String, accountId: String): Config {
        val value = reply as? JsonObject ?: throw IllegalStateException("插件返回的验证码配置无效")
        requireConfigBinding(value, providerId, accountId)
        val enabled = value.bool("enabled") ?: throw IllegalStateException("验证码配置缺少 enabled")
        val engine = value.text("engine", 32) ?: throw IllegalStateException("验证码配置缺少 engine")
        if (engine != if (enabled) "aliyun" else "none") {
            throw IllegalStateException("验证码配置 engine 与 enabled 不匹配")
        }
        val configId = value.text("configId", 256)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("验证码配置缺少 configId")
        val prefix = value.text("prefix", 256) ?: throw IllegalStateException("验证码配置缺少 prefix")
        val sceneId = value.text("sceneId", 256) ?: throw IllegalStateException("验证码配置缺少 sceneId")
        val region = value.text("region", 256) ?: throw IllegalStateException("验证码配置缺少 region")
        if (enabled && (prefix.isBlank() || sceneId.isBlank() || region.isBlank())) {
            throw IllegalStateException("验证码配置字段不完整或格式无效，请重新获取配置")
        }
        val skipModelRequest = value.bool("skipModelRequest") ?: throw IllegalStateException("验证码配置缺少 skipModelRequest")
        val protocol = when (val raw = value["protocol"]) {
            null, JsonNull -> null
            else -> {
                val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
                if (text != "v2" && text != "v3") throw IllegalStateException("验证码配置 protocol 无效")
                text
            }
        }
        return Config(
            enabled = enabled,
            engine = engine,
            protocol = protocol,
            provider = value.string("provider")!!,
            accountId = value.string("accountId")!!,
            configId = configId,
            prefix = prefix,
            sceneId = sceneId,
            region = region,
            skipModelRequest = skipModelRequest,
        )
    }

    private fun parseStats(reply: JsonElement, providerId: String, accountId: String): Stats {
        val value = reply as? JsonObject ?: throw IllegalStateException("插件返回的验证码状态无效")
        requireConfigBinding(value, providerId, accountId)
        val ready = value.u64("ready")?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
            ?: throw IllegalStateException("验证码状态缺少 ready")
        val required = value.bool("required") ?: throw IllegalStateException("验证码状态缺少 required")
        val config = when (val raw = value["config"]) {
            null, JsonNull -> null
            else -> runCatching { parseConfig(raw, providerId, accountId) }.getOrElse {
                throw IllegalStateException("当前账号验证码配置不可用，请重新获取配置")
            }
        }
        return Stats(
            provider = providerId,
            accountId = accountId,
            ready = ready,
            required = required,
            demandActive = value.bool("demandActive") ?: false,
            minted = value.u64("minted") ?: 0L,
            consumed = value.u64("consumed") ?: 0L,
            ttlMs = value.u64("ttlMs"),
            lastChallengeAt = value["lastChallengeAt"]?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.longOrNull },
            error = value.text("error", 512)?.takeIf { it.isNotBlank() },
            config = config,
        )
    }

    private fun requireConfigBinding(value: JsonObject, providerId: String, accountId: String) {
        if (value.string("provider") != providerId || value.string("accountId") != accountId) {
            throw IllegalStateException("验证码配置与当前账号或验证组件不一致")
        }
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** 文本字段：必须存在且为字符串，长度受限，不允许控制字符。 */
    private fun JsonObject.text(key: String, limit: Int): String? {
        val raw = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (raw.length > limit || raw.any { it < ' ' || it == '\u007f' }) return null
        return raw
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val raw = this[key] as? JsonPrimitive ?: return null
        if (raw.isString) return null
        return raw.booleanOrNull
    }

    private fun JsonObject.u64(key: String): Long? {
        val raw = this[key] as? JsonPrimitive ?: return null
        if (raw.isString) return null
        val parsed = raw.longOrNull ?: return null
        return parsed.takeIf { it >= 0 }
    }

    companion object {
        const val CAPABILITY = "verification.account.v1"
        const val MAX_TOKENS = 12
    }
}