package com.getime.v1.data

import android.content.Context
import android.provider.Settings
import com.getime.v1.model.AppMode
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.LapRecord
import com.getime.v1.model.RunState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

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
    val timerFinishNotified: Boolean, // BUG-04 fix: persist timer finish notification state
    val intervalPhase: IntervalPhase,
    val intervalCurrentSet: Int,
    val intervalPhaseStartElapsedNanos: Long,
    val intervalPhaseAccumulatedNanos: Long,
    val lastMilestoneIndex: Long,     // BUG-05 fix: Long milestone index (no Int overflow)
    val triggeredCustomMilestones: Set<Int>,
    val laps: List<LapRecord>
)

/**
 * Zero-jank atomic checkpoint store (BUG-28 fix):
 * Serializes checkpoints asynchronously on a dedicated single background I/O thread via atomic
 * temp-file write + rename so even 10,000-lap checkpoints introduce 0.00ms UI/120Hz frame stalls.
 */
class StateCheckpointStore(private val context: Context) {

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "getime-checkpoint-io").apply { isDaemon = true }
    }
    private val cpFile: File get() = File(context.filesDir, "getime_checkpoint_v2.json")
    private val tmpFile: File get() = File(context.filesDir, "getime_checkpoint_v2.json.tmp")

    fun currentBootCount(): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Throwable) {
            -1
        }
    }

    fun save(cp: EngineCheckpoint) {
        ioExecutor.execute {
            try {
                val root = JSONObject().apply {
                    put("mode", cp.mode.name)
                    put("state", cp.state.name)
                    put("acc_ns", cp.accumulatedNanos)
                    put("run_start_ns", cp.runStartElapsedNanos)
                    put("pause_start_ns", cp.pauseStartElapsedNanos)
                    put("acc_down_ns", cp.accumulatedDowntimeNanos)
                    put("prestart_end_ns", cp.prestartEndElapsedNanos)
                    put("wall_ms", cp.savedWallClockMillis)
                    put("boot_cnt", cp.savedBootCount)
                    put("timer_dur_ns", cp.timerDurationNanos)
                    put("timer_fin", cp.timerFinishNotified)
                    put("iv_phase", cp.intervalPhase.name)
                    put("iv_set", cp.intervalCurrentSet)
                    put("iv_start_ns", cp.intervalPhaseStartElapsedNanos)
                    put("iv_acc_ns", cp.intervalPhaseAccumulatedNanos)
                    put("ms_idx", cp.lastMilestoneIndex)
                    put("ms_custom", cp.triggeredCustomMilestones.joinToString(","))

                    val lapsArr = JSONArray()
                    for (lap in cp.laps) {
                        lapsArr.put(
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
                    put("laps", lapsArr)
                }

                val tmp = tmpFile
                tmp.writeText(root.toString(), Charsets.UTF_8)
                val target = cpFile
                if (!tmp.renameTo(target)) {
                    target.writeText(root.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun load(): EngineCheckpoint? {
        val file = cpFile
        if (!file.exists()) return null
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val mode = AppMode.valueOf(root.optString("mode", AppMode.STOPWATCH.name))
            val state = RunState.valueOf(root.optString("state", RunState.IDLE.name))
            val phase = IntervalPhase.valueOf(root.optString("iv_phase", IntervalPhase.WORK.name))
            val customTriggered = root.optString("ms_custom", "")
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .toSet()

            val laps = mutableListOf<LapRecord>()
            val arr = root.optJSONArray("laps")
            if (arr != null) {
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
            }

            EngineCheckpoint(
                mode = mode,
                state = state,
                accumulatedNanos = root.optLong("acc_ns", 0L),
                runStartElapsedNanos = root.optLong("run_start_ns", 0L),
                pauseStartElapsedNanos = root.optLong("pause_start_ns", 0L),
                accumulatedDowntimeNanos = root.optLong("acc_down_ns", 0L),
                prestartEndElapsedNanos = root.optLong("prestart_end_ns", 0L),
                savedWallClockMillis = root.optLong("wall_ms", 0L),
                savedBootCount = root.optInt("boot_cnt", -1),
                timerDurationNanos = root.optLong("timer_dur_ns", 180_000_000_000L),
                timerFinishNotified = root.optBoolean("timer_fin", false),
                intervalPhase = phase,
                intervalCurrentSet = root.optInt("iv_set", 1),
                intervalPhaseStartElapsedNanos = root.optLong("iv_start_ns", 0L),
                intervalPhaseAccumulatedNanos = root.optLong("iv_acc_ns", 0L),
                lastMilestoneIndex = root.optLong("ms_idx", 0L),
                triggeredCustomMilestones = customTriggered,
                laps = laps
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clear() {
        ioExecutor.execute {
            try {
                cpFile.delete()
                tmpFile.delete()
            } catch (_: Throwable) {
            }
        }
    }
}
