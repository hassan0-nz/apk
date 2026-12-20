package com.example.lasertag.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp

/**
 * Position: fused-provider GPS fixes -> local ENU metres -> per-axis constant-velocity Kalman filter
 *           (measurement noise = reported accuracy^2). Between fixes the pose is extrapolated.
 *           Optional [applyProximityHint] injects Wi-Fi RTT / BLE-beacon / base-station constraints.
 * Heading : GAME_ROTATION_VECTOR (accel+gyro: smooth, no magnetic spikes, but yaw drifts)
 *           complementary-corrected toward ROTATION_VECTOR (accel+gyro+mag: absolute, but noisy)
 *           + magnetic declination -> TRUE-north heading of the back camera (phone upright, portrait).
 *
 * Reality check for game design: phone GPS is 3-8 m outdoors, worse near buildings. Use this for team
 * awareness, mini-map, and plausibility-checking hit claims ([relativeBearingDeg]); the CAMERA decides hits.
 *
 * Threading: one HandlerThread receives both sensors and location callbacks. Readers call [readPose]
 * from any thread (brief lock, zero allocation).
 */
class PlayerLocationTracker(private val context: Context) : SensorEventListener {

    class Pose {
        @JvmField var eastM = 0.0
        @JvmField var northM = 0.0
        @JvmField var headingDeg = 0f          // 0 = true north, clockwise
        @JvmField var speedMps = 0f
        @JvmField var accuracyM = Float.MAX_VALUE
        @JvmField var hasFix = false
        @JvmField var latDeg = 0.0
        @JvmField var lonDeg = 0.0
    }

    // ---- Kalman axis: state [p, v], covariance [[p00 p01][p10 p11]] ----
    private class Axis {
        var p = 0.0; var v = 0.0
        var p00 = 1e6; var p01 = 0.0; var p10 = 0.0; var p11 = 25.0

        fun init(z: Double, r: Double) { p = z; v = 0.0; p00 = r; p01 = 0.0; p10 = 0.0; p11 = 25.0 }

        fun predict(dt: Double) {
            val dt2 = dt * dt
            p += v * dt
            v *= exp(-dt / VEL_TAU)
            val n00 = p00 + dt * (p01 + p10) + dt2 * p11 + ACCEL_NOISE * dt2 * dt2 / 4.0
            val n01 = p01 + dt * p11 + ACCEL_NOISE * dt2 * dt / 2.0
            val n10 = p10 + dt * p11 + ACCEL_NOISE * dt2 * dt / 2.0
            val n11 = p11 + ACCEL_NOISE * dt2
            p00 = n00; p01 = n01; p10 = n10; p11 = n11
        }

        fun update(z: Double, r: Double) {
            val s = p00 + r
            val k0 = p00 / s
            val k1 = p10 / s
            val innov = z - p
            p += k0 * innov
            v += k1 * innov
            val a00 = (1 - k0) * p00
            val a01 = (1 - k0) * p01
            val a10 = p10 - k1 * p00
            val a11 = p11 - k1 * p01
            p00 = a00; p01 = a01; p10 = a10; p11 = a11
        }
    }

    private val fused = LocationServices.getFusedLocationProviderClient(context)
    private val sensors: SensorManager? = context.getSystemService(SensorManager::class.java)

    private var thread: HandlerThread? = null

    private val lock = Any()
    private val axisE = Axis()
    private val axisN = Axis()
    private var hasOrigin = false
    private var lat0 = 0.0
    private var lon0 = 0.0
    private var cosLat0 = 1.0
    private var lastNs = 0L
    private var speed = 0f
    private var accuracy = Float.MAX_VALUE
    private var declination = 0f

    // ---- heading state (sensor thread) ----
    @Volatile private var headingDeg = 0f
    @Volatile var angularSpeedDegS = 0f
        private set
    private var hasGameSensor = false
    private var gameYaw = 0f
    private var prevYaw = 0f
    private var lastRotNs = 0L
    private var gameYawValid = false
    private var yawOffset = 0f
    private var offsetInit = false

    private val rv = FloatArray(4)
    private val rot = FloatArray(9)
    private val rotRemap = FloatArray(9)
    private val ori = FloatArray(3)

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) onFix(loc)
        }
    }

    val rttSupported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
    val bleSupported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    /** Returns false if location permission is missing (request it first; see ARCHITECTURE.md). */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return false
        if (thread != null) return true

        val t = HandlerThread("geo-sensors", Process.THREAD_PRIORITY_DISPLAY).also { it.start(); thread = it }
        val handler = Handler(t.looper)

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .setWaitForAccurateLocation(false)
            .build()
        try {
            fused.requestLocationUpdates(req, callback, t.looper)
        } catch (_: SecurityException) {
            t.quitSafely()
            thread = null
            return false
        }

        val mgr = sensors
        val game = mgr?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val mag = mgr?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        hasGameSensor = game != null
        if (game != null) mgr.registerListener(this, game, SAMPLE_US, handler)
        if (mag != null) mgr.registerListener(this, mag, SAMPLE_US, handler)
        return true
    }

    fun stop() {
        fused.removeLocationUpdates(callback)
        sensors?.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        synchronized(lock) {
            hasOrigin = false
            accuracy = Float.MAX_VALUE
            lastNs = 0L
            speed = 0f
        }
        offsetInit = false
        gameYawValid = false
        angularSpeedDegS = 0f
        lastRotNs = 0L
    }

    /** Zero-allocation snapshot, extrapolated to [nowNs]. */
    fun readPose(out: Pose, nowNs: Long = SystemClock.elapsedRealtimeNanos()) {
        out.headingDeg = headingDeg
        synchronized(lock) {
            if (!hasOrigin) { out.hasFix = false; return }
            val dt = ((nowNs - lastNs) / 1e9).coerceIn(0.0, 2.0)
            out.eastM = axisE.p + axisE.v * dt
            out.northM = axisN.p + axisN.v * dt
            out.speedMps = speed
            out.accuracyM = accuracy
            out.latDeg = lat0 + out.northM / M_PER_DEG
            out.lonDeg = lon0 + out.eastM / (M_PER_DEG * cosLat0)
            out.hasFix = true
        }
    }

    /**
     * Position constraint from a source better than GPS in a known spot: Wi-Fi RTT range to a known AP
     * (solve to a point first), a BLE beacon at a base ("you are within 3 m of anchor X"), a QR-scanned
     * spawn point, etc. [sigmaM] is 1-sigma error of that estimate.
     */
    fun applyProximityHint(eastM: Double, northM: Double, sigmaM: Double) {
        synchronized(lock) {
            if (!hasOrigin) return
            predictTo(SystemClock.elapsedRealtimeNanos())
            val r = sigmaM * sigmaM
            axisE.update(eastM, r)
            axisN.update(northM, r)
        }
    }

    /** Convert a peer's lat/lon into this tracker's local frame. out[0]=east, out[1]=north. */
    fun toLocal(lat: Double, lon: Double, out: DoubleArray): Boolean {
        synchronized(lock) {
            if (!hasOrigin) return false
            out[0] = (lon - lon0) * M_PER_DEG * cosLat0
            out[1] = (lat - lat0) * M_PER_DEG
            return true
        }
    }

    /**
     * Signed angle (-180..180) from where the camera points to a target at (targetE, targetN).
     * Use it to veto hit claims that are geometrically impossible (target 120 degrees off-axis).
     * Allow +/- (FOV/2 + atan(gpsError / distance)) as slack.
     */
    fun relativeBearingDeg(pose: Pose, targetE: Double, targetN: Double): Float {
        val brg = Math.toDegrees(atan2(targetE - pose.eastM, targetN - pose.northM)).toFloat()
        return wrap180(brg - pose.headingDeg)
    }

    // ------------------------------------------------------------------ location

    private fun onFix(loc: Location) {
        if (loc.accuracy > MAX_ACCURACY_M) return
        val mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock
        else @Suppress("DEPRECATION") loc.isFromMockProvider
        if (mock) return                                   // basic anti-spoof

        synchronized(lock) {
            val r = (loc.accuracy * loc.accuracy).toDouble()
            if (!hasOrigin) {
                lat0 = loc.latitude; lon0 = loc.longitude
                cosLat0 = cos(Math.toRadians(lat0))
                declination = GeomagneticField(
                    loc.latitude.toFloat(), loc.longitude.toFloat(),
                    loc.altitude.toFloat(), System.currentTimeMillis()
                ).declination
                axisE.init(0.0, r); axisN.init(0.0, r)
                lastNs = loc.elapsedRealtimeNanos
                hasOrigin = true
            } else {
                predictTo(loc.elapsedRealtimeNanos)
                axisE.update((loc.longitude - lon0) * M_PER_DEG * cosLat0, r)
                axisN.update((loc.latitude - lat0) * M_PER_DEG, r)
            }
            speed = if (loc.hasSpeed()) loc.speed else speed
            accuracy = loc.accuracy
        }
    }

    private fun predictTo(nowNs: Long) {
        val dt = (nowNs - lastNs) / 1e9
        if (dt > 0.0) {
            axisE.predict(dt); axisN.predict(dt)
            lastNs = nowNs
        }
    }

    // -------------------------------------------------------------------- sensors

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                val newYaw = azimuthDeg(e.values)
                updateAngularSpeed(newYaw, e.timestamp)
                gameYaw = newYaw
                gameYawValid = true
                publishHeading()
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                val magYaw = azimuthDeg(e.values)
                if (!hasGameSensor) {
                    updateAngularSpeed(magYaw, e.timestamp)
                    // fallback: low-pass the compass only (handle wrap-around via the error term)
                    val cur = headingDeg - declination
                    headingDeg = wrap360(cur + 0.15f * wrap180(magYaw - cur) + declination)
                    return
                }
                if (!gameYawValid) return
                if (!offsetInit) {
                    yawOffset = wrap180(magYaw - gameYaw); offsetInit = true
                } else {
                    val gain = if (e.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM) MAG_GAIN else MAG_GAIN_LOW
                    yawOffset += gain * wrap180(magYaw - (gameYaw + yawOffset))
                }
            }
        }
    }

    private fun updateAngularSpeed(newYaw: Float, tNs: Long) {
        if (lastRotNs != 0L && tNs > lastRotNs) {
            val dt = (tNs - lastRotNs) / 1e9f
            if (dt in 0.002f..0.5f) {
                val inst = abs(wrap180(newYaw - prevYaw)) / dt
                angularSpeedDegS = angularSpeedDegS * 0.6f + inst * 0.4f
            }
        }
        prevYaw = newYaw
        lastRotNs = tNs
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun publishHeading() {
        headingDeg = wrap360(gameYaw + yawOffset + declination)
    }

    /** Azimuth of the BACK-CAMERA axis for a phone held upright in portrait. */
    private fun azimuthDeg(values: FloatArray): Float {
        val v = if (values.size > 4) { System.arraycopy(values, 0, rv, 0, 4); rv } else values
        SensorManager.getRotationMatrixFromVector(rot, v)
        SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_X, SensorManager.AXIS_Z, rotRemap)
        SensorManager.getOrientation(rotRemap, ori)
        return Math.toDegrees(ori[0].toDouble()).toFloat()
    }

    private fun wrap360(a: Float): Float { val r = a % 360f; return if (r < 0) r + 360f else r }
    private fun wrap180(a: Float): Float { var r = wrap360(a); if (r > 180f) r -= 360f; return r }

    private companion object {
        const val M_PER_DEG = 111_320.0
        const val MAX_ACCURACY_M = 30f
        const val ACCEL_NOISE = 2.0          // m/s^2 process noise: players start/stop abruptly
        const val VEL_TAU = 4.0              // s, velocity decay so stale velocity can't run away
        const val SAMPLE_US = 20_000         // 50 Hz
        const val MAG_GAIN = 0.02f
        const val MAG_GAIN_LOW = 0.003f
    }
}
