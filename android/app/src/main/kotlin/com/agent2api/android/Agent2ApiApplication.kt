package com.agent2api.android

import android.app.Application
import com.agent2api.service.GatewayNotifications
import com.agent2api.service.GatewayRuntime
import com.agent2api.work.LogMaintenanceWorker

class Agent2ApiApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        GatewayRuntime.install(this)
        GatewayNotifications.createChannel(this)
        LogMaintenanceWorker.schedule(this)
    }
}
