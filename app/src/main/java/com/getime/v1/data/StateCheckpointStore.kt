package com.getime.v1.data

import android.content.Context
import android.provider.Settings
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.getime.v1.model.AppMode
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.LapRecord
import com.getime.v1.model.RunState
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class EngineCheckpoint(
    val schemaVersion: Int = StateCheckpointStore.CURRENT_SCHEMA_VERSION,
    val mode: AppMode,
    val state: RunState,
    val accumulatedNanos: Long,
    val runStartElapsedNanos: Long,
    val pauseStartElapsedNanos: Long,
    val accumulatedDowntimeNanos: Long,
    val prestartEndElapsedNanos: Long,
    val prestartDurationNanos: Long = 0L,
    val savedElapsedNanos: Long = 0L,
    val savedWallClockMillis: Long,
    val savedBootCount: Int,
    val timerDurationNanos: Long,
    val timerFinishNotified: Boolean,
    val hasCustomIdleTimerDuration: Boolean = false,
    val intervalPhase: IntervalPhase,
    val intervalCurrentSet: Int,
    val intervalPhaseStartElapsedNanos: Long,
    val intervalPhaseAccumulatedNanos: Long,
    val lastMilestoneIndex: Long,
    val triggeredCustomMilestones: Set<Int>,
    val laps: List<LapRecord>
)

/**
 * Zero-jank, crash-safe, streaming atomic checkpoint store.
 * Fixes CORE-73..79 & OS-32/33:
 * - Synchronizes load() with async save()/clear() via ioLock + in-memory pending op check
 * - Latest-wins coalescing via AtomicReference<PendingOp> + explicit flush() barrier
 * - Uses android.util.AtomicFile (fsync + atomic rename + backup recovery)
 * - Streaming android.util.JsonWriter / JsonReader (O(1) memory even for 10,000+ laps)
 * - Null-safe "d" reading, tolerant enum & per-lap parsing, corrupt-file quarantine
 * - Lazy cached BOOT_COUNT (avoids repeated ContentResolver Binder IPC inside engine lock)
 * - Uses applicationContext to prevent Activity leaks
 */
class StateCheckpointStore(context: Context) {

    private sealed class PendingOp {
        data class Save(val cp: EngineCheckpoint) : PendingOp()
        data object Clear : PendingOp()
    }

    private val appContext: Context = context.applicationContext
    private val ioLock = Any()
    private val pendingOp = AtomicReference<PendingOp?>(null)
    private val drainScheduled = AtomicBoolean(false)

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "getime-checkpoint-io").apply { isDaemon = false }
    }

    private val cpFile: File get() = File(appContext.filesDir, CHECKPOINT_FILENAME)
    private val legacyTmpFile: File get() = File(appContext.filesDir, "$CHECKPOINT_FILENAME.tmp")
    private val atomicFile: AtomicFile get() = AtomicFile(cpFile)

    @Volatile
    private var cachedBootCount: Int = BOOT_COUNT_UNINITIALIZED

    fun currentBootCount(): Int {
        val cached = cachedBootCount
        if (cached != BOOT_COUNT_UNINITIALIZED) return cached
        val resolved = try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Exception) {
            -1
        }
        cachedBootCount = resolved
        return resolved
    }

    fun save(cp: EngineCheckpoint) {
        pendingOp.set(PendingOp.Save(cp))
        scheduleDrain()
    }

    fun clear() {
        pendingOp.set(PendingOp.Clear)
        scheduleDrain()
    }

    /**
     * Blocks until all queued checkpoint writes/clears have fsync'd to disk.
     * Call from BroadcastReceiver.goAsync(), ACTION_SHUTDOWN, or Activity.onStop().
     */
    fun flush(timeoutMs: Long = 2_000L): Boolean {
        return try {
            ioExecutor.submit { drainPendingOps() }.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (_: Exception) {
            // Best-effort inline drain if executor timed out or was interrupted
            try {
                drainPendingOps()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun load(): EngineCheckpoint? {
        synchronized(ioLock) {
            when (val op = pendingOp.get()) {
                is PendingOp.Save -> return op.cp
                PendingOp.Clear -> return null
                null -> {}
            }
            val af = atomicFile
            if (!af.baseFile.exists() && !File(af.baseFile.path + ".bak").exists()) {
                return null
            }
            return try {
                af.openRead().use { stream ->
                    JsonReader(BufferedReader(InputStreamReader(stream, Charsets.UTF_8))).use { reader ->
                        readCheckpoint(reader)
                    }
                }
            } catch (_: Exception) {
                quarantineCorruptFileLocked()
                null
            }
        }
    }

    private fun scheduleDrain() {
        if (drainScheduled.compareAndSet(false, true)) {
            ioExecutor.execute { drainPendingOps() }
        }
    }

    private fun drainPendingOps() {
        synchronized(ioLock) {
            while (true) {
                val op = pendingOp.getAndSet(null)
                if (op == null) {
                    drainScheduled.set(false)
                    if (pendingOp.get() != null && drainScheduled.compareAndSet(false, true)) {
                        continue
                    }
                    break
                }
                when (op) {
                    is PendingOp.Save -> writeAtomicLocked(op.cp)
                    PendingOp.Clear -> clearAtomicLocked()
                }
            }
        }
    }

    private fun writeAtomicLocked(cp: EngineCheckpoint) {
        val af = atomicFile
        var fos: java.io.FileOutputStream? = null
        try {
            fos = af.startWrite()
            val writer = JsonWriter(BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8)))
            writeCheckpoint(writer, cp)
            writer.flush()
            af.finishWrite(fos)
            fos = null
            if (legacyTmpFile.exists()) legacyTmpFile.delete()
        } catch (_: Exception) {
            if (fos != null) {
                try {
                    af.failWrite(fos)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun clearAtomicLocked() {
        try {
            atomicFile.delete()
            if (legacyTmpFile.exists()) legacyTmpFile.delete()
        } catch (_: Exception) {
        }
    }

    private fun quarantineCorruptFileLocked() {
        try {
            val f = cpFile
            if (f.exists()) {
                val corrupt = File(appContext.filesDir, "$CHECKPOINT_FILENAME.corrupt")
                if (corrupt.exists()) corrupt.delete()
                if (!f.renameTo(corrupt)) f.delete()
            }
            atomicFile.delete()
        } catch (_: Exception) {
        }
    }

    private fun writeCheckpoint(w: JsonWriter, cp: EngineCheckpoint) {
        w.beginObject()
        w.name("ver").value(cp.schemaVersion)
        w.name("mode").value(cp.mode.name)
        w.name("state").value(cp.state.name)
        w.name("acc_ns").value(cp.accumulatedNanos)
        w.name("run_start_ns").value(cp.runStartElapsedNanos)
        w.name("pause_start_ns").value(cp.pauseStartElapsedNanos)
        w.name("acc_down_ns").value(cp.accumulatedDowntimeNanos)
        w.name("prestart_end_ns").value(cp.prestartEndElapsedNanos)
        w.name("prestart_dur_ns").value(cp.prestartDurationNanos)
        w.name("saved_elapsed_ns").value(cp.savedElapsedNanos)
        w.name("wall_ms").value(cp.savedWallClockMillis)
        w.name("boot_cnt").value(cp.savedBootCount)
        w.name("timer_dur_ns").value(cp.timerDurationNanos)
        w.name("timer_fin").value(cp.timerFinishNotified)
        w.name("timer_custom_idle").value(cp.hasCustomIdleTimerDuration)
        w.name("iv_phase").value(cp.intervalPhase.name)
        w.name("iv_set").value(cp.intervalCurrentSet)
        w.name("iv_start_ns").value(cp.intervalPhaseStartElapsedNanos)
        w.name("iv_acc_ns").value(cp.intervalPhaseAccumulatedNanos)
        w.name("ms_idx").value(cp.lastMilestoneIndex)
        w.name("ms_custom").value(cp.triggeredCustomMilestones.sorted().joinToString(","))

        w.name("laps")
        w.beginArray()
        for (lap in cp.laps) {
            w.beginObject()
            w.name("i").value(lap.index)
            w.name("s").value(lap.splitNanos)
            w.name("l").value(lap.lapNanos)
            if (lap.deltaFromPrevNanos != null) {
                w.name("d").value(lap.deltaFromPrevNanos)
            }
            if (lap.note.isNotEmpty()) {
                w.name("n").value(lap.note)
            }
            w.name("t").value(lap.recordedEpochMillis)
            w.endObject()
        }
        w.endArray()
        w.endObject()
    }

    private fun readCheckpoint(r: JsonReader): EngineCheckpoint {
        var schemaVersion = 1
        var mode = AppMode.STOPWATCH
        var state = RunState.IDLE
        var accumulatedNanos = 0L
        var runStartElapsedNanos = 0L
        var pauseStartElapsedNanos = -1L
        var accumulatedDowntimeNanos = 0L
        var prestartEndElapsedNanos = 0L
        var prestartDurationNanos = 0L
        var savedElapsedNanos = 0L
        var savedWallClockMillis = 0L
        var savedBootCount = -1
        var timerDurationNanos = 180_000_000_000L
        var timerFinishNotified = false
        var hasCustomIdleTimerDuration = false
        var intervalPhase = IntervalPhase.WORK
        var intervalCurrentSet = 1
        var intervalPhaseStartElapsedNanos = 0L
        var intervalPhaseAccumulatedNanos = 0L
        var lastMilestoneIndex = 0L
        val triggeredCustomMilestones = linkedSetOf<Int>()
        val laps = mutableListOf<LapRecord>()

        r.beginObject()
        while (r.hasNext()) {
            val key = r.nextName()
            if (r.peek() == JsonToken.NULL) {
                r.nextNull()
                continue
            }
            when (key) {
                "ver" -> schemaVersion = safeNextInt(r, 1)
                "mode" -> mode = safeEnum(safeNextString(r, AppMode.STOPWATCH.name), AppMode.STOPWATCH)
                "state" -> state = safeEnum(safeNextString(r, RunState.IDLE.name), RunState.IDLE)
                "acc_ns" -> accumulatedNanos = safeNextLong(r, 0L)
                "run_start_ns" -> runStartElapsedNanos = safeNextLong(r, 0L)
                "pause_start_ns" -> pauseStartElapsedNanos = safeNextLong(r, -1L)
                "acc_down_ns" -> accumulatedDowntimeNanos = safeNextLong(r, 0L)
                "prestart_end_ns" -> prestartEndElapsedNanos = safeNextLong(r, 0L)
                "prestart_dur_ns" -> prestartDurationNanos = safeNextLong(r, 0L)
                "saved_elapsed_ns" -> savedElapsedNanos = safeNextLong(r, 0L)
                "wall_ms" -> savedWallClockMillis = safeNextLong(r, 0L)
                "boot_cnt" -> savedBootCount = safeNextInt(r, -1)
                "timer_dur_ns" -> timerDurationNanos = safeNextLong(r, 180_000_000_000L)
                "timer_fin" -> timerFinishNotified = safeNextBoolean(r, false)
                "timer_custom_idle" -> hasCustomIdleTimerDuration = safeNextBoolean(r, false)
                "iv_phase" -> intervalPhase = safeEnum(safeNextString(r, IntervalPhase.WORK.name), IntervalPhase.WORK)
                "iv_set" -> intervalCurrentSet = safeNextInt(r, 1)
                "iv_start_ns" -> intervalPhaseStartElapsedNanos = safeNextLong(r, 0L)
                "iv_acc_ns" -> intervalPhaseAccumulatedNanos = safeNextLong(r, 0L)
                "ms_idx" -> lastMilestoneIndex = safeNextLong(r, 0L)
                "ms_custom" -> {
                    val raw = safeNextString(r, "")
                    for (part in raw.split(",")) {
                        val v = part.trim().toIntOrNull()
                        if (v != null && v > 0) triggeredCustomMilestones.add(v)
                    }
                }
                "laps" -> readLapsArray(r, laps)
                else -> r.skipValue()
            }
        }
        r.endObject()

        // Normalize v1 checkpoints where pause_start_ns == 0L meant "unset"
        if (schemaVersion < 2 && state != RunState.PAUSED && pauseStartElapsedNanos == 0L) {
            pauseStartElapsedNanos = -1L
        }

        // Sanitize laps: ensure positive indices and non-negative monotonic splits
        val sanitizedLaps = ArrayList<LapRecord>(laps.size)
        var prevSplit = 0L
        for (lap in laps) {
            val split = lap.splitNanos.coerceAtLeast(prevSplit)
            val lapNs = lap.lapNanos.coerceAtLeast(0L)
            sanitizedLaps.add(
                lap.copy(
                    index = sanitizedLaps.size + 1,
                    splitNanos = split,
                    lapNanos = lapNs
                )
            )
            prevSplit = split
        }

        return EngineCheckpoint(
            schemaVersion = schemaVersion,
            mode = mode,
            state = state,
            accumulatedNanos = accumulatedNanos.coerceAtLeast(0L),
            runStartElapsedNanos = runStartElapsedNanos.coerceAtLeast(0L),
            pauseStartElapsedNanos = pauseStartElapsedNanos,
            accumulatedDowntimeNanos = accumulatedDowntimeNanos.coerceAtLeast(0L),
            prestartEndElapsedNanos = prestartEndElapsedNanos.coerceAtLeast(0L),
            prestartDurationNanos = prestartDurationNanos.coerceAtLeast(0L),
            savedElapsedNanos = savedElapsedNanos.coerceAtLeast(0L),
            savedWallClockMillis = savedWallClockMillis.coerceAtLeast(0L),
            savedBootCount = savedBootCount,
            timerDurationNanos = timerDurationNanos.coerceAtLeast(1_000_000_000L),
            timerFinishNotified = timerFinishNotified,
            hasCustomIdleTimerDuration = hasCustomIdleTimerDuration,
            intervalPhase = intervalPhase,
            intervalCurrentSet = intervalCurrentSet.coerceAtLeast(1),
            intervalPhaseStartElapsedNanos = intervalPhaseStartElapsedNanos.coerceAtLeast(0L),
            intervalPhaseAccumulatedNanos = intervalPhaseAccumulatedNanos.coerceAtLeast(0L),
            lastMilestoneIndex = lastMilestoneIndex.coerceAtLeast(0L),
            triggeredCustomMilestones = triggeredCustomMilestones,
            laps = sanitizedLaps
        )
    }

    private fun readLapsArray(r: JsonReader, out: MutableList<LapRecord>) {
        if (r.peek() != JsonToken.BEGIN_ARRAY) {
            r.skipValue()
            return
        }
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) {
                r.skipValue()
                continue
            }
            try {
                var idx = -1
                var split = -1L
                var lapNs = -1L
                var delta: Long? = null
                var note = ""
                var recMs = 0L
                r.beginObject()
                while (r.hasNext()) {
                    val k = r.nextName()
                    if (r.peek() == JsonToken.NULL) {
                        r.nextNull()
                        continue
                    }
                    when (k) {
                        "i" -> idx = safeNextInt(r, -1)
                        "s" -> split = safeNextLong(r, -1L)
                        "l" -> lapNs = safeNextLong(r, -1L)
                        "d" -> delta = safeNextLongOrNull(r)
                        "n" -> note = safeNextString(r, "")
                        "t" -> recMs = safeNextLong(r, 0L)
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                if (idx >= 1 && split >= 0L && lapNs >= 0L) {
                    out.add(LapRecord(idx, split, lapNs, delta, note, recMs))
                }
            } catch (_: Exception) {
                // Tolerant per-lap skip: recover if a single element was malformed
                try {
                    r.skipValue()
                } catch (_: Exception) {
                    break
                }
            }
        }
        r.endArray()
    }

    private fun safeNextString(r: JsonReader, fallback: String): String =
        try { r.nextString() } catch (_: Exception) { r.skipValue(); fallback }

    private fun safeNextInt(r: JsonReader, fallback: Int): Int =
        try { r.nextInt() } catch (_: Exception) { r.skipValue(); fallback }

    private fun safeNextLong(r: JsonReader, fallback: Long): Long =
        try { r.nextLong() } catch (_: Exception) { r.skipValue(); fallback }

    private fun safeNextLongOrNull(r: JsonReader): Long? =
        try { r.nextLong() } catch (_: Exception) { r.skipValue(); null }

    private fun safeNextBoolean(r: JsonReader, fallback: Boolean): Boolean =
        try { r.nextBoolean() } catch (_: Exception) { r.skipValue(); fallback }

    private inline fun <reified T : Enum<T>> safeEnum(raw: String, fallback: T): T =
        try { enumValueOf<T>(raw) } catch (_: IllegalArgumentException) { fallback }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        private const val CHECKPOINT_FILENAME = "getime_checkpoint_v2.json"
        private const val BOOT_COUNT_UNINITIALIZED = Int.MIN_VALUE
    }
}
