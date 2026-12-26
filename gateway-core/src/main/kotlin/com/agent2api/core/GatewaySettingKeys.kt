package com.agent2api.core

/** Room `settings` 表中与网关运行相关的键名（界面 / 服务 / Worker 共用）。 */
object GatewaySettingKeys {
    const val PORT = "server.port"
    const val ALLOW_LAN = "server.allowLan"
    const val KEEPALIVE_SECONDS = "server.keepaliveSeconds"
    const val AUTO_START = "server.autoStart"
    const val LOG_RETENTION_DAYS = "logs.retentionDays"
    const val DEFAULT_MODEL = "defaultModel"

    /** 上游出口代理（`http://…` / `socks5://…`）；空白表示跟随系统默认出口。 */
    const val UPSTREAM_PROXY_URL = "upstream.proxyUrl"

    // 云端统计上报（可选）：不配置时统计只留在本地 Room。
    const val CLOUD_REPORT_ENABLED = "cloud.reportEnabled"
    const val CLOUD_REPORT_URL = "cloud.reportUrl"
    const val CLOUD_REPORT_TOKEN = "cloud.reportToken"
    const val CLOUD_REPORT_INTERVAL_MINUTES = "cloud.reportIntervalMinutes"
    const val CLOUD_REPORT_LAST_AT = "cloud.reportLastAt"
    const val CLOUD_REPORT_LAST_RESULT = "cloud.reportLastResult"
}
