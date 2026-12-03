package com.getime.v1.data

import android.content.Context
import android.content.SharedPreferences
import com.getime.v1.model.*
import java.util.concurrent.CopyOnWriteArraySet

class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("getime_v1_settings", Context.MODE_PRIVATE)

    @Volatile
    var current: AppSettings = load()
        private set

    private val listeners = CopyOnWriteArraySet<(AppSettings) -> Unit>()
    private val updateLock = Any()

    fun addListener(listener: (AppSettings) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (AppSettings) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val next = synchronized(updateLock) {
            val updated = transform(current)
            if (updated == current) return updated
            current = updated
            save(updated)
            updated
        }
        listeners.forEach { it(next) }
        return next
    }

    private fun load(): AppSettings {
        val customListRaw = prefs.getString("milestone_custom", "") ?: ""
        val customList = customListRaw.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it > 0 }
            .distinct()
            .sorted()

        // Gracefully migrate legacy MORPH_TWO_BUTTON enum name to DUAL_FIXED
        val rawLayout = prefs.getString("button_layout_mode", null)
        val layoutMode = if (rawLayout == "MORPH_TWO_BUTTON") {
            ButtonLayoutMode.DUAL_FIXED
        } else {
            enumByName(rawLayout, ButtonLayoutMode.DUAL_FIXED)
        }

        return AppSettings(
            accentPreset = enumByName(prefs.getString("accent_preset", null), AccentPreset.BRAUN_ORANGE),
            customAccentColor = prefs.getInt("custom_accent_color", 0xFFFF5500.toInt()),
            backgroundColor = prefs.getInt("background_color", 0xFF000000.toInt()),
            primaryTextColor = prefs.getInt("primary_text_color", 0xFFFFFFFF.toInt()),
            secondaryTextAlpha = prefs.getFloat("secondary_text_alpha", 0.52f).coerceIn(0.15f, 1.0f),
            fontChoice = enumByName(prefs.getString("font_choice", null), FontChoice.INTER_VARIABLE),
            fontWeight = prefs.getInt("font_weight", 320).coerceIn(100, 900),
            letterSpacingEm = prefs.getFloat("letter_spacing_em", -0.02f).coerceIn(-0.08f, 0.14f),
            timeScale = prefs.getFloat("time_scale", 1.0f).coerceIn(0.65f, 1.45f),
            decimalScaleRatio = prefs.getFloat("decimal_scale_ratio", 0.44f).coerceIn(0.25f, 0.90f),
            precisionMode = enumByName(prefs.getString("precision_mode", null), PrecisionMode.MILLISECONDS),
            hourDisplayMode = enumByName(prefs.getString("hour_display_mode", null), HourDisplayMode.AUTO),
            digitRollTransition = prefs.getBoolean("digit_roll_transition", false),
            showChronoRing = prefs.getBoolean("show_chrono_ring", true),
            showLapMarkersOnRing = prefs.getBoolean("show_lap_markers_on_ring", true),
            hudMirrorMode = prefs.getBoolean("hud_mirror_mode", false),

            touchTriggerMode = enumByName(prefs.getString("touch_trigger_mode", null), TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY),
            buttonLayoutMode = layoutMode,
            swapButtonsLeftRight = prefs.getBoolean("swap_buttons_lr", false),
            bottomThumbOffsetDp = prefs.getInt("bottom_thumb_offset_dp", 0).coerceIn(-24, 72),
            volumeUpAction = enumByName(prefs.getString("vol_up_action", null), VolumeKeyAction.START_STOP),
            volumeDownAction = enumByName(prefs.getString("vol_down_action", null), VolumeKeyAction.LAP),
            orientationLock = enumByName(prefs.getString("orientation_lock", null), OrientationLock.AUTO),

            hapticsEnabled = prefs.getBoolean("haptics_enabled", true),
            hapticProfile = enumByName(prefs.getString("haptic_profile", null), HapticProfile.MECHANICAL_CHRONO),
            hapticIntensity = prefs.getFloat("haptic_intensity", 0.90f).coerceIn(0f, 1f),
            hapticOnStartStop = prefs.getBoolean("haptic_on_start_stop", true),
            hapticOnLap = prefs.getBoolean("haptic_on_lap", true),
            hapticOnReset = prefs.getBoolean("haptic_on_reset", true),
            hapticOnMilestone = prefs.getBoolean("haptic_on_milestone", true),
            hapticOnRelease = prefs.getBoolean("haptic_on_release", true),
            milestone = MilestoneConfig(
                enabled = prefs.getBoolean("milestone_enabled", false),
                intervalSeconds = prefs.getInt("milestone_interval_sec", 60).coerceAtLeast(0),
                customSecondsList = customList,
                visualFlash = prefs.getBoolean("milestone_visual_flash", true),
                hapticPulse = prefs.getBoolean("milestone_haptic_pulse", true)
            ),

            startOffsetSeconds = prefs.getLong("start_offset_sec", 0L).coerceAtLeast(0L),
            prestartSeconds = prefs.getInt("prestart_sec", 0).coerceIn(0, 15),
            autoArchiveOnReset = prefs.getBoolean("auto_archive_on_reset", true),
            timerDurationSeconds = prefs.getLong("timer_duration_sec", 180L).coerceAtLeast(1L),
            timerAllowOvertime = prefs.getBoolean("timer_allow_overtime", true),
            intervalConfig = IntervalConfig(
                workSeconds = prefs.getInt("interval_work_sec", 45).coerceAtLeast(1),
                restSeconds = prefs.getInt("interval_rest_sec", 15).coerceAtLeast(0),
                totalSets = prefs.getInt("interval_total_sets", 8).coerceAtLeast(0),
                autoContinue = prefs.getBoolean("interval_auto_continue", true)
            ),

            liveUpdatesEnabled = prefs.getBoolean("live_updates_enabled", true),
            keepScreenOnWhileRunning = prefs.getBoolean("keep_screen_on", true),
            autoDimAfterSeconds = prefs.getInt("auto_dim_after_sec", 0).coerceAtLeast(0),
            amoledPixelShift = prefs.getBoolean("amoled_pixel_shift", true),
            showPerfHud = prefs.getBoolean("show_perf_hud", false),
            floatingPillAlpha = prefs.getFloat("floating_pill_alpha", 0.88f).coerceIn(0.30f, 1.0f),
            floatingPillScale = prefs.getFloat("floating_pill_scale", 1.0f).coerceIn(0.75f, 1.45f),

            lastDistanceMeters = java.lang.Double.longBitsToDouble(
                prefs.getLong("last_distance_meters_bits", java.lang.Double.doubleToRawLongBits(0.0))
            )
        )
    }

    private fun save(s: AppSettings) {
        prefs.edit().apply {
            putString("accent_preset", s.accentPreset.name)
            putInt("custom_accent_color", s.customAccentColor)
            putInt("background_color", s.backgroundColor)
            putInt("primary_text_color", s.primaryTextColor)
            putFloat("secondary_text_alpha", s.secondaryTextAlpha)
            putString("font_choice", s.fontChoice.name)
            putInt("font_weight", s.fontWeight)
            putFloat("letter_spacing_em", s.letterSpacingEm)
            putFloat("time_scale", s.timeScale)
            putFloat("decimal_scale_ratio", s.decimalScaleRatio)
            putString("precision_mode", s.precisionMode.name)
            putString("hour_display_mode", s.hourDisplayMode.name)
            putBoolean("digit_roll_transition", s.digitRollTransition)
            putBoolean("show_chrono_ring", s.showChronoRing)
            putBoolean("show_lap_markers_on_ring", s.showLapMarkersOnRing)
            putBoolean("hud_mirror_mode", s.hudMirrorMode)

            putString("touch_trigger_mode", s.touchTriggerMode.name)
            putString("button_layout_mode", s.buttonLayoutMode.name)
            putBoolean("swap_buttons_lr", s.swapButtonsLeftRight)
            putInt("bottom_thumb_offset_dp", s.bottomThumbOffsetDp)
            putString("vol_up_action", s.volumeUpAction.name)
            putString("vol_down_action", s.volumeDownAction.name)
            putString("orientation_lock", s.orientationLock.name)

            putBoolean("haptics_enabled", s.hapticsEnabled)
            putString("haptic_profile", s.hapticProfile.name)
            putFloat("haptic_intensity", s.hapticIntensity)
            putBoolean("haptic_on_start_stop", s.hapticOnStartStop)
            putBoolean("haptic_on_lap", s.hapticOnLap)
            putBoolean("haptic_on_reset", s.hapticOnReset)
            putBoolean("haptic_on_milestone", s.hapticOnMilestone)
            putBoolean("haptic_on_release", s.hapticOnRelease)
            putBoolean("milestone_enabled", s.milestone.enabled)
            putInt("milestone_interval_sec", s.milestone.intervalSeconds)
            putString("milestone_custom", s.milestone.customSecondsList.joinToString(","))
            putBoolean("milestone_visual_flash", s.milestone.visualFlash)
            putBoolean("milestone_haptic_pulse", s.milestone.hapticPulse)

            putLong("start_offset_sec", s.startOffsetSeconds)
            putInt("prestart_sec", s.prestartSeconds)
            putBoolean("auto_archive_on_reset", s.autoArchiveOnReset)
            putLong("timer_duration_sec", s.timerDurationSeconds)
            putBoolean("timer_allow_overtime", s.timerAllowOvertime)
            putInt("interval_work_sec", s.intervalConfig.workSeconds)
            putInt("interval_rest_sec", s.intervalConfig.restSeconds)
            putInt("interval_total_sets", s.intervalConfig.totalSets)
            putBoolean("interval_auto_continue", s.intervalConfig.autoContinue)

            putBoolean("live_updates_enabled", s.liveUpdatesEnabled)
            putBoolean("keep_screen_on", s.keepScreenOnWhileRunning)
            putInt("auto_dim_after_sec", s.autoDimAfterSeconds)
            putBoolean("amoled_pixel_shift", s.amoledPixelShift)
            putBoolean("show_perf_hud", s.showPerfHud)
            putFloat("floating_pill_alpha", s.floatingPillAlpha)
            putFloat("floating_pill_scale", s.floatingPillScale)

            putLong("last_distance_meters_bits", java.lang.Double.doubleToRawLongBits(s.lastDistanceMeters))
            apply()
        }
    }

    private inline fun <reified T : Enum<T>> enumByName(name: String?, fallback: T): T {
        if (name == null) return fallback
        return try {
            enumValueOf<T>(name)
        } catch (_: IllegalArgumentException) {
            fallback
        }
    }
}
