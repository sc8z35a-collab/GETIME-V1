package com.getime.v1.engine

import android.os.SystemClock
import com.getime.v1.data.EngineCheckpoint
import com.getime.v1.data.HistoryDatabase
import com.getime.v1.data.StateCheckpointStore
import com.getime.v1.model.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArraySet

data class ChronoSnapshot(
    val mode: AppMode,
    val state: RunState,
    val displayNanos: Long,
    val totalElapsedNanos: Long,
    val currentLapNanos: Long,
    val downtimeNanos: Long,
    val prestartRemainingNanos: Long,
    val dialProgressFraction: Float,
    val laps: List<LapRecord>,
    val intervalPhase: IntervalPhase,
    val intervalCurrentSet: Int,
    val intervalTotalSets: Int,
    val isOvertime: Boolean
)

enum class ChronoEvent {
    START,
    PAUSE,
    LAP,
    RESET,
    MILESTONE,
    PHASE_CHANGE,
    FINISHED,
    PRESTART_TICK
}

interface ChronoListener {
    fun onStateChanged(snapshot: ChronoSnapshot)
    fun onEvent(event: ChronoEvent, label: String = "")
}

/**
 * Thread-safe, zero-copy-laps, nanosecond monotonic chronometer engine.
 * Fixes BUG-01..06, BUG-13..16:
 * - Full synchronization for concurrent 120Hz SurfaceView render thread + UI thread + Services
 * - Zero-copy immutable laps cache updated atomically on mutations
 * - O(1) modular interval catch-up after arbitrarily long background intervals
 * - Long milestone indexing (unlimited duration without Int overflow)
 * - Reboot + clock-rewind fallback detection even when BOOT_COUNT is unavailable
 * - Auto-archives active work on mode switch to prevent accidental data loss
 * - Thread-safe java.time DateTimeFormatter
 */
class ChronoEngine(
    private val settingsProvider: () -> AppSettings,
    private val checkpointStore: StateCheckpointStore? = null,
    private val historyDb: HistoryDatabase? = null,
    private val elapsedNanosClock: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val wallClockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<ChronoListener>()

    private var mode: AppMode = AppMode.STOPWATCH
    private var state: RunState = RunState.IDLE

    private var accumulatedNanos: Long = 0L
    private var runStartElapsedNanos: Long = 0L
    private var pauseStartElapsedNanos: Long = 0L
    private var accumulatedDowntimeNanos: Long = 0L
    private var prestartEndElapsedNanos: Long = 0L
    private var lastPrestartWholeSec: Int = -1

    private var timerDurationNanos: Long = 180L * TimeFormatter.NANOS_PER_SECOND
    private var timerFinishNotified: Boolean = false

    private var intervalPhase: IntervalPhase = IntervalPhase.WORK
    private var intervalCurrentSet: Int = 1
    private var intervalPhaseStartElapsedNanos: Long = 0L
    private var intervalPhaseAccumulatedNanos: Long = 0L

    private var lastMilestoneIndex: Long = 0L
    private val triggeredCustomMilestones = mutableSetOf<Int>()

    private val laps = mutableListOf<LapRecord>()
    @Volatile
    private var cachedLapsSnapshot: List<LapRecord> = emptyList()

    private fun refreshLapsCacheLocked() {
        cachedLapsSnapshot = laps.toList()
    }

    fun addListener(listener: ChronoListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: ChronoListener) {
        listeners.remove(listener)
    }

    fun currentMode(): AppMode = synchronized(lock) { mode }
    fun currentState(): RunState = synchronized(lock) { state }
    fun currentLaps(): List<LapRecord> = cachedLapsSnapshot

    fun restoreFromCheckpoint(): Boolean {
        val store = checkpointStore ?: return false
        val cp = store.load() ?: return false
        val nowElapsed = elapsedNanosClock()
        val nowWall = wallClockMillis()
        val nowBoot = store.currentBootCount()

        val snap: ChronoSnapshot
        val active: Boolean
        synchronized(lock) {
            // BUG-03 fix: detect reboot via BOOT_COUNT OR elapsedRealtime rewind fallback
            val clockRewound = (cp.state == RunState.RUNNING && cp.runStartElapsedNanos > nowElapsed) ||
                (cp.state == RunState.PAUSED && cp.pauseStartElapsedNanos > nowElapsed) ||
                (cp.state == RunState.PRESTART && cp.prestartEndElapsedNanos > nowElapsed + 60L * TimeFormatter.NANOS_PER_SECOND)
            val rebooted = (cp.savedBootCount >= 0 && nowBoot >= 0 && cp.savedBootCount != nowBoot) || clockRewound

            mode = cp.mode
            state = cp.state
            accumulatedNanos = cp.accumulatedNanos.coerceAtLeast(0L)
            accumulatedDowntimeNanos = cp.accumulatedDowntimeNanos.coerceAtLeast(0L)
            timerDurationNanos = cp.timerDurationNanos.coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
            timerFinishNotified = cp.timerFinishNotified
            intervalPhase = cp.intervalPhase
            intervalCurrentSet = cp.intervalCurrentSet.coerceAtLeast(1)
            intervalPhaseAccumulatedNanos = cp.intervalPhaseAccumulatedNanos.coerceAtLeast(0L)
            lastMilestoneIndex = cp.lastMilestoneIndex.coerceAtLeast(0L)
            triggeredCustomMilestones.clear()
            triggeredCustomMilestones.addAll(cp.triggeredCustomMilestones)
            laps.clear()
            laps.addAll(cp.laps)
            refreshLapsCacheLocked()

            if (rebooted) {
                val wallDeltaNanos = ((nowWall - cp.savedWallClockMillis).coerceAtLeast(0L)) * TimeFormatter.NANOS_PER_MILLI
                when (state) {
                    RunState.RUNNING -> {
                        accumulatedNanos += wallDeltaNanos
                        runStartElapsedNanos = nowElapsed
                        intervalPhaseAccumulatedNanos += wallDeltaNanos
                        intervalPhaseStartElapsedNanos = nowElapsed
                    }
                    RunState.PAUSED -> {
                        accumulatedDowntimeNanos += wallDeltaNanos
                        pauseStartElapsedNanos = nowElapsed
                    }
                    RunState.PRESTART -> {
                        state = RunState.RUNNING
                        runStartElapsedNanos = nowElapsed
                        intervalPhaseStartElapsedNanos = nowElapsed
                    }
                    else -> {}
                }
                saveCheckpointLocked()
            } else {
                runStartElapsedNanos = cp.runStartElapsedNanos
                pauseStartElapsedNanos = cp.pauseStartElapsedNanos
                prestartEndElapsedNanos = cp.prestartEndElapsedNanos
                intervalPhaseStartElapsedNanos = cp.intervalPhaseStartElapsedNanos
            }
            snap = snapshotLocked(nowElapsed)
            active = state == RunState.RUNNING || state == RunState.PRESTART
        }

        // Reconcile elapsed transitions safely outside lock
        tick(nowElapsed)
        notifyState(snap)
        return active
    }

    fun setMode(newMode: AppMode, nowElapsedNanos: Long = elapsedNanosClock()) {
        val snap: ChronoSnapshot?
        synchronized(lock) {
            if (mode == newMode) return
            val settings = settingsProvider()
            // BUG-13 fix: archive active/non-empty work before mode switch so data is never silently lost
            val hadWork = computeTotalElapsedNanosLocked(nowElapsedNanos) > 0L || laps.isNotEmpty()
            if (state == RunState.RUNNING || state == RunState.PRESTART) {
                pauseInternalLocked(nowElapsedNanos)
            }
            if (hadWork && settings.autoArchiveOnReset) {
                archiveCurrentSessionLocked(nowElapsedNanos, null, "")
            }
            mode = newMode
            resetInternalLocked(nowElapsedNanos, archiveIfNeeded = false, syncTimerFromSettings = true)
            if (newMode == AppMode.TIMER) {
                timerDurationNanos = settings.timerDurationSeconds.coerceAtLeast(1L) * TimeFormatter.NANOS_PER_SECOND
            }
            saveCheckpointLocked()
            snap = snapshotLocked(nowElapsedNanos)
        }
        snap?.let { notifyState(it) }
    }

    fun syncModeConfigFromSettings(nowElapsedNanos: Long = elapsedNanosClock()) {
        val snap: ChronoSnapshot?
        synchronized(lock) {
            val settings = settingsProvider()
            if (state != RunState.IDLE) return
            timerDurationNanos = settings.timerDurationSeconds.coerceAtLeast(1L) * TimeFormatter.NANOS_PER_SECOND
            if (mode == AppMode.STOPWATCH) {
                accumulatedNanos = settings.startOffsetSeconds.coerceAtLeast(0L) * TimeFormatter.NANOS_PER_SECOND
                recalcMilestoneBaselineLocked(accumulatedNanos)
            }
            snap = snapshotLocked(nowElapsedNanos)
        }
        snap?.let { notifyState(it) }
    }

    fun toggleStartPause(eventElapsedNanos: Long = elapsedNanosClock()) {
        val st = synchronized(lock) { state }
        when (st) {
            RunState.IDLE -> start(eventElapsedNanos)
            RunState.PAUSED -> resume(eventElapsedNanos)
            RunState.RUNNING -> pause(eventElapsedNanos)
            RunState.PRESTART -> pause(eventElapsedNanos)
            RunState.FINISHED -> {
                reset(eventElapsedNanos, force = true)
                start(eventElapsedNanos)
            }
        }
    }

    fun start(eventElapsedNanos: Long = elapsedNanosClock()) {
        var eventToEmit: Pair<ChronoEvent, String>? = null
        val snap: ChronoSnapshot
        synchronized(lock) {
            if (state == RunState.RUNNING || state == RunState.PRESTART) return
            val settings = settingsProvider()
            if (state == RunState.IDLE) {
                timerDurationNanos = settings.timerDurationSeconds.coerceAtLeast(1L) * TimeFormatter.NANOS_PER_SECOND
                timerFinishNotified = false
                accumulatedDowntimeNanos = 0L
                intervalPhase = IntervalPhase.WORK
                intervalCurrentSet = 1
                intervalPhaseAccumulatedNanos = 0L
                if (mode == AppMode.STOPWATCH) {
                    if (accumulatedNanos == 0L && settings.startOffsetSeconds > 0L) {
                        accumulatedNanos = settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND
                    }
                    recalcMilestoneBaselineLocked(accumulatedNanos)
                }
                if (settings.prestartSeconds > 0) {
                    state = RunState.PRESTART
                    prestartEndElapsedNanos = eventElapsedNanos + settings.prestartSeconds * TimeFormatter.NANOS_PER_SECOND
                    lastPrestartWholeSec = settings.prestartSeconds
                    saveCheckpointLocked()
                    eventToEmit = ChronoEvent.PRESTART_TICK to settings.prestartSeconds.toString()
                    snap = snapshotLocked(eventElapsedNanos)
                } else {
                    state = RunState.RUNNING
                    runStartElapsedNanos = eventElapsedNanos
                    intervalPhaseStartElapsedNanos = eventElapsedNanos
                    saveCheckpointLocked()
                    eventToEmit = ChronoEvent.START to ""
                    snap = snapshotLocked(eventElapsedNanos)
                }
            } else {
                if (state == RunState.PAUSED && pauseStartElapsedNanos > 0L) {
                    accumulatedDowntimeNanos += (eventElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L)
                }
                state = RunState.RUNNING
                runStartElapsedNanos = eventElapsedNanos
                intervalPhaseStartElapsedNanos = eventElapsedNanos
                saveCheckpointLocked()
                eventToEmit = ChronoEvent.START to ""
                snap = snapshotLocked(eventElapsedNanos)
            }
        }
        eventToEmit?.let { emitEvent(it.first, it.second) }
        notifyState(snap)
    }

    fun resume(eventElapsedNanos: Long = elapsedNanosClock()) {
        start(eventElapsedNanos)
    }

    fun pause(eventElapsedNanos: Long = elapsedNanosClock()) {
        val snap: ChronoSnapshot?
        synchronized(lock) {
            if (!pauseInternalLocked(eventElapsedNanos)) return
            saveCheckpointLocked()
            snap = snapshotLocked(eventElapsedNanos)
        }
        emitEvent(ChronoEvent.PAUSE)
        snap?.let { notifyState(it) }
    }

    private fun pauseInternalLocked(eventElapsedNanos: Long): Boolean {
        if (state == RunState.PRESTART) {
            state = RunState.IDLE
            prestartEndElapsedNanos = 0L
            lastPrestartWholeSec = -1
            return true
        }
        if (state != RunState.RUNNING) return false
        val delta = (eventElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L)
        accumulatedNanos += delta
        intervalPhaseAccumulatedNanos += (eventElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L)
        pauseStartElapsedNanos = eventElapsedNanos
        state = RunState.PAUSED
        return true
    }

    fun recordLap(eventElapsedNanos: Long = elapsedNanosClock()): LapRecord? {
        val record: LapRecord
        val snap: ChronoSnapshot
        synchronized(lock) {
            if (state != RunState.RUNNING && state != RunState.PAUSED) return null
            val splitNanos = computeTotalElapsedNanosLocked(eventElapsedNanos)
            val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
            // BUG-16 fix: prevent accidental zero-delta duplicate laps while paused
            if (state == RunState.PAUSED && laps.isNotEmpty() && splitNanos <= prevSplit) {
                return null
            }
            val lapNanos = (splitNanos - prevSplit).coerceAtLeast(0L)
            val prevLapNanos = laps.lastOrNull()?.lapNanos
            val delta = prevLapNanos?.let { lapNanos - it }

            record = LapRecord(
                index = laps.size + 1,
                splitNanos = splitNanos,
                lapNanos = lapNanos,
                deltaFromPrevNanos = delta,
                recordedEpochMillis = wallClockMillis()
            )
            laps.add(record)
            refreshLapsCacheLocked()
            saveCheckpointLocked()
            snap = snapshotLocked(eventElapsedNanos)
        }
        emitEvent(ChronoEvent.LAP, "#${record.index}")
        notifyState(snap)
        return record
    }

    fun updateLapNote(lapIndex: Int, note: String) {
        val now = elapsedNanosClock()
        val snap: ChronoSnapshot?
        synchronized(lock) {
            val pos = laps.indexOfFirst { it.index == lapIndex }
            if (pos < 0) return
            laps[pos] = laps[pos].copy(note = note.trim())
            refreshLapsCacheLocked()
            saveCheckpointLocked()
            snap = snapshotLocked(now)
        }
        snap?.let { notifyState(it) }
    }

    /**
     * Only allowed when paused/finished/idle (not while running).
     * BUG-14 fix: returns false (no-op) when already cleanly at IDLE with zero data.
     */
    fun reset(eventElapsedNanos: Long = elapsedNanosClock(), force: Boolean = false): Boolean {
        val snap: ChronoSnapshot
        synchronized(lock) {
            if (!force && (state == RunState.RUNNING || state == RunState.PRESTART)) {
                return false
            }
            val settings = settingsProvider()
            val expectedIdleAcc = if (mode == AppMode.STOPWATCH) {
                settings.startOffsetSeconds.coerceAtLeast(0L) * TimeFormatter.NANOS_PER_SECOND
            } else 0L
            if (!force && state == RunState.IDLE && accumulatedNanos == expectedIdleAcc && laps.isEmpty()) {
                return false
            }
            resetInternalLocked(
                nowElapsedNanos = eventElapsedNanos,
                archiveIfNeeded = settings.autoArchiveOnReset,
                syncTimerFromSettings = true
            )
            saveCheckpointLocked()
            snap = snapshotLocked(eventElapsedNanos)
        }
        emitEvent(ChronoEvent.RESET)
        notifyState(snap)
        return true
    }

    /**
     * Manual adjustment while paused/idle (+/- deltaNanos).
     * BUG-15 fix:
     * - Stopwatch lower bound respects latest lap split so lap intervals never invert.
     * - Timer consistently treats +delta as adding remaining time and updates timerFinishNotified.
     */
    fun adjustTimeNanos(deltaNanos: Long, nowElapsedNanos: Long = elapsedNanosClock()): Boolean {
        val snap: ChronoSnapshot
        synchronized(lock) {
            if (state == RunState.RUNNING || state == RunState.PRESTART) return false
            when (mode) {
                AppMode.STOPWATCH -> {
                    val minAllowed = laps.lastOrNull()?.splitNanos ?: 0L
                    accumulatedNanos = (accumulatedNanos + deltaNanos).coerceAtLeast(minAllowed)
                    if (accumulatedNanos > 0L && state == RunState.IDLE) {
                        state = RunState.PAUSED
                        pauseStartElapsedNanos = nowElapsedNanos
                    }
                    recalcMilestoneBaselineLocked(accumulatedNanos)
                }
                AppMode.TIMER -> {
                    if (state == RunState.IDLE) {
                        timerDurationNanos = (timerDurationNanos + deltaNanos).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                    } else {
                        // Increasing remaining time reduces elapsed or extends total duration
                        val newRemaining = (timerDurationNanos - accumulatedNanos) + deltaNanos
                        if (newRemaining > timerDurationNanos) {
                            timerDurationNanos = newRemaining
                            accumulatedNanos = 0L
                        } else {
                            accumulatedNanos = (timerDurationNanos - newRemaining).coerceAtLeast(0L)
                        }
                        if (newRemaining > 0L) {
                            timerFinishNotified = false
                            if (state == RunState.FINISHED) state = RunState.PAUSED
                        }
                    }
                }
                AppMode.INTERVAL -> {
                    val cfg = settingsProvider().intervalConfig
                    val phaseDur = currentPhaseDurationNanosLocked(cfg).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                    intervalPhaseAccumulatedNanos = (intervalPhaseAccumulatedNanos - deltaNanos).coerceIn(0L, phaseDur)
                }
            }
            saveCheckpointLocked()
            snap = snapshotLocked(nowElapsedNanos)
        }
        notifyState(snap)
        return true
    }

    fun setStartOffsetSeconds(offsetSec: Long, nowElapsedNanos: Long = elapsedNanosClock()) {
        val safe = offsetSec.coerceAtLeast(0L)
        val snap: ChronoSnapshot?
        synchronized(lock) {
            if (mode != AppMode.STOPWATCH || state != RunState.IDLE) return
            accumulatedNanos = safe * TimeFormatter.NANOS_PER_SECOND
            recalcMilestoneBaselineLocked(accumulatedNanos)
            saveCheckpointLocked()
            snap = snapshotLocked(nowElapsedNanos)
        }
        snap?.let { notifyState(it) }
    }

    fun archiveCurrentSession(customTitle: String? = null, tag: String = ""): Long? {
        val now = elapsedNanosClock()
        return synchronized(lock) {
            archiveCurrentSessionLocked(now, customTitle, tag)
        }
    }

    private fun archiveCurrentSessionLocked(nowElapsedNanos: Long, customTitle: String?, tag: String): Long? {
        val db = historyDb ?: return null
        val total = computeTotalElapsedNanosLocked(nowElapsedNanos)
        if (total <= 0L && laps.isEmpty()) return null
        val settings = settingsProvider()
        val nowWall = wallClockMillis()
        val timeLabel = SESSION_DATE_FMT.format(Instant.ofEpochMilli(nowWall).atZone(ZoneId.systemDefault()))
        val title = customTitle?.takeIf { it.isNotBlank() } ?: "${mode.jpLabel} $timeLabel"
        val lapsCopy = cachedLapsSnapshot
        val record = SessionRecord(
            title = title,
            tag = tag,
            mode = mode,
            totalNanos = total,
            downtimeNanos = computeDowntimeNanosLocked(nowElapsedNanos),
            createdEpochMillis = nowWall,
            distanceMeters = settings.lastDistanceMeters,
            lapCount = lapsCopy.size,
            laps = lapsCopy
        )
        return try {
            db.insertSession(record)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Called on every 120Hz SurfaceView frame (or background ticker) while active.
     */
    fun tick(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        val pendingEvents = mutableListOf<Pair<ChronoEvent, String>>()
        var stateChanged = false
        val snap: ChronoSnapshot

        synchronized(lock) {
            val settings = settingsProvider()

            if (state == RunState.PRESTART) {
                val rem = prestartEndElapsedNanos - nowElapsedNanos
                if (rem <= 0L) {
                    state = RunState.RUNNING
                    runStartElapsedNanos = prestartEndElapsedNanos
                    intervalPhaseStartElapsedNanos = prestartEndElapsedNanos
                    lastPrestartWholeSec = -1
                    saveCheckpointLocked()
                    pendingEvents.add(ChronoEvent.START to "GO")
                    stateChanged = true
                } else {
                    val wholeSec = ((rem + TimeFormatter.NANOS_PER_SECOND - 1L) / TimeFormatter.NANOS_PER_SECOND).toInt()
                    if (wholeSec != lastPrestartWholeSec && wholeSec > 0) {
                        lastPrestartWholeSec = wholeSec
                        pendingEvents.add(ChronoEvent.PRESTART_TICK to wholeSec.toString())
                    }
                }
            }

            if (state == RunState.RUNNING) {
                val totalElapsed = computeTotalElapsedNanosLocked(nowElapsedNanos)
                when (mode) {
                    AppMode.STOPWATCH -> {
                        checkMilestonesLocked(totalElapsed, settings.milestone)?.let { label ->
                            pendingEvents.add(ChronoEvent.MILESTONE to label)
                        }
                    }
                    AppMode.TIMER -> {
                        val remaining = timerDurationNanos - totalElapsed
                        if (remaining <= 0L && !timerFinishNotified) {
                            timerFinishNotified = true
                            if (settings.timerAllowOvertime) {
                                saveCheckpointLocked()
                                pendingEvents.add(ChronoEvent.FINISHED to "TIME UP")
                                stateChanged = true // ensure widget & Live Updates switch to Overtime
                            } else {
                                accumulatedNanos = timerDurationNanos
                                state = RunState.FINISHED
                                saveCheckpointLocked()
                                pendingEvents.add(ChronoEvent.FINISHED to "TIME UP")
                                stateChanged = true
                            }
                        }
                    }
                    AppMode.INTERVAL -> {
                        if (advanceIntervalO1Locked(nowElapsedNanos, settings.intervalConfig, pendingEvents)) {
                            stateChanged = true
                        }
                    }
                }
            }

            snap = snapshotLocked(nowElapsedNanos)
        }

        for ((ev, lbl) in pendingEvents) {
            emitEvent(ev, lbl)
        }
        if (stateChanged) {
            notifyState(snap)
        }
        return snap
    }

    fun snapshot(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        return synchronized(lock) { snapshotLocked(nowElapsedNanos) }
    }

    private fun snapshotLocked(nowElapsedNanos: Long): ChronoSnapshot {
        val settings = settingsProvider()
        val totalElapsed = computeTotalElapsedNanosLocked(nowElapsedNanos)
        val downtime = computeDowntimeNanosLocked(nowElapsedNanos)
        val prestartRem = if (state == RunState.PRESTART) {
            (prestartEndElapsedNanos - nowElapsedNanos).coerceAtLeast(0L)
        } else 0L

        val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
        val currentLap = (totalElapsed - prevSplit).coerceAtLeast(0L)
        val lapsRef = cachedLapsSnapshot // BUG-02 fix: zero-copy immutable reference

        return when (mode) {
            AppMode.STOPWATCH -> {
                val display = if (state == RunState.PRESTART) prestartRem else totalElapsed
                val progress = if (state == RunState.PRESTART) {
                    val totalPre = (settings.prestartSeconds.coerceAtLeast(1) * TimeFormatter.NANOS_PER_SECOND).toFloat()
                    (prestartRem.toFloat() / totalPre).coerceIn(0f, 1f)
                } else {
                    ((totalElapsed % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble()).toFloat()
                }
                ChronoSnapshot(
                    mode = mode,
                    state = state,
                    displayNanos = display,
                    totalElapsedNanos = totalElapsed,
                    currentLapNanos = currentLap,
                    downtimeNanos = downtime,
                    prestartRemainingNanos = prestartRem,
                    dialProgressFraction = progress,
                    laps = lapsRef,
                    intervalPhase = intervalPhase,
                    intervalCurrentSet = intervalCurrentSet,
                    intervalTotalSets = settings.intervalConfig.totalSets,
                    isOvertime = false
                )
            }

            AppMode.TIMER -> {
                val dur = timerDurationNanos.coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                val remaining = if (state == RunState.IDLE) dur else (dur - totalElapsed)
                val isOvertime = remaining < 0L
                val display = if (state == RunState.PRESTART) prestartRem else remaining
                val progress = if (state == RunState.PRESTART) {
                    val totalPre = (settings.prestartSeconds.coerceAtLeast(1) * TimeFormatter.NANOS_PER_SECOND).toFloat()
                    (prestartRem.toFloat() / totalPre).coerceIn(0f, 1f)
                } else if (isOvertime) {
                    (((-remaining) % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble()).toFloat()
                } else {
                    (remaining.toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                ChronoSnapshot(
                    mode = mode,
                    state = state,
                    displayNanos = display,
                    totalElapsedNanos = totalElapsed,
                    currentLapNanos = currentLap,
                    downtimeNanos = downtime,
                    prestartRemainingNanos = prestartRem,
                    dialProgressFraction = progress,
                    laps = lapsRef,
                    intervalPhase = intervalPhase,
                    intervalCurrentSet = intervalCurrentSet,
                    intervalTotalSets = settings.intervalConfig.totalSets,
                    isOvertime = isOvertime
                )
            }

            AppMode.INTERVAL -> {
                val cfg = settings.intervalConfig
                val phaseDur = currentPhaseDurationNanosLocked(cfg).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                val phaseElapsed = computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos)
                val remaining = if (state == RunState.IDLE) {
                    cfg.workSeconds * TimeFormatter.NANOS_PER_SECOND
                } else if (state == RunState.FINISHED) {
                    0L
                } else {
                    (phaseDur - phaseElapsed).coerceAtLeast(0L)
                }
                val display = if (state == RunState.PRESTART) prestartRem else remaining
                val progress = if (state == RunState.PRESTART) {
                    val totalPre = (settings.prestartSeconds.coerceAtLeast(1) * TimeFormatter.NANOS_PER_SECOND).toFloat()
                    (prestartRem.toFloat() / totalPre).coerceIn(0f, 1f)
                } else {
                    (remaining.toDouble() / phaseDur.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                ChronoSnapshot(
                    mode = mode,
                    state = state,
                    displayNanos = display,
                    totalElapsedNanos = totalElapsed,
                    currentLapNanos = currentLap,
                    downtimeNanos = downtime,
                    prestartRemainingNanos = prestartRem,
                    dialProgressFraction = progress,
                    laps = lapsRef,
                    intervalPhase = intervalPhase,
                    intervalCurrentSet = intervalCurrentSet,
                    intervalTotalSets = cfg.totalSets,
                    isOvertime = false
                )
            }
        }
    }

    fun computeNotificationWhenMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        val nowWall = wallClockMillis()
        val snap = snapshot(nowElapsedNanos)
        if (snap.state == RunState.PRESTART) {
            return nowWall + (snap.prestartRemainingNanos / TimeFormatter.NANOS_PER_MILLI)
        }
        return when (snap.mode) {
            AppMode.STOPWATCH -> nowWall - (snap.totalElapsedNanos / TimeFormatter.NANOS_PER_MILLI)
            AppMode.TIMER -> {
                if (snap.isOvertime) nowWall - ((-snap.displayNanos) / TimeFormatter.NANOS_PER_MILLI)
                else nowWall + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
            }
            AppMode.INTERVAL -> nowWall + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
        }
    }

    /**
     * Computes base timestamp in SystemClock.elapsedRealtime() ms domain for both
     * AppWidget Chronometer and Android 17.2 Notification.Metric.TimeDifference.
     */
    fun computeZeroElapsedRealtimeMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        val nowMs = nowElapsedNanos / TimeFormatter.NANOS_PER_MILLI
        val snap = snapshot(nowElapsedNanos)
        if (snap.state == RunState.PRESTART) {
            return nowMs + (snap.prestartRemainingNanos / TimeFormatter.NANOS_PER_MILLI)
        }
        return when (snap.mode) {
            AppMode.STOPWATCH -> nowMs - (snap.totalElapsedNanos / TimeFormatter.NANOS_PER_MILLI)
            AppMode.TIMER -> {
                if (snap.isOvertime) nowMs - ((-snap.displayNanos) / TimeFormatter.NANOS_PER_MILLI)
                else nowMs + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
            }
            AppMode.INTERVAL -> nowMs + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
        }
    }

    private fun computeTotalElapsedNanosLocked(nowElapsedNanos: Long): Long {
        return when (state) {
            RunState.RUNNING -> accumulatedNanos + (nowElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L)
            else -> accumulatedNanos
        }
    }

    private fun computeDowntimeNanosLocked(nowElapsedNanos: Long): Long {
        return if (state == RunState.PAUSED && pauseStartElapsedNanos > 0L) {
            accumulatedDowntimeNanos + (nowElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L)
        } else {
            accumulatedDowntimeNanos
        }
    }

    private fun computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos: Long): Long {
        return if (state == RunState.RUNNING) {
            intervalPhaseAccumulatedNanos + (nowElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L)
        } else {
            intervalPhaseAccumulatedNanos
        }
    }

    private fun currentPhaseDurationNanosLocked(cfg: IntervalConfig): Long {
        val sec = if (intervalPhase == IntervalPhase.WORK) cfg.workSeconds else cfg.restSeconds
        return sec.coerceAtLeast(0).toLong() * TimeFormatter.NANOS_PER_SECOND
    }

    /**
     * BUG-06 fix: O(1) modular catch-up so even days of background time advance interval sets
     * instantly with exact overflow instead of truncating after 1000 iterations.
     */
    private fun advanceIntervalO1Locked(
        nowElapsedNanos: Long,
        cfg: IntervalConfig,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ): Boolean {
        val workNs = cfg.workSeconds.coerceAtLeast(1).toLong() * TimeFormatter.NANOS_PER_SECOND
        val restNs = cfg.restSeconds.coerceAtLeast(0).toLong() * TimeFormatter.NANOS_PER_SECOND
        val cycleNs = workNs + restNs
        var phaseElapsed = computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos)
        val curDur = if (intervalPhase == IntervalPhase.WORK) workNs else restNs
        if (phaseElapsed < curDur) return false

        // Convert remaining excess into absolute offset from start of current set
        var setOffsetNs = if (intervalPhase == IntervalPhase.WORK) phaseElapsed else (workNs + phaseElapsed)
        val setsSkipped = (setOffsetNs / cycleNs)
        var remInCycle = setOffsetNs % cycleNs

        if (setsSkipped > 0L) {
            val nextSet = intervalCurrentSet.toLong() + setsSkipped
            if (cfg.totalSets > 0 && nextSet > cfg.totalSets.toLong()) {
                accumulatedNanos = computeTotalElapsedNanosLocked(nowElapsedNanos)
                state = RunState.FINISHED
                intervalCurrentSet = cfg.totalSets
                intervalPhase = if (restNs > 0L) IntervalPhase.REST else IntervalPhase.WORK
                intervalPhaseAccumulatedNanos = 0L
                saveCheckpointLocked()
                pendingEvents.add(ChronoEvent.FINISHED to "COMPLETE")
                return true
            }
            intervalCurrentSet = nextSet.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        if (remInCycle < workNs || restNs == 0L) {
            intervalPhase = IntervalPhase.WORK
            intervalPhaseAccumulatedNanos = remInCycle
            intervalPhaseStartElapsedNanos = nowElapsedNanos
            saveCheckpointLocked()
            pendingEvents.add(ChronoEvent.PHASE_CHANGE to "SET $intervalCurrentSet")
        } else {
            intervalPhase = IntervalPhase.REST
            intervalPhaseAccumulatedNanos = remInCycle - workNs
            intervalPhaseStartElapsedNanos = nowElapsedNanos
            saveCheckpointLocked()
            pendingEvents.add(ChronoEvent.PHASE_CHANGE to "REST")
        }
        return true
    }

    private fun checkMilestonesLocked(totalElapsedNanos: Long, cfg: MilestoneConfig): String? {
        if (!cfg.enabled) return null
        // BUG-05 fix: Long seconds prevents 68-year Int overflow
        val elapsedSec = totalElapsedNanos / TimeFormatter.NANOS_PER_SECOND
        if (elapsedSec <= 0L) return null

        var firedLabel: String? = null
        if (cfg.intervalSeconds > 0) {
            val interval = cfg.intervalSeconds.toLong()
            val idx = elapsedSec / interval
            if (idx > lastMilestoneIndex) {
                lastMilestoneIndex = idx
                firedLabel = formatMilestoneSec(idx * interval)
            }
        }
        for (targetSec in cfg.customSecondsList) {
            if (elapsedSec >= targetSec.toLong() && triggeredCustomMilestones.add(targetSec)) {
                firedLabel = formatMilestoneSec(targetSec.toLong())
            }
        }
        return firedLabel
    }

    private fun formatMilestoneSec(sec: Long): String {
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0L && s == 0L) "${m}m" else if (m > 0L) "${m}m${s}s" else "${s}s"
    }

    private fun recalcMilestoneBaselineLocked(elapsedNanos: Long) {
        val cfg = settingsProvider().milestone
        val sec = elapsedNanos / TimeFormatter.NANOS_PER_SECOND
        lastMilestoneIndex = if (cfg.intervalSeconds > 0) sec / cfg.intervalSeconds.toLong() else 0L
        triggeredCustomMilestones.clear()
        for (target in cfg.customSecondsList) {
            if (sec >= target.toLong()) triggeredCustomMilestones.add(target)
        }
    }

    private fun resetInternalLocked(
        nowElapsedNanos: Long,
        archiveIfNeeded: Boolean,
        syncTimerFromSettings: Boolean
    ) {
        if (archiveIfNeeded && (computeTotalElapsedNanosLocked(nowElapsedNanos) > 0L || laps.isNotEmpty())) {
            archiveCurrentSessionLocked(nowElapsedNanos, null, "")
        }
        val settings = settingsProvider()
        state = RunState.IDLE
        accumulatedNanos = if (mode == AppMode.STOPWATCH) {
            settings.startOffsetSeconds.coerceAtLeast(0L) * TimeFormatter.NANOS_PER_SECOND
        } else 0L
        runStartElapsedNanos = 0L
        pauseStartElapsedNanos = 0L
        accumulatedDowntimeNanos = 0L
        prestartEndElapsedNanos = 0L
        lastPrestartWholeSec = -1
        timerFinishNotified = false
        if (syncTimerFromSettings) {
            timerDurationNanos = settings.timerDurationSeconds.coerceAtLeast(1L) * TimeFormatter.NANOS_PER_SECOND
        }
        intervalPhase = IntervalPhase.WORK
        intervalCurrentSet = 1
        intervalPhaseStartElapsedNanos = 0L
        intervalPhaseAccumulatedNanos = 0L
        laps.clear()
        refreshLapsCacheLocked()
        recalcMilestoneBaselineLocked(accumulatedNanos)
    }

    private fun saveCheckpointLocked() {
        val store = checkpointStore ?: return
        if (state == RunState.IDLE && accumulatedNanos == 0L && laps.isEmpty()) {
            store.clear()
            return
        }
        store.save(
            EngineCheckpoint(
                mode = mode,
                state = state,
                accumulatedNanos = accumulatedNanos,
                runStartElapsedNanos = runStartElapsedNanos,
                pauseStartElapsedNanos = pauseStartElapsedNanos,
                accumulatedDowntimeNanos = accumulatedDowntimeNanos,
                prestartEndElapsedNanos = prestartEndElapsedNanos,
                savedWallClockMillis = wallClockMillis(),
                savedBootCount = store.currentBootCount(),
                timerDurationNanos = timerDurationNanos,
                timerFinishNotified = timerFinishNotified,
                intervalPhase = intervalPhase,
                intervalCurrentSet = intervalCurrentSet,
                intervalPhaseStartElapsedNanos = intervalPhaseStartElapsedNanos,
                intervalPhaseAccumulatedNanos = intervalPhaseAccumulatedNanos,
                lastMilestoneIndex = lastMilestoneIndex,
                triggeredCustomMilestones = triggeredCustomMilestones.toSet(),
                laps = cachedLapsSnapshot
            )
        )
    }

    private fun notifyState(snap: ChronoSnapshot) {
        for (l in listeners) l.onStateChanged(snap)
    }

    private fun emitEvent(event: ChronoEvent, label: String = "") {
        for (l in listeners) l.onEvent(event, label)
    }

    companion object {
        private val SESSION_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd HH:mm")
    }
}
