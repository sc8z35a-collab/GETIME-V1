package com.getime.v1.engine

import com.getime.v1.model.CopyFormat
import com.getime.v1.model.LapRecord
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.SessionRecord
import com.getime.v1.model.TimeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Arrays
import java.util.Locale
import kotlin.math.roundToLong
import kotlin.math.sqrt

data class LapStats(
    val count: Int,
    val bestLapIndex: Int, // 1-based lap index, -1 if none or all equal
    val worstLapIndex: Int,
    val bestLapNanos: Long,
    val worstLapNanos: Long,
    val averageLapNanos: Long,
    val medianLapNanos: Long,
    val stdDevNanos: Long,
    val totalSplitNanos: Long
)

object LapAnalyzer {

    /**
     * Fixes CORE-37..40:
     * - Equal-duration laps return bestLapIndex = -1, worstLapIndex = -1
     * - Overflow-safe median midpoint a + (b - a) / 2
     * - Welford's online algorithm for mean & variance with roundToLong() (zero catastrophic cancellation)
     * - Primitive LongArray sort (zero Long boxing) & maxOf splitNanos regardless of list ordering
     */
    fun analyze(laps: List<LapRecord>): LapStats {
        val n = laps.size
        if (n == 0) {
            return LapStats(0, -1, -1, 0L, 0L, 0L, 0L, 0L, 0L)
        }
        var bestIdx = laps[0].index
        var worstIdx = laps[0].index
        var bestVal = laps[0].lapNanos
        var worstVal = laps[0].lapNanos
        var maxSplit = laps[0].splitNanos

        // Welford's online mean & M2 for numerical stability across large nanosecond durations
        var mean = 0.0
        var m2 = 0.0
        val sorted = LongArray(n)

        for (i in 0 until n) {
            val lap = laps[i]
            val v = lap.lapNanos
            sorted[i] = v
            if (lap.splitNanos > maxSplit) maxSplit = lap.splitNanos
            if (v < bestVal) {
                bestVal = v
                bestIdx = lap.index
            }
            if (v > worstVal) {
                worstVal = v
                worstIdx = lap.index
            }
            val dv = v.toDouble()
            val delta = dv - mean
            mean += delta / (i + 1)
            val delta2 = dv - mean
            m2 += delta * delta2
        }

        val stdDev = if (n > 1) sqrt((m2 / n).coerceAtLeast(0.0)).roundToLong() else 0L

        Arrays.sort(sorted)
        val median = if (n % 2 == 1) {
            sorted[n / 2]
        } else {
            val a = sorted[n / 2 - 1]
            val b = sorted[n / 2]
            a + (b - a) / 2L
        }

        val hasDistinctExtremes = n >= 2 && bestVal != worstVal
        return LapStats(
            count = n,
            bestLapIndex = if (hasDistinctExtremes) bestIdx else -1,
            worstLapIndex = if (hasDistinctExtremes) worstIdx else -1,
            bestLapNanos = bestVal,
            worstLapNanos = worstVal,
            averageLapNanos = mean.roundToLong(),
            medianLapNanos = median,
            stdDevNanos = stdDev,
            totalSplitNanos = maxSplit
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
        val hasValidDistance = distanceMeters.isFinite() && distanceMeters > 0.0 && totalNanos > 0L

        return when (format) {
            CopyFormat.PLAIN -> buildString {
                appendLine("GETIME V1 — ${title.replace('\r', ' ').replace('\n', ' ').trim()}")
                appendLine("合計: $totalText")
                if (downtimeNanos > 0L) appendLine("一時停止合計: $downtimeText")
                if (hasValidDistance) {
                    appendLine(
                        "距離: ${formatDistance(distanceMeters)} | ペース: ${TimeFormatter.formatPacePerKm(totalNanos, distanceMeters)} | 速度: ${TimeFormatter.formatSpeedKmh(totalNanos, distanceMeters)}"
                    )
                }
                if (laps.isNotEmpty()) {
                    appendLine("---")
                    appendLine("ラップ数: ${stats.count} / 平均: ${TimeFormatter.formatCompact(stats.averageLapNanos, precision)} / 中央値: ${TimeFormatter.formatCompact(stats.medianLapNanos, precision)} / 標準偏差: ±${TimeFormatter.formatCompact(stats.stdDevNanos, precision)}")
                    if (stats.bestLapIndex > 0 && stats.worstLapIndex > 0) {
                        appendLine("最速: #${stats.bestLapIndex} (${TimeFormatter.formatCompact(stats.bestLapNanos, precision)}) / 最遅: #${stats.worstLapIndex} (${TimeFormatter.formatCompact(stats.worstLapNanos, precision)})")
                    }
                    appendLine("---")
                    for (lap in laps) {
                        val delta = lap.deltaFromPrevNanos?.let { " (${TimeFormatter.formatDelta(it, precision)})" } ?: ""
                        val mark = when (lap.index) {
                            stats.bestLapIndex -> " [BEST]"
                            stats.worstLapIndex -> " [SLOW]"
                            else -> ""
                        }
                        val cleanNote = lap.note.replace('\r', ' ').replace('\n', ' ').trim()
                        val note = if (cleanNote.isNotEmpty()) " — $cleanNote" else ""
                        appendLine("#${lap.index.toString().padStart(2, '0')}  LAP ${TimeFormatter.formatCompact(lap.lapNanos, precision)}  SPLIT ${TimeFormatter.formatCompact(lap.splitNanos, precision)}$delta$mark$note")
                    }
                }
            }.trimEnd()

            CopyFormat.CSV -> buildString {
                appendLine("lap,lap_time,split_time,delta,lap_ms,split_ms,note")
                for (lap in laps) {
                    val deltaCell = lap.deltaFromPrevNanos?.let { escapeCsvCell(TimeFormatter.formatDelta(it, precision)) } ?: ""
                    val noteCell = escapeCsvCell(lap.note)
                    appendLine(
                        "${lap.index},${TimeFormatter.formatCompact(lap.lapNanos, precision)},${TimeFormatter.formatCompact(lap.splitNanos, precision)},$deltaCell,${lap.lapNanos / 1_000_000L},${lap.splitNanos / 1_000_000L},$noteCell"
                    )
                }
                if (laps.isEmpty()) {
                    appendLine("TOTAL,$totalText,$totalText,,${totalNanos / 1_000_000L},${totalNanos / 1_000_000L},${escapeCsvCell(title)}")
                }
            }.trimEnd()

            CopyFormat.MARKDOWN -> buildString {
                appendLine("### GETIME V1 — ${escapeMarkdownInline(title)}")
                appendLine("- **合計**: `$totalText`")
                if (downtimeNanos > 0L) appendLine("- **一時停止合計**: `$downtimeText`")
                if (hasValidDistance) {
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
                        appendLine("| ${lap.index} | `${TimeFormatter.formatCompact(lap.lapNanos, precision)}` | `${TimeFormatter.formatCompact(lap.splitNanos, precision)}` | `$delta` | ${escapeMarkdownInline(lap.note)}$badge |")
                    }
                }
            }.trimEnd()
        }
    }

    private val COMPARE_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)

    fun formatComparison(a: SessionRecord, b: SessionRecord, precision: PrecisionMode): String {
        val zone = ZoneId.systemDefault()
        val diff = saturatingSub(a.totalNanos, b.totalNanos)
        return buildString {
            appendLine("比較: ${a.title} vs ${b.title}")
            appendLine("A: ${TimeFormatter.formatCompact(a.totalNanos, precision)} (${formatSafeEpoch(a.createdEpochMillis, zone)})")
            appendLine("B: ${TimeFormatter.formatCompact(b.totalNanos, precision)} (${formatSafeEpoch(b.createdEpochMillis, zone)})")
            appendLine("合計差 (A - B): ${TimeFormatter.formatDelta(diff, precision)}")
            if (a.laps.isNotEmpty() || b.laps.isNotEmpty()) {
                val mapA = a.laps.associateBy { it.index }
                val mapB = b.laps.associateBy { it.index }
                val allIndices = (mapA.keys + mapB.keys).sorted()
                appendLine("---")
                for (idx in allIndices) {
                    val la = mapA[idx]
                    val lb = mapB[idx]
                    val ta = la?.let { TimeFormatter.formatCompact(it.lapNanos, precision) } ?: "—"
                    val tb = lb?.let { TimeFormatter.formatCompact(it.lapNanos, precision) } ?: "—"
                    val d = if (la != null && lb != null) {
                        TimeFormatter.formatDelta(saturatingSub(la.lapNanos, lb.lapNanos), precision)
                    } else "—"
                    appendLine("#${idx.toString().padStart(2, '0')}  A:$ta  B:$tb  Δ:$d")
                }
            }
        }.trimEnd()
    }

    fun formatDistance(meters: Double): String {
        if (!meters.isFinite() || meters < 0.0) return "-- m"
        return when {
            meters >= 999.5 -> String.format(Locale.US, "%.2f km", meters / 1000.0)
            meters > 0.0 && meters < 1.0 -> String.format(Locale.US, "%.2f m", meters)
            else -> String.format(Locale.US, "%.0f m", meters)
        }
    }

    /**
     * RFC 4180 CSV cell escaping with spreadsheet formula-injection neutralization (CORE-41, CORE-42).
     */
    fun escapeCsvCell(raw: String): String {
        val normalized = raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        val neutralized = if (normalized.isNotEmpty() && normalized[0] in charArrayOf('=', '+', '-', '@', '\t')) {
            "'$normalized"
        } else {
            normalized
        }
        return "\"${neutralized.replace("\"", "\"\"")}\""
    }

    /**
     * Escapes Markdown table pipes, backticks, and newlines (CORE-43).
     */
    fun escapeMarkdownInline(raw: String): String {
        return raw.replace("\r\n", " ")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace("|", "\\|")
            .replace("`", "\\`")
            .trim()
    }

    private fun formatSafeEpoch(epochMillis: Long, zone: ZoneId): String {
        val clamped = epochMillis.coerceIn(-62_135_596_800_000L, 253_402_300_799_000L)
        return try {
            COMPARE_DATE_FMT.format(Instant.ofEpochMilli(clamped).atZone(zone))
        } catch (_: Exception) {
            "----/--/-- --:--"
        }
    }

    private fun saturatingSub(a: Long, b: Long): Long {
        val r = a - b
        return if (((a xor b) and (a xor r)) < 0L) {
            if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
        } else {
            r
        }
    }
}
