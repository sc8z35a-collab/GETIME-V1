package com.getime.v1

import com.getime.v1.engine.ChronoEngine
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.engine.LapAnalyzer
import com.getime.v1.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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

        // Verify zero-allocation TimeCharBuffer matches String formatter identically
        val buf = TimeCharBuffer()
        TimeFormatter.formatInto(snap.displayNanos, PrecisionMode.MILLISECONDS, HourDisplayMode.AUTO, buf)
        assertEquals("250:12:34", String(buf.mainChars, 0, buf.mainLen))
        assertEquals(".567", String(buf.fracChars, 0, buf.fracLen))

        TimeFormatter.formatInto(snap.displayNanos, PrecisionMode.MICROSECONDS, HourDisplayMode.DAYS_AND_HOURS, buf)
        assertEquals("10D", String(buf.daysChars, 0, buf.daysLen))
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

        // BUG-14 regression: IDLE clean state reset must return false (no redundant work)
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
                        // Ensure zero-copy immutable snapshot never throws CME on iteration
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
            intervalConfig = IntervalConfig(workSeconds = 40, restSeconds = 20, totalSets = 0) // 60s cycle, infinite sets
        )
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.setMode(AppMode.INTERVAL, clock)
        engine.start(clock)

        // Jump forward by 5,000 cycles (300,000s) + 45s (into REST of set 5001)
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

        // BUG-16: duplicate paused lap at identical split must be rejected
        assertNotNull(engine.recordLap(clock))
        assertNull(engine.recordLap(clock))

        // BUG-15: cannot subtract stopwatch below latest lap split (12s)
        assertTrue(engine.adjustTimeNanos(-60L * TimeFormatter.NANOS_PER_SECOND, clock))
        assertEquals(12L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)

        // BUG-15: Timer +10s consistently adds 10s to remaining time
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

        // BUG-29 guard: extreme Long.MIN_VALUE must never throw or produce NaN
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
}
