package com.getime.v1.engine

import android.os.SystemClock
import com.getime.v1.data.EngineCheckpoint
import com.getime.v1.data.HistoryDatabase
import com.getime.v1.data.StateCheckpointStore
import com.getime.v1.model.*
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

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
    val isOvertime: Boolean,
    val snapshotElapsedNanos: Long = 0L
)

/**
 * Mutable render-thread snapshot holder for zero-allocation 120Hz ticking (HW-59).
 */
class ChronoRenderSnapshot {
    var mode: AppMode = AppMode.STOPWATCH
    var state: RunState = RunState.IDLE
    var displayNanos: Long = 0L
    var totalElapsedNanos: Long = 0L
    var currentLapNanos: Long = 0L
    var downtimeNanos: Long = 0L
    var prestartRemainingNanos: Long = 0L
    var dialProgressFraction: Float = 0f
    var laps: List<LapRecord> = emptyList()
    var intervalPhase: IntervalPhase = IntervalPhase.WORK
    var intervalCurrentSet: Int = 1
    var intervalTotalSets: Int = 0
    var isOvertime: Boolean = false
    var snapshotElapsedNanos: Long = 0L

    fun copyFrom(snap: ChronoSnapshot) {
        mode = snap.mode
        state = snap.state
        displayNanos = snap.displayNanos
        totalElapsedNanos = snap.totalElapsedNanos
        currentLapNanos = snap.currentLapNanos
        downtimeNanos = snap.downtimeNanos
        prestartRemainingNanos = snap.prestartRemainingNanos
        dialProgressFraction = snap.dialProgressFraction
        laps = snap.laps
        intervalPhase = snap.intervalPhase
        intervalCurrentSet = snap.intervalCurrentSet
        intervalTotalSets = snap.intervalTotalSets
        isOvertime = snap.isOvertime
        snapshotElapsedNanos = snap.snapshotElapsedNanos
    }

    fun toImmutable(): ChronoSnapshot = ChronoSnapshot(
        mode = mode,
        state = state,
        displayNanos = displayNanos,
        totalElapsedNanos = totalElapsedNanos,
        currentLapNanos = currentLapNanos,
        downtimeNanos = downtimeNanos,
        prestartRemainingNanos = prestartRemainingNanos,
        dialProgressFraction = dialProgressFraction,
        laps = laps,
        intervalPhase = intervalPhase,
        intervalCurrentSet = intervalCurrentSet,
        intervalTotalSets = intervalTotalSets,
        isOvertime = isOvertime,
        snapshotElapsedNanos = snapshotElapsedNanos
    )
}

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
 * Thread-safe, zero-allocation-tick, 0%-drift nanosecond monotonic chronometer engine (v2.2.0).
 * - Pure 64-bit integer CLOCK_BOOTTIME nanosecond math with exact boundary anchoring (0 ns cumulative drift)
 * - Dual-bracket clock correlation & nearest-millisecond rounding for OS notification/widget chronometers
 * - Idempotent restoreFromCheckpoint() with savedElapsedNanos reboot folding & post-tick reconciliation
 * - Atomic toggleStartPause() & pause() with pre-tick reconciliation and FINISHED restart safety
 * - Exact-zero Timer Overtime boundary & saturating nanosecond arithmetic everywhere
 * - Hardware-anchored nextDeadlineElapsedNanos() for sub-millisecond background/Doze precision
 */
class ChronoEngine(
    private val settingsProvider: () -> AppSettings,
    private val checkpointStore: StateCheckpointStore? = null,
    private val historyDb: HistoryDatabase? = null,
    private val elapsedNanosClock: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val wallClockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val notifyLock = Any()
    private val listeners = CopyOnWriteArraySet<ChronoListener>()
    private val archiveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "getime-archive-io").apply { isDaemon = false }
    }

    private var mode: AppMode = AppMode.STOPWATCH
    private var state: RunState = RunState.IDLE
    private var checkpointRestored: Boolean = false

    private var accumulatedNanos: Long = 0L
    private var runStartElapsedNanos: Long = 0L
    private var pauseStartElapsedNanos: Long = UNSET_TIMESTAMP
    private var accumulatedDowntimeNanos: Long = 0L
    private var prestartEndElapsedNanos: Long = 0L
    private var prestartDurationNanos: Long = 0L
    private var lastPrestartWholeSec: Int = -1

    private var timerDurationNanos: Long = 300L * TimeFormatter.NANOS_PER_SECOND
    private var timerFinishNotified: Boolean = false
    private var hasCustomIdleTimerDuration: Boolean = false
    private var hasCustomIdleStopwatchOffset: Boolean = false

    private var intervalPhase: IntervalPhase = IntervalPhase.WORK
    private var intervalCurrentSet: Int = 1
    private var intervalPhaseStartElapsedNanos: Long = 0L
    private var intervalPhaseAccumulatedNanos: Long = 0L

    private var lastMilestoneIndex: Long = 0L
    private val triggeredCustomMilestones = mutableSetOf<Int>()
    private var trackedMilestoneIntervalSec: Int = -1
    private var trackedMilestoneEnabled: Boolean = false

    private var stateSeq: Long = 0L
    private var lastNotifiedSeq: Long = 0L

    private val laps = mutableListOf<LapRecord>()

    @Volatile
    private var cachedLapsSnapshot: List<LapRecord> = emptyList()

    init {
        val initSettings = try {
            settingsProvider().sanitized()
        } catch (_: Exception) {
            AppSettings()
        }
        timerDurationNanos = saturatingMul(
            initSettings.timerDurationSeconds.coerceAtLeast(1L),
            TimeFormatter.NANOS_PER_SECOND
        )
        accumulatedNanos = saturatingMul(
            initSettings.startOffsetSeconds.coerceAtLeast(0L),
            TimeFormatter.NANOS_PER_SECOND
        )
        trackedMilestoneIntervalSec = initSettings.milestone.intervalSeconds
        trackedMilestoneEnabled = initSettings.milestone.enabled
        recalcMilestoneBaselineLocked(accumulatedNanos, initSettings.milestone)
    }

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

    fun flushCheckpoint(timeoutMs: Long = 2_000L): Boolean {
        return checkpointStore?.flush(timeoutMs) ?: true
    }

    /**
     * Forces an immediate checkpoint write with the current clock (e.g., on ACTION_SHUTDOWN).
     */
    fun persistCheckpointNow(nowElapsedNanos: Long = elapsedNanosClock(), flush: Boolean = false) {
        synchronized(lock) {
            saveCheckpointLocked(nowElapsedNanos)
        }
        if (flush) checkpointStore?.flush()
    }

    /**
     * Strictly idempotent checkpoint restoration (CORE-01..07, OS-01, OS-32).
     * Returns true if the reconciled post-tick state is RUNNING or PRESTART.
     */
    fun restoreFromCheckpoint(): Boolean {
        val store = checkpointStore ?: return false
        val cp: EngineCheckpoint
        synchronized(lock) {
            if (checkpointRestored) {
                return state == RunState.RUNNING || state == RunState.PRESTART
            }
            checkpointRestored = true
            cp = store.load() ?: return false
        }

        val nowElapsed = elapsedNanosClock()
        val nowWall = wallClockMillis()
        val nowBoot = store.currentBootCount()

        var pendingEvents: MutableList<Pair<ChronoEvent, String>>? = null
        val finalSnap: ChronoSnapshot
        val seq: Long
        val active: Boolean

        synchronized(lock) {
            val clockRewound = (cp.savedElapsedNanos > 0L && cp.savedElapsedNanos > nowElapsed) ||
                (cp.state == RunState.RUNNING && (cp.runStartElapsedNanos > nowElapsed || cp.intervalPhaseStartElapsedNanos > nowElapsed)) ||
                (cp.state == RunState.PAUSED && cp.pauseStartElapsedNanos >= 0L && cp.pauseStartElapsedNanos > nowElapsed) ||
                (cp.state == RunState.PRESTART && cp.savedElapsedNanos == 0L && cp.prestartEndElapsedNanos > nowElapsed + 60L * TimeFormatter.NANOS_PER_SECOND)
            val rebooted = (cp.savedBootCount >= 0 && nowBoot >= 0 && cp.savedBootCount != nowBoot) || clockRewound

            mode = cp.mode
            state = cp.state
            accumulatedNanos = cp.accumulatedNanos.coerceAtLeast(0L)
            accumulatedDowntimeNanos = cp.accumulatedDowntimeNanos.coerceAtLeast(0L)
            timerDurationNanos = cp.timerDurationNanos.coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
            timerFinishNotified = cp.timerFinishNotified
            hasCustomIdleTimerDuration = cp.hasCustomIdleTimerDuration
            intervalPhase = cp.intervalPhase
            intervalCurrentSet = cp.intervalCurrentSet.coerceAtLeast(1)
            intervalPhaseAccumulatedNanos = cp.intervalPhaseAccumulatedNanos.coerceAtLeast(0L)
            lastMilestoneIndex = cp.lastMilestoneIndex.coerceAtLeast(0L)
            prestartDurationNanos = cp.prestartDurationNanos.coerceAtLeast(0L)
            lastPrestartWholeSec = -1
            triggeredCustomMilestones.clear()
            triggeredCustomMilestones.addAll(cp.triggeredCustomMilestones)
            laps.clear()
            laps.addAll(cp.laps)
            refreshLapsCacheLocked()

            val settings = settingsProvider().sanitized()
            trackedMilestoneIntervalSec = settings.milestone.intervalSeconds
            trackedMilestoneEnabled = settings.milestone.enabled

            if (rebooted) {
                // Step 1 (CORE-01): Fold pre-save active delta using savedElapsedNanos before adding reboot wall delta
                if (cp.savedElapsedNanos > 0L) {
                    when (state) {
                        RunState.RUNNING -> {
                            if (cp.savedElapsedNanos > cp.runStartElapsedNanos) {
                                accumulatedNanos = saturatingAdd(accumulatedNanos, cp.savedElapsedNanos - cp.runStartElapsedNanos)
                            }
                            if (cp.savedElapsedNanos > cp.intervalPhaseStartElapsedNanos) {
                                intervalPhaseAccumulatedNanos = saturatingAdd(
                                    intervalPhaseAccumulatedNanos,
                                    cp.savedElapsedNanos - cp.intervalPhaseStartElapsedNanos
                                )
                            }
                        }
                        RunState.PAUSED -> {
                            if (cp.pauseStartElapsedNanos >= 0L && cp.savedElapsedNanos > cp.pauseStartElapsedNanos) {
                                accumulatedDowntimeNanos = saturatingAdd(
                                    accumulatedDowntimeNanos,
                                    cp.savedElapsedNanos - cp.pauseStartElapsedNanos
                                )
                            }
                        }
                        else -> {}
                    }
                }

                // Step 2 (CORE-05, CORE-07): Safe wall-clock delta only if savedWall > 0 and clock hasn't jumped backwards pre-NTP
                val wallDeltaMs = if (cp.savedWallClockMillis > 0L && nowWall > cp.savedWallClockMillis) {
                    nowWall - cp.savedWallClockMillis
                } else {
                    0L
                }
                val wallDeltaNanos = saturatingMul(wallDeltaMs, TimeFormatter.NANOS_PER_MILLI)
                val preservedWallMs = if (cp.savedWallClockMillis > 0L && nowWall < cp.savedWallClockMillis) {
                    cp.savedWallClockMillis
                } else {
                    nowWall
                }

                when (state) {
                    RunState.RUNNING -> {
                        accumulatedNanos = saturatingAdd(accumulatedNanos, wallDeltaNanos)
                        runStartElapsedNanos = nowElapsed
                        pauseStartElapsedNanos = UNSET_TIMESTAMP
                        intervalPhaseAccumulatedNanos = saturatingAdd(intervalPhaseAccumulatedNanos, wallDeltaNanos)
                        intervalPhaseStartElapsedNanos = nowElapsed
                    }
                    RunState.PAUSED -> {
                        accumulatedDowntimeNanos = saturatingAdd(accumulatedDowntimeNanos, wallDeltaNanos)
                        pauseStartElapsedNanos = nowElapsed
                    }
                    RunState.PRESTART -> {
                        // CORE-06: Compute remaining prestart at save time and carry over post-prestart wall delta
                        val remAtSave = if (cp.savedElapsedNanos > 0L) {
                            (cp.prestartEndElapsedNanos - cp.savedElapsedNanos).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        if (wallDeltaNanos < remAtSave) {
                            prestartEndElapsedNanos = saturatingAdd(nowElapsed, remAtSave - wallDeltaNanos)
                            if (prestartDurationNanos <= 0L) {
                                prestartDurationNanos = remAtSave.coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                            }
                        } else {
                            val postPrestartElapsed = wallDeltaNanos - remAtSave
                            state = RunState.RUNNING
                            prestartEndElapsedNanos = 0L
                            prestartDurationNanos = 0L
                            lastPrestartWholeSec = -1
                            accumulatedNanos = saturatingAdd(accumulatedNanos, postPrestartElapsed)
                            runStartElapsedNanos = nowElapsed
                            pauseStartElapsedNanos = UNSET_TIMESTAMP
                            intervalPhaseAccumulatedNanos = saturatingAdd(intervalPhaseAccumulatedNanos, postPrestartElapsed)
                            intervalPhaseStartElapsedNanos = nowElapsed
                            pendingEvents = mutableListOf(ChronoEvent.START to "GO")
                        }
                    }
                    else -> {
                        pauseStartElapsedNanos = UNSET_TIMESTAMP
                    }
                }
                saveCheckpointLocked(nowElapsed, overrideWallMillis = preservedWallMs)
            } else {
                runStartElapsedNanos = cp.runStartElapsedNanos
                pauseStartElapsedNanos = cp.pauseStartElapsedNanos
                prestartEndElapsedNanos = cp.prestartEndElapsedNanos
                intervalPhaseStartElapsedNanos = cp.intervalPhaseStartElapsedNanos
            }

            // CORE-02 & OS-01: Reconcile elapsed transitions BEFORE taking the final snapshot and computing active
            val tickEvents = mutableListOf<Pair<ChronoEvent, String>>()
            reconcileTickLocked(nowElapsed, settings, tickEvents)
            if (tickEvents.isNotEmpty()) {
                val existing = pendingEvents
                if (existing == null) pendingEvents = tickEvents else existing.addAll(tickEvents)
            }

            finalSnap = snapshotLocked(nowElapsed, settings)
            seq = nextSeqLocked()
            active = state == RunState.RUNNING || state == RunState.PRESTART
        }

        pendingEvents?.forEach { (ev, lbl) -> emitEvent(ev, lbl) }
        notifyState(finalSnap, seq)
        return active
    }

    /**
     * Re-baselines milestones or clamps running config when AppSettings changes at runtime (CORE-27).
     */
    fun onSettingsChanged(newSettings: AppSettings, nowElapsedNanos: Long = elapsedNanosClock()) {
        val safe = newSettings.sanitized()
        var snapToNotify: ChronoSnapshot? = null
        var seq = 0L
        var pendingEvents: MutableList<Pair<ChronoEvent, String>>? = null

        synchronized(lock) {
            val msChanged = safe.milestone.intervalSeconds != trackedMilestoneIntervalSec ||
                safe.milestone.enabled != trackedMilestoneEnabled
            if (msChanged) {
                trackedMilestoneIntervalSec = safe.milestone.intervalSeconds
                trackedMilestoneEnabled = safe.milestone.enabled
                val elapsed = computeTotalElapsedNanosLocked(nowElapsedNanos)
                recalcMilestoneBaselineLocked(elapsed, safe.milestone)
                if (state == RunState.RUNNING || state == RunState.PAUSED) {
                    saveCheckpointLocked(nowElapsedNanos)
                }
            }

            if (state == RunState.IDLE) {
                if (!hasCustomIdleTimerDuration) {
                    timerDurationNanos = saturatingMul(
                        safe.timerDurationSeconds.coerceAtLeast(1L),
                        TimeFormatter.NANOS_PER_SECOND
                    )
                }
                if (mode == AppMode.STOPWATCH && !hasCustomIdleStopwatchOffset) {
                    accumulatedNanos = saturatingMul(
                        safe.startOffsetSeconds.coerceAtLeast(0L),
                        TimeFormatter.NANOS_PER_SECOND
                    )
                    recalcMilestoneBaselineLocked(accumulatedNanos, safe.milestone)
                }
                snapToNotify = snapshotLocked(nowElapsedNanos, safe)
                seq = nextSeqLocked()
            } else if (state == RunState.RUNNING) {
                // Reconcile immediately if timerAllowOvertime was disabled mid-overtime or interval sets lowered
                val evs = mutableListOf<Pair<ChronoEvent, String>>()
                if (reconcileTickLocked(nowElapsedNanos, safe, evs)) {
                    if (evs.isNotEmpty()) pendingEvents = evs
                    snapToNotify = snapshotLocked(nowElapsedNanos, safe)
                    seq = nextSeqLocked()
                }
            }
        }

        pendingEvents?.forEach { (ev, lbl) -> emitEvent(ev, lbl) }
        snapToNotify?.let { notifyState(it, seq) }
    }

    fun setMode(newMode: AppMode, nowElapsedNanos: Long = elapsedNanosClock()) {
        var snap: ChronoSnapshot? = null
        var seq = 0L
        var recordToArchive: SessionRecord? = null

        synchronized(lock) {
            if (mode == newMode) return
            val settings = settingsProvider().sanitized()
            // CORE-29: Never falsely archive unstarted IDLE/PRESTART Stopwatch with startOffsetSeconds > 0
            val hadActualWork = hasArchivableWorkLocked(nowElapsedNanos)
            if (state == RunState.RUNNING || state == RunState.PRESTART) {
                pauseInternalLocked(nowElapsedNanos)
            }
            if (hadActualWork && settings.autoArchiveOnReset) {
                recordToArchive = buildSessionRecordLocked(nowElapsedNanos, settings, null, "")
            }
            mode = newMode
            resetInternalLocked(settings, syncTimerFromSettings = true)
            if (newMode == AppMode.TIMER) {
                timerDurationNanos = saturatingMul(
                    settings.timerDurationSeconds.coerceAtLeast(1L),
                    TimeFormatter.NANOS_PER_SECOND
                )
            }
            saveCheckpointLocked(nowElapsedNanos)
            snap = snapshotLocked(nowElapsedNanos, settings)
            seq = nextSeqLocked()
        }

        recordToArchive?.let { enqueueAutoArchive(it) }
        snap?.let { notifyState(it, seq) }
    }

    fun syncModeConfigFromSettings(nowElapsedNanos: Long = elapsedNanosClock()) {
        var snap: ChronoSnapshot? = null
        var seq = 0L
        synchronized(lock) {
            val settings = settingsProvider().sanitized()
            if (state != RunState.IDLE) return
            hasCustomIdleTimerDuration = false
            hasCustomIdleStopwatchOffset = false
            timerDurationNanos = saturatingMul(
                settings.timerDurationSeconds.coerceAtLeast(1L),
                TimeFormatter.NANOS_PER_SECOND
            )
            if (mode == AppMode.STOPWATCH) {
                accumulatedNanos = saturatingMul(
                    settings.startOffsetSeconds.coerceAtLeast(0L),
                    TimeFormatter.NANOS_PER_SECOND
                )
                recalcMilestoneBaselineLocked(accumulatedNanos, settings.milestone)
            }
            saveCheckpointLocked(nowElapsedNanos)
            snap = snapshotLocked(nowElapsedNanos, settings)
            seq = nextSeqLocked()
        }
        snap?.let { notifyState(it, seq) }
    }

    /**
     * Fully atomic toggle with pre-tick reconciliation (CORE-08, CORE-09, OS-34a, OS-38).
     */
    fun toggleStartPause(eventElapsedNanos: Long = elapsedNanosClock()) {
        val pendingEvents = mutableListOf<Pair<ChronoEvent, String>>()
        val snap: ChronoSnapshot
        val seq: Long
        var recordToArchive: SessionRecord? = null

        synchronized(lock) {
            val settings = settingsProvider().sanitized()
            // Reconcile expired running Timer/Interval before deciding the toggle action
            if (state == RunState.RUNNING || state == RunState.PRESTART) {
                reconcileTickLocked(eventElapsedNanos, settings, pendingEvents)
            }

            when (state) {
                RunState.IDLE -> {
                    startFromIdleLocked(eventElapsedNanos, settings, pendingEvents)
                }
                RunState.PAUSED -> {
                    resumeFromPausedLocked(eventElapsedNanos, pendingEvents)
                }
                RunState.RUNNING, RunState.PRESTART -> {
                    if (pauseInternalLocked(eventElapsedNanos)) {
                        saveCheckpointLocked(eventElapsedNanos)
                        pendingEvents.add(ChronoEvent.PAUSE to "")
                    }
                }
                RunState.FINISHED -> {
                    if (settings.autoArchiveOnReset && hasArchivableWorkLocked(eventElapsedNanos)) {
                        recordToArchive = buildSessionRecordLocked(eventElapsedNanos, settings, null, "")
                    }
                    resetInternalLocked(settings, syncTimerFromSettings = true)
                    startFromIdleLocked(eventElapsedNanos, settings, pendingEvents)
                }
            }
            snap = snapshotLocked(eventElapsedNanos, settings)
            seq = nextSeqLocked()
        }

        recordToArchive?.let { enqueueAutoArchive(it) }
        for ((ev, lbl) in pendingEvents) emitEvent(ev, lbl)
        notifyState(snap, seq)
    }

    fun start(eventElapsedNanos: Long = elapsedNanosClock()) {
        val pendingEvents = mutableListOf<Pair<ChronoEvent, String>>()
        var snap: ChronoSnapshot? = null
        var seq = 0L
        var recordToArchive: SessionRecord? = null

        synchronized(lock) {
            if (state == RunState.RUNNING || state == RunState.PRESTART) return
            val settings = settingsProvider().sanitized()
            when (state) {
                RunState.IDLE -> startFromIdleLocked(eventElapsedNanos, settings, pendingEvents)
                RunState.PAUSED -> resumeFromPausedLocked(eventElapsedNanos, pendingEvents)
                RunState.FINISHED -> {
                    // CORE-08: Never resume a FINISHED timer/interval in a broken state — cleanly restart
                    if (settings.autoArchiveOnReset && hasArchivableWorkLocked(eventElapsedNanos)) {
                        recordToArchive = buildSessionRecordLocked(eventElapsedNanos, settings, null, "")
                    }
                    resetInternalLocked(settings, syncTimerFromSettings = true)
                    startFromIdleLocked(eventElapsedNanos, settings, pendingEvents)
                }
                RunState.RUNNING, RunState.PRESTART -> return
            }
            snap = snapshotLocked(eventElapsedNanos, settings)
            seq = nextSeqLocked()
        }

        recordToArchive?.let { enqueueAutoArchive(it) }
        for ((ev, lbl) in pendingEvents) emitEvent(ev, lbl)
        snap?.let { notifyState(it, seq) }
    }

    fun resume(eventElapsedNanos: Long = elapsedNanosClock()) {
        start(eventElapsedNanos)
    }

    private fun startFromIdleLocked(
        eventElapsedNanos: Long,
        settings: AppSettings,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ) {
        if (!hasCustomIdleTimerDuration) {
            timerDurationNanos = saturatingMul(
                settings.timerDurationSeconds.coerceAtLeast(1L),
                TimeFormatter.NANOS_PER_SECOND
            )
        }
        timerFinishNotified = false
        accumulatedDowntimeNanos = 0L
        pauseStartElapsedNanos = UNSET_TIMESTAMP
        intervalPhase = IntervalPhase.WORK
        intervalCurrentSet = 1
        intervalPhaseAccumulatedNanos = 0L

        if (mode == AppMode.STOPWATCH) {
            if (!hasCustomIdleStopwatchOffset) {
                accumulatedNanos = saturatingMul(
                    settings.startOffsetSeconds.coerceAtLeast(0L),
                    TimeFormatter.NANOS_PER_SECOND
                )
            }
            recalcMilestoneBaselineLocked(accumulatedNanos, settings.milestone)
        } else {
            // CORE-28: Clear any stale accumulatedNanos before starting TIMER/INTERVAL from IDLE
            accumulatedNanos = 0L
        }
        hasCustomIdleTimerDuration = false
        hasCustomIdleStopwatchOffset = false
        trackedMilestoneIntervalSec = settings.milestone.intervalSeconds
        trackedMilestoneEnabled = settings.milestone.enabled

        if (settings.prestartSeconds > 0) {
            state = RunState.PRESTART
            val preNs = saturatingMul(settings.prestartSeconds.toLong(), TimeFormatter.NANOS_PER_SECOND)
            prestartDurationNanos = preNs
            prestartEndElapsedNanos = saturatingAdd(eventElapsedNanos, preNs)
            lastPrestartWholeSec = settings.prestartSeconds
            saveCheckpointLocked(eventElapsedNanos)
            pendingEvents.add(ChronoEvent.PRESTART_TICK to settings.prestartSeconds.toString())
        } else {
            state = RunState.RUNNING
            runStartElapsedNanos = eventElapsedNanos
            intervalPhaseStartElapsedNanos = eventElapsedNanos
            prestartEndElapsedNanos = 0L
            prestartDurationNanos = 0L
            saveCheckpointLocked(eventElapsedNanos)
            pendingEvents.add(ChronoEvent.START to "")
        }
    }

    private fun resumeFromPausedLocked(
        eventElapsedNanos: Long,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ) {
        if (pauseStartElapsedNanos != UNSET_TIMESTAMP) {
            accumulatedDowntimeNanos = saturatingAdd(
                accumulatedDowntimeNanos,
                (eventElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L)
            )
            pauseStartElapsedNanos = UNSET_TIMESTAMP
        }
        state = RunState.RUNNING
        runStartElapsedNanos = eventElapsedNanos
        intervalPhaseStartElapsedNanos = eventElapsedNanos
        saveCheckpointLocked(eventElapsedNanos)
        pendingEvents.add(ChronoEvent.START to "")
    }

    fun pause(eventElapsedNanos: Long = elapsedNanosClock()) {
        val pendingEvents = mutableListOf<Pair<ChronoEvent, String>>()
        var snap: ChronoSnapshot? = null
        var seq = 0L
        synchronized(lock) {
            val settings = settingsProvider().sanitized()
            var reconciled = false
            if (state == RunState.RUNNING) {
                reconciled = reconcileTickLocked(eventElapsedNanos, settings, pendingEvents)
            }
            val paused = pauseInternalLocked(eventElapsedNanos)
            if (paused) {
                saveCheckpointLocked(eventElapsedNanos)
                pendingEvents.add(ChronoEvent.PAUSE to "")
            }
            if (!paused && !reconciled) return
            snap = snapshotLocked(eventElapsedNanos, settings)
            seq = nextSeqLocked()
        }
        for ((ev, lbl) in pendingEvents) emitEvent(ev, lbl)
        snap?.let { notifyState(it, seq) }
    }

    private fun pauseInternalLocked(eventElapsedNanos: Long): Boolean {
        if (state == RunState.PRESTART) {
            state = RunState.IDLE
            prestartEndElapsedNanos = 0L
            prestartDurationNanos = 0L
            lastPrestartWholeSec = -1
            pauseStartElapsedNanos = UNSET_TIMESTAMP
            return true
        }
        if (state != RunState.RUNNING) return false
        val delta = (eventElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L)
        accumulatedNanos = saturatingAdd(accumulatedNanos, delta)
        // CORE-24: Ensure touch-timestamp pause can never freeze below last recorded lap split
        val lastLapSplit = laps.lastOrNull()?.splitNanos ?: 0L
        if (accumulatedNanos < lastLapSplit) {
            accumulatedNanos = lastLapSplit
        }
        intervalPhaseAccumulatedNanos = saturatingAdd(
            intervalPhaseAccumulatedNanos,
            (eventElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L)
        )
        pauseStartElapsedNanos = eventElapsedNanos
        state = RunState.PAUSED
        return true
    }

    /**
     * Records a lap in STOPWATCH mode only (CORE-22, CORE-23, OS-34b).
     */
    fun recordLap(eventElapsedNanos: Long = elapsedNanosClock()): LapRecord? {
        val record: LapRecord
        val snap: ChronoSnapshot
        val seq: Long
        synchronized(lock) {
            if (mode != AppMode.STOPWATCH) return null
            if (state != RunState.RUNNING && state != RunState.PAUSED) return null
            val rawSplit = computeTotalElapsedNanosLocked(eventElapsedNanos)
            val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
            // CORE-23: Disallow 0-time Lap #1 or zero-delta duplicate lap while PAUSED
            if (state == RunState.PAUSED) {
                if (laps.isEmpty() && rawSplit <= 0L) return null
                if (laps.isNotEmpty() && rawSplit <= prevSplit) return null
            }
            // CORE-23: Monotonic floor prevents negative/backwards split under 480Hz touch timestamps
            val splitNanos = maxOf(rawSplit, prevSplit)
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
            saveCheckpointLocked(eventElapsedNanos)
            snap = snapshotLocked(eventElapsedNanos, settingsProvider().sanitized())
            seq = nextSeqLocked()
        }
        emitEvent(ChronoEvent.LAP, "#${record.index}")
        notifyState(snap, seq)
        return record
    }

    fun updateLapNote(lapIndex: Int, note: String) {
        val now = elapsedNanosClock()
        val trimmed = note.trim()
        var snap: ChronoSnapshot? = null
        var seq = 0L
        synchronized(lock) {
            val pos = laps.indexOfFirst { it.index == lapIndex }
            if (pos < 0) return
            // CORE-36: Skip no-op checkpoint & broadcast when trimmed note is unchanged
            if (laps[pos].note == trimmed) return
            laps[pos] = laps[pos].copy(note = trimmed)
            refreshLapsCacheLocked()
            saveCheckpointLocked(now)
            snap = snapshotLocked(now, settingsProvider().sanitized())
            seq = nextSeqLocked()
        }
        snap?.let { notifyState(it, seq) }
    }

    fun reset(eventElapsedNanos: Long = elapsedNanosClock(), force: Boolean = false): Boolean {
        val snap: ChronoSnapshot
        val seq: Long
        var recordToArchive: SessionRecord? = null

        synchronized(lock) {
            if (!force && (state == RunState.RUNNING || state == RunState.PRESTART)) {
                return false
            }
            val settings = settingsProvider().sanitized()
            val expectedIdleAcc = if (mode == AppMode.STOPWATCH) {
                saturatingMul(settings.startOffsetSeconds.coerceAtLeast(0L), TimeFormatter.NANOS_PER_SECOND)
            } else 0L
            if (!force && state == RunState.IDLE &&
                accumulatedNanos == expectedIdleAcc &&
                laps.isEmpty() &&
                !hasCustomIdleTimerDuration &&
                !hasCustomIdleStopwatchOffset
            ) {
                return false
            }
            if (settings.autoArchiveOnReset && hasArchivableWorkLocked(eventElapsedNanos)) {
                recordToArchive = buildSessionRecordLocked(eventElapsedNanos, settings, null, "")
            }
            resetInternalLocked(settings, syncTimerFromSettings = true)
            saveCheckpointLocked(eventElapsedNanos)
            snap = snapshotLocked(eventElapsedNanos, settings)
            seq = nextSeqLocked()
        }

        recordToArchive?.let { enqueueAutoArchive(it) }
        emitEvent(ChronoEvent.RESET)
        notifyState(snap, seq)
        return true
    }

    /**
     * Manual adjustment while paused/finished/idle (+/- deltaNanos).
     * Fixes CORE-13..17: saturating arithmetic, preserved IDLE timer adjustment,
     * non-overtime clamp, sentinel pauseStartElapsedNanos, and synced INTERVAL totalElapsed.
     */
    fun adjustTimeNanos(deltaNanos: Long, nowElapsedNanos: Long = elapsedNanosClock()): Boolean {
        val snap: ChronoSnapshot
        val seq: Long
        synchronized(lock) {
            if (state == RunState.RUNNING || state == RunState.PRESTART) return false
            val settings = settingsProvider().sanitized()
            val maxDurNanos = saturatingMul(AppSettings.MAX_DURATION_SECONDS, TimeFormatter.NANOS_PER_SECOND)

            when (mode) {
                AppMode.STOPWATCH -> {
                    val minAllowed = laps.lastOrNull()?.splitNanos ?: 0L
                    val nextAcc = saturatingAdd(accumulatedNanos, deltaNanos).coerceIn(minAllowed, maxDurNanos)
                    if (nextAcc == accumulatedNanos) return false
                    accumulatedNanos = nextAcc
                    val expectedIdleAcc = saturatingMul(
                        settings.startOffsetSeconds.coerceAtLeast(0L),
                        TimeFormatter.NANOS_PER_SECOND
                    )
                    if (state == RunState.IDLE && accumulatedNanos != expectedIdleAcc) {
                        if (accumulatedNanos > 0L) {
                            state = RunState.PAUSED
                            pauseStartElapsedNanos = nowElapsedNanos
                        } else {
                            hasCustomIdleStopwatchOffset = true
                        }
                    }
                    recalcMilestoneBaselineLocked(accumulatedNanos, settings.milestone)
                }

                AppMode.TIMER -> {
                    if (state == RunState.IDLE) {
                        val nextDur = saturatingAdd(timerDurationNanos, deltaNanos)
                            .coerceIn(TimeFormatter.NANOS_PER_SECOND, maxDurNanos)
                        if (nextDur == timerDurationNanos) return false
                        timerDurationNanos = nextDur
                        hasCustomIdleTimerDuration = true
                    } else {
                        val currentRem = saturatingSub(timerDurationNanos, accumulatedNanos)
                        var newRemaining = saturatingAdd(currentRem, deltaNanos)
                        if (!settings.timerAllowOvertime && newRemaining <= 0L) {
                            // CORE-15: Clamp to 0 and mark FINISHED when overtime is disabled
                            accumulatedNanos = timerDurationNanos
                            timerFinishNotified = true
                            state = RunState.FINISHED
                            pauseStartElapsedNanos = UNSET_TIMESTAMP
                        } else {
                            if (newRemaining > timerDurationNanos) {
                                timerDurationNanos = newRemaining.coerceAtMost(maxDurNanos)
                                accumulatedNanos = 0L
                            } else {
                                accumulatedNanos = saturatingSub(timerDurationNanos, newRemaining).coerceIn(0L, maxDurNanos)
                            }
                            if (newRemaining > 0L) {
                                timerFinishNotified = false
                                if (state == RunState.FINISHED) {
                                    state = RunState.PAUSED
                                    pauseStartElapsedNanos = nowElapsedNanos
                                }
                            }
                        }
                    }
                }

                AppMode.INTERVAL -> {
                    val cfg = settings.intervalConfig
                    val phaseDur = currentPhaseDurationNanosLocked(cfg).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                    when (state) {
                        RunState.IDLE -> return false
                        RunState.FINISHED -> {
                            if (deltaNanos <= 0L) return false
                            val restoredRem = deltaNanos.coerceAtMost(phaseDur)
                            intervalPhaseAccumulatedNanos = (phaseDur - restoredRem).coerceIn(0L, phaseDur)
                            accumulatedNanos = saturatingSub(accumulatedNanos, restoredRem).coerceAtLeast(0L)
                            state = RunState.PAUSED
                            pauseStartElapsedNanos = nowElapsedNanos
                        }
                        RunState.PAUSED -> {
                            val prevPhaseAcc = intervalPhaseAccumulatedNanos
                            val nextPhaseAcc = saturatingSub(prevPhaseAcc, deltaNanos).coerceIn(0L, phaseDur)
                            if (nextPhaseAcc == prevPhaseAcc) return false
                            val actualDelta = nextPhaseAcc - prevPhaseAcc
                            intervalPhaseAccumulatedNanos = nextPhaseAcc
                            accumulatedNanos = saturatingAdd(accumulatedNanos, actualDelta).coerceAtLeast(0L)
                        }
                        else -> return false
                    }
                }
            }

            saveCheckpointLocked(nowElapsedNanos)
            snap = snapshotLocked(nowElapsedNanos, settings)
            seq = nextSeqLocked()
        }
        notifyState(snap, seq)
        return true
    }

    fun setStartOffsetSeconds(offsetSec: Long, nowElapsedNanos: Long = elapsedNanosClock()) {
        val safe = offsetSec.coerceIn(0L, AppSettings.MAX_DURATION_SECONDS)
        var snap: ChronoSnapshot? = null
        var seq = 0L
        synchronized(lock) {
            if (mode != AppMode.STOPWATCH || state != RunState.IDLE) return
            val settings = settingsProvider().sanitized()
            accumulatedNanos = saturatingMul(safe, TimeFormatter.NANOS_PER_SECOND)
            hasCustomIdleStopwatchOffset = (safe != settings.startOffsetSeconds)
            recalcMilestoneBaselineLocked(accumulatedNanos, settings.milestone)
            saveCheckpointLocked(nowElapsedNanos)
            snap = snapshotLocked(nowElapsedNanos, settings)
            seq = nextSeqLocked()
        }
        snap?.let { notifyState(it, seq) }
    }

    /**
     * Archives current session cleanly OUTSIDE synchronized(lock) (CORE-31, CORE-32).
     */
    fun archiveCurrentSession(customTitle: String? = null, tag: String = ""): Long? {
        val db = historyDb ?: return null
        val now = elapsedNanosClock()
        val record = synchronized(lock) {
            buildSessionRecordLocked(now, settingsProvider().sanitized(), customTitle, tag)
        } ?: return null

        return try {
            val id = db.insertSession(record)
            if (id > 0L) id else null
        } catch (_: Exception) {
            null
        }
    }

    private fun enqueueAutoArchive(record: SessionRecord) {
        val db = historyDb ?: return
        archiveExecutor.execute {
            try {
                db.insertSession(record)
            } catch (_: Exception) {
            }
        }
    }

    private fun hasArchivableWorkLocked(nowElapsedNanos: Long): Boolean {
        if (laps.isNotEmpty()) return true
        if (state == RunState.IDLE || state == RunState.PRESTART) return false
        return computeTotalElapsedNanosLocked(nowElapsedNanos) > 0L
    }

    private fun buildSessionRecordLocked(
        nowElapsedNanos: Long,
        settings: AppSettings,
        customTitle: String?,
        tag: String
    ): SessionRecord? {
        val total = computeTotalElapsedNanosLocked(nowElapsedNanos)
        if (total <= 0L && laps.isEmpty()) return null
        val nowWall = wallClockMillis()
        val trimmedTitle = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: mode.shortCode
        val trimmedTag = tag.trim()
        val lapsCopy = cachedLapsSnapshot
        val safeDist = if (settings.lastDistanceMeters.isFinite() && settings.lastDistanceMeters >= 0.0) {
            settings.lastDistanceMeters
        } else 0.0
        return SessionRecord(
            title = trimmedTitle,
            tag = trimmedTag,
            mode = mode,
            totalNanos = total,
            downtimeNanos = computeDowntimeNanosLocked(nowElapsedNanos),
            createdEpochMillis = nowWall,
            distanceMeters = safeDist,
            lapCount = lapsCopy.size,
            laps = lapsCopy
        )
    }

    /**
     * Zero-allocation tick directly into a reusable ChronoRenderSnapshot (HW-59).
     */
    fun tickInto(nowElapsedNanos: Long, out: ChronoRenderSnapshot) {
        var pendingEvents: MutableList<Pair<ChronoEvent, String>>? = null
        var notifySnap: ChronoSnapshot? = null
        var seq = 0L

        synchronized(lock) {
            val settings = settingsProvider()
            val stateChanged = if (state == RunState.RUNNING || state == RunState.PRESTART) {
                val evs = mutableListOf<Pair<ChronoEvent, String>>()
                val changed = reconcileTickLocked(nowElapsedNanos, settings, evs)
                if (evs.isNotEmpty()) pendingEvents = evs
                changed
            } else {
                false
            }
            fillRenderSnapshotLocked(nowElapsedNanos, settings, out)
            if (stateChanged) {
                notifySnap = out.toImmutable()
                seq = nextSeqLocked()
            }
        }

        pendingEvents?.forEach { (ev, lbl) -> emitEvent(ev, lbl) }
        notifySnap?.let { notifyState(it, seq) }
    }

    /**
     * Standard tick returning an immutable ChronoSnapshot.
     */
    fun tick(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        var pendingEvents: MutableList<Pair<ChronoEvent, String>>? = null
        var stateChanged = false
        val snap: ChronoSnapshot
        var seq = 0L

        synchronized(lock) {
            val settings = settingsProvider()
            if (state == RunState.RUNNING || state == RunState.PRESTART) {
                val evs = mutableListOf<Pair<ChronoEvent, String>>()
                stateChanged = reconcileTickLocked(nowElapsedNanos, settings, evs)
                if (evs.isNotEmpty()) pendingEvents = evs
            }
            snap = snapshotLocked(nowElapsedNanos, settings)
            if (stateChanged) seq = nextSeqLocked()
        }

        pendingEvents?.forEach { (ev, lbl) -> emitEvent(ev, lbl) }
        if (stateChanged) notifyState(snap, seq)
        return snap
    }

    private fun reconcileTickLocked(
        nowElapsedNanos: Long,
        settings: AppSettings,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ): Boolean {
        var stateChanged = false

        if (state == RunState.PRESTART) {
            val rem = prestartEndElapsedNanos - nowElapsedNanos
            if (rem <= 0L) {
                state = RunState.RUNNING
                runStartElapsedNanos = prestartEndElapsedNanos
                intervalPhaseStartElapsedNanos = prestartEndElapsedNanos
                prestartEndElapsedNanos = 0L
                prestartDurationNanos = 0L
                lastPrestartWholeSec = -1
                saveCheckpointLocked(nowElapsedNanos)
                pendingEvents.add(ChronoEvent.START to "GO")
                stateChanged = true
            } else {
                // CORE-34: Overflow-safe ceiling whole-second tick & monotonic < guard
                val wholeSec = (((rem - 1L) / TimeFormatter.NANOS_PER_SECOND) + 1L)
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (wholeSec > 0 && (lastPrestartWholeSec < 0 || wholeSec < lastPrestartWholeSec)) {
                    lastPrestartWholeSec = wholeSec
                    pendingEvents.add(ChronoEvent.PRESTART_TICK to wholeSec.toString())
                }
            }
        }

        if (state == RunState.RUNNING) {
            // CORE-27: Detect milestone setting change even if listener hasn't fired yet
            if (settings.milestone.intervalSeconds != trackedMilestoneIntervalSec ||
                settings.milestone.enabled != trackedMilestoneEnabled
            ) {
                trackedMilestoneIntervalSec = settings.milestone.intervalSeconds
                trackedMilestoneEnabled = settings.milestone.enabled
                recalcMilestoneBaselineLocked(computeTotalElapsedNanosLocked(nowElapsedNanos), settings.milestone)
            }

            val totalElapsed = computeTotalElapsedNanosLocked(nowElapsedNanos)
            when (mode) {
                AppMode.STOPWATCH -> {
                    val fired = checkMilestonesLocked(totalElapsed, settings.milestone, pendingEvents)
                    if (fired) {
                        // CORE-25: Persist fired milestones to prevent duplicates after process kill
                        saveCheckpointLocked(nowElapsedNanos)
                    }
                }
                AppMode.TIMER -> {
                    val remaining = timerDurationNanos - totalElapsed
                    if (remaining <= 0L) {
                        if (!settings.timerAllowOvertime) {
                            // CORE-11: Even if already in overtime, disabling overtime finishes cleanly
                            accumulatedNanos = timerDurationNanos
                            state = RunState.FINISHED
                            pauseStartElapsedNanos = UNSET_TIMESTAMP
                            val firstFinish = !timerFinishNotified
                            timerFinishNotified = true
                            saveCheckpointLocked(nowElapsedNanos)
                            if (firstFinish) pendingEvents.add(ChronoEvent.FINISHED to "TIME UP")
                            stateChanged = true
                        } else if (!timerFinishNotified) {
                            timerFinishNotified = true
                            saveCheckpointLocked(nowElapsedNanos)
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

        return stateChanged
    }

    fun snapshot(nowElapsedNanos: Long = elapsedNanosClock()): ChronoSnapshot {
        return synchronized(lock) { snapshotLocked(nowElapsedNanos, settingsProvider()) }
    }

    /**
     * Returns the exact hardware-anchored elapsedRealtimeNanos timestamp of the next scheduled transition
     * (PRESTART end, TIMER expiry, INTERVAL phase end, or next STOPWATCH milestone), or null if none.
     * Computed directly from immutable nanosecond anchors (0 ns drift) for sub-ms AlarmManager/Handler wakeups.
     */
    fun nextDeadlineElapsedNanos(nowElapsedNanos: Long = elapsedNanosClock()): Long? {
        synchronized(lock) {
            val settings = settingsProvider().sanitized()
            if (state == RunState.PRESTART) {
                return prestartEndElapsedNanos.takeIf { it > nowElapsedNanos }
            }
            if (state != RunState.RUNNING) return null
            return when (mode) {
                AppMode.TIMER -> {
                    if (timerFinishNotified) null
                    else {
                        val remFromStart = saturatingSub(timerDurationNanos, accumulatedNanos)
                        saturatingAdd(runStartElapsedNanos, remFromStart).coerceAtLeast(nowElapsedNanos)
                    }
                }
                AppMode.INTERVAL -> {
                    val cfg = settings.intervalConfig
                    val phaseDur = currentPhaseDurationNanosLocked(cfg)
                    val remFromPhaseStart = saturatingSub(phaseDur, intervalPhaseAccumulatedNanos)
                    saturatingAdd(intervalPhaseStartElapsedNanos, remFromPhaseStart).coerceAtLeast(nowElapsedNanos)
                }
                AppMode.STOPWATCH -> {
                    val ms = settings.milestone
                    if (!ms.enabled) return null
                    var bestTargetSec = Long.MAX_VALUE
                    if (ms.intervalSeconds > 0) {
                        val nextPeriodic = saturatingMul(lastMilestoneIndex + 1L, ms.intervalSeconds.toLong())
                        if (nextPeriodic < bestTargetSec) bestTargetSec = nextPeriodic
                    }
                    for (t in ms.customSecondsList) {
                        if (t > 0 && t !in triggeredCustomMilestones && t.toLong() < bestTargetSec) {
                            bestTargetSec = t.toLong()
                        }
                    }
                    if (bestTargetSec == Long.MAX_VALUE) null
                    else {
                        val targetNs = saturatingMul(bestTargetSec, TimeFormatter.NANOS_PER_SECOND)
                        val remFromStart = saturatingSub(targetNs, accumulatedNanos)
                        saturatingAdd(runStartElapsedNanos, remFromStart).coerceAtLeast(nowElapsedNanos)
                    }
                }
            }
        }
    }

    private fun snapshotLocked(nowElapsedNanos: Long, settings: AppSettings): ChronoSnapshot {
        val tmp = ChronoRenderSnapshot()
        fillRenderSnapshotLocked(nowElapsedNanos, settings, tmp)
        return tmp.toImmutable()
    }

    private fun fillRenderSnapshotLocked(
        nowElapsedNanos: Long,
        settings: AppSettings,
        out: ChronoRenderSnapshot
    ) {
        val totalElapsed = computeTotalElapsedNanosLocked(nowElapsedNanos)
        val downtime = computeDowntimeNanosLocked(nowElapsedNanos)
        val prestartRem = if (state == RunState.PRESTART) {
            (prestartEndElapsedNanos - nowElapsedNanos).coerceAtLeast(0L)
        } else 0L

        val prevSplit = laps.lastOrNull()?.splitNanos ?: 0L
        val currentLap = (totalElapsed - prevSplit).coerceAtLeast(0L)

        out.mode = mode
        out.state = state
        out.totalElapsedNanos = totalElapsed
        out.currentLapNanos = currentLap
        out.downtimeNanos = downtime
        out.prestartRemainingNanos = prestartRem
        out.laps = cachedLapsSnapshot
        out.intervalPhase = intervalPhase
        out.intervalCurrentSet = intervalCurrentSet
        out.intervalTotalSets = settings.intervalConfig.totalSets
        out.snapshotElapsedNanos = nowElapsedNanos

        when (mode) {
            AppMode.STOPWATCH -> {
                out.displayNanos = if (state == RunState.PRESTART) prestartRem else totalElapsed
                out.dialProgressFraction = if (state == RunState.PRESTART) {
                    val totalPre = prestartDurationNanos
                        .takeIf { it > 0L }
                        ?: (settings.prestartSeconds.coerceAtLeast(1).toLong() * TimeFormatter.NANOS_PER_SECOND)
                    (prestartRem.toDouble() / totalPre.toDouble()).toFloat().coerceIn(0f, 1f)
                } else {
                    ((totalElapsed % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble()).toFloat()
                }
                out.isOvertime = false
            }

            AppMode.TIMER -> {
                val dur = timerDurationNanos.coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)
                val rawRemaining = if (state == RunState.IDLE) dur else saturatingSub(dur, totalElapsed)
                // CORE-10, CORE-12, OS-41: Exact-zero overtime transition + non-overtime clamp
                val isOver = if (settings.timerAllowOvertime) {
                    rawRemaining < 0L || (rawRemaining == 0L && timerFinishNotified && state != RunState.IDLE)
                } else {
                    false
                }
                val remaining = if (!settings.timerAllowOvertime) rawRemaining.coerceAtLeast(0L) else rawRemaining
                out.displayNanos = if (state == RunState.PRESTART) prestartRem else remaining
                out.dialProgressFraction = if (state == RunState.PRESTART) {
                    val totalPre = prestartDurationNanos
                        .takeIf { it > 0L }
                        ?: (settings.prestartSeconds.coerceAtLeast(1).toLong() * TimeFormatter.NANOS_PER_SECOND)
                    (prestartRem.toDouble() / totalPre.toDouble()).toFloat().coerceIn(0f, 1f)
                } else if (isOver) {
                    val overAbs = if (remaining == Long.MIN_VALUE) Long.MAX_VALUE else -remaining
                    ((overAbs % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble()).toFloat()
                } else {
                    (remaining.toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                out.isOvertime = isOver
            }

            AppMode.INTERVAL -> {
                val cfg = settings.intervalConfig
                val rawPhaseDur = currentPhaseDurationNanosLocked(cfg)
                val phaseElapsed = computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos)
                val workDur = saturatingMul(cfg.workSeconds.coerceAtLeast(1).toLong(), TimeFormatter.NANOS_PER_SECOND)
                val remaining = when {
                    state == RunState.IDLE -> workDur
                    state == RunState.FINISHED -> 0L
                    rawPhaseDur <= 0L -> 0L
                    else -> (rawPhaseDur - phaseElapsed).coerceAtLeast(0L)
                }
                out.displayNanos = if (state == RunState.PRESTART) prestartRem else remaining
                out.dialProgressFraction = if (state == RunState.PRESTART) {
                    val totalPre = prestartDurationNanos
                        .takeIf { it > 0L }
                        ?: (settings.prestartSeconds.coerceAtLeast(1).toLong() * TimeFormatter.NANOS_PER_SECOND)
                    (prestartRem.toDouble() / totalPre.toDouble()).toFloat().coerceIn(0f, 1f)
                } else if (rawPhaseDur <= 0L) {
                    0f
                } else {
                    (remaining.toDouble() / rawPhaseDur.toDouble()).toFloat().coerceIn(0f, 1f)
                }
                out.isOvertime = false
            }
        }
    }

    /**
     * Dual-bracket correlated hardware clock sampling (CLOCK_BOOTTIME <-> wall clock)
     * minimizing scheduler preemption skew when projecting monotonic nanos onto wall millis.
     */
    fun sampleCorrelatedClocks(): Pair<Long, Long> {
        val e1 = elapsedNanosClock()
        val w = wallClockMillis()
        val e2 = elapsedNanosClock()
        val eMid = e1 + ((e2 - e1) ushr 1)
        return eMid to w
    }

    /**
     * Single-snapshot notification wall-clock timestamp with zero-bias nearest-ms rounding (v2.2.0).
     */
    fun computeNotificationWhenMillis(
        snap: ChronoSnapshot,
        nowWallMillis: Long
    ): Long {
        if (snap.state == RunState.PRESTART) {
            return saturatingAdd(nowWallMillis, nanosToNearestMillis(snap.prestartRemainingNanos))
        }
        return when (snap.mode) {
            AppMode.STOPWATCH -> saturatingSub(nowWallMillis, nanosToNearestMillis(snap.totalElapsedNanos))
            AppMode.TIMER -> {
                if (snap.isOvertime) {
                    val overAbs = if (snap.displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else (-snap.displayNanos).coerceAtLeast(0L)
                    saturatingSub(nowWallMillis, nanosToNearestMillis(overAbs))
                } else {
                    saturatingAdd(nowWallMillis, nanosToNearestMillis(snap.displayNanos.coerceAtLeast(0L)))
                }
            }
            AppMode.INTERVAL -> saturatingAdd(nowWallMillis, nanosToNearestMillis(snap.displayNanos.coerceAtLeast(0L)))
        }
    }

    fun computeNotificationWhenMillis(snap: ChronoSnapshot): Long {
        val (eMid, wNow) = sampleCorrelatedClocks()
        val wallAtSnapMs = if (snap.snapshotElapsedNanos > 0L) {
            saturatingSub(wNow, nanosToNearestMillis(eMid - snap.snapshotElapsedNanos))
        } else {
            wNow
        }
        return computeNotificationWhenMillis(snap, wallAtSnapMs)
    }

    fun computeNotificationWhenMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        return computeNotificationWhenMillis(snapshot(nowElapsedNanos))
    }

    /**
     * Single-snapshot elapsedRealtime ms base with nearest-ms rounding (0.0ms systematic bias, max <= 0.5ms).
     */
    fun computeZeroElapsedRealtimeMillis(snap: ChronoSnapshot): Long {
        val baseNs = if (snap.state == RunState.PRESTART) {
            saturatingAdd(snap.snapshotElapsedNanos, snap.prestartRemainingNanos)
        } else {
            when (snap.mode) {
                AppMode.STOPWATCH -> saturatingSub(snap.snapshotElapsedNanos, snap.totalElapsedNanos)
                AppMode.TIMER -> {
                    if (snap.isOvertime) {
                        val overAbs = if (snap.displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else (-snap.displayNanos).coerceAtLeast(0L)
                        saturatingSub(snap.snapshotElapsedNanos, overAbs)
                    } else {
                        saturatingAdd(snap.snapshotElapsedNanos, snap.displayNanos.coerceAtLeast(0L))
                    }
                }
                AppMode.INTERVAL -> saturatingAdd(snap.snapshotElapsedNanos, snap.displayNanos.coerceAtLeast(0L))
            }
        }
        return Math.floorDiv(saturatingAdd(baseNs, 500_000L), TimeFormatter.NANOS_PER_MILLI)
    }

    fun computeZeroElapsedRealtimeMillis(nowElapsedNanos: Long = elapsedNanosClock()): Long {
        return computeZeroElapsedRealtimeMillis(snapshot(nowElapsedNanos))
    }

    private fun computeTotalElapsedNanosLocked(nowElapsedNanos: Long): Long {
        return when (state) {
            RunState.RUNNING -> saturatingAdd(accumulatedNanos, (nowElapsedNanos - runStartElapsedNanos).coerceAtLeast(0L))
            else -> accumulatedNanos
        }
    }

    private fun computeDowntimeNanosLocked(nowElapsedNanos: Long): Long {
        return if (state == RunState.PAUSED && pauseStartElapsedNanos != UNSET_TIMESTAMP) {
            saturatingAdd(accumulatedDowntimeNanos, (nowElapsedNanos - pauseStartElapsedNanos).coerceAtLeast(0L))
        } else {
            accumulatedDowntimeNanos
        }
    }

    private fun computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos: Long): Long {
        return if (state == RunState.RUNNING) {
            saturatingAdd(intervalPhaseAccumulatedNanos, (nowElapsedNanos - intervalPhaseStartElapsedNanos).coerceAtLeast(0L))
        } else {
            intervalPhaseAccumulatedNanos
        }
    }

    private fun currentPhaseDurationNanosLocked(cfg: IntervalConfig): Long {
        val sec = if (intervalPhase == IntervalPhase.WORK) cfg.workSeconds.coerceAtLeast(1) else cfg.restSeconds.coerceAtLeast(0)
        return saturatingMul(sec.toLong(), TimeFormatter.NANOS_PER_SECOND)
    }

    /**
     * O(1) modular catch-up with exact mathematical boundary anchoring (0 ns cumulative drift across
     * unlimited cycles & 480Hz touches), exact FINISHED overshoot subtraction, autoContinue=false pause,
     * and runtime totalSets reduction handling.
     */
    private fun advanceIntervalO1Locked(
        nowElapsedNanos: Long,
        cfg: IntervalConfig,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ): Boolean {
        val workNs = saturatingMul(cfg.workSeconds.coerceAtLeast(1).toLong(), TimeFormatter.NANOS_PER_SECOND)
        val restNs = saturatingMul(cfg.restSeconds.coerceAtLeast(0).toLong(), TimeFormatter.NANOS_PER_SECOND)
        val cycleNs = saturatingAdd(workNs, restNs).coerceAtLeast(TimeFormatter.NANOS_PER_SECOND)

        // CORE-20: If user reduced totalSets below intervalCurrentSet while running, finish immediately
        if (cfg.totalSets > 0 && intervalCurrentSet > cfg.totalSets) {
            accumulatedNanos = computeTotalElapsedNanosLocked(nowElapsedNanos)
            state = RunState.FINISHED
            pauseStartElapsedNanos = UNSET_TIMESTAMP
            intervalCurrentSet = cfg.totalSets
            intervalPhase = if (restNs > 0L) IntervalPhase.REST else IntervalPhase.WORK
            intervalPhaseAccumulatedNanos = 0L
            saveCheckpointLocked(nowElapsedNanos)
            pendingEvents.add(ChronoEvent.FINISHED to "COMPLETE")
            return true
        }

        val phaseElapsed = computeIntervalPhaseElapsedNanosLocked(nowElapsedNanos)
        val curDur = if (intervalPhase == IntervalPhase.WORK) workNs else restNs
        if (phaseElapsed < curDur) return false

        // CORE-19: Respect autoContinue == false by pausing cleanly at the start of the next phase
        if (!cfg.autoContinue) {
            val overshoot = (phaseElapsed - curDur).coerceAtLeast(0L)
            val totalAtBoundary = saturatingSub(computeTotalElapsedNanosLocked(nowElapsedNanos), overshoot).coerceAtLeast(0L)
            if (intervalPhase == IntervalPhase.WORK && restNs > 0L) {
                accumulatedNanos = totalAtBoundary
                intervalPhase = IntervalPhase.REST
                intervalPhaseAccumulatedNanos = 0L
                intervalPhaseStartElapsedNanos = nowElapsedNanos
                state = RunState.PAUSED
                pauseStartElapsedNanos = nowElapsedNanos
                saveCheckpointLocked(nowElapsedNanos)
                pendingEvents.add(ChronoEvent.PHASE_CHANGE to "REST")
                return true
            } else {
                val nextSet = intervalCurrentSet.toLong() + 1L
                if (cfg.totalSets > 0 && nextSet > cfg.totalSets.toLong()) {
                    accumulatedNanos = totalAtBoundary
                    state = RunState.FINISHED
                    pauseStartElapsedNanos = UNSET_TIMESTAMP
                    intervalCurrentSet = cfg.totalSets
                    intervalPhase = if (restNs > 0L) IntervalPhase.REST else IntervalPhase.WORK
                    intervalPhaseAccumulatedNanos = 0L
                    saveCheckpointLocked(nowElapsedNanos)
                    pendingEvents.add(ChronoEvent.FINISHED to "COMPLETE")
                    return true
                }
                accumulatedNanos = totalAtBoundary
                intervalCurrentSet = nextSet.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                intervalPhase = IntervalPhase.WORK
                intervalPhaseAccumulatedNanos = 0L
                intervalPhaseStartElapsedNanos = nowElapsedNanos
                state = RunState.PAUSED
                pauseStartElapsedNanos = nowElapsedNanos
                saveCheckpointLocked(nowElapsedNanos)
                pendingEvents.add(ChronoEvent.PHASE_CHANGE to "SET $intervalCurrentSet")
                return true
            }
        }

        // Convert remaining excess into absolute offset from start of current set
        val setOffsetNs = if (intervalPhase == IntervalPhase.WORK) phaseElapsed else saturatingAdd(workNs, phaseElapsed)
        val setsSkipped = setOffsetNs / cycleNs
        val remInCycle = setOffsetNs % cycleNs

        if (setsSkipped > 0L) {
            val nextSet = intervalCurrentSet.toLong() + setsSkipped
            if (cfg.totalSets > 0 && nextSet > cfg.totalSets.toLong()) {
                // CORE-18: Subtract post-completion overshoot so history doesn't include hours of idle sleep
                val setsRemainingToFinish = (cfg.totalSets.toLong() - intervalCurrentSet.toLong() + 1L).coerceAtLeast(1L)
                val exactFinishOffset = saturatingMul(setsRemainingToFinish, cycleNs)
                val overshoot = (setOffsetNs - exactFinishOffset).coerceAtLeast(0L)
                accumulatedNanos = saturatingSub(computeTotalElapsedNanosLocked(nowElapsedNanos), overshoot).coerceAtLeast(0L)
                state = RunState.FINISHED
                pauseStartElapsedNanos = UNSET_TIMESTAMP
                intervalCurrentSet = cfg.totalSets
                intervalPhase = if (restNs > 0L) IntervalPhase.REST else IntervalPhase.WORK
                intervalPhaseAccumulatedNanos = 0L
                saveCheckpointLocked(nowElapsedNanos)
                pendingEvents.add(ChronoEvent.FINISHED to "COMPLETE")
                return true
            }
            intervalCurrentSet = nextSet.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        // v2.2.0: Anchor phase start directly to exact mathematical boundary (0 ns drift even under 480Hz touches)
        if (remInCycle < workNs || restNs == 0L) {
            intervalPhase = IntervalPhase.WORK
            if (nowElapsedNanos >= remInCycle) {
                intervalPhaseAccumulatedNanos = 0L
                intervalPhaseStartElapsedNanos = nowElapsedNanos - remInCycle
            } else {
                intervalPhaseAccumulatedNanos = remInCycle
                intervalPhaseStartElapsedNanos = nowElapsedNanos
            }
            saveCheckpointLocked(nowElapsedNanos)
            pendingEvents.add(ChronoEvent.PHASE_CHANGE to "SET $intervalCurrentSet")
        } else {
            val remInRest = remInCycle - workNs
            intervalPhase = IntervalPhase.REST
            if (nowElapsedNanos >= remInRest) {
                intervalPhaseAccumulatedNanos = 0L
                intervalPhaseStartElapsedNanos = nowElapsedNanos - remInRest
            } else {
                intervalPhaseAccumulatedNanos = remInRest
                intervalPhaseStartElapsedNanos = nowElapsedNanos
            }
            saveCheckpointLocked(nowElapsedNanos)
            pendingEvents.add(ChronoEvent.PHASE_CHANGE to "REST")
        }
        return true
    }

    /**
     * Appends ALL newly crossed periodic + custom milestones into pendingEvents (CORE-26).
     */
    private fun checkMilestonesLocked(
        totalElapsedNanos: Long,
        cfg: MilestoneConfig,
        pendingEvents: MutableList<Pair<ChronoEvent, String>>
    ): Boolean {
        if (!cfg.enabled) return false
        val elapsedSec = totalElapsedNanos / TimeFormatter.NANOS_PER_SECOND
        if (elapsedSec <= 0L) return false

        var firedAny = false
        if (cfg.intervalSeconds > 0) {
            val interval = cfg.intervalSeconds.toLong()
            val idx = elapsedSec / interval
            if (idx > lastMilestoneIndex) {
                lastMilestoneIndex = idx
                pendingEvents.add(ChronoEvent.MILESTONE to formatMilestoneSec(idx * interval))
                firedAny = true
            }
        }
        for (targetSec in cfg.customSecondsList) {
            if (targetSec > 0 && elapsedSec >= targetSec.toLong() && triggeredCustomMilestones.add(targetSec)) {
                pendingEvents.add(ChronoEvent.MILESTONE to formatMilestoneSec(targetSec.toLong()))
                firedAny = true
            }
        }
        return firedAny
    }

    private fun formatMilestoneSec(sec: Long): String {
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0L && s == 0L) "${m}m" else if (m > 0L) "${m}m${s}s" else "${s}s"
    }

    private fun recalcMilestoneBaselineLocked(elapsedNanos: Long, cfg: MilestoneConfig) {
        val sec = (elapsedNanos / TimeFormatter.NANOS_PER_SECOND).coerceAtLeast(0L)
        lastMilestoneIndex = if (cfg.intervalSeconds > 0) sec / cfg.intervalSeconds.toLong() else 0L
        triggeredCustomMilestones.clear()
        for (target in cfg.customSecondsList) {
            if (target > 0 && sec >= target.toLong()) triggeredCustomMilestones.add(target)
        }
    }

    private fun resetInternalLocked(
        settings: AppSettings,
        syncTimerFromSettings: Boolean
    ) {
        state = RunState.IDLE
        accumulatedNanos = if (mode == AppMode.STOPWATCH) {
            saturatingMul(settings.startOffsetSeconds.coerceAtLeast(0L), TimeFormatter.NANOS_PER_SECOND)
        } else 0L
        runStartElapsedNanos = 0L
        pauseStartElapsedNanos = UNSET_TIMESTAMP
        accumulatedDowntimeNanos = 0L
        prestartEndElapsedNanos = 0L
        prestartDurationNanos = 0L
        lastPrestartWholeSec = -1
        timerFinishNotified = false
        hasCustomIdleTimerDuration = false
        hasCustomIdleStopwatchOffset = false
        if (syncTimerFromSettings) {
            timerDurationNanos = saturatingMul(
                settings.timerDurationSeconds.coerceAtLeast(1L),
                TimeFormatter.NANOS_PER_SECOND
            )
        }
        intervalPhase = IntervalPhase.WORK
        intervalCurrentSet = 1
        intervalPhaseStartElapsedNanos = 0L
        intervalPhaseAccumulatedNanos = 0L
        laps.clear()
        refreshLapsCacheLocked()
        recalcMilestoneBaselineLocked(accumulatedNanos, settings.milestone)
    }

    private fun saveCheckpointLocked(
        nowElapsedNanos: Long,
        overrideWallMillis: Long? = null
    ) {
        val store = checkpointStore ?: return
        // CORE-30: Preserve selected TIMER/INTERVAL mode & custom idle duration across process restarts
        if (mode == AppMode.STOPWATCH &&
            state == RunState.IDLE &&
            accumulatedNanos == 0L &&
            laps.isEmpty() &&
            !hasCustomIdleStopwatchOffset
        ) {
            store.clear()
            return
        }
        store.save(
            EngineCheckpoint(
                schemaVersion = StateCheckpointStore.CURRENT_SCHEMA_VERSION,
                mode = mode,
                state = state,
                accumulatedNanos = accumulatedNanos,
                runStartElapsedNanos = runStartElapsedNanos,
                pauseStartElapsedNanos = pauseStartElapsedNanos,
                accumulatedDowntimeNanos = accumulatedDowntimeNanos,
                prestartEndElapsedNanos = prestartEndElapsedNanos,
                prestartDurationNanos = prestartDurationNanos,
                savedElapsedNanos = nowElapsedNanos,
                savedWallClockMillis = overrideWallMillis ?: wallClockMillis(),
                savedBootCount = store.currentBootCount(),
                timerDurationNanos = timerDurationNanos,
                timerFinishNotified = timerFinishNotified,
                hasCustomIdleTimerDuration = hasCustomIdleTimerDuration,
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

    private fun nextSeqLocked(): Long {
        stateSeq++
        return stateSeq
    }

    private fun notifyState(snap: ChronoSnapshot, seq: Long) {
        synchronized(notifyLock) {
            if (seq < lastNotifiedSeq) return
            lastNotifiedSeq = seq
            for (l in listeners) {
                try {
                    l.onStateChanged(snap)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun emitEvent(event: ChronoEvent, label: String = "") {
        for (l in listeners) {
            try {
                l.onEvent(event, label)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val UNSET_TIMESTAMP = -1L

        internal fun nanosToNearestMillis(nanos: Long): Long {
            return if (nanos >= 0L) {
                saturatingAdd(nanos, 500_000L) / TimeFormatter.NANOS_PER_MILLI
            } else {
                val absNs = if (nanos == Long.MIN_VALUE) Long.MAX_VALUE else -nanos
                -(saturatingAdd(absNs, 500_000L) / TimeFormatter.NANOS_PER_MILLI)
            }
        }

        internal fun saturatingAdd(a: Long, b: Long): Long {
            val r = a + b
            return if (((a xor r) and (b xor r)) < 0L) {
                if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
            } else {
                r
            }
        }

        internal fun saturatingSub(a: Long, b: Long): Long {
            val r = a - b
            return if (((a xor b) and (a xor r)) < 0L) {
                if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
            } else {
                r
            }
        }

        internal fun saturatingMul(a: Long, b: Long): Long {
            if (a == 0L || b == 0L) return 0L
            val r = a * b
            if (a == Long.MIN_VALUE && b == -1L) return Long.MAX_VALUE
            if (r / b != a) {
                return if ((a xor b) >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
            }
            return r
        }
    }
}
