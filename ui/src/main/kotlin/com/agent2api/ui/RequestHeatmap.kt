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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
 * 最后一行是包含 [endDay] 的那一周，超出 [endDay] 与未覆盖的日期都留 level 0。
 */
fun heatmapGrid(endDay: LocalDate, values: Map<String, Long>, weeks: Int = 53): List<List<HeatmapCell>> {
    if (weeks <= 0) return emptyList()
    val lastMonday = endDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val firstMonday = lastMonday.minusWeeks((weeks - 1).toLong())
    val requestsByDay = (0 until weeks).map { week ->
        (0 until 7).map { weekday ->
            val date = firstMonday.plusDays((week * 7 + weekday).toLong())
            val key = date.toString()
            key to if (date <= endDay) (values[key] ?: 0L).coerceAtLeast(0L) else 0L
        }
    }
    // 峰值只取网格内（近 53 周、截止 endDay）的日期；网格外的旧数据不应把整张图压暗。
    val peak = requestsByDay.flatten().maxOfOrNull { it.second } ?: 0L
    return (0 until weeks).map { week ->
        requestsByDay[week].map { (key, requests) ->
            val level = when {
                requests <= 0L || peak <= 0L -> 0
                else -> (((requests * 4 + peak - 1) / peak).toInt()).coerceIn(1, 4)
            }
            HeatmapCell(key, requests, level)
        }
    }
}

@Composable
fun RequestHeatmap(daily: List<RequestDailyEntity>) {
    val values = daily.associate { it.day to it.requests }
    val lastDataDay = daily.map { it.day }.filter { it.length >= 10 }.maxOrNull()
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    // 日汇总按 UTC 自然日分桶（GatewayStorage），所以“今天”也取 UTC 日期；
    // 数据日期在未来（时钟回拨/测试数据）时以数据为准，避免整张图空白。
    val today = LocalDate.now(ZoneOffset.UTC)
    val endDay = lastDataDay?.takeIf { it.isAfter(today) } ?: today
    val grid = heatmapGrid(endDay, values)
    val base = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.surfaceVariant
    val levels = listOf(empty, base.copy(alpha = 0.25f), base.copy(alpha = 0.5f), base.copy(alpha = 0.75f), base)
    // 汇总口径与展示的网格一致：只统计网格内（近 53 周、截止 endDay）的日期。
    val cells = grid.flatten()
    val total = cells.sumOf { it.requests }
    val activeDays = cells.count { it.requests > 0 }
    val peak = cells.maxOfOrNull { it.requests } ?: 0L
    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp)
                .semantics {
                    contentDescription = "近一年请求热力图：$activeDays 天有请求，共 $total 次请求，单日最高 $peak 次"
                },
        ) {
            if (grid.isNotEmpty()) {
                val gap = 2.dp.toPx()
                val cellW = (size.width - gap * (grid.size - 1)) / grid.size
                val cellH = (size.height - gap * 6) / 7f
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
