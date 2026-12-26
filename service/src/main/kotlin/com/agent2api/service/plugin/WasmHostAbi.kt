package com.agent2api.service.plugin

import com.agent2api.core.GatewayJson
import java.security.SecureRandom
import java.util.Base64
import java.util.Random
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * WASM 宿主 ABI 的纯逻辑辅助，对齐桌面端 `server/core/plugin_host/wasm/services.rs`：
 * `random.bytes`、`ledger.*` 的参数校验与 `account.update` 的 `expect` 兼容形态，
 * 以及 `public_view.rs` 的公开视图安全校验、`settings.get` / `session.*` 的取值规则。
 */
internal object WasmHostAbi {
    /** `random.bytes`：长度 1..256，返回标准 Base64（`random.v1`）。 */
    fun randomBytes(length: Long?, random: Random = SecureRandom()): String {
        require(length != null && length in 1L..256L) { "随机字节长度无效" }
        val bytes = ByteArray(length.toInt())
        random.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** `ledger.get` / `ledger.put` 的台账名：非空且不超过 80 字符（UTF-8 字符数按 Kotlin String 长度）。 */
    fun ledgerKind(params: JsonObject): String {
        val kind = (params["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        require(kind.isNotEmpty() && kind.length <= 80) { "台账名称无效" }
        return kind
    }

    /**
     * `account.update` 的期望凭据：新版是对象；旧版允许「JSON 字符串形式的对象」
     * （桌面 `legacy_expect` 只接受长度 ≤ 256 KiB 且可解析为对象的字符串）。
     */
    fun expectedSecret(expect: JsonElement): JsonObject? = when (expect) {
        is JsonObject -> expect
        is JsonPrimitive -> {
            val raw = expect.contentOrNull
            if (raw == null || raw.length > 256 * 1024) {
                null
            } else {
                runCatching { GatewayJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
        }
        else -> null
    }

    // ── public_view.rs：`account.update` 的 `public` 不得夹带凭据或受保护字段 ──

    private fun normalizedKey(key: String): String = key.lowercase().replace("_", "").replace("-", "")

    private fun secretKey(key: String): Boolean {
        val k = normalizedKey(key)
        return "token" in k || "password" in k || "cookie" in k || "secret" in k ||
            "authorization" in k || "apikey" in k || k == "key"
    }

    private val BOOLEAN_KEYS = setOf(
        "hasaccesstoken", "hasrefreshtoken", "hasbalancetoken", "hastoken", "hasapikey",
        "hascookie", "refreshtokenlonglived",
    )
    private val TIMESTAMP_KEYS = setOf("tokenexpiresat", "tokenexpireat", "accesstokenexpiresat", "refreshtokenexpiresat")

    /** 名为凭据/令牌的字段，只允许少量可安全公开的形态（布尔存在性、非负时间戳、尾号 ≤6 位）。 */
    private fun safeScalar(key: String, value: JsonElement): Boolean {
        val normalized = normalizedKey(key)
        return when {
            normalized in BOOLEAN_KEYS -> value is JsonPrimitive && value.booleanOrNull != null
            normalized in TIMESTAMP_KEYS -> value is JsonNull
                || (value is JsonPrimitive && value !is JsonNull && !value.isString &&
                    value.content.toLongOrNull()?.let { it >= 0 } == true)
            normalized == "tokentail" -> value is JsonNull
                || (value is JsonPrimitive && value !is JsonNull && value.isString && value.content.length <= 6)
            else -> false
        }
    }

    private fun collectSecrets(value: JsonElement, protected: Boolean, out: MutableList<String>, depth: Int) {
        if (depth > 32) return
        when (value) {
            is JsonObject -> value.forEach { (key, item) -> collectSecrets(item, protected || secretKey(key), out, depth + 1) }
            is JsonArray -> value.forEach { collectSecrets(it, protected, out, depth + 1) }
            is JsonPrimitive ->
                if (protected && value.isString && value.content.toByteArray(Charsets.UTF_8).size >= 8) out.add(value.content)
            else -> {}
        }
    }

    private fun checkPublic(value: JsonElement, secrets: List<String>, depth: Int): Boolean {
        if (depth > 16) return false
        return when (value) {
            is JsonObject -> value.all { (key, item) ->
                (!secretKey(key) || safeScalar(key, item)) && checkPublic(item, secrets, depth + 1)
            }
            is JsonArray -> value.all { checkPublic(it, secrets, depth + 1) }
            is JsonPrimitive -> if (value.isString) secrets.none { value.content.contains(it) } else true
            else -> true
        }
    }

    /**
     * 返回错误消息（桌面 `public_view::validate` 同一套规则）；通过返回 null。
     * `secret` 必须是对象且 JSON 字节 ≤256 KiB，`public` 必须是对象且 ≤64 KiB。
     */
    fun publicViewProblem(public: JsonElement, secret: JsonElement): String? {
        if (secret !is JsonObject || secret.toString().toByteArray(Charsets.UTF_8).size > 256 * 1024 ||
            public !is JsonObject || public.toString().toByteArray(Charsets.UTF_8).size > 64 * 1024
        ) {
            return "插件公开视图或凭据格式无效、超出大小限制"
        }
        val secrets = mutableListOf<String>()
        collectSecrets(secret, false, secrets, 0)
        return if (checkPublic(public, secrets, 0)) null else "插件公开视图包含受保护内容或字段类型无效"
    }

    // ── settings.get / session.*（桌面 services.rs：settings.get 287-292、session.* 334-354）──

    /** `settings.get` 的 key：非空且 ≤128 字符。 */
    fun settingsKeyProblem(key: String): String? = if (key.isEmpty() || key.length > 128) "插件设置名称无效" else null

    /** `session.*` 的 id：非空且 ≤256 字符。 */
    fun sessionIdProblem(id: String): String? = if (id.isEmpty() || id.length > 256) "插件临时会话标识无效" else null

    /** `session.put` 的 value 序列化后 ≤64 KiB。 */
    fun sessionValueTooLarge(value: JsonElement): Boolean =
        value.toString().toByteArray(Charsets.UTF_8).size > 64 * 1024

    /** `session.put` 的 ttl_ms：缺省 5 分钟，夹在 [1s, 15min]（桌面 `ttl_ms.as_i64().unwrap_or(300_000).clamp(1000, 900_000)`）。 */
    fun sessionTtl(ttlMs: Long?): Long = (ttlMs ?: 300_000L).coerceIn(1_000L, 900_000L)
}
