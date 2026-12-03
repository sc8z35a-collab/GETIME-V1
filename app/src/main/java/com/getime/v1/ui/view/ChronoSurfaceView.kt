package com.getime.v1.ui.view

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.getime.v1.GetimeApp
import com.getime.v1.engine.ChronoRenderSnapshot
import com.getime.v1.hardware.DisplayGuard
import com.getime.v1.hardware.PerformanceManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated-thread 120Hz hardware-accelerated SurfaceView renderer.
 * Fixes HW-48..60:
 * - Per-surface generation counter prevents stale surfaceCreated lambdas from marking a destroyed Surface ready
 * - Synchronized teardown stops rendering strictly before surfaceDestroyed() returns and unregisters render TID
 * - renderingPaused + resumeRendering() prevents surfaceChanged() from restarting 120Hz loop while stopped
 * - Seamless Surface.setFrameRate(hz, FRAME_RATE_COMPATIBILITY_DEFAULT, CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
 *   guarded under surfaceLock with Float Hz tracking + PerformanceManager idle preference release
 * - Uses canvas.width/canvas.height and waits until surfaceW/H > 0; never corrupts BufferQueue with lockCanvas() fallback
 * - CLOCK_MONOTONIC ADPF WorkDuration reporting (excluding blocking buffer post where possible)
 * - Zero-allocation ChronoRenderSnapshot via engine.tickInto()
 * - 480Hz requestUnbufferedDispatch(SOURCE_TOUCHSCREEN) on attached window
 */
class ChronoSurfaceView(
    context: Context,
    private val app: GetimeApp,
    private val displayGuard: DisplayGuard,
    private val perfManager: PerformanceManager
) : SurfaceView(context), SurfaceHolder.Callback {

    val renderer = ChronoDialRenderer(resources.displayMetrics.density, app.fontManager)

    private val surfaceLock = Any()
    private val lifecycleLock = Any()
    private val surfaceGeneration = AtomicLong(0L)

    @Volatile private var renderThread: HandlerThread? = null
    @Volatile private var renderHandler: Handler? = null
    @Volatile private var renderChoreographer: Choreographer? = null
    @Volatile private var registeredRenderTid: Int = -1

    @Volatile private var surfaceReady = false
    @Volatile private var renderingPaused = false
    @Volatile private var surfaceW = 0
    @Volatile private var surfaceH = 0
    @Volatile private var loopActive = false
    @Volatile private var lockedFrameRateHz = -1f

    private val renderSnapshot = ChronoRenderSnapshot()

    private var lastFrameNanos = 0L
    private var fpsWindowStartNanos = 0L
    private var fpsFrameCount = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!surfaceReady || !loopActive || renderingPaused) return

            val cpuStartMono = SystemClock.uptimeNanos()
            val hz = perfManager.activeRefreshRateHz.coerceIn(30f, 240f)
            val dt = if (lastFrameNanos == 0L) 1f / hz
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameTimeNanos

            // HW-57: Accurate FPS window without +2 FPS off-by-one on first frame
            if (fpsWindowStartNanos == 0L) {
                fpsWindowStartNanos = frameTimeNanos
                fpsFrameCount = 0
            } else {
                fpsFrameCount++
                val windowNs = frameTimeNanos - fpsWindowStartNanos
                if (windowNs >= 500_000_000L) {
                    renderer.measuredFps = (fpsFrameCount * 1_000_000_000.0 / windowNs.toDouble()).toFloat()
                    fpsWindowStartNanos = frameTimeNanos
                    fpsFrameCount = 0
                }
            }

            val settings = app.settingsStore.current
            renderer.settings = settings
            renderer.displayRefreshHz = hz

            // HW-59: Zero-allocation render-thread tick
            app.engine.tickInto(SystemClock.elapsedRealtimeNanos(), renderSnapshot)
            displayGuard.refreshPixelShift(settings, renderSnapshot.state)
            val needsMore = renderer.stepAnimations(renderSnapshot, dt)
            val keepRunning = needsMore ||
                renderSnapshot.state == RunState.RUNNING ||
                renderSnapshot.state == RunState.PRESTART

            // HW-58: Zero FPS readout BEFORE drawing final idle frame so Perf HUD never freezes at "120 FPS"
            if (!keepRunning) {
                renderer.measuredFps = 0f
            }

            val drawCpuNanos = drawSingleFrameLocked(renderSnapshot, displayGuard.shiftX, displayGuard.shiftY)
            val totalWorkNanos = (SystemClock.uptimeNanos() - cpuStartMono).coerceAtLeast(1L)
            val cpuWorkNanos = if (drawCpuNanos > 0L) drawCpuNanos else totalWorkNanos

            renderer.measuredRenderMicros = cpuWorkNanos / 1_000L
            // HW-56: Report CLOCK_MONOTONIC timestamps (frameTimeNanos + cpuWorkNanos)
            perfManager.reportFrameWorkDuration(frameTimeNanos, cpuWorkNanos, totalWorkNanos)

            if (keepRunning && surfaceReady && loopActive && !renderingPaused) {
                updateSurfaceFrameRateLockedSafe(highRate = true)
                renderChoreographer?.postFrameCallback(this)
            } else {
                loopActive = false
                lastFrameNanos = 0L
                fpsWindowStartNanos = 0L
                fpsFrameCount = 0
                updateSurfaceFrameRateLockedSafe(highRate = false)
            }
        }
    }

    init {
        holder.addCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer.updateDensity(resources.displayMetrics.density)
        // HW-60: Enable raw 480Hz touch dispatch on SurfaceView for FULLSCREEN_TAP & swipe gestures
        try {
            requestUnbufferedDispatch(InputDevice.SOURCE_TOUCHSCREEN)
        } catch (_: Exception) {
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        renderer.updateDensity(resources.displayMetrics.density)
        requestRenderFrame()
    }

    fun applySettings(newSettings: AppSettings) {
        renderer.settings = newSettings
        requestRenderFrame()
    }

    fun triggerChronoPulse(isMilestone: Boolean = false) {
        renderHandler?.post {
            renderer.triggerChronoPulse(isMilestone)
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
        if (renderingPaused) return
        renderHandler?.post {
            startLoopOnRenderThread()
        }
    }

    fun resumeRendering() {
        renderingPaused = false
        requestRenderFrame()
    }

    fun pauseRendering() {
        renderingPaused = true
        renderHandler?.post {
            loopActive = false
            lastFrameNanos = 0L
            fpsWindowStartNanos = 0L
            fpsFrameCount = 0
            renderChoreographer?.removeFrameCallback(frameCallback)
            updateSurfaceFrameRateLockedSafe(highRate = false)
        }
    }

    private fun startLoopOnRenderThread() {
        if (!surfaceReady || renderingPaused || surfaceW <= 0 || surfaceH <= 0) return
        if (!loopActive) {
            loopActive = true
            lastFrameNanos = 0L
            renderChoreographer?.postFrameCallback(frameCallback)
        }
    }

    private fun updateSurfaceFrameRateLockedSafe(highRate: Boolean) {
        val targetHz = if (highRate) perfManager.maxSupportedRefreshRateHz.coerceIn(60f, 240f) else 0f
        if (targetHz == lockedFrameRateHz) return
        synchronized(surfaceLock) {
            if (!surfaceReady) return
            val surf = holder.surface ?: return
            if (!surf.isValid) return
            try {
                if (highRate) {
                    // HW-53: Seamless frame rate hint prevents black-screen display mode flashes
                    surf.setFrameRate(
                        targetHz,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                    )
                } else {
                    surf.clearFrameRate()
                }
                lockedFrameRateHz = targetHz
                perfManager.setHighRefreshRatePreferred(highRate)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Draws a single hardware-accelerated frame and returns CPU draw-recording duration in nanoseconds.
     */
    private fun drawSingleFrameLocked(snap: ChronoRenderSnapshot, shiftX: Float, shiftY: Float): Long {
        synchronized(surfaceLock) {
            if (!surfaceReady || surfaceW <= 0 || surfaceH <= 0) return 0L
            val surf = holder.surface
            if (surf == null || !surf.isValid) return 0L
            // HW-55: Never fall back to software lockCanvas() after hardware EGL producer is active
            val canvas = try {
                holder.lockHardwareCanvas()
            } catch (_: Exception) {
                null
            } ?: return 0L

            val drawStartMono = SystemClock.uptimeNanos()
            val drawCpuNanos: Long
            try {
                // HW-54: Always use exact locked canvas dimensions
                renderer.draw(canvas, canvas.width, canvas.height, snap, shiftX, shiftY, clearBackground = true)
            } finally {
                drawCpuNanos = (SystemClock.uptimeNanos() - drawStartMono).coerceAtLeast(1L)
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
            return drawCpuNanos
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val gen = surfaceGeneration.incrementAndGet()
        val thread = HandlerThread("getime-120hz-render", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)

        synchronized(lifecycleLock) {
            renderThread = thread
            renderHandler = handler
        }

        handler.post {
            // HW-48: Ignore stale init if surfaceDestroyed() already incremented generation
            if (surfaceGeneration.get() != gen) return@post
            val tid = Process.myTid()
            registeredRenderTid = tid
            renderChoreographer = Choreographer.getInstance()
            perfManager.registerRenderThread(tid)
            synchronized(surfaceLock) {
                if (surfaceGeneration.get() != gen) return@post
                surfaceReady = true
                lockedFrameRateHz = -1f
            }
            if (!renderingPaused && surfaceW > 0 && surfaceH > 0) {
                startLoopOnRenderThread()
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(surfaceLock) {
            surfaceW = width
            surfaceH = height
        }
        // HW-51: Do not wake 120Hz render loop while Activity is stopped/paused
        if (!renderingPaused && width > 0 && height > 0) {
            requestRenderFrame()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceGeneration.incrementAndGet()
        val threadToJoin: HandlerThread?
        val handlerToStop: Handler?
        val tidToUnregister: Int

        // HW-49: Acquire surfaceLock so any in-flight drawSingleFrameLocked completes BEFORE returning
        synchronized(surfaceLock) {
            surfaceReady = false
            loopActive = false
            lockedFrameRateHz = -1f
            surfaceW = 0
            surfaceH = 0
        }

        synchronized(lifecycleLock) {
            threadToJoin = renderThread
            handlerToStop = renderHandler
            tidToUnregister = registeredRenderTid
            renderThread = null
            renderHandler = null
            registeredRenderTid = -1
        }

        if (tidToUnregister > 0) {
            perfManager.unregisterRenderThread(tidToUnregister)
        }
        perfManager.setHighRefreshRatePreferred(false)

        handlerToStop?.post {
            renderChoreographer?.removeFrameCallback(frameCallback)
            renderChoreographer = null
        }
        threadToJoin?.quitSafely()
        try {
            threadToJoin?.join(1_500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
