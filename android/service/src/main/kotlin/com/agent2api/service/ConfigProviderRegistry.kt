package com.agent2api.service

import com.agent2api.core.ProviderConfigStore
import com.agent2api.provider.DefaultProviderRegistry
import com.agent2api.provider.ProviderAdapter
import com.agent2api.provider.ProviderRegistry
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.openai.OpenAiCompatProvider

/**
 * Provider 注册表的 Android 口径实现：**每个 Provider 配置行 = 一个 OpenAI 兼容适配器**。
 *
 * 手机端不运行 WASM 插件，因此「Provider 插件」由「Provider 配置」替代：用户在界面上
 * 新增任意 providerId（如 `openrouter`、`deepseek`）+ baseUrl，账号按 providerId 绑定。
 *
 * - [start] 时按已有配置注册；`byId` 命中不到时按配置（或纯 id）即时创建并注册，
 *   这样新增配置无需重启网关即可生效。
 * - 配置被删除后适配器仍保留在内存注册表里（仅本次进程内），重启后消失。
 */
class ConfigProviderRegistry(
    private val configs: ProviderConfigStore,
    private val http: UpstreamHttp,
) : ProviderRegistry {

    private val delegate = DefaultProviderRegistry()

    override fun byId(id: String): ProviderAdapter? =
        delegate.byId(id) ?: create(id)

    override fun all(): List<ProviderAdapter> {
        configs.all().forEach { config ->
            if (delegate.byId(config.providerId) == null) create(config.providerId)
        }
        return delegate.all()
    }

    override fun register(adapter: ProviderAdapter) = delegate.register(adapter)

    private fun create(id: String): ProviderAdapter? {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return null
        val config = configs.get(trimmed)
        val adapter = OpenAiCompatProvider(
            http = http,
            metadata = OpenAiCompatProvider.metadataFor(trimmed, config.displayName),
        )
        delegate.register(adapter)
        return adapter
    }
}
