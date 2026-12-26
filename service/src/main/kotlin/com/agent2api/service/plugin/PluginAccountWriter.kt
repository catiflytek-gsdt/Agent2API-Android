package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 把插件登录回包里的 `NormalizedAccount` 落成账号。 */
object PluginAccountWriter {

    /**
     * `account` 形如 `{label, secret:{…}, …}`；没有 `secret` 时整包当作凭据。
     * 返回新账号 id。
     */
    suspend fun write(storage: GatewayStorage, providerId: String, account: JsonObject): Long {
        val secret = (account["secret"] as? JsonObject) ?: account
        val name = account.text("label")
            ?: account.text("name")
            ?: account.text("nickname")
            ?: providerId
        return storage.addAccount(
            provider = providerId,
            name = name,
            credentials = secret,
            priority = 0,
            enabled = true,
        )
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}
