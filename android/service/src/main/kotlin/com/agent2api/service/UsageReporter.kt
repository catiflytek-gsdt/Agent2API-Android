package com.agent2api.service

import com.agent2api.core.GatewaySettingKeys
import com.agent2api.data.store.RequestDailyEntity
import com.agent2api.data.store.GatewayStorage
import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 云端统计上报（Android 端的「用量采集 / 云端统计」）。
 *
 * 手机端不运行用量采集 WASM 插件，因此改为**把本地统计快照 POST 到用户自建/自选的采集端点**：
 * - 上报内容是本地 Room 里的按天聚合（`RequestDailyEntity`）全量快照，天然幂等，重复上报无副作用；
 * - 端点、Bearer Token、间隔都在「设置」里配置，关闭或不填地址时完全不上网；
 * - 结果写入 settings（`cloud.reportLastAt` / `cloud.reportLastResult`），界面直接展示。
 */
class UsageReporter(
    private val storage: GatewayStorage,
    private val http: UpstreamHttp,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    data class Outcome(val ok: Boolean, val status: Int, val message: String)

    suspend fun reportNow(): Outcome {
        val enabled = storage.setting(GatewaySettingKeys.CLOUD_REPORT_ENABLED, "false").toBoolean()
        val url = storage.setting(GatewaySettingKeys.CLOUD_REPORT_URL, "").trim()
        if (!enabled || url.isBlank()) {
            val message = "未启用或未配置上报地址"
            storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_LAST_RESULT, message)
            return Outcome(false, 0, message)
        }

        val token = storage.setting(GatewaySettingKeys.CLOUD_REPORT_TOKEN, "").trim()
        val daily = storage.dailyStats(DAILY_LIMIT)
        val payload = buildReportPayload(now(), daily)

        val headers = linkedMapOf("content-type" to "application/json", "accept" to "application/json")
        if (token.isNotBlank()) headers["authorization"] = "Bearer $token"

        val outcome = try {
            val response = http.execute(
                OutboundRequest(
                    method = "POST",
                    url = url,
                    headers = headers,
                    body = payload.toString(),
                    timeoutMs = TIMEOUT_MS,
                ),
            )
            val buffer = ByteArrayOutputStream()
            response.body.collect { chunk -> if (buffer.size() < MAX_RESPONSE_BYTES) buffer.write(chunk) }
            val bodyText = buffer.toByteArray().toString(Charsets.UTF_8).trim()
            if (response.status in 200..299) {
                Outcome(true, response.status, "上报成功：${daily.size} 天聚合")
            } else {
                Outcome(false, response.status, "HTTP ${response.status}：${bodyText.take(200)}")
            }
        } catch (error: Exception) {
            Outcome(false, 0, "网络错误：${error.message ?: error.javaClass.simpleName}")
        }

        if (outcome.ok) {
            storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_LAST_AT, now().toString())
        }
        storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_LAST_RESULT, outcome.message)
        return outcome
    }

    companion object {
        const val CLIENT_ID = "agent2api-android"
        const val DEFAULT_INTERVAL_MINUTES = 15
        private const val DAILY_LIMIT = 90
        private const val TIMEOUT_MS = 20_000L
        private const val MAX_RESPONSE_BYTES = 8 * 1024
    }
}

/**
 * 上报正文：客户端标识 + 时间戳 + 按天聚合全量快照。
 *
 * 拆成纯函数便于单测，也方便以后接入其他采集端（只需复用同一份 JSON 口径）。
 */
internal fun buildReportPayload(reportedAt: Long, daily: List<RequestDailyEntity>): JsonObject = buildJsonObject {
    put("client", UsageReporter.CLIENT_ID)
    put("reportedAt", reportedAt)
    put(
        "daily",
        JsonArray(
            daily.map { row ->
                buildJsonObject {
                    put("day", row.day)
                    put("requests", row.requests)
                    put("success", row.success)
                    put("promptTokens", row.promptTokens)
                    put("completionTokens", row.completionTokens)
                    put("totalTokens", row.totalTokens)
                }
            },
        ),
    )
}
