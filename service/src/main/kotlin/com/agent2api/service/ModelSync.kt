package com.agent2api.service

import com.agent2api.core.ModelBinding
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.OkHttpUpstreamHttp
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.openai.OpenAiCompatProvider
import com.agent2api.service.plugin.PluginManager

/**
 * 从已启用账号的模型目录同步「模型映射」。
 *
 * 桌面版里模型目录由各 provider 的目录文件派生，账号连上就能在模型页勾选；
 * Android 这边 [ModelBinding] 表是网关唯一的模型来源，所以这里补一条同步链路：
 *
 * - 按 provider 分组，每个 provider 取 **优先级最高（priority 最小）且已启用**的账号去问一次模型列表；
 * - 兼容上游用 `OpenAiCompatProvider.listModels`，插件提供商走插件自己的 `models.list`；
 * - 合并策略见 [merge]：已有的映射保留用户的启用开关与优先级，只补新模型（上游真名变化时更新）；
 * - 同步失败（某个 provider 报错/没有模型）不阻断其它 provider，结果里回传错误信息。
 */
object ModelSync {

    data class Outcome(
        val discovered: Int,
        val added: Int,
        val providers: List<String>,
        val errors: List<String>,
    )

    suspend fun run(storage: GatewayStorage, plugins: PluginManager? = null): Outcome {
        val existing = storage.listModelBindings()
        val configs = runCatching { storage.all() }.getOrDefault(emptyList()).associateBy { it.providerId }
        val accounts = storage.listAccounts().filter { it.enabled }

        val discovered = mutableListOf<ModelBinding>()
        val providers = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var total = 0

        for ((provider, group) in accounts.groupBy { it.provider }) {
            val account = group.minByOrNull { it.priority } ?: continue
            val adapter = plugins?.adapter(provider) ?: OpenAiCompatProvider(OkHttpUpstreamHttp())
            val config = configs[provider] ?: ProviderConfig(providerId = provider)
            val context = ProviderContext(
                accountId = account.id,
                credentials = ProviderCredentials(account.credentials),
                config = config,
                upstreamModel = "",
                requestId = "models-sync-${System.currentTimeMillis()}",
            )
            val models = runCatching { adapter.listModels(context) }.getOrElse { error ->
                errors += "$provider: ${error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName}"
                emptyList()
            }
            if (models.isEmpty()) continue
            providers += provider
            for (descriptor in models) {
                val id = descriptor.id.trim()
                if (id.isEmpty()) continue
                total++
                discovered += ModelBinding(
                    model = id,
                    provider = provider,
                    upstreamModel = descriptor.upstreamId.trim().ifEmpty { id },
                    enabled = true,
                    priority = 0,
                )
            }
        }

        val merged = merge(existing, discovered)
        if (merged != existing) storage.replaceModelBindings(merged)
        return Outcome(
            discovered = total,
            added = (merged.size - existing.size).coerceAtLeast(0),
            providers = providers.distinct().sorted(),
            errors = errors,
        )
    }

    /**
     * 把账号同步发现的模型并进现有映射表：
     * 已存在的同 (model, provider) 条目**保留**原有 `enabled` / `priority`，只有上游真名变化才更新；
     * 新条目追加到尾部。
     */
    fun merge(existing: List<ModelBinding>, discovered: List<ModelBinding>): List<ModelBinding> {
        val result = existing.toMutableList()
        val byKey = result.associateBy { it.model to it.provider }.toMutableMap()
        for (candidate in discovered) {
            val key = candidate.model to candidate.provider
            val current = byKey[key]
            if (current == null) {
                byKey[key] = candidate
                result += candidate
            } else if (current.upstreamModel != candidate.upstreamModel) {
                val index = result.indexOfFirst { it.model == current.model && it.provider == current.provider }
                if (index >= 0) {
                    val replacement = current.copy(upstreamModel = candidate.upstreamModel)
                    result[index] = replacement
                    byKey[key] = replacement
                }
            }
        }
        return result
    }
}
