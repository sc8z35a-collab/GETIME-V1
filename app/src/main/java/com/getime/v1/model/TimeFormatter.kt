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

/**
 * Reusable zero-allocation buffer for 120Hz Canvas rendering (0 bytes allocated per frame).
 */
class TimeCharBuffer {
    val mainChars = CharArray(24)
    var mainLen = 0
    val fracChars = CharArray(10)
    var fracLen = 0
    val daysChars = CharArray(12)
    var daysLen = 0
    var mainDigitKey: Long = -1L // changes only when >= second digits change (for zero-alloc roll detection)
}

object TimeFormatter {
    const val NANOS_PER_MICRO = 1_000L
    const val NANOS_PER_MILLI = 1_000_000L
    const val NANOS_PER_SECOND = 1_000_000_000L
    const val NANOS_PER_MINUTE = 60_000_000_000L
    const val NANOS_PER_HOUR = 3_600_000_000_000L
    const val NANOS_PER_DAY = 86_400_000_000_000L

    /**
     * Zero-allocation high-speed formatter directly into a pre-allocated TimeCharBuffer.
     */
    fun formatInto(
        nanos: Long,
        precision: PrecisionMode,
        hourMode: HourDisplayMode,
        out: TimeCharBuffer
    ) {
        val negative = nanos < 0L
        val absNanos = if (nanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(nanos)

        val totalSeconds = absNanos / NANOS_PER_SECOND
        val remNanos = absNanos % NANOS_PER_SECOND
        out.mainDigitKey = if (negative) -totalSeconds - 1L else totalSeconds

        val seconds = (totalSeconds % 60L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val totalHours = totalSeconds / 3600L
        val days = totalHours / 24L
        val hoursInDay = (totalHours % 24L).toInt()

        var dPos = 0
        var mPos = 0
        if (negative) {
            out.mainChars[mPos++] = '-'
        }

        when (hourMode) {
            HourDisplayMode.DAYS_AND_HOURS -> {
                if (days > 0L) {
                    dPos = writeLong(out.daysChars, dPos, days)
                    out.daysChars[dPos++] = 'D'
                }
                if (days > 0L || totalHours > 0L) {
                    val hVal = if (days > 0L) hoursInDay.toLong() else totalHours
                    mPos = writeHours(out.mainChars, mPos, hVal)
                    out.mainChars[mPos++] = ':'
                }
                mPos = writeTwoDigits(out.mainChars, mPos, minutes)
                out.mainChars[mPos++] = ':'
                mPos = writeTwoDigits(out.mainChars, mPos, seconds)
            }
            HourDisplayMode.ALWAYS -> {
                mPos = writeHours(out.mainChars, mPos, totalHours)
                out.mainChars[mPos++] = ':'
                mPos = writeTwoDigits(out.mainChars, mPos, minutes)
                out.mainChars[mPos++] = ':'
                mPos = writeTwoDigits(out.mainChars, mPos, seconds)
            }
            HourDisplayMode.AUTO -> {
                if (totalHours > 0L) {
                    mPos = writeHours(out.mainChars, mPos, totalHours)
                    out.mainChars[mPos++] = ':'
                }
                mPos = writeTwoDigits(out.mainChars, mPos, minutes)
                out.mainChars[mPos++] = ':'
                mPos = writeTwoDigits(out.mainChars, mPos, seconds)
            }
        }
        out.daysLen = dPos
        out.mainLen = mPos

        var fPos = 0
        when (precision) {
            PrecisionMode.SECONDS -> {}
            PrecisionMode.TENTHS -> {
                out.fracChars[fPos++] = '.'
                out.fracChars[fPos++] = ('0'.code + (remNanos / 100_000_000L).toInt()).toChar()
            }
            PrecisionMode.HUNDREDTHS -> {
                out.fracChars[fPos++] = '.'
                fPos = writeTwoDigits(out.fracChars, fPos, (remNanos / 10_000_000L).toInt())
            }
            PrecisionMode.MILLISECONDS -> {
                out.fracChars[fPos++] = '.'
                val ms = (remNanos / 1_000_000L).toInt()
                out.fracChars[fPos++] = ('0'.code + (ms / 100)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((ms / 10) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + (ms % 10)).toChar()
            }
            PrecisionMode.MICROSECONDS -> {
                out.fracChars[fPos++] = '.'
                val us = (remNanos / 1_000L).toInt()
                out.fracChars[fPos++] = ('0'.code + (us / 100_000)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((us / 10_000) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((us / 1_000) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((us / 100) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((us / 10) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + (us % 10)).toChar()
            }
        }
        out.fracLen = fPos
    }

    private fun writeTwoDigits(buf: CharArray, pos: Int, value: Int): Int {
        val v = value.coerceIn(0, 99)
        buf[pos] = ('0'.code + (v / 10)).toChar()
        buf[pos + 1] = ('0'.code + (v % 10)).toChar()
        return pos + 2
    }

    private fun writeHours(buf: CharArray, pos: Int, hours: Long): Int {
        if (hours < 100L) return writeTwoDigits(buf, pos, hours.toInt())
        return writeLong(buf, pos, hours)
    }

    private fun writeLong(buf: CharArray, startPos: Int, value: Long): Int {
        var v = value
        var len = 0
        var tmp = v
        do {
            len++
            tmp /= 10L
        } while (tmp > 0L)
        for (i in (len - 1) downTo 0) {
            buf[startPos + i] = ('0'.code + (v % 10L).toInt()).toChar()
            v /= 10L
        }
        return startPos + len
    }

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
