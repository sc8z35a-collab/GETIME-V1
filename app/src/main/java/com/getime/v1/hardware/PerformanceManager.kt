package com.getime.v1.hardware

import android.app.Activity
import android.os.PerformanceHintManager
import android.os.Process
import android.os.WorkDuration
import android.view.Display

/**
 * Low-level hardware performance engine for POCO F7 (Snapdragon 8s Gen 4 / 120Hz AMOLED / Android 16-17.2+):
 * 1. Locks the highest native refresh-rate display mode at the current physical resolution.
 * 2. Registers BOTH the UI thread and dedicated SurfaceView render thread with ADPF PerformanceHintManager.
 * 3. Reports zero-allocation WorkDuration telemetry each frame directly to the SoC scheduler.
 */
class PerformanceManager(private val activity: Activity) {

    private var hintSession: PerformanceHintManager.Session? = null
    private var targetFrameDurationNanos: Long = 8_333_333L
    private var uiTid: Int = Process.myTid()
    private var renderTid: Int = -1
    private val reusableWorkDuration = WorkDuration()

    @Volatile
    var activeRefreshRateHz: Float = 120f
        private set

    fun attach() {
        uiTid = Process.myTid()
        lockHighestRefreshRateMode()
        startOrUpdateAdpfSession()
    }

    fun registerRenderThread(tid: Int) {
        if (tid <= 0 || tid == renderTid) return
        renderTid = tid
        val session = hintSession
        if (session != null) {
            try {
                session.setThreads(intArrayOf(uiTid, renderTid))
            } catch (_: Throwable) {
            }
        }
    }

    fun detach() {
        closeAdpfSession()
    }

    fun reportFrameWorkDuration(startNanos: Long, cpuWorkDurationNanos: Long) {
        val session = hintSession ?: return
        if (cpuWorkDurationNanos <= 0L) return
        try {
            reusableWorkDuration.workPeriodStartTimestampNanos = startNanos
            reusableWorkDuration.actualCpuDurationNanos = cpuWorkDurationNanos
            reusableWorkDuration.actualTotalDurationNanos = cpuWorkDurationNanos
            session.reportActualWorkDuration(reusableWorkDuration)
        } catch (_: Throwable) {
            try {
                session.reportActualWorkDuration(cpuWorkDurationNanos)
            } catch (_: Throwable) {
            }
        }
    }

    private fun lockHighestRefreshRateMode() {
        try {
            val display: Display = activity.display ?: return
            val currentMode = display.mode
            val bestMode = display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate } ?: currentMode

            activeRefreshRateHz = bestMode.refreshRate.coerceAtLeast(60f)
            targetFrameDurationNanos = (1_000_000_000.0 / activeRefreshRateHz.toDouble()).toLong()

            val lp = activity.window.attributes
            lp.preferredDisplayModeId = bestMode.modeId
            lp.preferredRefreshRate = activeRefreshRateHz
            activity.window.attributes = lp
        } catch (_: Throwable) {
        }
    }

    private fun startOrUpdateAdpfSession() {
        if (hintSession != null) return
        try {
            val mgr = activity.getSystemService(PerformanceHintManager::class.java) ?: return
            val tids = if (renderTid > 0 && renderTid != uiTid) intArrayOf(uiTid, renderTid) else intArrayOf(uiTid)
            hintSession = mgr.createHintSession(tids, targetFrameDurationNanos)
        } catch (_: Throwable) {
            hintSession = null
        }
    }

    private fun closeAdpfSession() {
        try {
            hintSession?.close()
        } catch (_: Throwable) {
        } finally {
            hintSession = null
        }
    }
}
