package com.agent2api.service

import com.agent2api.core.ProviderConfigStore
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ConfigProviderRegistry]：每个 Provider 配置行 = 一个 OpenAI 兼容适配器。 */
class ConfigProviderRegistryTest {

    private class FakeConfigs(private val map: Map<String, ProviderConfig>) : ProviderConfigStore {
        override fun get(providerId: String): ProviderConfig =
            map[providerId] ?: ProviderConfig(providerId = providerId)

        override fun all(): List<ProviderConfig> = map.values.toList()
    }

    private val http = object : UpstreamHttp {
        override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse =
            UpstreamHttpResponse(status = 200, headers = emptyMap(), body = emptyFlow())
    }

    private val configs = FakeConfigs(
        mapOf(
            "openrouter" to ProviderConfig(
                providerId = "openrouter",
                displayName = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
            ),
        ),
    )

    @Test
    fun `按配置创建适配器并复用同一实例`() {
        val registry = ConfigProviderRegistry(configs, http)

        val first = registry.byId("openrouter")
        val second = registry.byId("openrouter")

        assertEquals("openrouter", first?.metadata?.id?.value)
        assertEquals("OpenRouter", first?.metadata?.displayName)
        assertSame(first, second)
    }

    @Test
    fun `未配置的 id 也能即时创建通用适配器`() {
        val registry = ConfigProviderRegistry(configs, http)

        val adapter = registry.byId("deepseek")

        assertEquals("deepseek", adapter?.metadata?.id?.value)
        assertEquals("deepseek", adapter?.metadata?.displayName)
        assertNotSame(registry.byId("openrouter"), adapter)
    }

    @Test
    fun `空白 id 返回空`() {
        val registry = ConfigProviderRegistry(configs, http)
        assertEquals(null, registry.byId("  "))
    }

    @Test
    fun `all 会注册全部配置行`() {
        val registry = ConfigProviderRegistry(configs, http)
        val ids = registry.all().map { it.metadata.id.value }
        assertTrue(ids.contains("openrouter"))
    }
}
