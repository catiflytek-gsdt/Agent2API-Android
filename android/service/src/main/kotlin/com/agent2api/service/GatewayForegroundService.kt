package com.agent2api.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.http.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 承载本地网关的前台服务（`specialUse`）。
 *
 * 与源桌面端的区别：这里 Ktor 与界面同进程；服务被系统杀掉后由 START_STICKY 重启，
 * 端口配置从 Room `kv` 读取，界面改完配置后需重启服务生效。
 */
class GatewayForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        GatewayRuntime.install(this)
        GatewayNotifications.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseLocks()
            scope.launch {
                GatewayRuntime.stop()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        goForeground(GatewayStatus.state.value.port.let { if (it == 0) ServerConfig.DEFAULT_PORT else it })
        scope.launch { startGateway() }
        return START_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        runBlocking { runCatching { GatewayRuntime.stop() } }
        super.onDestroy()
    }

    private suspend fun startGateway() {
        val storage = GatewayRuntime.storage()
        val port = storage.setting(GatewaySettingKeys.PORT, ServerConfig.DEFAULT_PORT.toString()).toIntOrNull()
            ?: ServerConfig.DEFAULT_PORT
        val lan = storage.setting(GatewaySettingKeys.ALLOW_LAN, "false").toBoolean()
        val keepaliveSeconds = storage.setting(GatewaySettingKeys.KEEPALIVE_SECONDS, "15").toLongOrNull()?.coerceIn(0, 300) ?: 15
        val config = ServerConfig(
            host = if (lan) ServerConfig.ANY_HOST else ServerConfig.LOOPBACK_HOST,
            port = port,
            keepaliveMillis = if (keepaliveSeconds == 0L) 0 else keepaliveSeconds * 1000,
        )
        try {
            val bound = GatewayRuntime.start(config)
            acquireLocks()
            notifyState(config.host, bound)
        } catch (error: Exception) {
            GatewayStatus.markFailed(error.message ?: error.javaClass.simpleName)
            notifyFailed(error.message ?: error.javaClass.simpleName)
            releaseLocks()
            stopSelf()
        }
    }

    private fun goForeground(port: Int) {
        val notification = GatewayNotifications.build(this, GatewayStatus.state.value.host, port)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                GatewayNotifications.NOTIFICATION_ID,
                notification,
                GatewayNotifications.foregroundServiceType(),
            )
        } else {
            startForeground(GatewayNotifications.NOTIFICATION_ID, notification)
        }
    }

    private fun notifyState(host: String, port: Int) {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(GatewayNotifications.NOTIFICATION_ID, GatewayNotifications.build(this, host, port))
    }

    private fun notifyFailed(message: String) {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(
            GatewayNotifications.NOTIFICATION_ID,
            androidx.core.app.NotificationCompat.Builder(this, GatewayNotifications.CHANNEL_ID)
                .setContentTitle("本地网关启动失败")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val power = getSystemService(PowerManager::class.java)
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent2api:gateway").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "agent2api:gateway").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    companion object {
        const val ACTION_START = "com.agent2api.service.START"
        const val ACTION_STOP = "com.agent2api.service.STOP"

        fun start(context: Context) {
            val intent = Intent(context, GatewayForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, GatewayForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
