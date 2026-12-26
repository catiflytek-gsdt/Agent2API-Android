package com.agent2api.service

import com.agent2api.data.store.RequestDailyEntity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test

/** 云端统计上报正文的 JSON 口径。 */
class UsageReporterPayloadTest {

    @Test
    fun `正文含客户端标识、时间戳与按天聚合`() {
        val payload = buildReportPayload(
            reportedAt = 1_700_000_000_000,
            daily = listOf(
                RequestDailyEntity(
                    day = "2026-12-18",
                    requests = 3,
                    success = 2,
                    promptTokens = 10,
                    completionTokens = 20,
                    totalTokens = 30,
                ),
            ),
        )

        assertEquals("agent2api-android", payload["client"]!!.jsonPrimitive.content)
        assertEquals(1_700_000_000_000, payload["reportedAt"]!!.jsonPrimitive.long)

        val rows = payload["daily"] as JsonArray
        assertEquals(1, rows.size)
        val row = rows[0] as JsonObject
        assertEquals("2026-12-18", row["day"]!!.jsonPrimitive.content)
        assertEquals(3, row["requests"]!!.jsonPrimitive.long)
        assertEquals(2, row["success"]!!.jsonPrimitive.long)
        assertEquals(10, row["promptTokens"]!!.jsonPrimitive.long)
        assertEquals(20, row["completionTokens"]!!.jsonPrimitive.long)
        assertEquals(30, row["totalTokens"]!!.jsonPrimitive.long)
    }

    @Test
    fun `没有统计时 daily 为空数组`() {
        val payload = buildReportPayload(reportedAt = 1, daily = emptyList())
        assertEquals(0, (payload["daily"] as JsonArray).size)
    }
}
