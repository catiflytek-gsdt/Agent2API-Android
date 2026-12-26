package com.agent2api.core

import com.agent2api.provider.ProviderConfig
import kotlinx.serialization.json.JsonObject

/**
 * 模型目录：请求名 → 候选上游（provider + 上游真名）的映射表。
 *
 * 源项目里这一层由 `modelRules.mappings` + providers 目录派生；这里用一张显式的
 * [ModelBinding] 表表示，HTTP 层从 Room 读出来在构造时传入。
 *
 * 同一请求名可以有多条候选（按顺序作 provider 级 failover），每条的
 * `upstreamModel` 是上游实际认识的名字 —— 同时也是**冷却键**（见 routing.rs）。
 */
data class ModelBinding(
    val model: String,
    val provider: String,
    val upstreamModel: String,
    val enabled: Boolean = true,
    val priority: Int = 0,
)

data class RouteTarget(val provider: String, val upstreamModel: String)

/** 对外 GET /v1/models 的一行（OpenAI 风格对象）。 */
data class GatewayModel(
    val id: String,
    val objectType: String = "model",
    val created: Long = 0,
    val ownedBy: String = "agent2api",
)

class ModelCatalog(
    private val bindings: List<ModelBinding>,
    val defaultModel: String? = null,
) {
    /** 所有对外可见（至少有一条启用绑定）的模型名，去重保序。 */
    val openModelIds: List<String>
        get() = bindings.filter { it.enabled }.map { it.model }.distinct()

    /**
     * 解析请求模型名 → 有序候选列表。
     *
     * 错误文案对齐源 `api/pipeline.rs`：
     *  - 模型存在条目但全部被关闭 → [GatewayError.modelDisabled]
     *  - 目录里根本没有 → [GatewayError.modelNotFound]
     *  - 空模型名回落到 [defaultModel]；仍空 → 400。
     */
    fun resolve(requested: String?): ResolvedModel {
        val model = requested?.takeIf { it.isNotBlank() } ?: defaultModel?.takeIf { it.isNotBlank() }
            ?: throw GatewayError.badRequest("缺少 model 字段")
        val entries = bindings.filter { it.model == model }
        if (entries.isEmpty()) throw GatewayError.modelNotFound(model)
        val enabled = entries.filter { it.enabled }.sortedBy { it.priority }
        if (enabled.isEmpty()) throw GatewayError.modelDisabled(model)
        return ResolvedModel(model, enabled.map { RouteTarget(it.provider, it.upstreamModel) })
    }

    fun hasModel(model: String): Boolean = bindings.any { it.model == model }
}

data class ResolvedModel(val model: String, val targets: List<RouteTarget>)

/** KeyScope 的模型名单判定：返回 null 表示放行，否则返回拦截用的 [GatewayError]。 */
fun checkModelScope(model: String, scopeModels: List<String>?): GatewayError? {
    if (scopeModels == null) return null
    if (scopeModels.contains(model)) return null
    return if (scopeModels.isEmpty()) {
        GatewayError(404, "模型 '$model' 不可用：已被这把网关 Key 的模型名单限制", code = "model_not_found")
    } else {
        GatewayError(404, "模型 '$model' 不可用：不在这把网关 Key 的允许访问范围内", code = "model_not_found")
    }
}

/** 请求日志/统计的一条记录（字段对齐源 `request_stats::record`）。 */
data class RequestStat(
    val id: Long = 0,
    val requestId: String,
    val tsMs: Long,
    val protocol: String,
    val model: String,
    val provider: String,
    val accountId: Long,
    val stream: Boolean,
    val success: Boolean,
    val status: Int,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    /** 缓存读取（命中）tokens；命中率 = cacheReadTokens / promptTokens。 */
    val cacheReadTokens: Int = 0,
    /** 缓存写入 tokens，不计入命中率。 */
    val cacheCreationTokens: Int = 0,
    val durationMs: Long = 0,
    val errorType: String? = null,
    val errorMessage: String? = null,
    val attempts: Int = 1,
    val apiKeyId: Long = 0,
    val apiKeyName: String = "",
) {
    /** 源 `request_stats` 对模型名统一截到 256 字符。 */
    fun normalized(): RequestStat = copy(model = model.take(256), errorMessage = errorMessage?.take(500))
}

/** 存储侧接口（gateway-core 不依赖 Room）。 */
interface AccountStore {
    fun listAccounts(): List<AccountRecord>
    fun updateCredentials(accountId: Long, credentials: JsonObject)
    fun getAccount(accountId: Long): AccountRecord?
}

data class AccountRecord(
    val id: Long,
    val provider: String,
    val name: String,
    val priority: Int,
    val enabled: Boolean,
    val addedAt: Long,
    val credentials: JsonObject,
)

interface ProviderConfigStore {
    fun get(providerId: String): ProviderConfig
    fun all(): List<ProviderConfig>
}

interface StatsRecorder {
    fun record(stat: RequestStat)
}

interface ModelCatalogProvider {
    fun current(): ModelCatalog
}
