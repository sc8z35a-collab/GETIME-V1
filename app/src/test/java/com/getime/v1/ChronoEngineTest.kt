package com.getime.v1

import com.getime.v1.data.HistoryDatabase
import com.getime.v1.engine.ChronoEngine
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoRenderSnapshot
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.engine.LapAnalyzer
import com.getime.v1.model.*
import com.getime.v1.ui.view.SpringValue
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ChronoEngineTest {

    @Test
    fun stopwatchNanosecondPrecisionAndZeroAllocBuffer() {
        var clock = 1_000_000_000L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock },
            wallClockMillis = { clock / 1_000_000L }
        )

        engine.start(clock)
        val elapsed = 250L * TimeFormatter.NANOS_PER_HOUR +
            12L * TimeFormatter.NANOS_PER_MINUTE +
            34L * TimeFormatter.NANOS_PER_SECOND +
            567_890_000L
        clock += elapsed

        val snap = engine.tick(clock)
        assertEquals(elapsed, snap.totalElapsedNanos)

        // Verify zero-allocation TimeCharBuffer matches String formatter identically (CORE-53)
        val buf = TimeCharBuffer()
        TimeFormatter.formatInto(snap.displayNanos, PrecisionMode.MILLISECONDS, HourDisplayMode.AUTO, buf)
        assertEquals("250:12:34", String(buf.mainChars, 0, buf.mainLen))
        assertEquals(".567", String(buf.fracChars, 0, buf.fracLen))

        TimeFormatter.formatInto(snap.displayNanos, PrecisionMode.MICROSECONDS, HourDisplayMode.DAYS_AND_HOURS, buf)
        val fmt = TimeFormatter.format(snap.displayNanos, PrecisionMode.MICROSECONDS, HourDisplayMode.DAYS_AND_HOURS)
        assertEquals("10d", String(buf.daysChars, 0, buf.daysLen))
        assertEquals(fmt.daysPart, String(buf.daysChars, 0, buf.daysLen))
        assertEquals("10:12:34", String(buf.mainChars, 0, buf.mainLen))
        assertEquals(".567890", String(buf.fracChars, 0, buf.fracLen))
    }

    @Test
    fun resetBlockedWhileRunningAndIdleResetIsNoOp_Bug14() {
        var clock = 0L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock }
        )

        assertFalse(engine.reset(clock))

        engine.start(0L)
        clock += 5L * TimeFormatter.NANOS_PER_SECOND
        assertFalse("Reset must be blocked while running", engine.reset(clock))
        assertEquals(RunState.RUNNING, engine.currentState())

        engine.pause(clock)
        assertTrue("Reset must succeed while paused", engine.reset(clock))
        assertEquals(RunState.IDLE, engine.currentState())
        assertEquals(0L, engine.snapshot(clock).displayNanos)
    }

    @Test
    fun concurrentMultiThreadStressTest_Bug01_Bug02() {
        var clock = 0L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock }
        )
        engine.start(0L)

        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        val errors = AtomicInteger(0)

        for (t in 0 until 4) {
            pool.execute {
                try {
                    for (i in 1..200) {
                        clock += 1_000_000L
                        val snap = engine.tick(clock)
                        if (i % 20 == 0) engine.recordLap(clock)
                        for (lap in snap.laps) {
                            if (lap.index <= 0) errors.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(0, errors.get())
        assertTrue(engine.currentLaps().isNotEmpty())
        assertSame(engine.currentLaps(), engine.snapshot(clock).laps)
    }

    @Test
    fun intervalO1CatchUpAfterMultiDayBackgroundGap_Bug06() {
        var clock = 0L
        val settings = AppSettings(
            intervalConfig = IntervalConfig(workSeconds = 40, restSeconds = 20, totalSets = 0)
        )
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.setMode(AppMode.INTERVAL, clock)
        engine.start(clock)

        clock += (5000L * 60L + 45L) * TimeFormatter.NANOS_PER_SECOND
        val snap = engine.tick(clock)

        assertEquals(5001, snap.intervalCurrentSet)
        assertEquals(IntervalPhase.REST, snap.intervalPhase)
        assertEquals(15L * TimeFormatter.NANOS_PER_SECOND, snap.displayNanos)
    }

    @Test
    fun longDurationMilestonesDoNotOverflowInt_Bug05() {
        var clock = 0L
        val settings = AppSettings(
            milestone = MilestoneConfig(enabled = true, intervalSeconds = 30, customSecondsList = listOf(15, 45))
        )
        val fired = mutableListOf<String>()
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.addListener(object : ChronoListener {
            override fun onStateChanged(snapshot: ChronoSnapshot) {}
            override fun onEvent(event: ChronoEvent, label: String) {
                if (event == ChronoEvent.MILESTONE) fired.add(label)
            }
        })

        engine.start(0L)
        for (sec in 1..65) {
            clock = sec * TimeFormatter.NANOS_PER_SECOND
            engine.tick(clock)
        }
        assertEquals(listOf("15s", "30s", "45s", "1m"), fired)
    }

    @Test
    fun adjustTimeProtectsLapSplitsAndTimerRemainingSign_Bug15_Bug16() {
        var clock = 0L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings(timerDurationSeconds = 60L) },
            elapsedNanosClock = { clock }
        )
        engine.start(0L)
        clock = 10L * TimeFormatter.NANOS_PER_SECOND
        assertNotNull(engine.recordLap(clock))
        clock = 12L * TimeFormatter.NANOS_PER_SECOND
        engine.pause(clock)

        // Duplicate paused lap at identical split must be rejected
        assertNotNull(engine.recordLap(clock))
        assertNull(engine.recordLap(clock))

        // Already at latest lap split (12s): subtracting returns false and stays clamped at 12s
        assertFalse(engine.adjustTimeNanos(-60L * TimeFormatter.NANOS_PER_SECOND, clock))
        assertEquals(12L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)

        // Add +5s then subtract -60s: clamps strictly to latest lap split (12s) and returns true
        assertTrue(engine.adjustTimeNanos(5L * TimeFormatter.NANOS_PER_SECOND, clock))
        assertEquals(17L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)
        assertTrue(engine.adjustTimeNanos(-60L * TimeFormatter.NANOS_PER_SECOND, clock))
        assertEquals(12L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)

        // Timer +10s consistently adds 10s to remaining time
        engine.setMode(AppMode.TIMER, clock)
        engine.start(clock)
        clock += 20L * TimeFormatter.NANOS_PER_SECOND
        engine.pause(clock)
        assertEquals(40L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).displayNanos)
        engine.adjustTimeNanos(10L * TimeFormatter.NANOS_PER_SECOND, clock)
        assertEquals(50L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).displayNanos)
    }

    @Test
    fun lapAnalysisPaceAndClipboardFormatsAndMinValueGuard_Bug29() {
        val laps = listOf(
            LapRecord(1, 10_000_000_000L, 10_000_000_000L, null, "Start"),
            LapRecord(2, 19_000_000_000L, 9_000_000_000L, -1_000_000_000L, "Fast"),
            LapRecord(3, 30_000_000_000L, 11_000_000_000L, 2_000_000_000L, "Slow")
        )
        val stats = LapAnalyzer.analyze(laps)
        assertEquals(3, stats.count)
        assertEquals(2, stats.bestLapIndex)
        assertEquals(3, stats.worstLapIndex)
        assertEquals(10_000_000_000L, stats.averageLapNanos)
        assertEquals(10_000_000_000L, stats.medianLapNanos)

        assertEquals("4:00 /km", TimeFormatter.formatPacePerKm(240L * TimeFormatter.NANOS_PER_SECOND, 1000.0))
        assertEquals("15.00 km/h", TimeFormatter.formatSpeedKmh(240L * TimeFormatter.NANOS_PER_SECOND, 1000.0))

        val buf = TimeCharBuffer()
        TimeFormatter.formatInto(Long.MIN_VALUE, PrecisionMode.MILLISECONDS, HourDisplayMode.AUTO, buf)
        assertTrue(buf.mainLen > 0)

        val csv = LapAnalyzer.formatForClipboard("Run", 30_000_000_000L, 0L, laps, 1000.0, PrecisionMode.MILLISECONDS, CopyFormat.CSV)
        assertTrue(csv.contains("lap,lap_time,split_time"))
        assertTrue(csv.contains("\"Fast\""))

        val md = LapAnalyzer.formatForClipboard("Run", 30_000_000_000L, 0L, laps, 1000.0, PrecisionMode.MILLISECONDS, CopyFormat.MARKDOWN)
        assertTrue(md.contains("| # | Lap | Split | Δ Prev | Note |"))
        assertTrue(md.contains("**BEST**"))
    }

    // --- v2.1.0 Mega Audit Regression Tests ---

    @Test
    fun timerOvertimeExactZeroAndMidOvertimeDisableAndFinishedRestart_Core08_10_11_12() {
        var clock = 10_000_000_000L
        var settings = AppSettings(timerDurationSeconds = 10L, timerAllowOvertime = true)
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.setMode(AppMode.TIMER, clock)
        engine.start(clock)

        // CORE-10 & OS-41: At exact remaining == 0L with overtime enabled, isOvertime MUST be true
        clock += 10L * TimeFormatter.NANOS_PER_SECOND
        val exactZeroSnap = engine.tick(clock)
        assertTrue("Exact 0L overtime crossing must report isOvertime=true", exactZeroSnap.isOvertime)
        assertEquals(RunState.RUNNING, exactZeroSnap.state)

        // Advance 5s into overtime
        clock += 5L * TimeFormatter.NANOS_PER_SECOND
        val overSnap = engine.tick(clock)
        assertEquals(-5L * TimeFormatter.NANOS_PER_SECOND, overSnap.displayNanos)

        // CORE-11: Disabling timerAllowOvertime while already in overtime must immediately finish cleanly
        settings = settings.copy(timerAllowOvertime = false)
        engine.onSettingsChanged(settings, clock)
        val finSnap = engine.snapshot(clock)
        assertEquals(RunState.FINISHED, finSnap.state)
        assertFalse(finSnap.isOvertime)
        assertEquals(0L, finSnap.displayNanos)

        // CORE-08: Calling start() in FINISHED must cleanly restart from 10s, NOT resume in broken state
        clock += 2L * TimeFormatter.NANOS_PER_SECOND
        engine.start(clock)
        val restarted = engine.snapshot(clock)
        assertEquals(RunState.RUNNING, restarted.state)
        assertEquals(10L * TimeFormatter.NANOS_PER_SECOND, restarted.displayNanos)
        assertEquals(0L, restarted.downtimeNanos)
    }

    @Test
    fun intervalFinishedOvershootSubtractionAndAutoContinueFalseAndTotalSetsReduction_Core18_19_20() {
        var clock = 1_000_000_000L
        var settings = AppSettings(
            intervalConfig = IntervalConfig(workSeconds = 10, restSeconds = 5, totalSets = 2, autoContinue = true)
        )
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.setMode(AppMode.INTERVAL, clock)
        engine.start(clock)

        // CORE-18: Sleep for 3 hours past a 30s total interval — totalElapsedNanos must be exact 30s, not 3h!
        clock += 3L * TimeFormatter.NANOS_PER_HOUR
        val finSnap = engine.tick(clock)
        assertEquals(RunState.FINISHED, finSnap.state)
        assertEquals(30L * TimeFormatter.NANOS_PER_SECOND, finSnap.totalElapsedNanos)

        // CORE-19: autoContinue == false pauses cleanly at start of REST phase
        settings = AppSettings(
            intervalConfig = IntervalConfig(workSeconds = 10, restSeconds = 5, totalSets = 3, autoContinue = false)
        )
        engine.reset(clock, force = true)
        engine.start(clock)
        clock += 14L * TimeFormatter.NANOS_PER_SECOND // 4s past WORK end
        val pausedAtRest = engine.tick(clock)
        assertEquals(RunState.PAUSED, pausedAtRest.state)
        assertEquals(IntervalPhase.REST, pausedAtRest.intervalPhase)
        assertEquals(5L * TimeFormatter.NANOS_PER_SECOND, pausedAtRest.displayNanos)
        assertEquals(10L * TimeFormatter.NANOS_PER_SECOND, pausedAtRest.totalElapsedNanos)

        // CORE-20: Reducing totalSets below intervalCurrentSet while running finishes cleanly
        settings = AppSettings(
            intervalConfig = IntervalConfig(workSeconds = 10, restSeconds = 0, totalSets = 5, autoContinue = true)
        )
        engine.reset(clock, force = true)
        engine.start(clock)
        clock += 25L * TimeFormatter.NANOS_PER_SECOND // Set 3
        assertEquals(3, engine.tick(clock).intervalCurrentSet)
        settings = settings.copy(intervalConfig = settings.intervalConfig.copy(totalSets = 2))
        engine.onSettingsChanged(settings, clock)
        assertEquals(RunState.FINISHED, engine.snapshot(clock).state)
    }

    @Test
    fun lapStopwatchOnlyAndMonotonicFloorAndPauseFloor_Core22_23_24() {
        var clock = 10_000_000_000L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock }
        )

        // CORE-22: recordLap rejected in TIMER and INTERVAL modes
        engine.setMode(AppMode.TIMER, clock)
        engine.start(clock)
        clock += 2L * TimeFormatter.NANOS_PER_SECOND
        assertNull(engine.recordLap(clock))

        // Switch back to STOPWATCH
        engine.setMode(AppMode.STOPWATCH, clock)
        engine.start(clock)
        clock += 5L * TimeFormatter.NANOS_PER_SECOND
        val lap1 = engine.recordLap(clock)
        assertNotNull(lap1)
        assertEquals(5L * TimeFormatter.NANOS_PER_SECOND, lap1!!.splitNanos)

        // CORE-23: Touch timestamp slightly earlier than lap1 must never produce negative lapNanos
        val lap2 = engine.recordLap(clock - 10_000_000L)
        assertNotNull(lap2)
        assertTrue(lap2!!.splitNanos >= lap1.splitNanos)
        assertTrue(lap2.lapNanos >= 0L)

        // CORE-24: Pause with earlier compensated touch timestamp must never freeze below latest lap split
        engine.pause(clock - 20_000_000L)
        assertTrue(engine.snapshot(clock).totalElapsedNanos >= lap2.splitNanos)
    }

    @Test
    fun simultaneousMilestonesAndRebaselineAndZeroAllocTickInto_Core26_27_Hw59() {
        var clock = 0L
        var settings = AppSettings(
            milestone = MilestoneConfig(enabled = true, intervalSeconds = 30, customSecondsList = listOf(30, 60))
        )
        val fired = mutableListOf<String>()
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.addListener(object : ChronoListener {
            override fun onStateChanged(snapshot: ChronoSnapshot) {}
            override fun onEvent(event: ChronoEvent, label: String) {
                if (event == ChronoEvent.MILESTONE) fired.add(label)
            }
        })

        engine.start(0L)
        clock = 30L * TimeFormatter.NANOS_PER_SECOND
        val renderOut = ChronoRenderSnapshot()
        engine.tickInto(clock, renderOut)
        // CORE-26: Both periodic 30s AND custom 30s fire without overwriting each other
        assertEquals(2, fired.size)
        assertEquals(clock, renderOut.totalElapsedNanos)

        // CORE-27: Changing interval from 30s -> 10s at 30s re-baselines to idx 3 (doesn't spuriously fire 10s/20s/30s)
        fired.clear()
        settings = settings.copy(milestone = settings.milestone.copy(intervalSeconds = 10))
        engine.onSettingsChanged(settings, clock)
        clock = 35L * TimeFormatter.NANOS_PER_SECOND
        engine.tickInto(clock, renderOut)
        assertTrue(fired.isEmpty())
        clock = 40L * TimeFormatter.NANOS_PER_SECOND
        engine.tickInto(clock, renderOut)
        assertEquals(listOf("40s"), fired)
    }

    @Test
    fun timeFormatterEdgeCases_Core52_54_56_57() {
        // CORE-52: formatDelta(Long.MIN_VALUE) must not overflow with double minus or corrupt digits
        val minDelta = TimeFormatter.formatDelta(Long.MIN_VALUE, PrecisionMode.MILLISECONDS)
        assertFalse(minDelta.startsWith("--"))
        assertTrue(minDelta.startsWith("-"))

        // CORE-54: Negative zero suppressed when truncated value is 0
        assertEquals("00:00", TimeFormatter.formatCompact(-500_000_000L, PrecisionMode.SECONDS))
        assertEquals("+0s", TimeFormatter.formatDelta(-500_000_000L, PrecisionMode.SECONDS))

        // CORE-56: Countdown roundUpForCountdown displays 00:01 while 0.5s remains in SECONDS mode
        assertEquals("00:01", TimeFormatter.formatCompact(500_000_000L, PrecisionMode.SECONDS, roundUpForCountdown = true))
        assertEquals("00:00", TimeFormatter.formatCompact(0L, PrecisionMode.SECONDS, roundUpForCountdown = true))

        // CORE-57: formatPacePerKm rounds accurately (no 181.9999999 -> 3:01 bug)
        assertEquals("3:02 /km", TimeFormatter.formatPacePerKm(181_999_999_999L, 1000.0))
        assertEquals("--:-- /km", TimeFormatter.formatPacePerKm(100L, Double.NaN))
        assertEquals("--.- km/h", TimeFormatter.formatSpeedKmh(100L, Double.POSITIVE_INFINITY))
    }

    @Test
    fun lapAnalyzerEqualLapsCsvFormulaInjectionMarkdownEscapeAndDistance_Core37_46() {
        // CORE-37: Equal laps must NOT mark Lap #1 as both Best and Worst
        val equalLaps = listOf(
            LapRecord(1, 10_000_000_000L, 10_000_000_000L, null),
            LapRecord(2, 20_000_000_000L, 10_000_000_000L, 0L)
        )
        val eqStats = LapAnalyzer.analyze(equalLaps)
        assertEquals(-1, eqStats.bestLapIndex)
        assertEquals(-1, eqStats.worstLapIndex)
        assertEquals(0L, eqStats.stdDevNanos)

        // CORE-41 & CORE-42: CSV escaping quotes & formula injection neutralization
        assertEquals("\"'=CMD()\"", LapAnalyzer.escapeCsvCell("=CMD()"))
        assertEquals("\"\"\"quoted\"\"\"", LapAnalyzer.escapeCsvCell("\"quoted\""))

        // CORE-43: Markdown table pipe & newline escaping
        assertEquals("a \\| b c", LapAnalyzer.escapeMarkdownInline("a | b\nc"))

        // CORE-46: formatDistance boundaries
        assertEquals("1.00 km", LapAnalyzer.formatDistance(999.7))
        assertEquals("0.50 m", LapAnalyzer.formatDistance(0.5))
        assertEquals("-- m", LapAnalyzer.formatDistance(Double.NaN))
        assertEquals("-- m", LapAnalyzer.formatDistance(-10.0))

        // CORE-59: SQL LIKE wildcard escaping
        assertEquals("100\\%\\_\\\\test", HistoryDatabase.escapeLikePattern("100%_\\test"))
    }

    @Test
    fun appSettingsSanitizationGuardsNaNInfinityAndAlpha_Core51_66() {
        val corrupted = AppSettings(
            customAccentColor = 0x00FF5500,
            secondaryTextAlpha = Float.NaN,
            timeScale = Float.POSITIVE_INFINITY,
            hapticIntensity = Float.NEGATIVE_INFINITY,
            lastDistanceMeters = Double.NaN,
            startOffsetSeconds = -50L,
            timerDurationSeconds = 0L,
            intervalConfig = IntervalConfig(workSeconds = -5, restSeconds = -1, totalSets = -2)
        ).sanitized()

        assertEquals(0xFFFF5500.toInt(), corrupted.customAccentColor)
        assertTrue(corrupted.secondaryTextAlpha.isFinite())
        assertTrue(corrupted.timeScale.isFinite())
        assertTrue(corrupted.hapticIntensity.isFinite())
        assertEquals(0.0, corrupted.lastDistanceMeters, 0.0)
        assertEquals(0L, corrupted.startOffsetSeconds)
        assertEquals(1L, corrupted.timerDurationSeconds)
        assertEquals(1, corrupted.intervalConfig.workSeconds)
        assertEquals(0, corrupted.intervalConfig.restSeconds)
        assertEquals(0, corrupted.intervalConfig.totalSets)
    }

    @Test
    fun analyticalSpringStabilityAcrossRefreshRatesAndNaNGuard_Hw29_32() {
        // HW-30: Analytical solver produces identical trajectories at 30Hz vs 120Hz (zero Euler drift)
        val s120 = SpringValue(0f, stiffness = 400f, damping = 24f).apply { target = 1f }
        val s30 = SpringValue(0f, stiffness = 400f, damping = 24f).apply { target = 1f }
        repeat(12) { s120.step(1f / 120f) }
        repeat(3) { s30.step(1f / 30f) }
        assertTrue("Analytical spring must match across 30Hz and 120Hz", abs(s120.value - s30.value) < 0.002f)

        // HW-29: NaN / Infinity inputs never poison spring state
        val sNan = SpringValue(Float.NaN, stiffness = -10f, damping = Float.NaN)
        sNan.target = Float.POSITIVE_INFINITY
        sNan.step(Float.NaN)
        assertTrue(sNan.value.isFinite())

        // HW-31: Final settle step returns true once, then false
        val sSettle = SpringValue(0.9999f, stiffness = 400f, damping = 32f).apply { target = 1f }
        assertTrue(sSettle.step(1f / 120f))
        assertEquals(1f, sSettle.value, 0f)
        assertFalse(sSettle.step(1f / 120f))
    }

    // --- v2.2.0 Zero-Drift Precision & Minimalization Tests ---

    @Test
    fun zeroDriftAcrossTenThousandPauseResumesAndIntervalBoundaryAnchoring_v22() {
        var clock = 100_000_000_000L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock },
            wallClockMillis = { clock / 1_000_000L }
        )

        var expectedRunNs = 0L
        var expectedDownNs = 0L
        engine.start(clock)
        for (i in 1..10_000) {
            val runSlice = 123_456_789L + (i * 13L)
            clock += runSlice
            expectedRunNs += runSlice
            engine.pause(clock)

            val pauseSlice = 98_765_432L + (i * 7L)
            clock += pauseSlice
            expectedDownNs += pauseSlice
            engine.resume(clock)
        }
        val swSnap = engine.tick(clock)
        assertEquals("0 ns drift across 10,000 pause/resume cycles", expectedRunNs, swSnap.totalElapsedNanos)
        assertEquals("0 ns downtime drift across 10,000 pause/resume cycles", expectedDownNs, swSnap.downtimeNanos)

        // Exact boundary anchoring across 100,000 30-min/30-min interval cycles + 480Hz pre-tick touch pause
        var ivClock = 50_000_000_000L
        val ivSettings = AppSettings(
            intervalConfig = IntervalConfig(workSeconds = 1800, restSeconds = 1800, totalSets = 0)
        )
        val ivEngine = ChronoEngine(
            settingsProvider = { ivSettings },
            elapsedNanosClock = { ivClock }
        )
        ivEngine.setMode(AppMode.INTERVAL, ivClock)
        ivEngine.start(ivClock)

        // Advance 100,000 full 60-minute cycles + 1800s WORK + 4ms tick overshoot into REST
        val cycleNs = 3_600L * TimeFormatter.NANOS_PER_SECOND
        val exactRestBoundary = ivClock + 100_000L * cycleNs + 1_800L * TimeFormatter.NANOS_PER_SECOND
        ivClock = exactRestBoundary + 4_000_000L // tick arrives 4ms after boundary
        val restSnap = ivEngine.tick(ivClock)
        assertEquals(100_001, restSnap.intervalCurrentSet)
        assertEquals(IntervalPhase.REST, restSnap.intervalPhase)
        assertEquals(1_800L * TimeFormatter.NANOS_PER_SECOND - 4_000_000L, restSnap.displayNanos)

        // 480Hz touch arrived at exactRestBoundary + 2ms (2ms BEFORE the tick at +4ms):
        // Exact boundary anchoring guarantees phase elapsed freezes at exact 2ms, NOT 4ms!
        ivEngine.pause(exactRestBoundary + 2_000_000L)
        val pausedSnap = ivEngine.snapshot(ivClock)
        assertEquals(RunState.PAUSED, pausedSnap.state)
        assertEquals(1_800L * TimeFormatter.NANOS_PER_SECOND - 2_000_000L, pausedSnap.displayNanos)
    }

    @Test
    fun hardwareAnchoredDeadlinesNearestMsRoundingAndPauseReconciliation_v22() {
        var clock = 10_000_000_000L
        var wallMs = 1_700_000_010_000L
        val settings = AppSettings(
            timerDurationSeconds = 300L,
            intervalConfig = IntervalConfig(workSeconds = 10, restSeconds = 5, totalSets = 4)
        )
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock },
            wallClockMillis = { wallMs }
        )

        // Hardware-anchored TIMER deadline exact to the nanosecond
        engine.setMode(AppMode.TIMER, clock)
        engine.start(clock)
        val expectedDeadline = clock + 300L * TimeFormatter.NANOS_PER_SECOND
        assertEquals(expectedDeadline, engine.nextDeadlineElapsedNanos(clock))
        clock += 12_345_678_901L
        assertEquals(expectedDeadline, engine.nextDeadlineElapsedNanos(clock))

        // Nearest-ms rounding (0.0ms bias: 500_000ns rounds up, 499_999ns rounds down)
        val snapUp = ChronoSnapshot(
            mode = AppMode.STOPWATCH, state = RunState.RUNNING,
            displayNanos = 1_500_000L, totalElapsedNanos = 1_500_000L,
            currentLapNanos = 0L, downtimeNanos = 0L, prestartRemainingNanos = 0L,
            dialProgressFraction = 0f, laps = emptyList(),
            intervalPhase = IntervalPhase.WORK, intervalCurrentSet = 1, intervalTotalSets = 0,
            isOvertime = false, snapshotElapsedNanos = 10_000_000_000L
        )
        // baseNs = 10_000_000_000 - 1_500_000 = 9_998_500_000 -> +500_000 = 9_999_000_000 -> 9999ms
        assertEquals(9_999L, engine.computeZeroElapsedRealtimeMillis(snapUp))
        assertEquals(1_700_000_009_998L, engine.computeNotificationWhenMillis(snapUp, 1_700_000_010_000L))

        // Dual-bracket snapshot-age compensation: snapshot taken 20ms earlier still yields exact wall base
        clock = 10_020_000_000L
        wallMs = 1_700_000_010_020L
        assertEquals(1_700_000_009_998L, engine.computeNotificationWhenMillis(snapUp))

        // pause() pre-tick reconciliation across interval boundary pauses cleanly inside REST
        engine.setMode(AppMode.INTERVAL, clock)
        engine.start(clock)
        clock += 11L * TimeFormatter.NANOS_PER_SECOND // 1s into REST
        engine.pause(clock)
        val ivPaused = engine.snapshot(clock)
        assertEquals(RunState.PAUSED, ivPaused.state)
        assertEquals(IntervalPhase.REST, ivPaused.intervalPhase)
        assertEquals(4L * TimeFormatter.NANOS_PER_SECOND, ivPaused.displayNanos)
    }

    @Test
    fun v22DefaultsInterval1800sBoundsAndShortCodeTitles() {
        val defaults = AppSettings()
        assertEquals(300L, defaults.timerDurationSeconds)
        assertTrue(defaults.timerAllowOvertime)
        assertEquals(0, defaults.prestartSeconds)

        assertEquals(1_800, IntervalConfig.MAX_INTERVAL_PHASE_SECONDS)
        val full30m = IntervalConfig(workSeconds = 1800, restSeconds = 1800, totalSets = 0).sanitized()
        assertEquals(1800, full30m.workSeconds)
        assertEquals(1800, full30m.restSeconds)
        val clamped = IntervalConfig(workSeconds = 2500, restSeconds = 2500, totalSets = 0).sanitized()
        assertEquals(1800, clamped.workSeconds)
        assertEquals(1800, clamped.restSeconds)

        assertEquals("SW", AppMode.STOPWATCH.shortCode)
        assertEquals("TMR", AppMode.TIMER.shortCode)
        assertEquals("INT", AppMode.INTERVAL.shortCode)

        // Legacy Japanese auto-titles normalize cleanly to SW/TMR/INT; custom titles are preserved
        val legacySw = SessionRecord(1L, "ストップウォッチ 12/03 02:55", "", AppMode.STOPWATCH, 5_000L, 0L, 0L)
        val legacyTmr = SessionRecord(2L, "タイマー 12/03 02:55", "", AppMode.TIMER, 5_000L, 0L, 0L)
        val legacyInt = SessionRecord(3L, "インターバル", "", AppMode.INTERVAL, 5_000L, 0L, 0L)
        val custom = SessionRecord(4L, "朝ラン 5km", "run", AppMode.STOPWATCH, 5_000L, 0L, 0L)
        assertEquals("SW", com.getime.v1.ui.sheet.HistoryDialog.displayTitle(legacySw))
        assertEquals("TMR", com.getime.v1.ui.sheet.HistoryDialog.displayTitle(legacyTmr))
        assertEquals("INT", com.getime.v1.ui.sheet.HistoryDialog.displayTitle(legacyInt))
        assertEquals("朝ラン 5km", com.getime.v1.ui.sheet.HistoryDialog.displayTitle(custom))
    }

    // --- v2.3.0 Ultra Energy Saver Adaptive Cadence Tests ---

    @Test
    fun adaptivePowerCadenceTiersAndDeadlineClamping_v23() {
        val policy = com.getime.v1.hardware.PowerCadencePolicy

        // Idle & Paused (settled) -> 0Hz completely parked
        assertEquals(0f, policy.targetDialFps(RunState.IDLE, PrecisionMode.MILLISECONDS, true, false, false, false, 120f), 0f)
        assertEquals(0f, policy.targetDialFps(RunState.PAUSED, PrecisionMode.MILLISECONDS, true, false, false, false, 120f), 0f)

        // Tactile spring animation burst -> full 120Hz (capped to 60Hz in Battery Saver)
        assertEquals(120f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, true, true, false, false, 120f), 0f)
        assertEquals(60f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, true, true, false, true, 120f), 0f)

        // Steady-state running steps down automatically to minimum clean cadence
        assertEquals(1f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.SECONDS, true, false, false, false, 120f), 0f)
        assertEquals(10f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.TENTHS, false, false, false, false, 120f), 0f)
        assertEquals(20f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.TENTHS, true, false, false, false, 120f), 0f)
        assertEquals(60f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, true, false, false, false, 120f), 0f)
        assertEquals(30f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, true, false, false, true, 120f), 0f)
        assertEquals(15f, policy.targetDialFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, true, false, true, false, 120f), 0f)

        // Phase-locked 1Hz sleep for Stopwatch: at 12.002s, sleeps 999ms (lands at 13.001s)
        val swDelay = policy.computeLowPowerDelayMs(
            targetFps = 1f,
            mode = AppMode.STOPWATCH,
            displayNanos = 12_002_000_000L,
            isOvertime = false,
            nowElapsedNanos = 100_000_000_000L,
            nextDeadlineElapsedNanos = null
        )
        assertEquals(999L, swDelay)

        // Imminent Timer deadline (120ms away) overrides 1Hz cadence so 00:00 hits with 0ms lag!
        val tmrDeadlineDelay = policy.computeLowPowerDelayMs(
            targetFps = 1f,
            mode = AppMode.TIMER,
            displayNanos = 800_000_000L,
            isOvertime = false,
            nowElapsedNanos = 100_000_000_000L,
            nextDeadlineElapsedNanos = 100_120_000_000L
        )
        assertEquals(120L, tmrDeadlineDelay)

        // Overlay cadence & default 45s auto-dim
        assertEquals(1f, policy.targetOverlayFps(RunState.RUNNING, PrecisionMode.SECONDS, false, false), 0f)
        assertEquals(20f, policy.targetOverlayFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, false, false), 0f)
        assertEquals(10f, policy.targetOverlayFps(RunState.RUNNING, PrecisionMode.MILLISECONDS, false, true), 0f)
        assertEquals(45, AppSettings().autoDimAfterSeconds)
    }
}


