package com.agent2api.service

import com.agent2api.core.AccountRecord
import com.agent2api.data.store.GatewayStorage
import com.agent2api.http.OkHttpUpstreamHttp
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.ProviderContext
import com.agent2api.provider.ProviderCredentials
import com.agent2api.provider.ChatRequest
import com.agent2api.provider.ValidationResult
import com.agent2api.provider.openai.OpenAiCompatProvider
import com.agent2api.service.plugin.PluginManager
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 账号「测试连接」：
 * - 有上游配置（OpenAI / Anthropic / Responses 兼容）的账号：请求一次该上游的 `/models`；
 * - 插件提供商的账号：让插件跑一次 `models.list`，能返回模型列表即视为可用。
 */
object AccountProbe {

    suspend fun run(
        storage: GatewayStorage,
        account: AccountRecord,
        plugins: PluginManager? = null,
    ): ValidationResult {
        val config = storage.get(account.provider)
        if (config != null) return probe(account.credentials, config)

        val adapter = plugins?.adapter(account.provider)
            ?: return ValidationResult(false, "「${account.provider}」既没有上游配置，也没有加载对应插件")
        val context = ProviderContext(
            accountId = account.id,
            credentials = ProviderCredentials(account.credentials),
            config = ProviderConfig(providerId = account.provider),
            upstreamModel = "",
            requestId = "probe-${System.currentTimeMillis()}",
        )
        return runCatching { adapter.listModels(context) }
            .map { models -> ValidationResult(true, "插件返回 ${models.size} 个模型") }
            .getOrElse { error ->
                ValidationResult(
                    false,
                    error.message?.takeIf { it.isNotBlank() } ?: "插件探测失败（${error::class.simpleName}）",
                )
            }
    }

    suspend fun probe(credentials: JsonObject, config: ProviderConfig): ValidationResult {
        val provider = OpenAiCompatProvider(OkHttpUpstreamHttp())
        return provider.validateCredentials(ProviderCredentials(credentials), config)
    }

    /**
     * 账号「试聊」：用给定模型真发一条 `ping`，验证的不只是鉴权，而是整条请求链路
     * （插件适配器 / 兼容上游 → 请求计划 → 上游响应 → 文本解码）。
     */
    suspend fun chat(
        storage: GatewayStorage,
        account: AccountRecord,
        model: String,
        plugins: PluginManager? = null,
    ): ValidationResult {
        val config = storage.get(account.provider) ?: ProviderConfig(providerId = account.provider)
        val adapter = plugins?.adapter(account.provider) ?: OpenAiCompatProvider(OkHttpUpstreamHttp())
        return chatWith(account.id, account.credentials, config, adapter, model)
    }

    suspend fun chatWith(
        accountId: Long,
        credentials: JsonObject,
        config: ProviderConfig,
        adapter: com.agent2api.provider.ProviderAdapter,
        model: String,
    ): ValidationResult {
        val upstreamModel = model.trim()
        if (upstreamModel.isEmpty()) return ValidationResult(false, "请先填写要测试的模型名")
        val context = ProviderContext(
            accountId = accountId,
            credentials = ProviderCredentials(credentials),
            config = config,
            upstreamModel = upstreamModel,
            requestId = "DeepSeek-V4.1-Flash-1214be-${System.currentTimeMillis()}",
        )
        val payload = buildJsonObject {
            put("model", upstreamModel)
            put("stream", false)
            put("max_tokens", 32)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    put("content", "ping")
                }
            }
        }
        return runCatching { adapter.chatCompletion(ChatRequest(payload, upstreamModel, false), context) }
            .map { response ->
                val text = response.content?.trim().orEmpty()
                ValidationResult(
                    true,
                    if (text.isEmpty()) "上游返回空内容（请求本身成功）" else "回复：${text.take(60)}",
                )
            }
            .getOrElse { error ->
                ValidationResult(
                    false,
                    error.message?.takeIf { it.isNotBlank() } ?: "对话测试失败：${error::class.simpleName}",
                )
            }
    }
}
