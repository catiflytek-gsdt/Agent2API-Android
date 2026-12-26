package com.agent2api.work

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.data.secret.KeystoreSecretBox
import com.agent2api.data.store.AppDatabase
import com.agent2api.data.store.GatewayStorage
import com.agent2api.service.GatewayNotifications
import java.util.concurrent.TimeUnit

/**
 * 每日维护：按保留天数清理请求日志，并提醒即将过期的网关 API Key。
 */
class LogMaintenanceWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val storage = GatewayStorage(AppDatabase.create(applicationContext), KeystoreSecretBox())
        return try {
            storage.refresh()
            val days = storage.setting(GatewaySettingKeys.LOG_RETENTION_DAYS, "30")
                .toIntOrNull()?.coerceIn(1, 365) ?: 30
            val now = System.currentTimeMillis()
            storage.prune(beforeMs = now - days * DAY_MS, keep = 500)

            val expiring = storage.listApiKeys().filter { key ->
                key.enabled && key.expiresAt != null && key.expiresAt!! in (now - DAY_MS)..(now + 3 * DAY_MS)
            }
            if (expiring.isNotEmpty()) notifyExpiring(expiring.size)
            Result.success()
        } catch (error: Exception) {
            Result.retry()
        }
    }

    private fun notifyExpiring(count: Int) {
        val context = applicationContext
        GatewayNotifications.createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, GatewayNotifications.CHANNEL_ID)
                .setContentTitle("有 $count 个网关 API Key 即将过期")
                .setContentText("打开 Agent2API 查看并在设置中延长或重建")
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .build(),
        )
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val NOTIFICATION_ID = 2002
        const val WORK_NAME = "log-maintenance"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LogMaintenanceWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
