package com.getime.v1.engine

import com.getime.v1.model.CopyFormat
import com.getime.v1.model.LapRecord
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.SessionRecord
import com.getime.v1.model.TimeFormatter
import java.util.Locale
import kotlin.math.sqrt

data class LapStats(
    val count: Int,
    val bestLapIndex: Int, // 1-based lap index, -1 if none
    val worstLapIndex: Int,
    val bestLapNanos: Long,
    val worstLapNanos: Long,
    val averageLapNanos: Long,
    val medianLapNanos: Long,
    val stdDevNanos: Long,
    val totalSplitNanos: Long
)

object LapAnalyzer {

    fun analyze(laps: List<LapRecord>): LapStats {
        if (laps.isEmpty()) {
            return LapStats(0, -1, -1, 0L, 0L, 0L, 0L, 0L, 0L)
        }
        var bestIdx = laps[0].index
        var worstIdx = laps[0].index
        var bestVal = laps[0].lapNanos
        var worstVal = laps[0].lapNanos
        var sum = 0.0

        for (lap in laps) {
            val v = lap.lapNanos
            sum += v.toDouble()
            if (v < bestVal) {
                bestVal = v
                bestIdx = lap.index
            }
            if (v > worstVal) {
                worstVal = v
                worstIdx = lap.index
            }
        }

        val avg = sum / laps.size
        var varianceSum = 0.0
        for (lap in laps) {
            val diff = lap.lapNanos.toDouble() - avg
            varianceSum += diff * diff
        }
        val stdDev = sqrt(varianceSum / laps.size).toLong()

        val sorted = laps.map { it.lapNanos }.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2L
        }

        return LapStats(
            count = laps.size,
            bestLapIndex = if (laps.size >= 2) bestIdx else -1,
            worstLapIndex = if (laps.size >= 2) worstIdx else -1,
            bestLapNanos = bestVal,
            worstLapNanos = worstVal,
            averageLapNanos = avg.toLong(),
            medianLapNanos = median,
            stdDevNanos = stdDev,
            totalSplitNanos = laps.last().splitNanos
        )
    }

    fun formatForClipboard(
        title: String,
        totalNanos: Long,
        downtimeNanos: Long,
        laps: List<LapRecord>,
        distanceMeters: Double,
        precision: PrecisionMode,
        format: CopyFormat
    ): String {
        val stats = analyze(laps)
        val totalText = TimeFormatter.formatCompact(totalNanos, precision)
        val downtimeText = TimeFormatter.formatCompact(downtimeNanos, precision)

        return when (format) {
            CopyFormat.PLAIN -> buildString {
                appendLine("GETIME V1 — $title")
                appendLine("合計: $totalText")
                if (downtimeNanos > 0L) appendLine("一時停止合計: $downtimeText")
                if (distanceMeters > 0.0 && totalNanos > 0L) {
                    appendLine(
                        "距離: ${formatDistance(distanceMeters)} | ペース: ${TimeFormatter.formatPacePerKm(totalNanos, distanceMeters)} | 速度: ${TimeFormatter.formatSpeedKmh(totalNanos, distanceMeters)}"
                    )
                }
                if (laps.isNotEmpty()) {
                    appendLine("---")
                    appendLine("ラップ数: ${stats.count} / 平均: ${TimeFormatter.formatCompact(stats.averageLapNanos, precision)} / 中央値: ${TimeFormatter.formatCompact(stats.medianLapNanos, precision)} / 標準偏差: ±${TimeFormatter.formatCompact(stats.stdDevNanos, precision)}")
                    appendLine("最速: #${if (stats.bestLapIndex > 0) stats.bestLapIndex else 1} (${TimeFormatter.formatCompact(stats.bestLapNanos, precision)}) / 最遅: #${if (stats.worstLapIndex > 0) stats.worstLapIndex else 1} (${TimeFormatter.formatCompact(stats.worstLapNanos, precision)})")
                    appendLine("---")
                    for (lap in laps) {
                        val delta = lap.deltaFromPrevNanos?.let { " (${TimeFormatter.formatDelta(it, precision)})" } ?: ""
                        val mark = when (lap.index) {
                            stats.bestLapIndex -> " [BEST]"
                            stats.worstLapIndex -> " [SLOW]"
                            else -> ""
                        }
                        val note = if (lap.note.isNotBlank()) " — ${lap.note}" else ""
                        appendLine("#${lap.index.toString().padStart(2, '0')}  LAP ${TimeFormatter.formatCompact(lap.lapNanos, precision)}  SPLIT ${TimeFormatter.formatCompact(lap.splitNanos, precision)}$delta$mark$note")
                    }
                }
            }.trimEnd()

            CopyFormat.CSV -> buildString {
                appendLine("lap,lap_time,split_time,delta,lap_ms,split_ms,note")
                for (lap in laps) {
                    val delta = lap.deltaFromPrevNanos?.let { TimeFormatter.formatDelta(it, precision) } ?: ""
                    val escapedNote = lap.note.replace("\"", "\"\"")
                    appendLine(
                        "${lap.index},${TimeFormatter.formatCompact(lap.lapNanos, precision)},${TimeFormatter.formatCompact(lap.splitNanos, precision)},$delta,${lap.lapNanos / 1_000_000L},${lap.splitNanos / 1_000_000L},\"$escapedNote\""
                    )
                }
                if (laps.isEmpty()) {
                    appendLine("TOTAL,$totalText,$totalText,,${totalNanos / 1_000_000L},${totalNanos / 1_000_000L},\"$title\"")
                }
            }.trimEnd()

            CopyFormat.MARKDOWN -> buildString {
                appendLine("### GETIME V1 — $title")
                appendLine("- **合計**: `$totalText`")
                if (downtimeNanos > 0L) appendLine("- **一時停止合計**: `$downtimeText`")
                if (distanceMeters > 0.0 && totalNanos > 0L) {
                    appendLine("- **距離 / ペース**: ${formatDistance(distanceMeters)} / `${TimeFormatter.formatPacePerKm(totalNanos, distanceMeters)}` (`${TimeFormatter.formatSpeedKmh(totalNanos, distanceMeters)}`)")
                }
                if (laps.isNotEmpty()) {
                    appendLine("- **平均 / 中央値 / SD**: `${TimeFormatter.formatCompact(stats.averageLapNanos, precision)}` / `${TimeFormatter.formatCompact(stats.medianLapNanos, precision)}` / `±${TimeFormatter.formatCompact(stats.stdDevNanos, precision)}`")
                    appendLine()
                    appendLine("| # | Lap | Split | Δ Prev | Note |")
                    appendLine("|--:|----:|------:|-------:|------|")
                    for (lap in laps) {
                        val delta = lap.deltaFromPrevNanos?.let { TimeFormatter.formatDelta(it, precision) } ?: "—"
                        val badge = when (lap.index) {
                            stats.bestLapIndex -> " **BEST**"
                            stats.worstLapIndex -> " *SLOW*"
                            else -> ""
                        }
                        appendLine("| ${lap.index} | `${TimeFormatter.formatCompact(lap.lapNanos, precision)}` | `${TimeFormatter.formatCompact(lap.splitNanos, precision)}` | `$delta` | ${lap.note}$badge |")
                    }
                }
            }.trimEnd()
        }
    }

    private val COMPARE_DATE_FMT: java.time.format.DateTimeFormatter =
        java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

    fun formatComparison(a: SessionRecord, b: SessionRecord, precision: PrecisionMode): String {
        val zone = java.time.ZoneId.systemDefault()
        val diff = a.totalNanos - b.totalNanos
        return buildString {
            appendLine("比較: ${a.title} vs ${b.title}")
            appendLine("A: ${TimeFormatter.formatCompact(a.totalNanos, precision)} (${COMPARE_DATE_FMT.format(java.time.Instant.ofEpochMilli(a.createdEpochMillis).atZone(zone))})")
            appendLine("B: ${TimeFormatter.formatCompact(b.totalNanos, precision)} (${COMPARE_DATE_FMT.format(java.time.Instant.ofEpochMilli(b.createdEpochMillis).atZone(zone))})")
            appendLine("合計差 (A - B): ${TimeFormatter.formatDelta(diff, precision)}")
            val maxLaps = maxOf(a.laps.size, b.laps.size)
            if (maxLaps > 0) {
                appendLine("---")
                for (i in 0 until maxLaps) {
                    val la = a.laps.getOrNull(i)
                    val lb = b.laps.getOrNull(i)
                    val ta = la?.let { TimeFormatter.formatCompact(it.lapNanos, precision) } ?: "—"
                    val tb = lb?.let { TimeFormatter.formatCompact(it.lapNanos, precision) } ?: "—"
                    val d = if (la != null && lb != null) TimeFormatter.formatDelta(la.lapNanos - lb.lapNanos, precision) else "—"
                    appendLine("#${(i + 1).toString().padStart(2, '0')}  A:$ta  B:$tb  Δ:$d")
                }
            }
        }.trimEnd()
    }

    fun formatDistance(meters: Double): String {
        return if (meters >= 1000.0) {
            String.format(Locale.US, "%.2f km", meters / 1000.0)
        } else {
            String.format(Locale.US, "%.0f m", meters)
        }
    }
}
