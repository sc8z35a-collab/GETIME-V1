package com.getime.v1

import com.getime.v1.engine.ChronoEngine
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.engine.LapAnalyzer
import com.getime.v1.model.*
import org.junit.Assert.*
import org.junit.Test

class ChronoEngineTest {

    @Test
    fun stopwatchNanosecondPrecisionAndUnlimitedHours() {
        var clock = 1_000_000_000L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock },
            wallClockMillis = { clock / 1_000_000L }
        )

        engine.start(clock)
        // Advance 250 hours + 12m + 34s + 567ms + 890us
        val elapsed = 250L * TimeFormatter.NANOS_PER_HOUR +
            12L * TimeFormatter.NANOS_PER_MINUTE +
            34L * TimeFormatter.NANOS_PER_SECOND +
            567_890_000L
        clock += elapsed

        val snap = engine.tick(clock)
        assertEquals(elapsed, snap.totalElapsedNanos)
        assertEquals("250:12:34.567", TimeFormatter.format(snap.displayNanos, PrecisionMode.MILLISECONDS, HourDisplayMode.AUTO).fullText())
        assertEquals("10d 10:12:34.567890", TimeFormatter.format(snap.displayNanos, PrecisionMode.MICROSECONDS, HourDisplayMode.DAYS_AND_HOURS).fullText())
    }

    @Test
    fun resetBlockedWhileRunningAllowedWhenPaused() {
        var clock = 0L
        val engine = ChronoEngine(
            settingsProvider = { AppSettings() },
            elapsedNanosClock = { clock }
        )

        engine.start(0L)
        clock += 5L * TimeFormatter.NANOS_PER_SECOND
        assertFalse("Reset must be blocked while running (Q11-A)", engine.reset(clock))
        assertEquals(RunState.RUNNING, engine.currentState())

        engine.pause(clock)
        assertTrue("Reset must succeed while paused", engine.reset(clock))
        assertEquals(RunState.IDLE, engine.currentState())
        assertEquals(0L, engine.snapshot(clock).displayNanos)
    }

    @Test
    fun downtimePrestartOffsetAndManualAdjust() {
        var clock = 10_000_000_000L
        val settings = AppSettings(startOffsetSeconds = 60L, prestartSeconds = 3)
        val events = mutableListOf<ChronoEvent>()
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.addListener(object : ChronoListener {
            override fun onStateChanged(snapshot: ChronoSnapshot) {}
            override fun onEvent(event: ChronoEvent, label: String) { events.add(event) }
        })

        engine.start(clock)
        assertEquals(RunState.PRESTART, engine.currentState())
        clock += 3L * TimeFormatter.NANOS_PER_SECOND
        engine.tick(clock)
        assertEquals(RunState.RUNNING, engine.currentState())
        assertTrue(events.contains(ChronoEvent.START))

        // Run 10s -> total 70s (60s offset + 10s run)
        clock += 10L * TimeFormatter.NANOS_PER_SECOND
        engine.pause(clock)
        assertEquals(70L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)

        // Pause for 5s -> downtime 5s
        clock += 5L * TimeFormatter.NANOS_PER_SECOND
        assertEquals(5L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).downtimeNanos)

        // Manual +15s adjust while paused -> 85s
        assertTrue(engine.adjustTimeNanos(15L * TimeFormatter.NANOS_PER_SECOND, clock))
        assertEquals(85L * TimeFormatter.NANOS_PER_SECOND, engine.snapshot(clock).totalElapsedNanos)

        // Resume and run 2s -> total 87s, downtime preserved at 5s
        engine.resume(clock)
        clock += 2L * TimeFormatter.NANOS_PER_SECOND
        val snap = engine.snapshot(clock)
        assertEquals(87L * TimeFormatter.NANOS_PER_SECOND, snap.totalElapsedNanos)
        assertEquals(5L * TimeFormatter.NANOS_PER_SECOND, snap.downtimeNanos)
    }

    @Test
    fun milestonesPeriodicAndCustom() {
        var clock = 0L
        val settings = AppSettings(
            milestone = MilestoneConfig(
                enabled = true,
                intervalSeconds = 30,
                customSecondsList = listOf(15, 45)
            )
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
    fun timerOvertimeAndIntervalTransitions() {
        var clock = 0L
        val settings = AppSettings(
            timerDurationSeconds = 5L,
            timerAllowOvertime = true,
            intervalConfig = IntervalConfig(workSeconds = 4, restSeconds = 2, totalSets = 2)
        )
        val events = mutableListOf<Pair<ChronoEvent, String>>()
        val engine = ChronoEngine(
            settingsProvider = { settings },
            elapsedNanosClock = { clock }
        )
        engine.addListener(object : ChronoListener {
            override fun onStateChanged(snapshot: ChronoSnapshot) {}
            override fun onEvent(event: ChronoEvent, label: String) { events.add(event to label) }
        })

        // Timer overtime test
        engine.setMode(AppMode.TIMER, clock)
        engine.start(clock)
        clock += 7L * TimeFormatter.NANOS_PER_SECOND
        val tSnap = engine.tick(clock)
        assertTrue(tSnap.isOvertime)
        assertEquals(-2L * TimeFormatter.NANOS_PER_SECOND, tSnap.displayNanos)
        assertTrue(events.any { it.first == ChronoEvent.FINISHED })

        // Interval test (4s work + 2s rest) x 2 sets = 12s total
        events.clear()
        engine.setMode(AppMode.INTERVAL, clock)
        engine.start(clock)
        clock += 4L * TimeFormatter.NANOS_PER_SECOND
        var ivSnap = engine.tick(clock)
        assertEquals(IntervalPhase.REST, ivSnap.intervalPhase)
        assertEquals(1, ivSnap.intervalCurrentSet)

        clock += 2L * TimeFormatter.NANOS_PER_SECOND
        ivSnap = engine.tick(clock)
        assertEquals(IntervalPhase.WORK, ivSnap.intervalPhase)
        assertEquals(2, ivSnap.intervalCurrentSet)

        clock += 6L * TimeFormatter.NANOS_PER_SECOND
        ivSnap = engine.tick(clock)
        assertEquals(RunState.FINISHED, ivSnap.state)
    }

    @Test
    fun lapAnalysisPaceAndClipboardFormats() {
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

        // 1000m in 240s = 4:00 /km & 15.00 km/h
        assertEquals("4:00 /km", TimeFormatter.formatPacePerKm(240L * TimeFormatter.NANOS_PER_SECOND, 1000.0))
        assertEquals("15.00 km/h", TimeFormatter.formatSpeedKmh(240L * TimeFormatter.NANOS_PER_SECOND, 1000.0))

        val csv = LapAnalyzer.formatForClipboard("Run", 30_000_000_000L, 0L, laps, 1000.0, PrecisionMode.MILLISECONDS, CopyFormat.CSV)
        assertTrue(csv.contains("lap,lap_time,split_time"))
        assertTrue(csv.contains("\"Fast\""))

        val md = LapAnalyzer.formatForClipboard("Run", 30_000_000_000L, 0L, laps, 1000.0, PrecisionMode.MILLISECONDS, CopyFormat.MARKDOWN)
        assertTrue(md.contains("| # | Lap | Split | Δ Prev | Note |"))
        assertTrue(md.contains("**BEST**"))
    }
}
