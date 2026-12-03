package com.getime.v1.ui.view

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.getime.v1.GetimeApp
import com.getime.v1.hardware.DisplayGuard
import com.getime.v1.hardware.PerformanceManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState

/**
 * Dedicated-thread 120Hz hardware-accelerated SurfaceView renderer (5-2):
 * - Runs completely decoupled from the Android UI thread on an URGENT_DISPLAY HandlerThread
 *   with its own Choreographer VSync loop and lockHardwareCanvas().
 * - Explicitly locks Surface.setFrameRate(120f, FIXED_SOURCE, CHANGE_FRAME_RATE_ALWAYS) while active
 *   and calls Surface.clearFrameRate() at 0 FPS idle for optimal LTPS AMOLED efficiency.
 * - Feeds exact per-frame render work duration into ADPF PerformanceManager and optional Perf HUD.
 */
class ChronoSurfaceView(
    context: Context,
    private val app: GetimeApp,
    private val displayGuard: DisplayGuard,
    private val perfManager: PerformanceManager
) : SurfaceView(context), SurfaceHolder.Callback {

    val renderer = ChronoDialRenderer(resources.displayMetrics.density, app.fontManager)

    private val surfaceLock = Any()
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var renderChoreographer: Choreographer? = null

    @Volatile private var surfaceReady = false
    @Volatile private var surfaceW = 0
    @Volatile private var surfaceH = 0
    @Volatile private var loopActive = false
    @Volatile private var highRateLocked = false

    private var lastFrameNanos = 0L
    private var fpsWindowStartNanos = 0L
    private var fpsFrameCount = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!surfaceReady || !loopActive) return
            val workStart = SystemClock.elapsedRealtimeNanos()
            val dt = if (lastFrameNanos == 0L) 1f / 120f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameTimeNanos

            // Measure live FPS over 500ms window
            if (fpsWindowStartNanos == 0L) fpsWindowStartNanos = frameTimeNanos
            fpsFrameCount++
            val windowNs = frameTimeNanos - fpsWindowStartNanos
            if (windowNs >= 500_000_000L) {
                renderer.measuredFps = (fpsFrameCount * 1_000_000_000.0 / windowNs.toDouble()).toFloat()
                fpsWindowStartNanos = frameTimeNanos
                fpsFrameCount = 0
            }

            val settings = app.settingsStore.current
            renderer.settings = settings
            renderer.displayRefreshHz = perfManager.activeRefreshRateHz

            val snap = app.engine.tick()
            displayGuard.refreshPixelShift(settings, snap.state)
            val needsMore = renderer.stepAnimations(snap, dt)

            drawSingleFrameLocked(snap, displayGuard.shiftX, displayGuard.shiftY)

            val workDur = SystemClock.elapsedRealtimeNanos() - workStart
            renderer.measuredRenderMicros = workDur / 1_000L
            perfManager.reportFrameWorkDuration(workStart, workDur)

            val keepRunning = needsMore || snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
            if (keepRunning && surfaceReady && loopActive) {
                updateSurfaceFrameRate(highRate = true)
                renderChoreographer?.postFrameCallback(this)
            } else {
                loopActive = false
                lastFrameNanos = 0L
                fpsWindowStartNanos = 0L
                fpsFrameCount = 0
                renderer.measuredFps = 0f
                updateSurfaceFrameRate(highRate = false)
            }
        }
    }

    init {
        holder.addCallback(this)
    }

    fun applySettings(newSettings: AppSettings) {
        renderer.settings = newSettings
        requestRenderFrame()
    }

    fun triggerChronoPulse() {
        renderHandler?.post {
            renderer.triggerChronoPulse()
            startLoopOnRenderThread()
        }
    }

    fun triggerMechanicalKick(strength: Float = 0.018f) {
        renderHandler?.post {
            renderer.triggerMechanicalKick(strength)
            startLoopOnRenderThread()
        }
    }

    fun recordTouchLatencyMs(lagMs: Float) {
        renderer.measuredTouchLagMs = lagMs
    }

    fun requestRenderFrame() {
        renderHandler?.post {
            startLoopOnRenderThread()
        }
    }

    fun pauseRendering() {
        renderHandler?.post {
            loopActive = false
            renderChoreographer?.removeFrameCallback(frameCallback)
            updateSurfaceFrameRate(highRate = false)
        }
    }

    private fun startLoopOnRenderThread() {
        if (!surfaceReady) return
        if (!loopActive) {
            loopActive = true
            lastFrameNanos = 0L
            renderChoreographer?.postFrameCallback(frameCallback)
        }
    }

    private fun updateSurfaceFrameRate(highRate: Boolean) {
        if (highRate == highRateLocked) return
        val surf = holder.surface ?: return
        if (!surf.isValid) return
        highRateLocked = highRate
        try {
            if (highRate) {
                surf.setFrameRate(
                    perfManager.activeRefreshRateHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                )
            } else {
                surf.clearFrameRate()
            }
        } catch (_: Throwable) {
        }
    }

    private fun drawSingleFrameLocked(snap: com.getime.v1.engine.ChronoSnapshot, shiftX: Float, shiftY: Float) {
        synchronized(surfaceLock) {
            if (!surfaceReady) return
            val surf = holder.surface
            if (surf == null || !surf.isValid) return
            val canvas = try {
                holder.lockHardwareCanvas()
            } catch (_: Throwable) {
                try {
                    holder.lockCanvas()
                } catch (_: Throwable) {
                    null
                }
            } ?: return
            try {
                renderer.draw(canvas, surfaceW, surfaceH, snap, shiftX, shiftY, clearBackground = true)
            } finally {
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val thread = HandlerThread("getime-120hz-render", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)
        renderThread = thread
        renderHandler = handler

        handler.post {
            renderChoreographer = Choreographer.getInstance()
            perfManager.registerRenderThread(Process.myTid())
            synchronized(surfaceLock) {
                surfaceReady = true
            }
            startLoopOnRenderThread()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(surfaceLock) {
            surfaceW = width
            surfaceH = height
        }
        requestRenderFrame()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(surfaceLock) {
            surfaceReady = false
            loopActive = false
            highRateLocked = false
        }
        renderHandler?.post {
            renderChoreographer?.removeFrameCallback(frameCallback)
        }
        renderThread?.quitSafely()
        try {
            renderThread?.join(250L)
        } catch (_: InterruptedException) {
        }
        renderThread = null
        renderHandler = null
        renderChoreographer = null
    }
}
