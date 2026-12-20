package com.example.lasertag.camera

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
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
import com.example.lasertag.player.PlayerIdentity
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min

/**
 * Quality tiers chosen once at startup from RAM class (and droppable to LOW on memory pressure).
 * Analysis uses 320x240 on LOW and MEDIUM to match LowLightHitDetector directly (no wasted 4x copy).
 */
enum class QualityTier(
    val previewSize: Size,
    val analysisSize: Size,
    val minFrameIntervalMs: Long,
    val bodyEveryNFrames: Int,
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
 * Owns CameraX. Separate Preview (SurfaceView, zero CPU copies) and Analysis (YUV_420_888, KEEP_ONLY_LATEST).
 * Copies Y + compact U/V chroma planes into reused buffers so player appearance matching and one-shot
 * avatar/opponent photo capture work seamlessly even in PreviewView PERFORMANCE mode.
 */
class GameCameraManager(
    private val context: Context,
    tier: QualityTier = QualityTier.detect(context)
) {
    /** Reused buffers: consume synchronously inside callback, do not keep references. */
    fun interface YuvFrameListener {
        fun onYuvFrame(
            y: ByteArray, u: ByteArray, v: ByteArray,
            width: Int, height: Int, uvW: Int, uvH: Int,
            rotationDegrees: Int, lowLight: Boolean, avgLuma: Int, timestampNs: Long
        )
    }

    /** Result of a one-shot photo + color signature capture (delivered on main thread). */
    fun interface SnapshotCallback {
        fun onSnapshot(avatar: Bitmap?, jpegBytes: ByteArray?, signature: ByteArray?)
    }

    @Volatile var tier: QualityTier = tier
        private set
    @Volatile var useFrontCamera = false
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
    private var ownerRef: LifecycleOwner? = null
    private var previewViewRef: PreviewView? = null
    private var yuvListener: YuvFrameListener? = null
    private var onBoundRef: ((Boolean) -> Unit)? = null
    @Volatile private var released = false

    // --- analysis state (analyzer thread only unless @Volatile) ---
    private var lumaBuf = ByteArray(0)
    private var uBuf = ByteArray(0)
    private var vBuf = ByteArray(0)
    private val snapSigScratch = IntArray(PlayerIdentity.SIG_SIZE)
    private var lastProcessedNs = 0L
    private var modeSinceMs = 0L
    private var lastHeadroomCheckMs = 0L
    @Volatile private var thermalHeadroom = 0f

    // --- pending one-shot photo + signature capture ---
    private class PendingSnap(
        val mirrorX: Boolean,
        val sigBoxX0: Float,
        val sigBoxY0: Float,
        val sigBoxX1: Float,
        val sigBoxY1: Float,
        val callback: SnapshotCallback
    )
    @Volatile private var pendingSnap: PendingSnap? = null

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

    // --- torch (separate user toggle vs pulse so pulsing never turns off a user-enabled torch) ---
    @Volatile private var userTorchOn = false
    @Volatile private var pulsing = false
    @Volatile private var pulseCooldownUntilMs = 0L
    private var lastPulseMs = 0L
    private val torchOffRunnable = Runnable {
        pulsing = false
        applyTorch(userTorchOn)
    }

    val isTorchOn: Boolean get() = userTorchOn || pulsing
    val isPulseCoolingDown: Boolean
        get() = pulsing || SystemClock.elapsedRealtime() < pulseCooldownUntilMs

    @Volatile var verticalFovDeg = 64f
        private set
    @Volatile var horizontalFovDeg = 50f
        private set

    fun start(
        owner: LifecycleOwner,
        previewView: PreviewView,
        frameListener: YuvFrameListener,
        frontCamera: Boolean = false,
        onBound: (hasTorch: Boolean) -> Unit = {}
    ) {
        released = false
        ownerRef = owner
        previewViewRef = previewView
        yuvListener = frameListener
        onBoundRef = onBound
        useFrontCamera = frontCamera
        previewView.implementationMode = PreviewView.ImplementationMode.PERFORMANCE // SurfaceView

        val mainExec = ContextCompat.getMainExecutor(context)
        if (!thermalRegistered && powerManager != null) {
            powerManager.addThermalStatusListener(mainExec, thermalListener)
            thermalRegistered = true
        }
        bindCurrentCamera()
    }

    /** Switch between back camera (combat / scan opponent) and front camera (selfie avatar). */
    fun setFrontCamera(front: Boolean) {
        if (useFrontCamera == front) return
        if (front) setTorch(false)
        useFrontCamera = front
        lastProcessedNs = 0L
        bindCurrentCamera()
    }

    fun flipCamera() = setFrontCamera(!useFrontCamera)

    /**
     * Captures the very next analyzed YUV frame as a square avatar photo + 48-byte clothing color signature.
     * [sigBoxX0..sigBoxY1] defines the upright normalized region for signature sampling (e.g. torso/center).
     */
    fun captureSnapshot(
        mirrorX: Boolean = useFrontCamera,
        sigBoxX0: Float = 0.30f,
        sigBoxY0: Float = 0.25f,
        sigBoxX1: Float = 0.70f,
        sigBoxY1: Float = 0.80f,
        callback: SnapshotCallback
    ) {
        pendingSnap = PendingSnap(mirrorX, sigBoxX0, sigBoxY0, sigBoxX1, sigBoxY1, callback)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCurrentCamera() {
        val owner = ownerRef ?: return
        val previewView = previewViewRef ?: return
        val mainExec = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (released || owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return@addListener
            try {
                val p = future.get().also { provider = it }
                val selectorLens = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

                val preview = Preview.Builder()
                    .setResolutionSelector(selector(tier.previewSize))
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(selector(tier.analysisSize))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)

                Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, 30)
                )

                val analysis = analysisBuilder.build().also {
                    it.setAnalyzer(analysisExecutor, ImageAnalysis.Analyzer { img -> analyze(img) })
                }

                p.unbindAll()
                val cam = p.bindToLifecycle(owner, selectorLens, preview, analysis)
                camera = cam
                readFov(cam)

                cam.cameraInfo.torchState.observe(owner) { state ->
                    val on = state == TorchState.ON
                    if (!pulsing) userTorchOn = on
                    onTorchChanged?.invoke(on)
                }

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

                onBoundRef?.invoke(cam.cameraInfo.hasFlashUnit() && !useFrontCamera)
            } catch (e: Exception) {
                onCameraError?.invoke("Failed to start camera: ${e.message ?: "unknown error"}")
            }
        }, mainExec)
    }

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
        if (useFrontCamera) {
            userTorchOn = false
            pulsing = false
            return
        }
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
        if (useFrontCamera || !cam.cameraInfo.hasFlashUnit()) return
        cam.cameraControl.enableTorch(on)
    }

    fun pulseTorch(durationMs: Long = 70L) {
        if (useFrontCamera || userTorchOn) return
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
            val snap = pendingSnap
            val ts = image.imageInfo.timestamp
            val minGapNs = (tier.minFrameIntervalMs * thermalMultiplier()).toLong() * 1_000_000L
            if (snap == null && lastProcessedNs != 0L && ts >= lastProcessedNs && ts - lastProcessedNs < minGapNs) return
            lastProcessedNs = ts

            val rot = image.imageInfo.rotationDegrees
            val w = image.width
            val h = image.height
            val needY = w * h
            if (lumaBuf.size != needY) lumaBuf = ByteArray(needY)

            // Copy Y plane
            val yPlane = image.planes[0]
            val yb = yPlane.buffer
            val yRow = yPlane.rowStride
            val yPix = yPlane.pixelStride
            if (yPix == 1 && yRow == w) {
                yb.position(0); yb.get(lumaBuf, 0, needY)
            } else if (yPix == 1) {
                for (row in 0 until h) {
                    yb.position(row * yRow); yb.get(lumaBuf, row * w, w)
                }
            } else {
                var dst = 0
                for (row in 0 until h) {
                    val base = row * yRow
                    for (col in 0 until w) lumaBuf[dst++] = yb.get(base + col * yPix)
                }
            }

            // Copy U and V chroma planes (usually half res: 160x120 = 19 KB each)
            val uvW = w / 2
            val uvH = h / 2
            val needUv = uvW * uvH
            if (uBuf.size != needUv) { uBuf = ByteArray(needUv); vBuf = ByteArray(needUv) }
            copyChromaPlane(image.planes[1], uvW, uvH, uBuf)
            copyChromaPlane(image.planes[2], uvW, uvH, vBuf)

            image.close()
            closed = true

            // Handle one-shot photo + color signature capture if requested
            if (snap != null) {
                pendingSnap = null
                val captured = PlayerIdentity.captureAvatarFromYuv(
                    lumaBuf, uBuf, vBuf, w, h, uvW, uvH, rot, snap.mirrorX
                )
                val sig = ByteArray(PlayerIdentity.SIG_SIZE)
                PlayerIdentity.extractSignature(
                    lumaBuf, uBuf, vBuf, w, h, uvW, uvH, rot,
                    snap.sigBoxX0, snap.sigBoxY0, snap.sigBoxX1, snap.sigBoxY1,
                    stepPx = 3, smoothUv = true, outSig = sig, scratchCounts = snapSigScratch
                )
                mainHandler.post {
                    snap.callback.onSnapshot(captured?.first, captured?.second, sig)
                }
            }

            maybeSampleThermalHeadroom()
            val avg = sampleAverage(lumaBuf, w, h)
            updateMode(avg)
            yuvListener?.onYuvFrame(lumaBuf, uBuf, vBuf, w, h, uvW, uvH, rot, lowLight, avg, ts)
        } finally {
            if (!closed) image.close()
        }
    }

    private fun copyChromaPlane(plane: ImageProxy.PlaneProxy, outW: Int, outH: Int, dst: ByteArray) {
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val bufCap = buf.capacity()
        if (pixelStride == 1 && rowStride == outW && bufCap >= outW * outH) {
            buf.position(0)
            buf.get(dst, 0, outW * outH)
            return
        }
        var o = 0
        for (row in 0 until outH) {
            val base = row * rowStride
            for (col in 0 until outW) {
                val idx = base + col * pixelStride
                dst[o++] = if (idx < bufCap) buf.get(idx) else 128.toByte()
            }
        }
    }

    private fun sampleAverage(y: ByteArray, w: Int, h: Int): Int {
        var sum = 0L; var n = 0; var yy = 0
        while (yy < h) {
            val base = yy * w
            var xx = 0
            while (xx < w) { sum += y[base + xx].toInt() and 0xFF; n++; xx += 8 }
            yy += 8
        }
        return if (n == 0) 128 else (sum / n).toInt()
    }

    private fun maybeSampleThermalHeadroom() {
        if (Build.VERSION.SDK_INT < 30 || powerManager == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeadroomCheckMs < 5_000L) return
        lastHeadroomCheckMs = now
        try {
            val hr = powerManager.getThermalHeadroom(10)
            if (!hr.isNaN()) thermalHeadroom = hr
        } catch (_: Exception) { }
    }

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
        const val LOW_ENTER = 48
        const val LOW_EXIT = 68
        const val MODE_DWELL_MS = 600L
        const val MIN_PULSE_GAP_MS = 350L
        const val PULSE_CV_SUPPRESS_TAIL_MS = 180L
    }
}
