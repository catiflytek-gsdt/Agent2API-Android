package com.agent2api.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.agent2api.data.store.RequestDailyEntity
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** 单日格子：level 0 = 无请求，1..4 由当日请求数相对全年峰值分档。 */
data class HeatmapCell(val day: String, val requests: Long, val level: Int)

/** 缓存命中率，口径同桌面 `report-cache-panels.tsx`：缓存读取 / 输入 tokens，不夹取到 100%。 */
fun cacheHitRate(cacheRead: Long, promptTokens: Long): String =
    if (promptTokens <= 0) "—" else "%.1f%%".format(Locale.US, cacheRead * 100.0 / promptTokens)

/**
 * 把按天汇总排成 53 列 × 7 行（周一为第一行）的网格。
 * 最后一行是包含 [today] 的那一周，超出今天与未覆盖的日期都留 level 0。
 */
fun heatmapGrid(endDay: LocalDate, values: Map<String, Long>, weeks: Int = 53): List<List<HeatmapCell>> {
    val lastMonday = endDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val firstMonday = lastMonday.minusWeeks((weeks - 1).toLong())
    val peak = values.values.filter { it > 0 }.maxOrNull() ?: 1L
    return (0 until weeks).map { week ->
        (0 until 7).map { weekday ->
            val date = firstMonday.plusDays((week * 7 + weekday).toLong())
            val key = date.toString()
            val requests = if (date <= endDay) values[key] ?: 0L else 0L
            val level = when {
                requests <= 0L -> 0
                else -> (((requests * 4 + peak - 1) / peak).toInt()).coerceIn(1, 4)
            }
            HeatmapCell(key, requests, level)
        }
    }
}

@Composable
fun RequestHeatmap(daily: List<RequestDailyEntity>) {
    val values = daily.associate { it.day to it.requests }
    val endDay = daily.map { it.day }.filter { it.length >= 10 }.maxOrNull()
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?: LocalDate.now()
    val grid = heatmapGrid(endDay, values)
    val base = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.surfaceVariant
    val levels = listOf(empty, base.copy(alpha = 0.25f), base.copy(alpha = 0.5f), base.copy(alpha = 0.75f), base)
    val total = daily.sumOf { it.requests }
    val activeDays = daily.count { it.requests > 0 }
    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        Canvas(modifier = Modifier.fillMaxWidth().height(92.dp)) {
            val gap = 2.dp.toPx()
            val cellW = (size.width - gap * (grid.size - 1)) / grid.size
            val cellH = (size.height - gap * 6) / 7f
            val cell = minOf(cellW, cellH)
            grid.forEachIndexed { week, column ->
                column.forEachIndexed { weekday, cellData ->
                    drawRoundRect(
                        color = levels[cellData.level],
                        topLeft = Offset(week * (cellW + gap), weekday * (cellH + gap)),
                        size = Size(cellW, cellH),
                        cornerRadius = CornerRadius(2.dp.toPx()),
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
            Text("少", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            levels.forEach { color ->
                Spacer(Modifier.size(10.dp).background(color, RoundedCornerShape(2.dp)))
            }
            Text("多", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "近一年共 $total 次请求，$activeDays 天有请求",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
