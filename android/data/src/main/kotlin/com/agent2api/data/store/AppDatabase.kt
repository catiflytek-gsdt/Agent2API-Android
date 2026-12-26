package com.agent2api.data.store

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import android.content.Context

/** 账号行：凭证字段整体加密为 `enc1:` 信封，库文件里不出现明文 token。 */
@Entity(tableName = "accounts", indices = [Index("provider"), Index(value = ["priority"], unique = true)])
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val provider: String,
    val name: String,
    val priority: Int,
    val enabled: Boolean,
    val addedAt: Long,
    val credentialsCipher: String,
    val updatedAt: Long,
)

/** 网关 Key 行：Key 本体同样加密存储，列表只展示 [keyPreview]。 */
@Entity(tableName = "gateway_api_keys")
data class GatewayApiKeyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val keyCipher: String,
    val keyPreview: String,
    /** null = 不限模型；JSON 数组字符串即白名单。 */
    val scopeModelsJson: String? = null,
    val enabled: Boolean = true,
    val expiresAt: Long? = null,
    val createdAt: Long,
)

@Entity(tableName = "provider_configs")
data class ProviderConfigEntity(
    @PrimaryKey val providerId: String,
    val displayName: String,
    val enabled: Boolean,
    val baseUrl: String?,
    /** Provider 设置（organization / extraHeaders 等）JSON 对象。 */
    val settingsJson: String,
    val updatedAt: Long,
)

@Entity(tableName = "model_bindings", indices = [Index("model")])
data class ModelBindingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val model: String,
    val provider: String,
    val upstreamModel: String,
    val enabled: Boolean = true,
    val priority: Int = 0,
)

@Entity(tableName = "request_logs", indices = [Index("tsMs")])
data class RequestLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val requestId: String,
    val tsMs: Long,
    val protocol: String,
    val model: String,
    val provider: String,
    val accountId: Long,
    val stream: Boolean,
    val success: Boolean,
    val status: Int,
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val durationMs: Long,
    val errorType: String?,
    val errorMessage: String?,
    val attempts: Int,
)

@Entity(tableName = "request_daily")
data class RequestDailyEntity(
    @PrimaryKey val day: String,
    val requests: Long,
    val success: Long,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
)

@Entity(tableName = "kv")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY priority ASC, addedAt ASC, id ASC")
    suspend fun all(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun byId(id: Long): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: AccountEntity): Long

    @Update
    suspend fun update(entity: AccountEntity)

    @Query("UPDATE accounts SET credentialsCipher = :cipher, updatedAt = :nowMs WHERE id = :id")
    suspend fun updateCredentials(id: Long, cipher: String, nowMs: Long)

    @Query("UPDATE accounts SET enabled = :enabled, updatedAt = :nowMs WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, nowMs: Long)

    @Query("UPDATE accounts SET name = :name, priority = :priority, updatedAt = :nowMs WHERE id = :id")
    suspend fun rename(id: Long, name: String, priority: Int, nowMs: Long)

    @Delete
    suspend fun delete(entity: AccountEntity)

    @Query("SELECT MAX(priority) FROM accounts")
    suspend fun maxPriority(): Int?
}

@Dao
interface GatewayApiKeyDao {
    @Query("SELECT * FROM gateway_api_keys ORDER BY id ASC")
    suspend fun all(): List<GatewayApiKeyEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: GatewayApiKeyEntity): Long

    @Update
    suspend fun update(entity: GatewayApiKeyEntity)

    @Query("UPDATE gateway_api_keys SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Delete
    suspend fun delete(entity: GatewayApiKeyEntity)
}

@Dao
interface ProviderConfigDao {
    @Query("SELECT * FROM provider_configs ORDER BY providerId ASC")
    suspend fun all(): List<ProviderConfigEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProviderConfigEntity)

    @Query("DELETE FROM provider_configs WHERE providerId = :providerId")
    suspend fun deleteById(providerId: String)
}

@Dao
interface ModelBindingDao {
    @Query("SELECT * FROM model_bindings ORDER BY model ASC, priority ASC, id ASC")
    suspend fun all(): List<ModelBindingEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(entities: List<ModelBindingEntity>)

    @Query("DELETE FROM model_bindings")
    suspend fun clear()
}

@Dao
interface RequestLogDao {
    @Insert
    suspend fun insert(entity: RequestLogEntity): Long

    @Query("SELECT * FROM request_logs ORDER BY tsMs DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<RequestLogEntity>

    @Query("DELETE FROM request_logs WHERE tsMs < :beforeMs")
    suspend fun deleteBefore(beforeMs: Long): Int

    @Query("DELETE FROM request_logs WHERE id NOT IN (SELECT id FROM request_logs ORDER BY tsMs DESC, id DESC LIMIT :keep)")
    suspend fun trimTo(keep: Int): Int

    @Query("SELECT * FROM request_daily WHERE day = :day")
    suspend fun daily(day: String): RequestDailyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDaily(entity: RequestDailyEntity)

    @Query("SELECT * FROM request_daily ORDER BY day DESC LIMIT :limit")
    suspend fun dailyRecent(limit: Int): List<RequestDailyEntity>

    @Query("DELETE FROM request_daily WHERE day < :day")
    suspend fun deleteDailyBefore(day: String): Int
}

@Dao
interface SettingDao {
    @Query("SELECT * FROM kv WHERE `key` = :key")
    suspend fun get(key: String): SettingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: SettingEntity)

    @Query("SELECT * FROM kv")
    suspend fun all(): List<SettingEntity>
}

@Database(
    entities = [
        AccountEntity::class,
        GatewayApiKeyEntity::class,
        ProviderConfigEntity::class,
        ModelBindingEntity::class,
        RequestLogEntity::class,
        RequestDailyEntity::class,
        SettingEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accounts(): AccountDao
    abstract fun apiKeys(): GatewayApiKeyDao
    abstract fun providerConfigs(): ProviderConfigDao
    abstract fun modelBindings(): ModelBindingDao
    abstract fun requestLogs(): RequestLogDao
    abstract fun settings(): SettingDao

    companion object {
        const val FILE_NAME = "agent2api.db"

        fun create(context: Context): AppDatabase = Room.databaseBuilder(
            context.applicationContext,
            AppDatabase::class.java,
            FILE_NAME,
        ).build()
    }
}
