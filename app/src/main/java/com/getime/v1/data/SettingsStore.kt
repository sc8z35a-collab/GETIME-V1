package com.getime.v1.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.getime.v1.model.*
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Thread-safe, diff-writing, coalesced SharedPreferences store.
 * Fixes CORE-66..72:
 * - Full AppSettings.sanitized() on both load() and update() (prevents Float.NaN / Infinity / alpha corruption)
 * - ClassCastException-safe typed SharedPreferences getters
 * - Diff-writes only changed keys and coalesces high-frequency slider bursts to eliminate QueuedWork disk storms
 * - Monotonically ordered, exception-isolated listener dispatch
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("getime_v1_settings", Context.MODE_PRIVATE)

    @Volatile
    var current: AppSettings = load()
        private set

    private val listeners = CopyOnWriteArraySet<(AppSettings) -> Unit>()
    private val updateLock = Any()
    private val notifyLock = Any()
    private val persistHandler = Handler(Looper.getMainLooper())

    private var lastPersisted: AppSettings = current
    private var lastDiskWriteElapsedMs: Long = 0L
    private var persistScheduled: Boolean = false
    private var stateVersion: Long = 0L
    private var lastNotifiedVersion: Long = 0L

    private val deferredFlushRunnable = Runnable {
        flush(sync = false)
    }

    fun addListener(listener: (AppSettings) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (AppSettings) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val next: AppSettings
        val myVersion: Long
        synchronized(updateLock) {
            val prev = current
            val updated = transform(prev).sanitized()
            if (updated == prev) return prev
            current = updated
            stateVersion++
            myVersion = stateVersion
            next = updated

            val now = SystemClock.elapsedRealtime()
            if (now - lastDiskWriteElapsedMs >= PERSIST_COALESCE_MS) {
                writeDiffLocked(lastPersisted, updated, sync = false)
                lastPersisted = updated
                lastDiskWriteElapsedMs = now
                if (persistScheduled) {
                    persistScheduled = false
                    persistHandler.removeCallbacks(deferredFlushRunnable)
                }
            } else if (!persistScheduled) {
                persistScheduled = true
                persistHandler.postDelayed(deferredFlushRunnable, PERSIST_COALESCE_MS)
            }
        }
        dispatchListenersOrdered(next, myVersion)
        return next
    }

    fun flush(sync: Boolean = false) {
        synchronized(updateLock) {
            if (persistScheduled) {
                persistScheduled = false
                persistHandler.removeCallbacks(deferredFlushRunnable)
            }
            if (current != lastPersisted) {
                writeDiffLocked(lastPersisted, current, sync = sync)
                lastPersisted = current
                lastDiskWriteElapsedMs = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun dispatchListenersOrdered(snapshot: AppSettings, version: Long) {
        synchronized(notifyLock) {
            if (version <= lastNotifiedVersion) return
            lastNotifiedVersion = version
            for (listener in listeners) {
                try {
                    listener(snapshot)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun load(): AppSettings {
        val customListRaw = safeString("milestone_custom", "")
        val customList = customListRaw.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it > 0 }
            .distinct()
            .sorted()

        val rawLayout = safeStringOrNull("button_layout_mode")
        val layoutMode = if (rawLayout == "MORPH_TWO_BUTTON") {
            ButtonLayoutMode.DUAL_FIXED
        } else {
            enumByName(rawLayout, ButtonLayoutMode.DUAL_FIXED)
        }

        val loaded = AppSettings(
            accentPreset = enumByName(safeStringOrNull("accent_preset"), AccentPreset.BRAUN_ORANGE),
            customAccentColor = safeInt("custom_accent_color", 0xFFFF5500.toInt()),
            backgroundColor = safeInt("background_color", 0xFF000000.toInt()),
            primaryTextColor = safeInt("primary_text_color", 0xFFFFFFFF.toInt()),
            secondaryTextAlpha = safeFloat("secondary_text_alpha", 0.52f),
            fontChoice = enumByName(safeStringOrNull("font_choice"), FontChoice.INTER_VARIABLE),
            fontWeight = safeInt("font_weight", 320),
            letterSpacingEm = safeFloat("letter_spacing_em", -0.02f),
            timeScale = safeFloat("time_scale", 1.0f),
            decimalScaleRatio = safeFloat("decimal_scale_ratio", 0.44f),
            precisionMode = enumByName(safeStringOrNull("precision_mode"), PrecisionMode.MILLISECONDS),
            hourDisplayMode = enumByName(safeStringOrNull("hour_display_mode"), HourDisplayMode.AUTO),
            digitRollTransition = safeBoolean("digit_roll_transition", false),
            showChronoRing = safeBoolean("show_chrono_ring", true),
            showLapMarkersOnRing = safeBoolean("show_lap_markers_on_ring", true),
            hudMirrorMode = safeBoolean("hud_mirror_mode", false),

            touchTriggerMode = enumByName(safeStringOrNull("touch_trigger_mode"), TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY),
            buttonLayoutMode = layoutMode,
            swapButtonsLeftRight = safeBoolean("swap_buttons_lr", false),
            bottomThumbOffsetDp = safeInt("bottom_thumb_offset_dp", 0),
            volumeUpAction = enumByName(safeStringOrNull("vol_up_action"), VolumeKeyAction.START_STOP),
            volumeDownAction = enumByName(safeStringOrNull("vol_down_action"), VolumeKeyAction.LAP),
            orientationLock = enumByName(safeStringOrNull("orientation_lock"), OrientationLock.AUTO),

            hapticsEnabled = safeBoolean("haptics_enabled", true),
            hapticProfile = enumByName(safeStringOrNull("haptic_profile"), HapticProfile.MECHANICAL_CHRONO),
            hapticIntensity = safeFloat("haptic_intensity", 0.90f),
            hapticOnStartStop = safeBoolean("haptic_on_start_stop", true),
            hapticOnLap = safeBoolean("haptic_on_lap", true),
            hapticOnReset = safeBoolean("haptic_on_reset", true),
            hapticOnMilestone = safeBoolean("haptic_on_milestone", true),
            hapticOnRelease = safeBoolean("haptic_on_release", true),
            milestone = MilestoneConfig(
                enabled = safeBoolean("milestone_enabled", false),
                intervalSeconds = safeInt("milestone_interval_sec", 60),
                customSecondsList = customList,
                visualFlash = safeBoolean("milestone_visual_flash", true),
                hapticPulse = safeBoolean("milestone_haptic_pulse", true)
            ),

            startOffsetSeconds = safeLong("start_offset_sec", 0L),
            prestartSeconds = safeInt("prestart_sec", 0),
            autoArchiveOnReset = safeBoolean("auto_archive_on_reset", true),
            timerDurationSeconds = safeLong("timer_duration_sec", 180L),
            timerAllowOvertime = safeBoolean("timer_allow_overtime", true),
            intervalConfig = IntervalConfig(
                workSeconds = safeInt("interval_work_sec", 45),
                restSeconds = safeInt("interval_rest_sec", 15),
                totalSets = safeInt("interval_total_sets", 8),
                autoContinue = safeBoolean("interval_auto_continue", true)
            ),

            liveUpdatesEnabled = safeBoolean("live_updates_enabled", true),
            keepScreenOnWhileRunning = safeBoolean("keep_screen_on", true),
            autoDimAfterSeconds = safeInt("auto_dim_after_sec", 0),
            amoledPixelShift = safeBoolean("amoled_pixel_shift", true),
            showPerfHud = safeBoolean("show_perf_hud", false),
            floatingPillAlpha = safeFloat("floating_pill_alpha", 0.88f),
            floatingPillScale = safeFloat("floating_pill_scale", 1.0f),
            floatingPillXFraction = safeFloat("floating_pill_x_frac", -1f),
            floatingPillYFraction = safeFloat("floating_pill_y_frac", -1f),

            lastDistanceMeters = java.lang.Double.longBitsToDouble(
                safeLong("last_distance_meters_bits", java.lang.Double.doubleToRawLongBits(0.0))
            )
        )
        return loaded.sanitized()
    }

    private fun writeDiffLocked(prev: AppSettings, next: AppSettings, sync: Boolean) {
        val editor = prefs.edit()
        var dirty = false

        if (prev.accentPreset != next.accentPreset) { editor.putString("accent_preset", next.accentPreset.name); dirty = true }
        if (prev.customAccentColor != next.customAccentColor) { editor.putInt("custom_accent_color", next.customAccentColor); dirty = true }
        if (prev.backgroundColor != next.backgroundColor) { editor.putInt("background_color", next.backgroundColor); dirty = true }
        if (prev.primaryTextColor != next.primaryTextColor) { editor.putInt("primary_text_color", next.primaryTextColor); dirty = true }
        if (prev.secondaryTextAlpha != next.secondaryTextAlpha) { editor.putFloat("secondary_text_alpha", next.secondaryTextAlpha); dirty = true }
        if (prev.fontChoice != next.fontChoice) { editor.putString("font_choice", next.fontChoice.name); dirty = true }
        if (prev.fontWeight != next.fontWeight) { editor.putInt("font_weight", next.fontWeight); dirty = true }
        if (prev.letterSpacingEm != next.letterSpacingEm) { editor.putFloat("letter_spacing_em", next.letterSpacingEm); dirty = true }
        if (prev.timeScale != next.timeScale) { editor.putFloat("time_scale", next.timeScale); dirty = true }
        if (prev.decimalScaleRatio != next.decimalScaleRatio) { editor.putFloat("decimal_scale_ratio", next.decimalScaleRatio); dirty = true }
        if (prev.precisionMode != next.precisionMode) { editor.putString("precision_mode", next.precisionMode.name); dirty = true }
        if (prev.hourDisplayMode != next.hourDisplayMode) { editor.putString("hour_display_mode", next.hourDisplayMode.name); dirty = true }
        if (prev.digitRollTransition != next.digitRollTransition) { editor.putBoolean("digit_roll_transition", next.digitRollTransition); dirty = true }
        if (prev.showChronoRing != next.showChronoRing) { editor.putBoolean("show_chrono_ring", next.showChronoRing); dirty = true }
        if (prev.showLapMarkersOnRing != next.showLapMarkersOnRing) { editor.putBoolean("show_lap_markers_on_ring", next.showLapMarkersOnRing); dirty = true }
        if (prev.hudMirrorMode != next.hudMirrorMode) { editor.putBoolean("hud_mirror_mode", next.hudMirrorMode); dirty = true }

        if (prev.touchTriggerMode != next.touchTriggerMode) { editor.putString("touch_trigger_mode", next.touchTriggerMode.name); dirty = true }
        if (prev.buttonLayoutMode != next.buttonLayoutMode) { editor.putString("button_layout_mode", next.buttonLayoutMode.name); dirty = true }
        if (prev.swapButtonsLeftRight != next.swapButtonsLeftRight) { editor.putBoolean("swap_buttons_lr", next.swapButtonsLeftRight); dirty = true }
        if (prev.bottomThumbOffsetDp != next.bottomThumbOffsetDp) { editor.putInt("bottom_thumb_offset_dp", next.bottomThumbOffsetDp); dirty = true }
        if (prev.volumeUpAction != next.volumeUpAction) { editor.putString("vol_up_action", next.volumeUpAction.name); dirty = true }
        if (prev.volumeDownAction != next.volumeDownAction) { editor.putString("vol_down_action", next.volumeDownAction.name); dirty = true }
        if (prev.orientationLock != next.orientationLock) { editor.putString("orientation_lock", next.orientationLock.name); dirty = true }

        if (prev.hapticsEnabled != next.hapticsEnabled) { editor.putBoolean("haptics_enabled", next.hapticsEnabled); dirty = true }
        if (prev.hapticProfile != next.hapticProfile) { editor.putString("haptic_profile", next.hapticProfile.name); dirty = true }
        if (prev.hapticIntensity != next.hapticIntensity) { editor.putFloat("haptic_intensity", next.hapticIntensity); dirty = true }
        if (prev.hapticOnStartStop != next.hapticOnStartStop) { editor.putBoolean("haptic_on_start_stop", next.hapticOnStartStop); dirty = true }
        if (prev.hapticOnLap != next.hapticOnLap) { editor.putBoolean("haptic_on_lap", next.hapticOnLap); dirty = true }
        if (prev.hapticOnReset != next.hapticOnReset) { editor.putBoolean("haptic_on_reset", next.hapticOnReset); dirty = true }
        if (prev.hapticOnMilestone != next.hapticOnMilestone) { editor.putBoolean("haptic_on_milestone", next.hapticOnMilestone); dirty = true }
        if (prev.hapticOnRelease != next.hapticOnRelease) { editor.putBoolean("haptic_on_release", next.hapticOnRelease); dirty = true }
        if (prev.milestone.enabled != next.milestone.enabled) { editor.putBoolean("milestone_enabled", next.milestone.enabled); dirty = true }
        if (prev.milestone.intervalSeconds != next.milestone.intervalSeconds) { editor.putInt("milestone_interval_sec", next.milestone.intervalSeconds); dirty = true }
        if (prev.milestone.customSecondsList != next.milestone.customSecondsList) { editor.putString("milestone_custom", next.milestone.customSecondsList.joinToString(",")); dirty = true }
        if (prev.milestone.visualFlash != next.milestone.visualFlash) { editor.putBoolean("milestone_visual_flash", next.milestone.visualFlash); dirty = true }
        if (prev.milestone.hapticPulse != next.milestone.hapticPulse) { editor.putBoolean("milestone_haptic_pulse", next.milestone.hapticPulse); dirty = true }

        if (prev.startOffsetSeconds != next.startOffsetSeconds) { editor.putLong("start_offset_sec", next.startOffsetSeconds); dirty = true }
        if (prev.prestartSeconds != next.prestartSeconds) { editor.putInt("prestart_sec", next.prestartSeconds); dirty = true }
        if (prev.autoArchiveOnReset != next.autoArchiveOnReset) { editor.putBoolean("auto_archive_on_reset", next.autoArchiveOnReset); dirty = true }
        if (prev.timerDurationSeconds != next.timerDurationSeconds) { editor.putLong("timer_duration_sec", next.timerDurationSeconds); dirty = true }
        if (prev.timerAllowOvertime != next.timerAllowOvertime) { editor.putBoolean("timer_allow_overtime", next.timerAllowOvertime); dirty = true }
        if (prev.intervalConfig.workSeconds != next.intervalConfig.workSeconds) { editor.putInt("interval_work_sec", next.intervalConfig.workSeconds); dirty = true }
        if (prev.intervalConfig.restSeconds != next.intervalConfig.restSeconds) { editor.putInt("interval_rest_sec", next.intervalConfig.restSeconds); dirty = true }
        if (prev.intervalConfig.totalSets != next.intervalConfig.totalSets) { editor.putInt("interval_total_sets", next.intervalConfig.totalSets); dirty = true }
        if (prev.intervalConfig.autoContinue != next.intervalConfig.autoContinue) { editor.putBoolean("interval_auto_continue", next.intervalConfig.autoContinue); dirty = true }

        if (prev.liveUpdatesEnabled != next.liveUpdatesEnabled) { editor.putBoolean("live_updates_enabled", next.liveUpdatesEnabled); dirty = true }
        if (prev.keepScreenOnWhileRunning != next.keepScreenOnWhileRunning) { editor.putBoolean("keep_screen_on", next.keepScreenOnWhileRunning); dirty = true }
        if (prev.autoDimAfterSeconds != next.autoDimAfterSeconds) { editor.putInt("auto_dim_after_sec", next.autoDimAfterSeconds); dirty = true }
        if (prev.amoledPixelShift != next.amoledPixelShift) { editor.putBoolean("amoled_pixel_shift", next.amoledPixelShift); dirty = true }
        if (prev.showPerfHud != next.showPerfHud) { editor.putBoolean("show_perf_hud", next.showPerfHud); dirty = true }
        if (prev.floatingPillAlpha != next.floatingPillAlpha) { editor.putFloat("floating_pill_alpha", next.floatingPillAlpha); dirty = true }
        if (prev.floatingPillScale != next.floatingPillScale) { editor.putFloat("floating_pill_scale", next.floatingPillScale); dirty = true }
        if (prev.floatingPillXFraction != next.floatingPillXFraction) { editor.putFloat("floating_pill_x_frac", next.floatingPillXFraction); dirty = true }
        if (prev.floatingPillYFraction != next.floatingPillYFraction) { editor.putFloat("floating_pill_y_frac", next.floatingPillYFraction); dirty = true }

        val prevBits = java.lang.Double.doubleToRawLongBits(prev.lastDistanceMeters)
        val nextBits = java.lang.Double.doubleToRawLongBits(next.lastDistanceMeters)
        if (prevBits != nextBits) { editor.putLong("last_distance_meters_bits", nextBits); dirty = true }

        if (dirty) {
            if (sync) editor.commit() else editor.apply()
        }
    }

    private fun safeString(key: String, fallback: String): String =
        try { prefs.getString(key, fallback) ?: fallback } catch (_: ClassCastException) { fallback }

    private fun safeStringOrNull(key: String): String? =
        try { prefs.getString(key, null) } catch (_: ClassCastException) { null }

    private fun safeInt(key: String, fallback: Int): Int =
        try { prefs.getInt(key, fallback) } catch (_: ClassCastException) { fallback }

    private fun safeLong(key: String, fallback: Long): Long =
        try { prefs.getLong(key, fallback) } catch (_: ClassCastException) { fallback }

    private fun safeFloat(key: String, fallback: Float): Float =
        try { prefs.getFloat(key, fallback) } catch (_: ClassCastException) { fallback }

    private fun safeBoolean(key: String, fallback: Boolean): Boolean =
        try { prefs.getBoolean(key, fallback) } catch (_: ClassCastException) { fallback }

    private inline fun <reified T : Enum<T>> enumByName(name: String?, fallback: T): T {
        if (name == null) return fallback
        return try {
            enumValueOf<T>(name)
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }

    companion object {
        private const val PERSIST_COALESCE_MS = 120L
    }
}
