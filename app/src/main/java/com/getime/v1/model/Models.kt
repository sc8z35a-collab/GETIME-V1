package com.getime.v1.model

enum class AppMode(val shortLabel: String, val jpLabel: String) {
    STOPWATCH("STOPWATCH", "ストップウォッチ"),
    TIMER("TIMER", "タイマー"),
    INTERVAL("INTERVAL", "インターバル")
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
    INTER_VARIABLE("fonts/inter_variable.ttf", "Inter Variable (スイス)", true),
    JETBRAINS_MONO_VARIABLE("fonts/jetbrains_mono_variable.ttf", "JetBrains Mono (計器)", false)
}

enum class AccentPreset(val colorInt: Int, val jpLabel: String) {
    BRAUN_ORANGE(0xFFFF5500.toInt(), "Braun Signal Orange"),
    SWISS_RED(0xFFFF2D20.toInt(), "Swiss Railway Red"),
    BRAUN_YELLOW(0xFFFFD000.toInt(), "Braun Chrono Yellow"),
    PURE_WHITE(0xFFFFFFFF.toInt(), "Pure Monochrome"),
    CUSTOM(0xFFFF5500.toInt(), "カスタムHEX (1677万色)")
}

enum class ButtonLayoutMode(val jpLabel: String) {
    MORPH_TWO_BUTTON("2ボタン変身型 (ミニマル)"),
    THREE_BUTTON("常時3ボタン (Reset / Start / Lap)"),
    FULLSCREEN_TAP("画面全域タップ (ボタン最小)")
}

enum class TouchTriggerMode(val jpLabel: String) {
    ACTION_DOWN_ZERO_LATENCY("触れた瞬間 0ms発火 (480Hz)"),
    ACTION_UP_STANDARD("指を離した時 (誤爆防止)")
}

enum class OrientationLock(val jpLabel: String) {
    AUTO("縦横自動 (横は巨大表示)"),
    PORTRAIT("縦画面固定"),
    LANDSCAPE("横画面固定")
}

enum class HapticProfile(val jpLabel: String) {
    MECHANICAL_CHRONO("機械式クロノグラフ"),
    MICRO_TICK("超微細クリック"),
    STRONG_PULSE("強め確実パルス")
}

enum class VolumeKeyAction(val jpLabel: String) {
    START_STOP("スタート / ストップ"),
    LAP("ラップ / スプリット"),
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
    val recordedEpochMillis: Long = System.currentTimeMillis()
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
    val laps: List<LapRecord> = emptyList()
)

data class IntervalConfig(
    val workSeconds: Int = 45,
    val restSeconds: Int = 15,
    val totalSets: Int = 8, // 0 = unlimited
    val autoContinue: Boolean = true
)

data class MilestoneConfig(
    val enabled: Boolean = false,
    val intervalSeconds: Int = 60, // 0 = disabled periodic
    val customSecondsList: List<Int> = emptyList(), // arbitrary custom timestamps
    val visualFlash: Boolean = true,
    val hapticPulse: Boolean = true
)

data class AppSettings(
    // Visual & Typography (Q1-Q6, Q31-Q35)
    val accentPreset: AccentPreset = AccentPreset.BRAUN_ORANGE,
    val customAccentColor: Int = 0xFFFF5500.toInt(),
    val backgroundColor: Int = 0xFF000000.toInt(),
    val primaryTextColor: Int = 0xFFFFFFFF.toInt(),
    val secondaryTextAlpha: Float = 0.52f, // decimal digits opacity
    val fontChoice: FontChoice = FontChoice.INTER_VARIABLE,
    val fontWeight: Int = 320, // 100..900 continuous
    val letterSpacingEm: Float = -0.02f, // -0.06..0.12
    val timeScale: Float = 1.0f, // 0.65..1.45
    val decimalScaleRatio: Float = 0.44f, // 0.28..0.85
    val precisionMode: PrecisionMode = PrecisionMode.MILLISECONDS,
    val hourDisplayMode: HourDisplayMode = HourDisplayMode.AUTO,
    val digitRollTransition: Boolean = false, // Q35-A optional subtle vertical roll on >= seconds
    val showChronoRing: Boolean = true, // Q2-B / Q31-A Swiss 60s precision dial
    val showLapMarkersOnRing: Boolean = true,
    val showCurrentLapSubline: Boolean = true,
    val showDowntimeSubline: Boolean = true,
    val hudMirrorMode: Boolean = false, // Q12-A

    // Input & Ergonomics (Q7-Q12, Q36-Q37)
    val touchTriggerMode: TouchTriggerMode = TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY,
    val buttonLayoutMode: ButtonLayoutMode = ButtonLayoutMode.MORPH_TWO_BUTTON,
    val swapButtonsLeftRight: Boolean = false,
    val bottomThumbOffsetDp: Int = 0, // -24..64 dp vertical thumb positioning
    val volumeUpAction: VolumeKeyAction = VolumeKeyAction.START_STOP,
    val volumeDownAction: VolumeKeyAction = VolumeKeyAction.LAP,
    val orientationLock: OrientationLock = OrientationLock.AUTO,

    // Haptics & Milestones (Q13-Q15, Q38-Q39)
    val hapticsEnabled: Boolean = true,
    val hapticProfile: HapticProfile = HapticProfile.MECHANICAL_CHRONO,
    val hapticIntensity: Float = 0.85f, // 0.0..1.0
    val hapticOnStartStop: Boolean = true,
    val hapticOnLap: Boolean = true,
    val hapticOnReset: Boolean = true,
    val hapticOnMilestone: Boolean = true,
    val milestone: MilestoneConfig = MilestoneConfig(),

    // Measurement extensions (Q18-Q20)
    val startOffsetSeconds: Long = 0L,
    val prestartSeconds: Int = 0, // 0 = off, 3 = 3-2-1, etc.
    val autoArchiveOnReset: Boolean = true,
    val timerDurationSeconds: Long = 180L, // default 3:00
    val timerAllowOvertime: Boolean = true,
    val intervalConfig: IntervalConfig = IntervalConfig(),

    // OS Integration & Display protection (Q22-Q26, Q40)
    val liveUpdatesEnabled: Boolean = true,
    val keepScreenOnWhileRunning: Boolean = true,
    val autoDimAfterSeconds: Int = 0, // 0 = off, e.g. 60, 120, 300
    val amoledPixelShift: Boolean = true,
    val floatingPillAlpha: Float = 0.88f,
    val floatingPillScale: Float = 1.0f,

    // Analysis helper
    val lastDistanceMeters: Double = 0.0
) {
    val activeAccentColor: Int
        get() = if (accentPreset == AccentPreset.CUSTOM) customAccentColor else accentPreset.colorInt
}
