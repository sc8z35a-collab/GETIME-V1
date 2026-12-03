package com.getime.v1.hardware

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PerformanceHintManager
import android.os.Process
import android.os.WorkDuration
import android.view.Display

/**
 * Low-level hardware performance engine for POCO F7 (Snapdragon 8s Gen 4 / 120Hz AMOLED / Android 16-17.2+):
 * Fixes HW-01..07:
 * - Full synchronization (sessionLock) across UI thread, DisplayListener, and 120Hz render thread
 * - unregisterRenderThread() removes dead TIDs on surfaceDestroyed()
 * - DisplayManager.DisplayListener tracks runtime 60/90/120Hz changes & calls updateTargetWorkDuration()
 * - Dynamically releases preferredDisplayModeId when idle/detached so LTPO/LTPS saves power
 * - Accepts CLOCK_MONOTONIC timestamps, honors getPreferredUpdateRateNanos(), and latches API fallback
 */
class PerformanceManager(private val activity: Activity) {

    private val sessionLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager: DisplayManager? =
        activity.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    private var hintSession: PerformanceHintManager.Session? = null
    private var targetFrameDurationNanos: Long = 16_666_666L
    private var preferredUpdateRateNanos: Long = 0L
    private var lastReportTimestampNanos: Long = 0L
    private var workDurationApiSupported: Boolean = true

    private var uiTid: Int = Process.myTid()
    private var renderTid: Int = -1
    private var attached: Boolean = false
    private var highRefreshPreferred: Boolean = false
    private var currentDisplayId: Int = Display.DEFAULT_DISPLAY

    private val reusableWorkDuration = WorkDuration()

    @Volatile
    var activeRefreshRateHz: Float = 60f
        private set

    @Volatile
    var maxSupportedRefreshRateHz: Float = 60f
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == currentDisplayId) {
                refreshDisplayMetrics(applyWindowMode = highRefreshPreferred)
            }
        }
    }

    fun attach() {
        synchronized(sessionLock) {
            uiTid = Process.myTid()
            attached = true
        }
        try {
            displayManager?.registerDisplayListener(displayListener, mainHandler)
        } catch (_: Exception) {
        }
        refreshDisplayMetrics(applyWindowMode = highRefreshPreferred)
        startOrUpdateAdpfSession()
    }

    fun detach() {
        synchronized(sessionLock) {
            attached = false
        }
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        clearWindowRefreshRatePreference()
        closeAdpfSession()
    }

    /**
     * Enables high-refresh preferredDisplayModeId while active (running/animating) and releases
     * it back to 0 when idle so Surface.clearFrameRate() can drop to low refresh rate (HW-05).
     */
    fun setHighRefreshRatePreferred(active: Boolean) {
        if (highRefreshPreferred == active) return
        highRefreshPreferred = active
        mainHandler.post {
            if (!attached || activity.isFinishing || activity.isDestroyed) return@post
            if (active) {
                refreshDisplayMetrics(applyWindowMode = true)
            } else {
                clearWindowRefreshRatePreference()
                refreshDisplayMetrics(applyWindowMode = false)
            }
        }
    }

    fun registerRenderThread(tid: Int) {
        if (tid <= 0) return
        synchronized(sessionLock) {
            renderTid = tid
            val session = hintSession ?: return
            val tids = buildThreadArrayLocked()
            try {
                session.setThreads(tids)
            } catch (_: Exception) {
            }
        }
    }

    fun unregisterRenderThread(tid: Int) {
        synchronized(sessionLock) {
            if (renderTid != tid) return
            renderTid = -1
            val session = hintSession ?: return
            try {
                session.setThreads(intArrayOf(uiTid))
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Reports frame CPU work duration using CLOCK_MONOTONIC timestamps (HW-01, HW-06).
     */
    fun reportFrameWorkDuration(
        workPeriodStartMonotonicNanos: Long,
        cpuWorkDurationNanos: Long,
        totalDurationNanos: Long = cpuWorkDurationNanos
    ) {
        if (cpuWorkDurationNanos <= 0L) return
        synchronized(sessionLock) {
            val session = hintSession ?: return
            if (preferredUpdateRateNanos > 0L &&
                lastReportTimestampNanos > 0L &&
                workPeriodStartMonotonicNanos - lastReportTimestampNanos < preferredUpdateRateNanos
            ) {
                return
            }
            lastReportTimestampNanos = workPeriodStartMonotonicNanos

            val safeTotal = maxOf(cpuWorkDurationNanos, totalDurationNanos)
            if (workDurationApiSupported) {
                try {
                    reusableWorkDuration.workPeriodStartTimestampNanos = workPeriodStartMonotonicNanos
                    reusableWorkDuration.actualCpuDurationNanos = cpuWorkDurationNanos
                    reusableWorkDuration.actualTotalDurationNanos = safeTotal
                    session.reportActualWorkDuration(reusableWorkDuration)
                    return
                } catch (_: Exception) {
                    workDurationApiSupported = false
                }
            }
            try {
                session.reportActualWorkDuration(cpuWorkDurationNanos)
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveDisplay(): Display? {
        return try {
            activity.display ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshDisplayMetrics(applyWindowMode: Boolean) {
        try {
            val display = resolveDisplay()
            if (display == null) {
                activeRefreshRateHz = 60f
                maxSupportedRefreshRateHz = 60f
                updateTargetDuration(60f)
                return
            }
            currentDisplayId = display.displayId
            val currentMode = display.mode
            val bestMode = display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate } ?: currentMode

            val actualHz = display.refreshRate.takeIf { it.isFinite() && it >= 30f } ?: currentMode.refreshRate.coerceAtLeast(60f)
            val bestHz = bestMode.refreshRate.takeIf { it.isFinite() && it >= 30f } ?: actualHz

            activeRefreshRateHz = actualHz
            maxSupportedRefreshRateHz = bestHz
            updateTargetDuration(if (applyWindowMode) bestHz else actualHz)

            if (applyWindowMode && !activity.isFinishing && !activity.isDestroyed) {
                val window = activity.window ?: return
                val lp = window.attributes
                if (lp.preferredDisplayModeId != bestMode.modeId || lp.preferredRefreshRate != bestHz) {
                    lp.preferredDisplayModeId = bestMode.modeId
                    lp.preferredRefreshRate = bestHz
                    window.attributes = lp
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun clearWindowRefreshRatePreference() {
        try {
            if (activity.isFinishing || activity.isDestroyed) return
            val window = activity.window ?: return
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != 0f) {
                lp.preferredDisplayModeId = 0
                lp.preferredRefreshRate = 0f
                window.attributes = lp
            }
        } catch (_: Exception) {
        }
    }

    private fun updateTargetDuration(hz: Float) {
        val clampedHz = hz.coerceIn(30f, 240f)
        val newTarget = (1_000_000_000.0 / clampedHz.toDouble()).toLong()
        synchronized(sessionLock) {
            if (newTarget == targetFrameDurationNanos) return
            targetFrameDurationNanos = newTarget
            val session = hintSession ?: return
            try {
                session.updateTargetWorkDuration(newTarget)
            } catch (_: Exception) {
            }
        }
    }

    private fun startOrUpdateAdpfSession() {
        synchronized(sessionLock) {
            val existing = hintSession
            if (existing != null) {
                try {
                    existing.updateTargetWorkDuration(targetFrameDurationNanos)
                } catch (_: Exception) {
                }
                return
            }
            try {
                val mgr = activity.getSystemService(PerformanceHintManager::class.java) ?: return
                preferredUpdateRateNanos = try {
                    mgr.preferredUpdateRateNanos.coerceAtLeast(0L)
                } catch (_: Exception) {
                    0L
                }
                val tids = buildThreadArrayLocked()
                hintSession = mgr.createHintSession(tids, targetFrameDurationNanos)
                    ?: if (tids.size > 1) mgr.createHintSession(intArrayOf(uiTid), targetFrameDurationNanos) else null
                lastReportTimestampNanos = 0L
            } catch (_: Exception) {
                hintSession = null
            }
        }
    }

    private fun buildThreadArrayLocked(): IntArray {
        return if (renderTid > 0 && renderTid != uiTid) {
            intArrayOf(uiTid, renderTid)
        } else {
            intArrayOf(uiTid)
        }
    }

    private fun closeAdpfSession() {
        synchronized(sessionLock) {
            try {
                hintSession?.close()
            } catch (_: Exception) {
            } finally {
                hintSession = null
                lastReportTimestampNanos = 0L
            }
        }
    }
}
