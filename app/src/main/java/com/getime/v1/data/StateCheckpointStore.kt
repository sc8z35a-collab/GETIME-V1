package com.getime.v1.data

import android.content.Context
import android.provider.Settings
import com.getime.v1.model.AppMode
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.LapRecord
import com.getime.v1.model.RunState
import org.json.JSONArray
import org.json.JSONObject

data class EngineCheckpoint(
    val mode: AppMode,
    val state: RunState,
    val accumulatedNanos: Long,
    val runStartElapsedNanos: Long,
    val pauseStartElapsedNanos: Long,
    val accumulatedDowntimeNanos: Long,
    val prestartEndElapsedNanos: Long,
    val savedWallClockMillis: Long,
    val savedBootCount: Int,
    val timerDurationNanos: Long,
    val intervalPhase: IntervalPhase,
    val intervalCurrentSet: Int,
    val intervalPhaseStartElapsedNanos: Long,
    val intervalPhaseAccumulatedNanos: Long,
    val lastMilestoneIndex: Int,
    val triggeredCustomMilestones: Set<Int>,
    val laps: List<LapRecord>
)

class StateCheckpointStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("getime_v1_checkpoint", Context.MODE_PRIVATE)

    fun currentBootCount(): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Throwable) {
            -1
        }
    }

    fun save(cp: EngineCheckpoint) {
        val lapsJson = JSONArray()
        for (lap in cp.laps) {
            lapsJson.put(
                JSONObject().apply {
                    put("i", lap.index)
                    put("s", lap.splitNanos)
                    put("l", lap.lapNanos)
                    if (lap.deltaFromPrevNanos != null) put("d", lap.deltaFromPrevNanos)
                    if (lap.note.isNotEmpty()) put("n", lap.note)
                    put("t", lap.recordedEpochMillis)
                }
            )
        }

        prefs.edit().apply {
            putBoolean("has_cp", true)
            putString("mode", cp.mode.name)
            putString("state", cp.state.name)
            putLong("acc_ns", cp.accumulatedNanos)
            putLong("run_start_ns", cp.runStartElapsedNanos)
            putLong("pause_start_ns", cp.pauseStartElapsedNanos)
            putLong("acc_down_ns", cp.accumulatedDowntimeNanos)
            putLong("prestart_end_ns", cp.prestartEndElapsedNanos)
            putLong("wall_ms", cp.savedWallClockMillis)
            putInt("boot_cnt", cp.savedBootCount)
            putLong("timer_dur_ns", cp.timerDurationNanos)
            putString("iv_phase", cp.intervalPhase.name)
            putInt("iv_set", cp.intervalCurrentSet)
            putLong("iv_start_ns", cp.intervalPhaseStartElapsedNanos)
            putLong("iv_acc_ns", cp.intervalPhaseAccumulatedNanos)
            putInt("ms_idx", cp.lastMilestoneIndex)
            putString("ms_custom", cp.triggeredCustomMilestones.joinToString(","))
            putString("laps_json", lapsJson.toString())
            apply()
        }
    }

    fun load(): EngineCheckpoint? {
        if (!prefs.getBoolean("has_cp", false)) return null
        return try {
            val mode = AppMode.valueOf(prefs.getString("mode", AppMode.STOPWATCH.name)!!)
            val state = RunState.valueOf(prefs.getString("state", RunState.IDLE.name)!!)
            val phase = IntervalPhase.valueOf(prefs.getString("iv_phase", IntervalPhase.WORK.name)!!)
            val customTriggered = (prefs.getString("ms_custom", "") ?: "")
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .toSet()

            val laps = mutableListOf<LapRecord>()
            val lapsRaw = prefs.getString("laps_json", "[]") ?: "[]"
            val arr = JSONArray(lapsRaw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                laps.add(
                    LapRecord(
                        index = o.getInt("i"),
                        splitNanos = o.getLong("s"),
                        lapNanos = o.getLong("l"),
                        deltaFromPrevNanos = if (o.has("d")) o.getLong("d") else null,
                        note = o.optString("n", ""),
                        recordedEpochMillis = o.optLong("t", 0L)
                    )
                )
            }

            EngineCheckpoint(
                mode = mode,
                state = state,
                accumulatedNanos = prefs.getLong("acc_ns", 0L),
                runStartElapsedNanos = prefs.getLong("run_start_ns", 0L),
                pauseStartElapsedNanos = prefs.getLong("pause_start_ns", 0L),
                accumulatedDowntimeNanos = prefs.getLong("acc_down_ns", 0L),
                prestartEndElapsedNanos = prefs.getLong("prestart_end_ns", 0L),
                savedWallClockMillis = prefs.getLong("wall_ms", 0L),
                savedBootCount = prefs.getInt("boot_cnt", -1),
                timerDurationNanos = prefs.getLong("timer_dur_ns", 180_000_000_000L),
                intervalPhase = phase,
                intervalCurrentSet = prefs.getInt("iv_set", 1),
                intervalPhaseStartElapsedNanos = prefs.getLong("iv_start_ns", 0L),
                intervalPhaseAccumulatedNanos = prefs.getLong("iv_acc_ns", 0L),
                lastMilestoneIndex = prefs.getInt("ms_idx", 0),
                triggeredCustomMilestones = customTriggered,
                laps = laps
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
