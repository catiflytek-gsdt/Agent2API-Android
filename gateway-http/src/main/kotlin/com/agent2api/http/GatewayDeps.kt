package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.ModelCatalog
import com.agent2api.core.StatsRecorder
import com.agent2api.core.AccountStore
import com.agent2api.core.CooldownStore
import com.agent2api.core.ModelCatalogProvider
import com.agent2api.core.ProviderConfigStore
import com.agent2api.provider.DefaultProviderRegistry
import com.agent2api.provider.ProviderRegistry
import kotlinx.serialization.json.JsonObject

/** 网关 API Key 的一条记录（对应源项目 `gateway_api_keys` 表）。 */
data class ApiKeyRecord(
    val id: Long,
    val name: String,
    val key: String,
    /** null = 不限模型；空列表 = 什么都不许；非空 = 白名单。 */
    val scopeModels: List<String>? = null,
    val enabled: Boolean = true,
    /** 过期时刻（毫秒时间戳）；null = 永不过期。 */
    val expiresAt: Long? = null,
)

interface ApiKeyStore {
    fun listApiKeys(): List<ApiKeyRecord>
}

/** 内存实现：测试与最小启动用。 */
class StaticApiKeyStore(private val keys: List<ApiKeyRecord>) : ApiKeyStore {
    override fun listApiKeys(): List<ApiKeyRecord> = keys
}

/** 鉴权结果：命中的 Key 记录 + 该 Key 的模型名单（null 表示不受限）。 */
data class AuthContext(
    val keyId: Long,
    val keyName: String,
    val scopeModels: List<String>?,
)

interface GatewayAuthenticator {
    /**
     * 校验请求头里的网关 Key。
     *
     * 与源 `api/model_access.rs::verify_presented_key` 对齐：
     *  - 没带 Key → 401 `model_api_key_required`；
     *  - Key 过期 → 401 `api_key_expired`；
     *  - Key 不存在 / 停用 → 401 `invalid_api_key`；
     *  - 环境变量 Key（[envKeys]）→ 不受限，scope 为 null。
     */
    fun authenticate(headers: HeaderReader): AuthContext
}

/** 轻量请求头读取器：屏蔽 Ktor 与测试 HttpHeaders 的差异。 */
fun interface HeaderReader {
    fun first(name: String): String?
}

/** 从请求头取出呈现的 Key：`x-api-key` 优先，其次 `Authorization: Bearer <key>`。 */
fun extractPresentedKey(headers: HeaderReader): String? {
    val apiKey = headers.first("x-api-key")?.trim()
    if (!apiKey.isNullOrEmpty()) return apiKey
    val authorization = headers.first("authorization")?.trim() ?: return null
    val bearer = when {
        authorization.startsWith("Bearer ", ignoreCase = true) -> authorization.substring(7)
        else -> authorization
    }.trim()
    return bearer.ifEmpty { null }
}

class DefaultGatewayAuthenticator(
    private val keyStore: ApiKeyStore,
    private val envKeys: Set<String> = emptySet(),
    private val clock: () -> Long = System::currentTimeMillis,
) : GatewayAuthenticator {

    override fun authenticate(headers: HeaderReader): AuthContext {
        val presented = extractPresentedKey(headers) ?: throw GatewayError(
            status = 401,
            message = "模型调用必须选择并携带 API Key，请先在「网关 Key」页创建并启用一把 Key",
            code = "model_api_key_required",
        )
        if (presented in envKeys) return AuthContext(keyId = 0, keyName = "env", scopeModels = null)
        val record = keyStore.listApiKeys().firstOrNull { it.key == presented }
        if (record == null || !record.enabled) {
            throw GatewayError(
                status = 401,
                message = "所选 API Key 已失效、停用或不可用，请重新选择一把启用的 Key",
                code = "invalid_api_key",
            )
        }
        record.expiresAt?.let { expiresAt ->
            if (expiresAt > 0 && expiresAt <= clock()) {
                throw GatewayError(
                    status = 401,
                    message = "所选 API Key 已过期，请在「网关 Key」页延长有效期或更换其他可用 Key",
                    code = "api_key_expired",
                )
            }
        }
        return AuthContext(keyId = record.id, keyName = record.name, scopeModels = record.scopeModels)
    }
}

/** 网关的全部依赖：以接口注入，便于 JVM 单测与 Android 侧装配。 */
class GatewayDeps(
    val catalogProvider: ModelCatalogProvider,
    val providers: ProviderRegistry = DefaultProviderRegistry(),
    val accounts: AccountStore,
    val configs: ProviderConfigStore,
    val stats: StatsRecorder,
    val cooldowns: CooldownStore,
    val authenticator: GatewayAuthenticator,
    val clock: () -> Long = System::currentTimeMillis,
    val requestIdGenerator: () -> String = { "a2a_" + java.util.UUID.randomUUID().toString().replace("-", "") },
    /** 参考图外链下载器；默认走安全下载器（见 [SafeImageDownloader]），测试可替换。 */
    val imageFetcher: ImageFetcher = SafeImageDownloader(),
    /** 生成图片转码器（`output_format` / `output_compression` 需要重新编码时使用）；Android 侧由 service 模块注入。 */
    val imageTranscoder: ImageTranscoder? = null,
)

/** 源项目 `/v1/models` 的一行（带额外元信息供前端模型管理页使用，对齐源 `models_response`）。 */
fun modelListPayload(catalog: ModelCatalog, scopeModels: List<String>?): JsonObject {
    val ids = catalog.openModelIds.filter { id -> scopeModels == null || scopeModels.contains(id) }
    return kotlinx.serialization.json.buildJsonObject {
        put("object", kotlinx.serialization.json.JsonPrimitive("list"))
        put("data", kotlinx.serialization.json.JsonArray(ids.map { id ->
            kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive(id))
                put("object", kotlinx.serialization.json.JsonPrimitive("model"))
                put("created", kotlinx.serialization.json.JsonPrimitive(0))
                put("owned_by", kotlinx.serialization.json.JsonPrimitive("agent2api"))
            }
        }))
    }
}
