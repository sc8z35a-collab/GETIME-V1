package com.getime.v1.model

enum class AppMode(val shortCode: String, val shortLabel: String, val jpLabel: String) {
    STOPWATCH("SW", "STOPWATCH", "ストップウォッチ"),
    TIMER("TMR", "TIMER", "タイマー"),
    INTERVAL("INT", "INTERVAL", "インターバル")
}

enum class RunState {
    IDLE,
    PRESTART,
    RUNNING,
    PAUSED,
    FINISHED
}

enum class PrecisionMode(val decimals: Int, val jpLabel: String, val example: String) {
    SECONDS(0, "秒のみ", "00:00"),
    TENTHS(1, "1/10秒", "00:00.0"),
    HUNDREDTHS(2, "1/100秒", "00:00.00"),
    MILLISECONDS(3, "1/1000秒 (ms)", "00:00.000"),
    MICROSECONDS(6, "マイクロ秒 (μs)", "00:00.000000")
}

enum class HourDisplayMode(val jpLabel: String) {
    AUTO("1時間以上で自動表示"),
    ALWAYS("常に HH:MM:SS 表示"),
    DAYS_AND_HOURS("日数+時間表示 (無制限)")
}

enum class FontChoice(val assetPath: String, val jpLabel: String, val hasOpsz: Boolean) {
    INTER_VARIABLE("fonts/inter_variable.ttf", "Inter (スイス)", true),
    JETBRAINS_MONO_VARIABLE("fonts/jetbrains_mono_variable.ttf", "JetBrains Mono", false)
}

enum class AccentPreset(val colorInt: Int, val jpLabel: String) {
    BRAUN_ORANGE(0xFFFF5500.toInt(), "Braun Orange"),
    SWISS_RED(0xFFFF2D20.toInt(), "Swiss Red"),
    BRAUN_YELLOW(0xFFFFD000.toInt(), "Chrono Yellow"),
    PURE_WHITE(0xFFFFFFFF.toInt(), "Monochrome"),
    CUSTOM(0xFFFF5500.toInt(), "カスタム1677万色")
}

enum class ButtonLayoutMode(val jpLabel: String) {
    DUAL_FIXED("2ボタン固定 (STOP & LAP)"),
    THREE_BUTTON("3ボタン (Reset / Start / Lap)"),
    FULLSCREEN_TAP("画面全域タップ")
}

enum class TouchTriggerMode(val jpLabel: String) {
    ACTION_DOWN_ZERO_LATENCY("触れた瞬間 0ms発火 (480Hz)"),
    ACTION_UP_STANDARD("指を離した時 (誤爆防止)")
}

enum class OrientationLock(val jpLabel: String) {
    AUTO("縦横自動"),
    PORTRAIT("縦固定"),
    LANDSCAPE("横固定")
}

enum class HapticProfile(val jpLabel: String) {
    MECHANICAL_CHRONO("機械式クロノグラフ"),
    MICRO_TICK("超微細クリック"),
    STRONG_PULSE("強めパルス")
}

enum class VolumeKeyAction(val jpLabel: String) {
    START_STOP("スタート / ストップ"),
    LAP("ラップ"),
    NONE("無効")
}

enum class IntervalPhase(val label: String, val jpLabel: String) {
    WORK("WORK", "ワーク"),
    REST("REST", "レスト")
}

enum class CopyFormat(val jpLabel: String) {
    PLAIN("プレーンテキスト"),
    CSV("CSV形式"),
    MARKDOWN("Markdown表")
}

data class LapRecord(
    val index: Int,
    val splitNanos: Long,
    val lapNanos: Long,
    val deltaFromPrevNanos: Long?,
    val note: String = "",
    val recordedEpochMillis: Long = 0L
)

data class SessionRecord(
    val id: Long = 0L,
    val title: String,
    val tag: String,
    val mode: AppMode,
    val totalNanos: Long,
    val downtimeNanos: Long,
    val createdEpochMillis: Long,
    val distanceMeters: Double = 0.0,
    val lapCount: Int = 0,
    val laps: List<LapRecord> = emptyList()
) {
    val effectiveLapCount: Int
        get() = if (laps.isNotEmpty()) laps.size else lapCount.coerceAtLeast(0)
}

data class IntervalConfig(
    val workSeconds: Int = 45,
    val restSeconds: Int = 15,
    val totalSets: Int = 8, // 0 = unlimited
    val autoContinue: Boolean = true
) {
    fun sanitized(): IntervalConfig = copy(
        workSeconds = workSeconds.coerceIn(1, MAX_INTERVAL_PHASE_SECONDS),
        restSeconds = restSeconds.coerceIn(0, MAX_INTERVAL_PHASE_SECONDS),
        totalSets = totalSets.coerceIn(0, MAX_INTERVAL_SETS)
    )

    companion object {
        const val MAX_INTERVAL_PHASE_SECONDS = 1_800 // 30 minutes (WORK & REST)
        const val MAX_INTERVAL_SETS = 9_999
    }
}

data class MilestoneConfig(
    val enabled: Boolean = false,
    val intervalSeconds: Int = 60, // 0 = disabled periodic
    val customSecondsList: List<Int> = emptyList(),
    val visualFlash: Boolean = true,
    val hapticPulse: Boolean = true
) {
    fun sanitized(): MilestoneConfig = copy(
        intervalSeconds = intervalSeconds.coerceIn(0, MAX_MILESTONE_SECONDS),
        customSecondsList = customSecondsList
            .filter { it in 1..MAX_MILESTONE_SECONDS }
            .distinct()
            .sorted()
    )

    companion object {
        const val MAX_MILESTONE_SECONDS = 86_400 * 30 // 30 days
    }
}

data class AppSettings(
    // Visual & Typography
    val accentPreset: AccentPreset = AccentPreset.BRAUN_ORANGE,
    val customAccentColor: Int = 0xFFFF5500.toInt(),
    val backgroundColor: Int = 0xFF000000.toInt(),
    val primaryTextColor: Int = 0xFFFFFFFF.toInt(),
    val secondaryTextAlpha: Float = 0.52f,
    val fontChoice: FontChoice = FontChoice.INTER_VARIABLE,
    val fontWeight: Int = 320,
    val letterSpacingEm: Float = -0.02f,
    val timeScale: Float = 1.0f,
    val decimalScaleRatio: Float = 0.44f,
    val precisionMode: PrecisionMode = PrecisionMode.MILLISECONDS,
    val hourDisplayMode: HourDisplayMode = HourDisplayMode.AUTO,
    val digitRollTransition: Boolean = false,
    val showChronoRing: Boolean = true,
    val showLapMarkersOnRing: Boolean = true,
    val hudMirrorMode: Boolean = false,

    // Input & Ergonomics
    val touchTriggerMode: TouchTriggerMode = TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY,
    val buttonLayoutMode: ButtonLayoutMode = ButtonLayoutMode.DUAL_FIXED,
    val swapButtonsLeftRight: Boolean = false,
    val bottomThumbOffsetDp: Int = 0,
    val volumeUpAction: VolumeKeyAction = VolumeKeyAction.START_STOP,
    val volumeDownAction: VolumeKeyAction = VolumeKeyAction.LAP,
    val orientationLock: OrientationLock = OrientationLock.AUTO,

    // Haptics & Milestones
    val hapticsEnabled: Boolean = true,
    val hapticProfile: HapticProfile = HapticProfile.MECHANICAL_CHRONO,
    val hapticIntensity: Float = 0.90f,
    val hapticOnStartStop: Boolean = true,
    val hapticOnLap: Boolean = true,
    val hapticOnReset: Boolean = true,
    val hapticOnMilestone: Boolean = true,
    val hapticOnRelease: Boolean = true,
    val milestone: MilestoneConfig = MilestoneConfig(),

    // Measurement extensions
    val startOffsetSeconds: Long = 0L,
    val prestartSeconds: Int = 0,
    val autoArchiveOnReset: Boolean = true,
    val timerDurationSeconds: Long = 300L,
    val timerAllowOvertime: Boolean = true,
    val intervalConfig: IntervalConfig = IntervalConfig(),

    // OS Integration & Display protection & Telemetry HUD (5-3)
    val liveUpdatesEnabled: Boolean = true,
    val keepScreenOnWhileRunning: Boolean = true,
    val autoDimAfterSeconds: Int = 45,
    val amoledPixelShift: Boolean = true,
    val showPerfHud: Boolean = false,
    val floatingPillAlpha: Float = 0.88f,
    val floatingPillScale: Float = 1.0f,
    val floatingPillXFraction: Float = -1f, // < 0 means default position
    val floatingPillYFraction: Float = -1f,

    // Analysis helper
    val lastDistanceMeters: Double = 0.0
) {
    val activeAccentColor: Int
        get() = (if (accentPreset == AccentPreset.CUSTOM) customAccentColor else accentPreset.colorInt) or OPAQUE_ALPHA_MASK

    fun sanitized(): AppSettings = copy(
        customAccentColor = customAccentColor or OPAQUE_ALPHA_MASK,
        backgroundColor = backgroundColor or OPAQUE_ALPHA_MASK,
        primaryTextColor = primaryTextColor or OPAQUE_ALPHA_MASK,
        secondaryTextAlpha = sanitizeFloat(secondaryTextAlpha, 0.52f, 0.15f, 1.0f),
        fontWeight = fontWeight.coerceIn(100, 900),
        letterSpacingEm = sanitizeFloat(letterSpacingEm, -0.02f, -0.08f, 0.14f),
        timeScale = sanitizeFloat(timeScale, 1.0f, 0.65f, 1.45f),
        decimalScaleRatio = sanitizeFloat(decimalScaleRatio, 0.44f, 0.25f, 0.90f),
        bottomThumbOffsetDp = bottomThumbOffsetDp.coerceIn(-24, 72),
        hapticIntensity = sanitizeFloat(hapticIntensity, 0.90f, 0f, 1f),
        milestone = milestone.sanitized(),
        startOffsetSeconds = startOffsetSeconds.coerceIn(0L, MAX_DURATION_SECONDS),
        prestartSeconds = prestartSeconds.coerceIn(0, 15),
        timerDurationSeconds = timerDurationSeconds.coerceIn(1L, MAX_DURATION_SECONDS),
        intervalConfig = intervalConfig.sanitized(),
        autoDimAfterSeconds = autoDimAfterSeconds.coerceIn(0, MAX_AUTO_DIM_SECONDS),
        floatingPillAlpha = sanitizeFloat(floatingPillAlpha, 0.88f, 0.30f, 1.0f),
        floatingPillScale = sanitizeFloat(floatingPillScale, 1.0f, 0.75f, 1.45f),
        floatingPillXFraction = if (floatingPillXFraction.isFinite() && floatingPillXFraction >= 0f) {
            floatingPillXFraction.coerceIn(0f, 1f)
        } else {
            -1f
        },
        floatingPillYFraction = if (floatingPillYFraction.isFinite() && floatingPillYFraction >= 0f) {
            floatingPillYFraction.coerceIn(0f, 1f)
        } else {
            -1f
        },
        lastDistanceMeters = if (lastDistanceMeters.isFinite() && lastDistanceMeters >= 0.0) {
            lastDistanceMeters.coerceAtMost(MAX_DISTANCE_METERS)
        } else {
            0.0
        }
    )

    companion object {
        const val OPAQUE_ALPHA_MASK = 0xFF000000.toInt()
        const val MAX_DURATION_SECONDS = 31_536_000L // 365 days (safe << Long.MAX_VALUE / 1e9)
        const val MAX_AUTO_DIM_SECONDS = 3_600
        const val MAX_DISTANCE_METERS = 1_000_000_000.0

        private fun sanitizeFloat(value: Float, fallback: Float, min: Float, max: Float): Float {
            return if (value.isFinite()) value.coerceIn(min, max) else fallback
        }
    }
}
