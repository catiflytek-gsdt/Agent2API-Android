package com.agent2api.data.store

import com.agent2api.core.AccountRecord
import com.agent2api.core.AccountStore
import com.agent2api.core.GatewayJson
import com.agent2api.core.ModelBinding
import com.agent2api.core.ModelCatalog
import com.agent2api.core.ModelCatalogProvider
import com.agent2api.core.ProviderConfigStore
import com.agent2api.core.RequestStat
import com.agent2api.core.StatsRecorder
import com.agent2api.data.secret.SecretBox
import com.agent2api.data.secret.SecretDecryptException
import com.agent2api.data.secret.SecretScope
import com.agent2api.http.ApiKeyRecord
import com.agent2api.http.ApiKeyStore
import com.agent2api.provider.ProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Room + Keystore 之上的存储层：同时实现网关侧的同步读接口（快照）与管理侧的挂起写接口。
 *
 * 读路径（网关每请求都会调用）走 [Snapshot]，不触库；写路径落库后异步刷新快照。
 */
class GatewayStorage(
    private val db: AppDatabase,
    private val secrets: SecretBox,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AccountStore, ProviderConfigStore, ApiKeyStore, StatsRecorder, ModelCatalogProvider {

    private data class Snapshot(
        val accounts: List<AccountRecord> = emptyList(),
        val configs: List<ProviderConfig> = emptyList(),
        val apiKeys: List<ApiKeyRecord> = emptyList(),
        val catalog: ModelCatalog = ModelCatalog(emptyList()),
        val decryptFailures: List<String> = emptyList(),
    )

    @Volatile
    private var snapshot = Snapshot()

    private val statQueue = Channel<RequestStat>(Channel.UNLIMITED)

    init {
        scope.launch { drainStats() }
    }

    // ───────────────────────── 网关侧同步读 ─────────────────────────

    override fun listAccounts(): List<AccountRecord> = snapshot.accounts

    override fun getAccount(accountId: Long): AccountRecord? = snapshot.accounts.firstOrNull { it.id == accountId }

    override fun get(providerId: String): ProviderConfig =
        snapshot.configs.firstOrNull { it.providerId == providerId } ?: ProviderConfig(providerId = providerId)

    override fun all(): List<ProviderConfig> = snapshot.configs

    override fun listApiKeys(): List<ApiKeyRecord> = snapshot.apiKeys

    override fun current(): ModelCatalog = snapshot.catalog

    // ───────────────────────── 快照加载 ─────────────────────────

    /** 启动与每次写操作后调用；解密失败的行走 [Snapshot.decryptFailures]。 */
    suspend fun refresh() {
        snapshot = withContext(Dispatchers.IO) { readSnapshot() }
    }

    private suspend fun readSnapshot(): Snapshot {
        val failures = ArrayList<String>()

        val accounts = db.accounts().all().mapNotNull { row ->
            try {
                AccountRecord(
                    id = row.id,
                    provider = row.provider,
                    name = row.name,
                    priority = row.priority,
                    enabled = row.enabled,
                    addedAt = row.addedAt,
                    credentials = decryptObject(SecretScope.ACCOUNT_CREDENTIALS, row.credentialsCipher, "账号 #${row.id}"),
                )
            } catch (error: SecretDecryptException) {
                failures += error.message ?: "账号 #${row.id} 解密失败"
                null
            }
        }

        val configs = db.providerConfigs().all().map { row ->
            ProviderConfig(
                providerId = row.providerId,
                displayName = row.displayName,
                enabled = row.enabled,
                baseUrl = row.baseUrl,
                settings = runCatching { GatewayJson.parseToJsonElement(row.settingsJson) as? JsonObject }.getOrNull()
                    ?: JsonObject(emptyMap()),
            )
        }

        val apiKeys = db.apiKeys().all().mapNotNull { row ->
            try {
                val key = String(secrets.open(SecretScope.GATEWAY_API_KEY, row.keyCipher), Charsets.UTF_8)
                ApiKeyRecord(
                    id = row.id,
                    name = row.name,
                    key = key,
                    scopeModels = row.scopeModelsJson?.let(::parseStringArray),
                    enabled = row.enabled,
                    expiresAt = row.expiresAt,
                )
            } catch (error: SecretDecryptException) {
                failures += "网关 Key「${row.name}」解密失败，请重新创建"
                null
            }
        }

        val bindings = db.modelBindings().all().map {
            ModelBinding(
                model = it.model,
                provider = it.provider,
                upstreamModel = it.upstreamModel,
                enabled = it.enabled,
                priority = it.priority,
            )
        }
        val defaultModel = db.settings().get(KEY_DEFAULT_MODEL)?.value

        return Snapshot(
            accounts = accounts,
            configs = configs,
            apiKeys = apiKeys,
            catalog = ModelCatalog(bindings, defaultModel),
            decryptFailures = failures,
        )
    }

    fun decryptFailures(): List<String> = snapshot.decryptFailures

    // ───────────────────────── 统计 ─────────────────────────

    override fun record(stat: RequestStat) {
        statQueue.trySend(stat.normalized())
    }

    private suspend fun drainStats() {
        for (stat in statQueue) {
            runCatching { persistStat(stat) }
        }
    }

    private suspend fun persistStat(stat: RequestStat) {
        db.requestLogs().insert(
            RequestLogEntity(
                requestId = stat.requestId,
                tsMs = stat.tsMs,
                protocol = stat.protocol,
                model = stat.model,
                provider = stat.provider,
                accountId = stat.accountId,
                stream = stat.stream,
                success = stat.success,
                status = stat.status,
                promptTokens = stat.promptTokens,
                completionTokens = stat.completionTokens,
                totalTokens = stat.totalTokens,
                cacheReadTokens = stat.cacheReadTokens,
                cacheCreationTokens = stat.cacheCreationTokens,
                durationMs = stat.durationMs,
                errorType = stat.errorType,
                errorMessage = stat.errorMessage,
                attempts = stat.attempts,
            apiKeyId = stat.apiKeyId,
            apiKeyName = stat.apiKeyName,
            ),
        )
        val day = DAY_FORMAT.format(Instant.ofEpochMilli(stat.tsMs).atZone(ZoneOffset.UTC))
        val existing = db.requestLogs().daily(day)
        db.requestLogs().upsertDaily(
            RequestDailyEntity(
                day = day,
                requests = (existing?.requests ?: 0) + 1,
                success = (existing?.success ?: 0) + if (stat.success) 1 else 0,
                promptTokens = (existing?.promptTokens ?: 0) + stat.promptTokens,
                completionTokens = (existing?.completionTokens ?: 0) + stat.completionTokens,
                totalTokens = (existing?.totalTokens ?: 0) + stat.totalTokens,
                cacheReadTokens = (existing?.cacheReadTokens ?: 0) + stat.cacheReadTokens,
                cacheCreationTokens = (existing?.cacheCreationTokens ?: 0) + stat.cacheCreationTokens,
            ),
        )
    }

    suspend fun recentLogs(limit: Int = 200): List<RequestLogEntity> = withContext(Dispatchers.IO) {
        db.requestLogs().recent(limit)
    }

    suspend fun dailyStats(limit: Int = 30): List<RequestDailyEntity> = withContext(Dispatchers.IO) {
        db.requestLogs().dailyRecent(limit)
    }

    /** 按保留天数与条数裁剪日志（对应源项目日志保留配置）。 */
    suspend fun prune(beforeMs: Long, keep: Int) = withContext(Dispatchers.IO) {
        db.requestLogs().deleteBefore(beforeMs)
        db.requestLogs().trimTo(keep)
    }

    // ───────────────────────── 账号管理 ─────────────────────────

    /** 网关侧同步写入：落库在后台协程完成，调用方无需等待。 */
    override fun updateCredentials(accountId: Long, credentials: JsonObject) {
        scope.launch { saveCredentials(accountId, credentials) }
    }

    suspend fun saveCredentials(accountId: Long, credentials: JsonObject) {
        withContext(Dispatchers.IO) {
            db.accounts().updateCredentials(
                id = accountId,
                cipher = secrets.seal(SecretScope.ACCOUNT_CREDENTIALS, GatewayJson.encodeToString(JsonObject.serializer(), credentials).toByteArray()),
                nowMs = System.currentTimeMillis(),
            )
        }
        refresh()
    }

    /** 新增账号，返回自增 id；priority 缺省追加到末尾。 */
    suspend fun addAccount(
        provider: String,
        name: String,
        credentials: JsonObject,
        priority: Int? = null,
        enabled: Boolean = true,
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val id = db.accounts().insert(
            AccountEntity(
                provider = provider,
                name = name,
                priority = priority ?: ((db.accounts().maxPriority() ?: 0) + 1),
                enabled = enabled,
                addedAt = now,
                credentialsCipher = secrets.seal(
                    SecretScope.ACCOUNT_CREDENTIALS,
                    GatewayJson.encodeToString(JsonObject.serializer(), credentials).toByteArray(),
                ),
                updatedAt = now,
            ),
        )
        id
    }.also { refresh() }

    suspend fun setAccountEnabled(id: Long, enabled: Boolean) {
        withContext(Dispatchers.IO) { db.accounts().setEnabled(id, enabled, System.currentTimeMillis()) }
        refresh()
    }

    suspend fun deleteAccount(id: Long) {
        withContext(Dispatchers.IO) {
            db.accounts().byId(id)?.let { db.accounts().delete(it) }
        }
        refresh()
    }

    suspend fun renameAccount(id: Long, name: String, priority: Int) {
        withContext(Dispatchers.IO) {
            db.accounts().rename(id, name.take(120), priority, System.currentTimeMillis())
        }
        refresh()
    }

    // ───────────────────────── Provider 配置 ─────────────────────────

    suspend fun upsertProviderConfig(config: ProviderConfig) {
        withContext(Dispatchers.IO) {
            db.providerConfigs().upsert(
                ProviderConfigEntity(
                    providerId = config.providerId,
                    displayName = config.displayName,
                    enabled = config.enabled,
                    baseUrl = config.baseUrl,
                    settingsJson = GatewayJson.encodeToString(JsonObject.serializer(), config.settings),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        refresh()
    }

    /** 删除 Provider 配置（绑定该 provider 的账号会因找不到适配器而失败，界面上需先确认）。 */
    suspend fun deleteProviderConfig(providerId: String) {
        withContext(Dispatchers.IO) { db.providerConfigs().deleteById(providerId) }
        refresh()
    }

    // ───────────────────────── 模型目录 ─────────────────────────

    suspend fun listModelBindings(): List<ModelBinding> = withContext(Dispatchers.IO) {
        db.modelBindings().all().map {
            ModelBinding(
                model = it.model,
                provider = it.provider,
                upstreamModel = it.upstreamModel,
                enabled = it.enabled,
                priority = it.priority,
            )
        }
    }

    suspend fun replaceModelBindings(bindings: List<ModelBinding>) {        withContext(Dispatchers.IO) {
            db.modelBindings().clear()
            db.modelBindings().insertAll(
                bindings.map {
                    ModelBindingEntity(
                        model = it.model,
                        provider = it.provider,
                        upstreamModel = it.upstreamModel,
                        enabled = it.enabled,
                        priority = it.priority,
                    )
                },
            )
        }
        refresh()
    }

    suspend fun setDefaultModel(model: String?) {
        withContext(Dispatchers.IO) {
            db.settings().put(SettingEntity(KEY_DEFAULT_MODEL, model.orEmpty()))
        }
        refresh()
    }

    suspend fun setting(key: String, default: String): String = withContext(Dispatchers.IO) {
        db.settings().get(key)?.value ?: default
    }

    suspend fun putSetting(key: String, value: String) {
        withContext(Dispatchers.IO) { db.settings().put(SettingEntity(key, value)) }
    }

    // ───────────────────────── 网关 Key ─────────────────────────

    /** 新建网关 Key，返回**只展示一次**的明文 Key。 */
    suspend fun createApiKey(
        name: String,
        scopeModels: List<String>? = null,
        expiresAt: Long? = null,
    ): String {
        val plaintext = generateKey()
        withContext(Dispatchers.IO) {
            db.apiKeys().insert(
                GatewayApiKeyEntity(
                    name = name,
                    keyCipher = secrets.seal(SecretScope.GATEWAY_API_KEY, plaintext.toByteArray()),
                    keyPreview = plaintext.take(8) + "…" + plaintext.takeLast(4),
                    scopeModelsJson = scopeModels?.let { GatewayJson.encodeToString(JsonArray.serializer(), JsonArray(it.map(::JsonPrimitive))) },
                    enabled = true,
                    expiresAt = expiresAt,
                    createdAt = System.currentTimeMillis(),
                ),
            )
        }
        refresh()
        return plaintext
    }

    /** 备份恢复：用备份里的明文令牌原样入库（保留名称 / 名单 / 过期时间）。 */
    suspend fun importApiKey(
        name: String,
        plaintext: String,
        scopeModels: List<String>?,
        enabled: Boolean,
        expiresAt: Long?,
    ) {
        withContext(Dispatchers.IO) {
            db.apiKeys().insert(
                GatewayApiKeyEntity(
                    name = name.take(120),
                    keyCipher = secrets.seal(SecretScope.GATEWAY_API_KEY, plaintext.toByteArray()),
                    keyPreview = if (plaintext.length <= 12) plaintext else plaintext.take(8) + "…" + plaintext.takeLast(4),
                    scopeModelsJson = scopeModels?.let { GatewayJson.encodeToString(JsonArray.serializer(), JsonArray(it.map(::JsonPrimitive))) },
                    enabled = enabled,
                    expiresAt = expiresAt,
                    createdAt = System.currentTimeMillis(),
                ),
            )
        }
        refresh()
    }

    suspend fun updateApiKey(
        id: Long,
        name: String,
        scopeModels: List<String>?,
        expiresAt: Long?,
    ) {
        withContext(Dispatchers.IO) {
            val dao = db.apiKeys()
            val current = dao.all().firstOrNull { it.id == id } ?: return@withContext
            dao.update(
                current.copy(
                    name = name,
                    scopeModelsJson = scopeModels?.let {
                        GatewayJson.encodeToString(JsonArray.serializer(), JsonArray(it.map(::JsonPrimitive)))
                    },
                    expiresAt = expiresAt,
                ),
            )
        }
        refresh()
    }

    suspend fun setApiKeyEnabled(id: Long, enabled: Boolean) {
        withContext(Dispatchers.IO) { db.apiKeys().setEnabled(id, enabled) }
        refresh()
    }

    suspend fun deleteApiKey(id: Long) {
        withContext(Dispatchers.IO) {
            db.apiKeys().all().firstOrNull { it.id == id }?.let { db.apiKeys().delete(it) }
        }
        refresh()
    }

    // ───────────────────────── 工具 ─────────────────────────

    private fun decryptObject(scope: SecretScope, envelope: String, label: String): JsonObject {
        val text = String(secrets.open(scope, envelope), Charsets.UTF_8)
        return GatewayJson.parseToJsonElement(text) as? JsonObject
            ?: throw SecretDecryptException("$label 凭证不是 JSON 对象")
    }

    private fun parseStringArray(json: String): List<String> =
        runCatching {
            (GatewayJson.parseToJsonElement(json) as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
        }.getOrNull().orEmpty()

    companion object {
        const val KEY_DEFAULT_MODEL = "defaultModel"
        private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        private val random = SecureRandom()
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        /** 与源项目一致的 `sk-a2a-` 前缀 + 32 位小写字母数字。 */
        fun generateKey(): String = buildString {
            append("sk-a2a-")
            repeat(32) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
    }
}
