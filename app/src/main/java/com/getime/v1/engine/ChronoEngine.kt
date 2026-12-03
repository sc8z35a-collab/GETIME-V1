package com.getime.v1.engine

import android.os.SystemClock
import com.getime.v1.data.EngineCheckpoint
import com.getime.v1.data.HistoryDatabase
import com.getime.v1.data.StateCheckpointStore
import com.getime.v1.model.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChronoSnapshot(
    val mode: AppMode,
    val state: RunState,
    val displayNanos: Long,          // Main readout nanos (elapsed for SW, remaining/overtime for Timer/Interval)
    val totalElapsedNanos: Long,     // Pure active time elapsed
    val currentLapNanos: Long,       // Current lap elapsed (SW)
    val downtimeNanos: Long,         // Accumulated paused time
    val prestartRemainingNanos: Long,// >0 when in PRESTART
    val dialProgressFraction: Float, // 0f..1f (60s sweep for SW, remaining fraction for Timer/Interval)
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

class ChronoEngine(
    private val settingsProvider: () -> AppSettings,
    private val checkpointStore: StateCheckpointStore? = null,
    private val historyDb: HistoryDatabase? = null,
    private val elapsedNanosClock: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val wallClockMillis: () -> Long = { System.currentTimeMillis() }
) {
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

    private var lastMilestoneIndex: Int = 0
    private val triggeredCustomMilestones = mutableSetOf<Int>()

    private val laps = mutableListOf<LapRecord>()
    private val listeners = mutableSetOf<ChronoListener>()

    fun addListener(listener: ChronoListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: ChronoListener) {
        listeners.remove(listener)
    }

    fun currentMode(): AppMode = mode
    fun currentState(): RunState = state
    fun currentLaps(): List<LapRecord> = laps.toList()

    fun restoreFromCheckpoint(): Boolean {
        val store = checkpointStore ?: return false
        val cp = store.load() ?: return false
        val nowElapsed = elapsedNanosClock()
        val nowWall = wallClockMillis()
        val nowBoot = store.currentBootCount()
        val rebooted = (cp.savedBootCount >= 0 && nowBoot >= 0 && cp.savedBootCount != nowBoot)

        mode = cp.mode
        state = cp.state
        accumulatedNanos = cp.accumulatedNanos
        accumulatedDowntimeNanos = cp.accumulatedDowntimeNanos
        timerDurationNanos = cp.timerDurationNanos
        intervalPhase = cp.intervalPhase
        intervalCurrentSet = cp.intervalCurrentSet
        intervalPhaseAccumulatedNanos = cp.intervalPhaseAccumulatedNanos
        lastMilestoneIndex = cp.lastMilestoneIndex
        triggeredCustomMilestones.clear()
        triggeredCustomMilestones.addAll(cp.triggeredCustomMilestones)
        laps.clear()
        laps.addAll(cp.laps)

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
            saveCheckpoint()
        } else {
            runStartElapsedNanos = cp.runStartElapsedNanos
            pauseStartElapsedNanos = cp.pauseStartElapsedNanos
            prestartEndElapsedNanos = cp.prestartEndElapsedNanos
            intervalPhaseStartElapsedNanos = cp.intervalPhaseStartElapsedNanos
        }

        // Reconcile any elapsed transitions (e.g. timer finished or interval advanced while killed)
        tick(nowElapsed)
        notifyState(nowElapsed)
        return state == RunState.RUNNING || state == RunState.PRESTART
    }

    fun setMode(newMode: AppMode, nowElapsedNanos: Long = elapsedNanosClock()) {
        if (mode == newMode) return
        // Only switch cleanly; pause if running so user never loses active data accidentally
        if (state == RunState.RUNNING || state == RunState.PRESTART) {
            pause(nowElapsedNanos)
        }
        val settings = settingsProvider()
        mode = newMode
        resetInternal(nowElapsedNanos, archiveIfNeeded = false, syncTimerFromSettings = true)
        if (newMode == AppMode.TIMER) {
            timerDurationNanos = settings.timerDurationSeconds * TimeFormatter.NANOS_PER_SECOND
        }
        saveCheckpoint()
        notifyState(nowElapsedNanos)
    }

    fun syncModeConfigFromSettings(nowElapsedNanos: Long = elapsedNanosClock()) {
        val settings = settingsProvider()
        if (state == RunState.IDLE) {
            timerDurationNanos = settings.timerDurationSeconds * TimeFormatter.NANOS_PER_SECOND
            if (mode == AppMode.STOPWATCH) {
                accumulatedNanos = settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND
                recalcMilestoneBaseline(accumulatedNanos)
            }
            notifyState(nowElapsedNanos)
        }
    }

    fun toggleStartPause(eventElapsedNanos: Long = elapsedNanosClock()) {
        when (state) {
            RunState.IDLE -> start(eventElapsedNanos)
            RunState.PAUSED -> resume(eventElapsedNanos)
            RunState.RUNNING -> pause(eventElapsedNanos)
            RunState.PRESTART -> cancelPrestart(eventElapsedNanos)
            RunState.FINISHED -> {
                reset(eventElapsedNanos)
                start(eventElapsedNanos)
            }
        }
    }

    fun start(eventElapsedNanos: Long = elapsedNanosClock()) {
        if (state == RunState.RUNNING || state == RunState.PRESTART) return
        val settings = settingsProvider()
        if (state == RunState.IDLE) {
            timerDurationNanos = settings.timerDurationSeconds * TimeFormatter.NANOS_PER_SECOND
            timerFinishNotified = false
            accumulatedDowntimeNanos = 0L
            intervalPhase = IntervalPhase.WORK
            intervalCurrentSet = 1
            intervalPhaseAccumulatedNanos = 0L
            if (mode == AppMode.STOPWATCH) {
                if (accumulatedNanos == 0L && settings.startOffsetSeconds > 0L) {
                    accumulatedNanos = settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND
                }
                recalcMilestoneBaseline(accumulatedNanos)
            }
            if (settings.prestartSeconds > 0) {
                state = RunState.PRESTART
                prestartEndElapsedNanos = eventElapsedNanos + settings.prestartSeconds * TimeFormatter.NANOS_PER_SECOND
                lastPrestartWholeSec = settings.prestartSeconds
                saveCheckpoint()
                emitEvent(ChronoEvent.PRESTART_TICK, settings.prestartSeconds.toString())
                notifyState(eventElapsedNanos)
                return
            }
        } else if (state == RunState.PAUSED) {
            accumulatedDowntimeNanos += (eventElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L)
        }

        state = RunState.RUNNING
        runStartElapsedNanos = eventElapsedNanos
        intervalPhaseStartElapsedNanos = eventElapsedNanos
        saveCheckpoint()
        emitEvent(ChronoEvent.START)
        notifyState(eventElapsedNanos)
    }

    fun resume(eventElapsedNanos: Long = elapsedNanosClock()) {
        start(eventElapsedNanos)
    }

    fun pause(eventElapsedNanos: Long = elapsedNanosClock()) {
        if (state == RunState.PRESTART) {
            cancelPrestart(eventElapsedNanos)
            return
        }
        if (state != RunState.RUNNING) return
        val delta = (eventElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L)
        accumulatedNanos += delta
        intervalPhaseAccumulatedNanos += (eventElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L)
        pauseStartElapsedNanos = eventElapsedNanos
        state = RunState.PAUSED
        saveCheckpoint()
        emitEvent(ChronoEvent.PAUSE)
        notifyState(eventElapsedNanos)
    }

    private fun cancelPrestart(nowElapsedNanos: Long) {
        state = RunState.IDLE
        prestartEndElapsedNanos = 0L
        saveCheckpoint()
        emitEvent(ChronoEvent.PAUSE)
        notifyState(nowElapsedNanos)
    }

    fun recordLap(eventElapsedNanos: Long = elapsedNanosClock()): LapRecord? {
        if (state != RunState.RUNNING && state != RunState.PAUSED) return null
        val splitNanos = computeTotalElapsedNanos(eventElapsedNanos)
        val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
        val lapNanos = (splitNanos - prevSplit).coerceAtLeast(0L)
        val prevLapNanos = laps.lastOrNull()?.lapNanos
        val delta = prevLapNanos?.let { lapNanos - it }

        val record = LapRecord(
            index = laps.size + 1,
            splitNanos = splitNanos,
            lapNanos = lapNanos,
            deltaFromPrevNanos = delta,
            recordedEpochMillis = wallClockMillis()
        )
        laps.add(record)
        saveCheckpoint()
        emitEvent(ChronoEvent.LAP, "#${record.index}")
        notifyState(eventElapsedNanos)
        return record
    }

    fun updateLapNote(lapIndex: Int, note: String) {
        val pos = laps.indexOfFirst { it.index == lapIndex }
        if (pos >= 0) {
            laps[pos] = laps[pos].copy(note = note.trim())
            saveCheckpoint()
            notifyState(elapsedNanosClock())
        }
    }

    /**
     * Q11-A: Only allowed when paused/finished/idle (not while running).
     */
    fun reset(eventElapsedNanos: Long = elapsedNanosClock(), force: Boolean = false): Boolean {
        if (!force && (state == RunState.RUNNING || state == RunState.PRESTART)) {
            return false
        }
        val shouldArchive = settingsProvider().autoArchiveOnReset
        resetInternal(eventElapsedNanos, archiveIfNeeded = shouldArchive, syncTimerFromSettings = true)
        saveCheckpoint()
        emitEvent(ChronoEvent.RESET)
        notifyState(eventElapsedNanos)
        return true
    }

    /**
     * Q18-B: Manual adjustment while paused or idle (+/- deltaNanos).
     */
    fun adjustTimeNanos(deltaNanos: Long, nowElapsedNanos: Long = elapsedNanosClock()): Boolean {
        if (state == RunState.RUNNING || state == RunState.PRESTART) return false
        when (mode) {
            AppMode.STOPWATCH -> {
                accumulatedNanos = (accumulatedNanos + deltaNanos).coerceAtLeast(0L)
                if (accumulatedNanos > 0L && state == RunState.IDLE) {
                    state = RunState.PAUSED
                    pauseStartElapsedNanos = nowElapsedNanos
                }
                recalcMilestoneBaseline(accumulatedNanos)
            }
            AppMode.TIMER -> {
                if (state == RunState.IDLE) {
                    timerDurationNanos = (timerDurationNanos + deltaNanos).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                } else {
                    accumulatedNanos = (accumulatedNanos - deltaNanos).coerceAtLeast(0L)
                }
            }
            AppMode.INTERVAL -> {
                intervalPhaseAccumulatedNanos = (intervalPhaseAccumulatedNanos - deltaNanos).coerceAtLeast(0L)
            }
        }
        saveCheckpoint()
        notifyState(nowElapsedNanos)
        return true
    }

    fun setStartOffsetSeconds(offsetSec: Long, nowElapsedNanos: Long = elapsedNanosClock()) {
        val safe = offsetSec.coerceAtLeast(0L)
        if (mode == AppMode.STOPWATCH && state == RunState.IDLE) {
            accumulatedNanos = safe * TimeFormatter.NANOS_PER_SECOND
            recalcMilestoneBaseline(accumulatedNanos)
            saveCheckpoint()
            notifyState(nowElapsedNanos)
        }
    }

    fun archiveCurrentSession(customTitle: String? = null, tag: String = ""): Long? {
        val db = historyDb ?: return null
        val total = computeTotalElapsedNanos(elapsedNanosClock())
        if (total <= 0L && laps.isEmpty()) return null
        val settings = settingsProvider()
        val df = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)
        val title = customTitle?.takeIf { it.isNotBlank() }
            ?: "${mode.jpLabel} ${df.format(Date(wallClockMillis()))}"
        val record = SessionRecord(
            title = title,
            tag = tag,
            mode = mode,
            totalNanos = total,
            downtimeNanos = computeDowntimeNanos(elapsedNanosClock()),
            createdEpochMillis = wallClockMillis(),
            distanceMeters = settings.lastDistanceMeters,
            laps = laps.toList()
        )
        return db.insertSession(record)
    }

    /**
     * Called on every 120Hz VSync frame (or background ticker) while active.
     */
    fun tick(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        val settings = settingsProvider()

        if (state == RunState.PRESTART) {
            val rem = prestartEndElapsedNanos - nowElapsedNanos
            if (rem <= 0L) {
                state = RunState.RUNNING
                runStartElapsedNanos = prestartEndElapsedNanos
                intervalPhaseStartElapsedNanos = prestartEndElapsedNanos
                lastPrestartWholeSec = -1
                saveCheckpoint()
                emitEvent(ChronoEvent.START, "GO")
                notifyState(nowElapsedNanos)
            } else {
                val wholeSec = ((rem + TimeFormatter.NANOS_PER_SECOND - 1L) / TimeFormatter.NANOS_PER_SECOND).toInt()
                if (wholeSec != lastPrestartWholeSec && wholeSec > 0) {
                    lastPrestartWholeSec = wholeSec
                    emitEvent(ChronoEvent.PRESTART_TICK, wholeSec.toString())
                }
            }
        }

        if (state == RunState.RUNNING) {
            val totalElapsed = computeTotalElapsedNanos(nowElapsedNanos)

            when (mode) {
                AppMode.STOPWATCH -> {
                    checkMilestones(totalElapsed, settings.milestone)
                }
                AppMode.TIMER -> {
                    val remaining = timerDurationNanos - totalElapsed
                    if (remaining <= 0L && !timerFinishNotified) {
                        timerFinishNotified = true
                        if (settings.timerAllowOvertime) {
                            emitEvent(ChronoEvent.FINISHED, "TIME UP")
                        } else {
                            accumulatedNanos = timerDurationNanos
                            state = RunState.FINISHED
                            saveCheckpoint()
                            emitEvent(ChronoEvent.FINISHED, "TIME UP")
                            notifyState(nowElapsedNanos)
                        }
                    }
                }
                AppMode.INTERVAL -> {
                    advanceIntervalIfNeeded(nowElapsedNanos, settings.intervalConfig)
                }
            }
        }

        return snapshot(nowElapsedNanos)
    }

    fun snapshot(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        val settings = settingsProvider()
        val totalElapsed = computeTotalElapsedNanos(nowElapsedNanos)
        val downtime = computeDowntimeNanos(nowElapsedNanos)
        val prestartRem = if (state == RunState.PRESTART) {
            (prestartEndElapsedNanos - nowElapsedNanos).coerceAtLeast(0L)
        } else 0L

        val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
        val currentLap = (totalElapsed - prevSplit).coerceAtLeast(0L)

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
                    laps = laps.toList(),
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
                    laps = laps.toList(),
                    intervalPhase = intervalPhase,
                    intervalCurrentSet = intervalCurrentSet,
                    intervalTotalSets = settings.intervalConfig.totalSets,
                    isOvertime = isOvertime
                )
            }

            AppMode.INTERVAL -> {
                val cfg = settings.intervalConfig
                val phaseDur = currentPhaseDurationNanos(cfg).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                val phaseElapsed = computeIntervalPhaseElapsedNanos(nowElapsedNanos)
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
                    laps = laps.toList(),
                    intervalPhase = intervalPhase,
                    intervalCurrentSet = intervalCurrentSet,
                    intervalTotalSets = cfg.totalSets,
                    isOvertime = false
                )
            }
        }
    }

    /**
     * Computes notification Chronometer base timestamp in System.currentTimeMillis() domain.
     */
    fun computeNotificationWhenMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        val nowWall = wallClockMillis()
        val snap = snapshot(nowElapsedNanos)
        return when (mode) {
            AppMode.STOPWATCH -> nowWall - (snap.totalElapsedNanos / TimeFormatter.NANOS_PER_MILLI)
            AppMode.TIMER -> {
                if (snap.isOvertime) {
                    nowWall - ((-snap.displayNanos) / TimeFormatter.NANOS_PER_MILLI)
                } else {
                    nowWall + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
                }
            }
            AppMode.INTERVAL -> nowWall + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
        }
    }

    /**
     * Computes android.widget.Chronometer base timestamp in SystemClock.elapsedRealtime() ms domain.
     */
    fun computeWidgetChronometerBaseMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        val nowMs = nowElapsedNanos / TimeFormatter.NANOS_PER_MILLI
        val snap = snapshot(nowElapsedNanos)
        return when (mode) {
            AppMode.STOPWATCH -> nowMs - (snap.totalElapsedNanos / TimeFormatter.NANOS_PER_MILLI)
            AppMode.TIMER -> {
                if (snap.isOvertime) nowMs - ((-snap.displayNanos) / TimeFormatter.NANOS_PER_MILLI)
                else nowMs + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
            }
            AppMode.INTERVAL -> nowMs + (snap.displayNanos / TimeFormatter.NANOS_PER_MILLI)
        }
    }

    private fun computeTotalElapsedNanos(nowElapsedNanos: Long): Long {
        return when (state) {
            RunState.RUNNING -> accumulatedNanos + (nowElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L)
            RunState.PAUSED, RunState.FINISHED -> accumulatedNanos
            RunState.IDLE -> accumulatedNanos
            RunState.PRESTART -> accumulatedNanos
        }
    }

    private fun computeDowntimeNanos(nowElapsedNanos: Long): Long {
        return if (state == RunState.PAUSED && pauseStartElapsedNanos > 0L) {
            accumulatedDowntimeNanos + (nowElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L)
        } else {
            accumulatedDowntimeNanos
        }
    }

    private fun computeIntervalPhaseElapsedNanos(nowElapsedNanos: Long): Long {
        return if (state == RunState.RUNNING) {
            intervalPhaseAccumulatedNanos + (nowElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L)
        } else {
            intervalPhaseAccumulatedNanos
        }
    }

    private fun currentPhaseDurationNanos(cfg: IntervalConfig): Long {
        val sec = if (intervalPhase == IntervalPhase.WORK) cfg.workSeconds else cfg.restSeconds
        return sec.coerceAtLeast(0).toLong() * TimeFormatter.NANOS_PER_SECOND
    }

    private fun advanceIntervalIfNeeded(nowElapsedNanos: Long, cfg: IntervalConfig) {
        var safetyLoop = 0
        while (state == RunState.RUNNING && safetyLoop < 1000) {
            safetyLoop++
            val phaseDur = currentPhaseDurationNanos(cfg)
            val phaseElapsed = computeIntervalPhaseElapsedNanos(nowElapsedNanos)
            if (phaseElapsed < phaseDur) break

            val overflow = phaseElapsed - phaseDur
            if (intervalPhase == IntervalPhase.WORK) {
                if (cfg.restSeconds > 0) {
                    intervalPhase = IntervalPhase.REST
                    intervalPhaseAccumulatedNanos = overflow
                    intervalPhaseStartElapsedNanos = nowElapsedNanos
                    saveCheckpoint()
                    emitEvent(ChronoEvent.PHASE_CHANGE, "REST")
                    notifyState(nowElapsedNanos)
                } else {
                    if (advanceSetOrFinish(nowElapsedNanos, cfg, overflow)) break
                }
            } else {
                if (advanceSetOrFinish(nowElapsedNanos, cfg, overflow)) break
            }
        }
    }

    private fun advanceSetOrFinish(nowElapsedNanos: Long, cfg: IntervalConfig, overflow: Long): Boolean {
        if (cfg.totalSets > 0 && intervalCurrentSet >= cfg.totalSets) {
            accumulatedNanos = computeTotalElapsedNanos(nowElapsedNanos)
            state = RunState.FINISHED
            intervalPhaseAccumulatedNanos = 0L
            saveCheckpoint()
            emitEvent(ChronoEvent.FINISHED, "COMPLETE")
            notifyState(nowElapsedNanos)
            return true
        }
        intervalCurrentSet++
        intervalPhase = IntervalPhase.WORK
        intervalPhaseAccumulatedNanos = overflow
        intervalPhaseStartElapsedNanos = nowElapsedNanos
        saveCheckpoint()
        emitEvent(ChronoEvent.PHASE_CHANGE, "SET $intervalCurrentSet")
        notifyState(nowElapsedNanos)
        return false
    }

    private fun checkMilestones(totalElapsedNanos: Long, cfg: MilestoneConfig) {
        if (!cfg.enabled) return
        val elapsedSec = (totalElapsedNanos / TimeFormatter.NANOS_PER_SECOND).toInt()
        if (elapsedSec <= 0) return

        var firedLabel: String? = null

        if (cfg.intervalSeconds > 0) {
            val idx = elapsedSec / cfg.intervalSeconds
            if (idx > lastMilestoneIndex) {
                lastMilestoneIndex = idx
                val secMark = idx * cfg.intervalSeconds
                firedLabel = formatMilestoneSec(secMark)
            }
        }

        for (targetSec in cfg.customSecondsList) {
            if (elapsedSec >= targetSec && triggeredCustomMilestones.add(targetSec)) {
                firedLabel = formatMilestoneSec(targetSec)
            }
        }

        if (firedLabel != null) {
            emitEvent(ChronoEvent.MILESTONE, firedLabel)
        }
    }

    private fun formatMilestoneSec(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return if (m > 0 && s == 0) "${m}m" else if (m > 0) "${m}m${s}s" else "${s}s"
    }

    private fun recalcMilestoneBaseline(elapsedNanos: Long) {
        val cfg = settingsProvider().milestone
        val sec = (elapsedNanos / TimeFormatter.NANOS_PER_SECOND).toInt()
        lastMilestoneIndex = if (cfg.intervalSeconds > 0) sec / cfg.intervalSeconds else 0
        triggeredCustomMilestones.clear()
        for (target in cfg.customSecondsList) {
            if (sec >= target) triggeredCustomMilestones.add(target)
        }
    }

    private fun resetInternal(
        nowElapsedNanos: Long,
        archiveIfNeeded: Boolean,
        syncTimerFromSettings: Boolean
    ) {
        if (archiveIfNeeded && (computeTotalElapsedNanos(nowElapsedNanos) > 0L || laps.isNotEmpty())) {
            archiveCurrentSession()
        }
        val settings = settingsProvider()
        state = RunState.IDLE
        accumulatedNanos = if (mode == AppMode.STOPWATCH) {
            settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND
        } else 0L
        runStartElapsedNanos = 0L
        pauseStartElapsedNanos = 0L
        accumulatedDowntimeNanos = 0L
        prestartEndElapsedNanos = 0L
        lastPrestartWholeSec = -1
        timerFinishNotified = false
        if (syncTimerFromSettings) {
            timerDurationNanos = settings.timerDurationSeconds * TimeFormatter.NANOS_PER_SECOND
        }
        intervalPhase = IntervalPhase.WORK
        intervalCurrentSet = 1
        intervalPhaseStartElapsedNanos = 0L
        intervalPhaseAccumulatedNanos = 0L
        laps.clear()
        recalcMilestoneBaseline(accumulatedNanos)
    }

    private fun saveCheckpoint() {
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
                intervalPhase = intervalPhase,
                intervalCurrentSet = intervalCurrentSet,
                intervalPhaseStartElapsedNanos = intervalPhaseStartElapsedNanos,
                intervalPhaseAccumulatedNanos = intervalPhaseAccumulatedNanos,
                lastMilestoneIndex = lastMilestoneIndex,
                triggeredCustomMilestones = triggeredCustomMilestones.toSet(),
                laps = laps.toList()
            )
        )
    }

    private fun notifyState(nowElapsedNanos: Long) {
        val snap = snapshot(nowElapsedNanos)
        listeners.toList().forEach { it.onStateChanged(snap) }
    }

    private fun emitEvent(event: ChronoEvent, label: String = "") {
        listeners.toList().forEach { it.onEvent(event, label) }
    }
}
