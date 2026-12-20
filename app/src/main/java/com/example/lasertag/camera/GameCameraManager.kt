package com.example.lasertag.camera

import android.app.ActivityManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min

/**
 * Quality tiers chosen once at startup from RAM class (and droppable to LOW on memory pressure).
 * (A "4 GB" phone reports ~3.7 GB totalMem, "6 GB" ~5.6, "8 GB" ~7.4.)
 *
 * Analysis uses 320x240 on LOW and MEDIUM to match LowLightHitDetector directly (no wasted 4x buffer copy).
 */
enum class QualityTier(
    val previewSize: Size,
    val analysisSize: Size,
    val minFrameIntervalMs: Long,   // CV analysis cadence
    val bodyEveryNFrames: Int,      // run pose model every N analysed frames
    val maxParticles: Int
) {
    LOW(Size(960, 720), Size(320, 240), 66L, 3, 32),      // ~15 Hz, Helio G85 4 GB
    MEDIUM(Size(1280, 960), Size(320, 240), 50L, 2, 64),  // ~20 Hz, 6 GB
    HIGH(Size(1280, 960), Size(640, 480), 33L, 2, 128);   // ~30 Hz, Helio G200 8 GB

    companion object {
        fun detect(context: Context): QualityTier {
            val am = context.getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val gb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
            return when {
                am.isLowRamDevice || gb < 4.5 -> LOW
                gb < 7.0 -> MEDIUM
                else -> HIGH
            }
        }
    }
}

/**
 * Owns CameraX. Preview and analysis are separate streams:
 *  - Preview: higher-res, goes straight to a SurfaceView (PreviewView PERFORMANCE mode), zero CPU copies.
 *  - Analysis: low-res YUV_420_888, STRATEGY_KEEP_ONLY_LATEST (stale frames are dropped, never queued),
 *    only the Y plane is copied (into one reused buffer) and the ImageProxy is closed immediately.
 *
 * The analyzer thread IS the CV thread: the listener runs there, so never touch UI from it.
 */
class GameCameraManager(
    private val context: Context,
    tier: QualityTier = QualityTier.detect(context)
) {
    /** [luma] is reused every frame: consume it synchronously, do not keep a reference. */
    fun interface LumaFrameListener {
        fun onLumaFrame(
            luma: ByteArray, width: Int, height: Int, rotationDegrees: Int,
            lowLight: Boolean, avgLuma: Int, timestampNs: Long
        )
    }

    @Volatile var tier: QualityTier = tier
        private set

    var onTorchChanged: ((Boolean) -> Unit)? = null
    var onCameraError: ((String) -> Unit)? = null
    var onThermalChange: ((Int) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = context.getSystemService(PowerManager::class.java)

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            r.run()
        }, "cv-analyzer")
    }

    private var camera: Camera? = null
    private var provider: ProcessCameraProvider? = null
    private var listener: LumaFrameListener? = null
    @Volatile private var released = false

    // --- analysis state (analyzer thread only unless @Volatile) ---
    private var lumaBuf = ByteArray(0)
    private var lastProcessedNs = 0L
    private var modeSinceMs = 0L
    private var lastHeadroomCheckMs = 0L
    @Volatile private var thermalHeadroom = 0f

    @Volatile var lowLight = false
        private set
    @Volatile var avgLuma = 128
        private set

    // --- thermal ---
    @Volatile private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private var thermalRegistered = false
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatus = status
        onThermalChange?.invoke(status)
    }

    // --- torch (separate user toggle vs brief pulse so pulsing never turns off a user-enabled torch) ---
    @Volatile private var userTorchOn = false
    @Volatile private var pulsing = false
    @Volatile private var pulseCooldownUntilMs = 0L
    private var lastPulseMs = 0L
    private val torchOffRunnable = Runnable {
        pulsing = false
        applyTorch(userTorchOn)
    }

    val isTorchOn: Boolean get() = userTorchOn || pulsing

    /** True while a muzzle-flash pulse is active or right after it ends (suppresses flash spikes in CV). */
    val isPulseCoolingDown: Boolean
        get() = pulsing || SystemClock.elapsedRealtime() < pulseCooldownUntilMs

    /** Field of view of the UPRIGHT (portrait) image: vertical = sensor long side. Approximate (assumes no crop). */
    @Volatile var verticalFovDeg = 64f
        private set
    @Volatile var horizontalFovDeg = 50f
        private set

    @OptIn(ExperimentalCamera2Interop::class)
    fun start(
        owner: LifecycleOwner,
        previewView: PreviewView,
        frameListener: LumaFrameListener,
        onBound: (hasTorch: Boolean) -> Unit = {}
    ) {
        released = false
        listener = frameListener
        previewView.implementationMode = PreviewView.ImplementationMode.PERFORMANCE // SurfaceView

        val mainExec = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (released || owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return@addListener
            try {
                val p = future.get().also { provider = it }

                val preview = Preview.Builder()
                    .setResolutionSelector(selector(tier.previewSize))
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(selector(tier.analysisSize))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)

                // Let AE drop to 15 fps in the dark (longer exposure = more signal) instead of pinning 30.
                Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, 30)
                )

                val analysis = analysisBuilder.build().also {
                    it.setAnalyzer(analysisExecutor, ImageAnalysis.Analyzer { img -> analyze(img) })
                }

                p.unbindAll()
                val cam = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                camera = cam
                readFov(cam)

                // Observe actual hardware torch state for UI button sync
                cam.cameraInfo.torchState.observe(owner) { state ->
                    val on = state == TorchState.ON
                    if (!pulsing) userTorchOn = on
                    onTorchChanged?.invoke(on)
                }

                // Handle API 36 privacy toggle / external revocation cleanly
                cam.cameraInfo.cameraState.observe(owner) { state ->
                    val err = state.error ?: return@observe
                    val msg = when (err.code) {
                        CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE -> "Camera is in use by another app."
                        CameraState.ERROR_CAMERA_DISABLED -> "Camera access blocked by privacy/policy setting."
                        CameraState.ERROR_CAMERA_FATAL_ERROR -> "Camera hardware error. Restart app."
                        else -> "Camera error (${err.code})."
                    }
                    onCameraError?.invoke(msg)
                }

                onBound(cam.cameraInfo.hasFlashUnit())
            } catch (e: Exception) {
                onCameraError?.invoke("Failed to start camera: ${e.message ?: "unknown error"}")
            }
        }, mainExec)

        if (!thermalRegistered && powerManager != null) {
            powerManager.addThermalStatusListener(mainExec, thermalListener) // API 29
            thermalRegistered = true
        }
    }

    /** Runtime downgrade (e.g. from Activity.onTrimMemory on 4 GB devices). */
    fun dropToLowQuality() {
        tier = QualityTier.LOW
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readFov(cam: Camera) {
        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sz = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (f != null && sz != null && f > 0f) {
                val longSide = max(sz.width, sz.height)
                val shortSide = min(sz.width, sz.height)
                verticalFovDeg = Math.toDegrees(2.0 * atan(longSide / (2.0 * f))).toFloat()
                horizontalFovDeg = Math.toDegrees(2.0 * atan(shortSide / (2.0 * f))).toFloat()
            }
        } catch (_: Exception) { /* keep defaults */ }
    }

    fun stop() {
        cancelTorchPulse()
        if (thermalRegistered && powerManager != null) {
            try { powerManager.removeThermalStatusListener(thermalListener) } catch (_: Exception) { }
            thermalRegistered = false
        }
        provider?.unbindAll()
        camera = null
    }

    fun release() {
        released = true
        stop()
        analysisExecutor.shutdown()
    }

    // ------------------------------------------------------------------ torch

    fun setTorch(on: Boolean) {
        userTorchOn = on
        pulsing = false
        mainHandler.removeCallbacks(torchOffRunnable)
        applyTorch(on)
    }

    fun toggleTorch() = setTorch(!userTorchOn)

    fun cancelTorchPulse() {
        mainHandler.removeCallbacks(torchOffRunnable)
        if (pulsing) {
            pulsing = false
            applyTorch(userTorchOn)
        }
    }

    private fun applyTorch(on: Boolean) {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        cam.cameraControl.enableTorch(on)
    }

    /**
     * Muzzle-flash / target-illumination pulse for dark indoor play.
     *  - Skips if user already turned continuous torch ON.
     *  - Rate-limited and disabled under thermal stress (LED is a top heat source on G85).
     *  - Restores previous torch state cleanly when done.
     */
    fun pulseTorch(durationMs: Long = 70L) {
        if (userTorchOn) return
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return
        if (thermalHeadroom >= 0.92f) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPulseMs < MIN_PULSE_GAP_MS) return
        lastPulseMs = now
        val clamped = durationMs.coerceIn(35L, 90L)
        pulsing = true
        pulseCooldownUntilMs = now + clamped + PULSE_CV_SUPPRESS_TAIL_MS
        mainHandler.removeCallbacks(torchOffRunnable)
        applyTorch(true)
        mainHandler.postDelayed(torchOffRunnable, clamped)
    }

    // --------------------------------------------------------------- analysis

    private fun analyze(image: ImageProxy) {
        var closed = false
        try {
            val ts = image.imageInfo.timestamp
            val minGapNs = (tier.minFrameIntervalMs * thermalMultiplier()).toLong() * 1_000_000L
            if (lastProcessedNs != 0L && ts >= lastProcessedNs && ts - lastProcessedNs < minGapNs) return
            lastProcessedNs = ts

            val rot = image.imageInfo.rotationDegrees
            val w = image.width
            val h = image.height
            val need = w * h
            if (lumaBuf.size != need) lumaBuf = ByteArray(need)   // once per session

            val plane = image.planes[0]                           // Y plane
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            if (pixelStride == 1 && rowStride == w) {
                buf.position(0)
                buf.get(lumaBuf, 0, need)
            } else if (pixelStride == 1) {
                for (row in 0 until h) {
                    buf.position(row * rowStride)
                    buf.get(lumaBuf, row * w, w)
                }
            } else {
                // Rare OEM fallback when Y pixelStride != 1
                var dst = 0
                for (row in 0 until h) {
                    val base = row * rowStride
                    for (col in 0 until w) {
                        lumaBuf[dst++] = buf.get(base + col * pixelStride)
                    }
                }
            }
            image.close()
            closed = true      // hand the buffer back to the camera HAL ASAP

            maybeSampleThermalHeadroom()
            val avg = sampleAverage(lumaBuf, w, h)
            updateMode(avg)
            listener?.onLumaFrame(lumaBuf, w, h, rot, lowLight, avg, ts)
        } finally {
            if (!closed) image.close()
        }
    }

    /** Samples every 8th pixel in both axes (~1.2k samples at 320x240, ~4.8k at 640x480). */
    private fun sampleAverage(y: ByteArray, w: Int, h: Int): Int {
        var sum = 0L
        var n = 0
        var yy = 0
        while (yy < h) {
            val base = yy * w
            var xx = 0
            while (xx < w) {
                sum += y[base + xx].toInt() and 0xFF
                n++
                xx += 8
            }
            yy += 8
        }
        return if (n == 0) 128 else (sum / n).toInt()
    }

    /** Poll API 30+ thermal headroom at most once every 5s to throttle smoothly before throttling hits. */
    private fun maybeSampleThermalHeadroom() {
        if (Build.VERSION.SDK_INT < 30 || powerManager == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeadroomCheckMs < 5_000L) return
        lastHeadroomCheckMs = now
        try {
            val hr = powerManager.getThermalHeadroom(10)
            if (!hr.isNaN()) thermalHeadroom = hr
        } catch (_: Exception) { /* vendor HAL quirk: rely on thermalStatus */ }
    }

    /** Hysteresis + dwell time so the pipeline doesn't flap between modes (torch pulses, passing lights). */
    private fun updateMode(avg: Int) {
        avgLuma = avg
        val now = SystemClock.elapsedRealtime()
        if (now - modeSinceMs < MODE_DWELL_MS) return
        if (!lowLight && avg < LOW_ENTER) setLowLight(true, now)
        else if (lowLight && avg > LOW_EXIT) setLowLight(false, now)
    }

    private fun setLowLight(dark: Boolean, now: Long) {
        lowLight = dark
        modeSinceMs = now
        mainHandler.post {
            val cam = camera ?: return@post
            val es = cam.cameraInfo.exposureState
            val range = es.exposureCompensationRange
            if (range.upper > 0) {
                // Cap boost to ~+2 EV so MediaTek ISPs brighten dark rooms without clipping walls to white
                val step = es.exposureCompensationStep.toFloat()
                val targetBoost = if (step > 0f) min(range.upper, max(1, (2.0f / step).toInt())) else range.upper
                cam.cameraControl.setExposureCompensationIndex(if (dark) targetBoost else 0)
            }
        }
    }

    private fun thermalMultiplier(): Double = when {
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> 2.5
        thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> 1.5
        thermalHeadroom >= 0.90f -> 1.35
        else -> 1.0
    }

    private fun selector(size: Size) = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
        )
        .build()

    private companion object {
        const val LOW_ENTER = 48          // avg Y (0..255) below which we enter indoor dark mode
        const val LOW_EXIT = 68           // must rise above this to exit it (hysteresis)
        const val MODE_DWELL_MS = 600L
        const val MIN_PULSE_GAP_MS = 350L
        const val PULSE_CV_SUPPRESS_TAIL_MS = 180L
    }
}
