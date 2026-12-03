package com.getime.v1.model

import kotlin.math.abs

data class FormattedTime(
    val sign: String,
    val daysPart: String,
    val mainPart: String,
    val fracPart: String
) {
    fun fullText(): String = buildString {
        if (sign.isNotEmpty()) append(sign)
        if (daysPart.isNotEmpty()) {
            append(daysPart)
            append(' ')
        }
        append(mainPart)
        if (fracPart.isNotEmpty()) append(fracPart)
    }
}

object TimeFormatter {
    const val NANOS_PER_MICRO = 1_000L
    const val NANOS_PER_MILLI = 1_000_000L
    const val NANOS_PER_SECOND = 1_000_000_000L
    const val NANOS_PER_MINUTE = 60_000_000_000L
    const val NANOS_PER_HOUR = 3_600_000_000_000L
    const val NANOS_PER_DAY = 86_400_000_000_000L

    fun format(
        nanos: Long,
        precision: PrecisionMode,
        hourMode: HourDisplayMode
    ): FormattedTime {
        val negative = nanos < 0L
        val absNanos = if (nanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(nanos)

        val totalSeconds = absNanos / NANOS_PER_SECOND
        val remNanos = absNanos % NANOS_PER_SECOND

        val seconds = (totalSeconds % 60L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val totalHours = totalSeconds / 3600L
        val days = totalHours / 24L
        val hoursInDay = (totalHours % 24L).toInt()

        val daysPart: String
        val mainPart: String

        when (hourMode) {
            HourDisplayMode.DAYS_AND_HOURS -> {
                daysPart = if (days > 0L) "${days}d" else ""
                mainPart = if (days > 0L || totalHours > 0L) {
                    formatHms(if (days > 0L) hoursInDay.toLong() else totalHours, minutes, seconds)
                } else {
                    formatMs(minutes, seconds)
                }
            }
            HourDisplayMode.ALWAYS -> {
                daysPart = ""
                mainPart = formatHms(totalHours, minutes, seconds)
            }
            HourDisplayMode.AUTO -> {
                daysPart = ""
                mainPart = if (totalHours > 0L) {
                    formatHms(totalHours, minutes, seconds)
                } else {
                    formatMs(minutes, seconds)
                }
            }
        }

        val fracPart = when (precision) {
            PrecisionMode.SECONDS -> ""
            PrecisionMode.TENTHS -> ".${(remNanos / 100_000_000L).toInt()}"
            PrecisionMode.HUNDREDTHS -> ".${pad2((remNanos / 10_000_000L).toInt())}"
            PrecisionMode.MILLISECONDS -> ".${pad3((remNanos / 1_000_000L).toInt())}"
            PrecisionMode.MICROSECONDS -> ".${pad6((remNanos / 1_000L).toInt())}"
        }

        return FormattedTime(
            sign = if (negative) "-" else "",
            daysPart = daysPart,
            mainPart = mainPart,
            fracPart = fracPart
        )
    }

    fun formatCompact(nanos: Long, precision: PrecisionMode = PrecisionMode.MILLISECONDS): String {
        return format(nanos, precision, HourDisplayMode.AUTO).fullText()
    }

    fun formatDelta(deltaNanos: Long, precision: PrecisionMode = PrecisionMode.MILLISECONDS): String {
        val sign = if (deltaNanos >= 0L) "+" else "-"
        val absNanos = abs(deltaNanos)
        if (absNanos < NANOS_PER_MINUTE) {
            val sec = absNanos / NANOS_PER_SECOND
            val rem = absNanos % NANOS_PER_SECOND
            val frac = when (precision) {
                PrecisionMode.SECONDS -> ""
                PrecisionMode.TENTHS -> ".${(rem / 100_000_000L).toInt()}"
                PrecisionMode.HUNDREDTHS -> ".${pad2((rem / 10_000_000L).toInt())}"
                PrecisionMode.MILLISECONDS -> ".${pad3((rem / 1_000_000L).toInt())}"
                PrecisionMode.MICROSECONDS -> ".${pad6((rem / 1_000L).toInt())}"
            }
            return "$sign$sec${frac}s"
        }
        return "$sign${format(absNanos, precision, HourDisplayMode.AUTO).fullText()}"
    }

    fun formatPacePerKm(nanos: Long, distanceMeters: Double): String {
        if (distanceMeters <= 0.0 || nanos <= 0L) return "--:-- /km"
        val secondsPerKm = (nanos.toDouble() / NANOS_PER_SECOND) / (distanceMeters / 1000.0)
        if (!secondsPerKm.isFinite() || secondsPerKm > 360_000.0) return "--:-- /km"
        val totalSec = secondsPerKm.toLong()
        val m = (totalSec / 60L)
        val s = (totalSec % 60L).toInt()
        return "$m:${pad2(s)} /km"
    }

    fun formatSpeedKmh(nanos: Long, distanceMeters: Double): String {
        if (distanceMeters <= 0.0 || nanos <= 0L) return "--.- km/h"
        val hours = nanos.toDouble() / NANOS_PER_HOUR
        val kmh = (distanceMeters / 1000.0) / hours
        if (!kmh.isFinite() || kmh > 99_999.0) return "--.- km/h"
        return String.format(java.util.Locale.US, "%.2f km/h", kmh)
    }

    private fun formatMs(minutes: Int, seconds: Int): String =
        "${pad2(minutes)}:${pad2(seconds)}"

    private fun formatHms(hours: Long, minutes: Int, seconds: Int): String {
        val hStr = if (hours < 10L) "0$hours" else hours.toString()
        return "$hStr:${pad2(minutes)}:${pad2(seconds)}"
    }

    private fun pad2(v: Int): String = if (v < 10) "0$v" else v.toString()

    private fun pad3(v: Int): String = when {
        v < 10 -> "00$v"
        v < 100 -> "0$v"
        else -> v.toString()
    }

    private fun pad6(v: Int): String = v.toString().padStart(6, '0')
}
