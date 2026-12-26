package com.agent2api.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/** 网关常驻通知：显示端口与运行状态，带「停止」按钮。 */
object GatewayNotifications {

    const val CHANNEL_ID = "gateway_status"
    const val NOTIFICATION_ID = 2001

    fun createChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "本地网关",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Agent2API 本地网关的运行状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun build(context: Context, host: String, port: Int): Notification {
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent().setClassName(context, "com.agent2api.android.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            context,
            1,
            Intent(context, GatewayForegroundService::class.java).setAction(GatewayForegroundService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val address = if (host == "0.0.0.0") "0.0.0.0（局域网）:$port" else "$host:$port"
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("本地网关运行中")
            .setContentText("监听 $address")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    fun foregroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
}
