package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonElement

/** 把 [PluginManager] 适配成 [PluginInvoker]，供登录编排与测试桩共用。 */
class PluginManagerInvoker(private val manager: PluginManager) : PluginInvoker {
    override suspend fun invoke(providerId: String, method: String, params: JsonElement, accountId: Long): JsonElement =
        manager.invoke(providerId, method, params, accountId)
}
