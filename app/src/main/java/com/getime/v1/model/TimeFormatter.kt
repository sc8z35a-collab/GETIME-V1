package com.getime.v1.model

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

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
    val mainChars = CharArray(28)
    var mainLen = 0
    val fracChars = CharArray(10)
    var fracLen = 0
    val daysChars = CharArray(16)
    var daysLen = 0
    var mainDigitKey: Long = Long.MIN_VALUE // never collides with negative second values
}

object TimeFormatter {
    const val NANOS_PER_MICRO = 1_000L
    const val NANOS_PER_MILLI = 1_000_000L
    const val NANOS_PER_SECOND = 1_000_000_000L
    const val NANOS_PER_MINUTE = 60_000_000_000L
    const val NANOS_PER_HOUR = 3_600_000_000_000L
    const val NANOS_PER_DAY = 86_400_000_000_000L

    private fun precisionUnitNanos(precision: PrecisionMode): Long = when (precision) {
        PrecisionMode.SECONDS -> NANOS_PER_SECOND
        PrecisionMode.TENTHS -> 100_000_000L
        PrecisionMode.HUNDREDTHS -> 10_000_000L
        PrecisionMode.MILLISECONDS -> NANOS_PER_MILLI
        PrecisionMode.MICROSECONDS -> NANOS_PER_MICRO
    }

    private fun adjustForCountdownDisplay(
        nanos: Long,
        precision: PrecisionMode,
        roundUpForCountdown: Boolean
    ): Long {
        if (!roundUpForCountdown || nanos <= 0L || precision != PrecisionMode.SECONDS) return nanos
        val rem = nanos % NANOS_PER_SECOND
        if (rem == 0L) return nanos
        val add = NANOS_PER_SECOND - rem
        return if (nanos > Long.MAX_VALUE - add) Long.MAX_VALUE else nanos + add
    }

    /**
     * Zero-allocation high-speed formatter directly into a pre-allocated TimeCharBuffer.
     */
    fun formatInto(
        nanos: Long,
        precision: PrecisionMode,
        hourMode: HourDisplayMode,
        out: TimeCharBuffer,
        roundUpForCountdown: Boolean = false
    ) {
        val effNanos = adjustForCountdownDisplay(nanos, precision, roundUpForCountdown)
        val rawNegative = effNanos < 0L
        val absNanos = if (effNanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(effNanos)
        val unitNanos = precisionUnitNanos(precision)
        // Suppress negative-zero (e.g. -00:00 or -00:00.000) when displayed value truncates to 0
        val negative = rawNegative && (absNanos / unitNanos) > 0L

        val totalSeconds = absNanos / NANOS_PER_SECOND
        val remNanos = absNanos % NANOS_PER_SECOND
        out.mainDigitKey = if (negative) -(totalSeconds + 1L) else totalSeconds

        val seconds = (totalSeconds % 60L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val totalHours = totalSeconds / 3600L
        val days = totalHours / 24L
        val hoursInDay = (totalHours % 24L).toInt()

        var dPos = 0
        var mPos = 0
        val hasDaysPrefix = hourMode == HourDisplayMode.DAYS_AND_HOURS && days > 0L

        if (negative) {
            if (hasDaysPrefix) {
                out.daysChars[dPos++] = '-'
            } else {
                out.mainChars[mPos++] = '-'
            }
        }

        when (hourMode) {
            HourDisplayMode.DAYS_AND_HOURS -> {
                if (days > 0L) {
                    dPos = writeLong(out.daysChars, dPos, days)
                    out.daysChars[dPos++] = 'd'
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
                out.fracChars[fPos++] = ('0'.code + ((remNanos / 100_000_000L).toInt().coerceIn(0, 9))).toChar()
            }
            PrecisionMode.HUNDREDTHS -> {
                out.fracChars[fPos++] = '.'
                fPos = writeTwoDigits(out.fracChars, fPos, (remNanos / 10_000_000L).toInt())
            }
            PrecisionMode.MILLISECONDS -> {
                out.fracChars[fPos++] = '.'
                val ms = (remNanos / 1_000_000L).toInt().coerceIn(0, 999)
                out.fracChars[fPos++] = ('0'.code + (ms / 100)).toChar()
                out.fracChars[fPos++] = ('0'.code + ((ms / 10) % 10)).toChar()
                out.fracChars[fPos++] = ('0'.code + (ms % 10)).toChar()
            }
            PrecisionMode.MICROSECONDS -> {
                out.fracChars[fPos++] = '.'
                val us = (remNanos / 1_000L).toInt().coerceIn(0, 999_999)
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
        val safe = hours.coerceAtLeast(0L)
        if (safe < 100L) return writeTwoDigits(buf, pos, safe.toInt())
        return writeLong(buf, pos, safe)
    }

    private fun writeLong(buf: CharArray, startPos: Int, value: Long): Int {
        var v = value.coerceAtLeast(0L)
        var len = 0
        var tmp = v
        do {
            len++
            tmp /= 10L
        } while (tmp > 0L)
        if (startPos + len > buf.size) return startPos
        for (i in (len - 1) downTo 0) {
            buf[startPos + i] = ('0'.code + (v % 10L).toInt()).toChar()
            v /= 10L
        }
        return startPos + len
    }

    fun format(
        nanos: Long,
        precision: PrecisionMode,
        hourMode: HourDisplayMode,
        roundUpForCountdown: Boolean = false
    ): FormattedTime {
        val effNanos = adjustForCountdownDisplay(nanos, precision, roundUpForCountdown)
        val rawNegative = effNanos < 0L
        val absNanos = if (effNanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(effNanos)
        val unitNanos = precisionUnitNanos(precision)
        val negative = rawNegative && (absNanos / unitNanos) > 0L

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
            PrecisionMode.TENTHS -> ".${(remNanos / 100_000_000L).toInt().coerceIn(0, 9)}"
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

    fun formatCompact(
        nanos: Long,
        precision: PrecisionMode = PrecisionMode.MILLISECONDS,
        hourMode: HourDisplayMode = HourDisplayMode.AUTO,
        roundUpForCountdown: Boolean = false
    ): String {
        return format(nanos, precision, hourMode, roundUpForCountdown).fullText()
    }

    fun formatDelta(deltaNanos: Long, precision: PrecisionMode = PrecisionMode.MILLISECONDS): String {
        val absNanos = if (deltaNanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(deltaNanos)
        val unitNanos = precisionUnitNanos(precision)
        val isZeroDisplayed = (absNanos / unitNanos) == 0L
        val sign = if (deltaNanos >= 0L || isZeroDisplayed) "+" else "-"
        if (absNanos < NANOS_PER_MINUTE) {
            val sec = absNanos / NANOS_PER_SECOND
            val rem = absNanos % NANOS_PER_SECOND
            val frac = when (precision) {
                PrecisionMode.SECONDS -> ""
                PrecisionMode.TENTHS -> ".${(rem / 100_000_000L).toInt().coerceIn(0, 9)}"
                PrecisionMode.HUNDREDTHS -> ".${pad2((rem / 10_000_000L).toInt())}"
                PrecisionMode.MILLISECONDS -> ".${pad3((rem / 1_000_000L).toInt())}"
                PrecisionMode.MICROSECONDS -> ".${pad6((rem / 1_000L).toInt())}"
            }
            return "$sign$sec${frac}s"
        }
        return "$sign${format(absNanos, precision, HourDisplayMode.AUTO).fullText()}"
    }

    fun formatPacePerKm(nanos: Long, distanceMeters: Double): String {
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0 || nanos <= 0L) return "--:-- /km"
        val secondsPerKm = (nanos.toDouble() / NANOS_PER_SECOND) / (distanceMeters / 1000.0)
        if (!secondsPerKm.isFinite() || secondsPerKm > 360_000.0 || secondsPerKm < 0.036) return "--:-- /km"
        val totalSec = secondsPerKm.roundToLong()
        if (totalSec <= 0L || totalSec > 360_000L) return "--:-- /km"
        val m = totalSec / 60L
        val s = (totalSec % 60L).toInt()
        return "$m:${pad2(s)} /km"
    }

    fun formatSpeedKmh(nanos: Long, distanceMeters: Double): String {
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0 || nanos <= 0L) return "--.- km/h"
        val hours = nanos.toDouble() / NANOS_PER_HOUR
        val kmh = (distanceMeters / 1000.0) / hours
        if (!kmh.isFinite() || kmh > 99_999.0 || kmh < 0.01) return "--.- km/h"
        return String.format(Locale.US, "%.2f km/h", kmh)
    }

    private fun formatMs(minutes: Int, seconds: Int): String =
        "${pad2(minutes)}:${pad2(seconds)}"

    private fun formatHms(hours: Long, minutes: Int, seconds: Int): String {
        val safeH = hours.coerceAtLeast(0L)
        val hStr = if (safeH < 10L) "0$safeH" else safeH.toString()
        return "$hStr:${pad2(minutes)}:${pad2(seconds)}"
    }

    private fun pad2(v: Int): String {
        val safe = v.coerceIn(0, 99)
        return if (safe < 10) "0$safe" else safe.toString()
    }

    private fun pad3(v: Int): String {
        val safe = v.coerceIn(0, 999)
        return when {
            safe < 10 -> "00$safe"
            safe < 100 -> "0$safe"
            else -> safe.toString()
        }
    }

    private fun pad6(v: Int): String {
        val safe = v.coerceIn(0, 999_999)
        return safe.toString().padStart(6, '0')
    }
}
