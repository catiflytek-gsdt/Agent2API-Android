package com.agent2api.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.agent2api.core.GatewaySettingKeys
import kotlinx.coroutines.runBlocking

/** 开机自启：仅在设置里开启 `server.autoStart` 时才拉起前台服务。 */
class GatewayBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val pending = goAsync()
        Thread {
            try {
                GatewayRuntime.install(context)
                val autoStart = runCatching {
                    runBlocking {
                        GatewayRuntime.storage().setting(GatewaySettingKeys.AUTO_START, "false")
                    }.toBoolean()
                }.getOrDefault(false)
                if (!autoStart) return@Thread
                GatewayForegroundService.start(context)
            } catch (error: Exception) {
                val message = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    error is ForegroundServiceStartNotAllowedException
                ) {
                    "系统不允许后台启动前台服务：${error.message}"
                } else {
                    error.message ?: error.javaClass.simpleName
                }
                GatewayStatus.markFailed(message)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
