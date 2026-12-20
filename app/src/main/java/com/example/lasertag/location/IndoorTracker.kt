package com.example.lasertag.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.example.lasertag.cv.HumanScale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Indoor positioning with NO GPS, NO beacons, NO permissions: pedestrian dead reckoning (PDR).
 *
 *  - Heading : GAME_ROTATION_VECTOR (accelerometer + gyroscope only). The magnetometer is deliberately NOT used:
 *              indoors, steel, wiring and speakers bend it by tens of degrees.
 *  - Steps   : peak detection on accelerometer magnitude (no ACTIVITY_RECOGNITION permission needed).
 *  - Step len: 0.413 x average human height (1.65 m) = ~0.68 m.
 *  - Room frame: everybody gathers at ONE spot facing the SAME direction and taps SYNC. That point becomes
 *              (0,0) and that direction becomes heading 0 on every phone, so all phones share a coordinate
 *              system without any server. East = x (right of heading 0), North = y (along heading 0).
 *  - Error   : grows ~7% of distance walked (+0.5 m). Re-SYNC at the gathering spot whenever it feels off.
 *
 * Output uses PlayerLocationTracker.Pose so the rest of the game doesn't care which tracker is active.
 */
class IndoorTracker(private val context: Context) : SensorEventListener {

    private val sm: SensorManager? = context.getSystemService(SensorManager::class.java)
    private var thread: HandlerThread? = null

    private val lock = Any()
    private var e = 0.0
    private var n = 0.0
    private var walked = 0.0
    private var synced = false
    @Volatile var steps = 0
        private set
    @Volatile var hasRotationSensor = true
        private set
    @Volatile var headingValid = false
        private set
    /** Smoothed camera angular speed (deg/s) derived from rotation vector (zero extra sensor power). */
    @Volatile var angularSpeedDegS = 0f
        private set

    @Volatile private var heading = 0f
    private var yaw = 0f
    private var prevYaw = 0f
    private var lastRotNs = 0L
    private var yawOffset = 0f
    private val stepLenM = 0.413 * HumanScale.AVG_HEIGHT_M

    // step detector state (sensor thread only)
    private var g = 9.81f
    private var s0 = 0f
    private var s1 = 0f
    private var s2 = 0f
    private var valley = 0f
    private var lastStepNs = 0L

    private val rv = FloatArray(4)
    private val rot = FloatArray(9)
    private val rotRemap = FloatArray(9)
    private val ori = FloatArray(3)

    val isSynced: Boolean get() = synchronized(lock) { synced }

    fun start(): Boolean {
        if (thread != null) return true
        val mgr = sm ?: run { hasRotationSensor = false; return false }
        val accel = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        val rotation = mgr.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: mgr.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        hasRotationSensor = rotation != null
        if (rotation == null) return false
        val t = HandlerThread("indoor-pdr", Process.THREAD_PRIORITY_DISPLAY).also { it.start(); thread = it }
        val h = Handler(t.looper)
        mgr.registerListener(this, accel, 20_000, h)
        mgr.registerListener(this, rotation, 20_000, h)
        return true
    }

    fun stop() {
        sm?.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        angularSpeedDegS = 0f
        lastRotNs = 0L
    }

    /** Declare "I am at the gathering point, facing the agreed direction". */
    fun sync() {
        synchronized(lock) {
            e = 0.0; n = 0.0; walked = 0.0; steps = 0
            yawOffset = -yaw
            heading = 0f
            synced = true
        }
    }

    /** Re-align heading 0° without resetting walked position (useful after gyro drift). */
    fun recenterHeading() {
        synchronized(lock) {
            yawOffset = -yaw
            heading = 0f
        }
    }

    fun readPose(out: PlayerLocationTracker.Pose) {
        out.headingDeg = heading
        synchronized(lock) {
            out.eastM = e
            out.northM = n
            out.accuracyM = (0.5 + 0.07 * walked).coerceAtMost(8.0).toFloat()
            out.speedMps = 0f
            out.hasFix = synced
        }
    }

    fun distanceWalkedM(): Double = synchronized(lock) { walked }

    fun relativeBearingDeg(pose: PlayerLocationTracker.Pose, targetE: Double, targetN: Double): Float {
        val brg = Math.toDegrees(atan2(targetE - pose.eastM, targetN - pose.northM)).toFloat()
        var r = (brg - pose.headingDeg) % 360f
        if (r > 180f) r -= 360f else if (r < -180f) r += 360f
        return r
    }

    // ---------------------------------------------------------------- sensors

    override fun onSensorChanged(ev: SensorEvent) {
        if (ev.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            onAccel(ev)
        } else {
            val newYaw = azimuthDeg(ev.values)
            val t = ev.timestamp
            if (lastRotNs != 0L && t > lastRotNs) {
                val dt = (t - lastRotNs) / 1e9f
                if (dt in 0.002f..0.5f) {
                    var dy = (newYaw - prevYaw) % 360f
                    if (dy > 180f) dy -= 360f else if (dy < -180f) dy += 360f
                    val inst = abs(dy) / dt
                    angularSpeedDegS = angularSpeedDegS * 0.6f + inst * 0.4f
                }
            }
            prevYaw = newYaw
            lastRotNs = t
            synchronized(lock) {
                yaw = newYaw
                var h = (yaw + yawOffset) % 360f
                if (h < 0f) h += 360f
                heading = h
            }
            headingValid = true
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onAccel(ev: SensorEvent) {
        val x = ev.values[0]; val y = ev.values[1]; val z = ev.values[2]
        val mag = sqrt(x * x + y * y + z * z)
        // Reject sharp taps/impacts (firing recoil taps, bumping walls) from biasing gravity baseline
        if (mag > 22f) return
        g += 0.02f * (mag - g)                     // slow baseline = gravity
        val dyn = mag - g
        s2 = s1; s1 = s0
        s0 = 0.5f * s0 + 0.5f * dyn
        if (s0 < valley) valley = s0
        val t = ev.timestamp
        val peakToValley = s1 - valley
        // Local peak above threshold with real valley-to-peak swing, not during a fast aiming flick
        if (s1 > STEP_THRESH && s1 < MAX_STEP_PEAK && peakToValley > MIN_VALLEY_TO_PEAK &&
            s1 >= s2 && s1 > s0 && angularSpeedDegS < MAX_STEP_TURN_DEG_S && t - lastStepNs > MIN_STEP_NS
        ) {
            lastStepNs = t
            valley = 0f
            onStep()
        } else if (t - lastStepNs > 900_000_000L && valley < -2f) {
            valley = 0f
        }
    }

    private fun onStep() {
        synchronized(lock) {
            if (!synced) return
            val h = Math.toRadians(heading.toDouble())
            e += stepLenM * sin(h)
            n += stepLenM * cos(h)
            walked += stepLenM
            steps++
        }
    }

    private fun azimuthDeg(values: FloatArray): Float {
        val v = if (values.size > 4) { System.arraycopy(values, 0, rv, 0, 4); rv } else values
        SensorManager.getRotationMatrixFromVector(rot, v)
        SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_X, SensorManager.AXIS_Z, rotRemap)
        SensorManager.getOrientation(rotRemap, ori)
        return Math.toDegrees(ori[0].toDouble()).toFloat()
    }

    private companion object {
        const val STEP_THRESH = 1.15f            // m/s^2 above gravity baseline; ignores aiming wobble
        const val MAX_STEP_PEAK = 10.5f          // m/s^2 cap; rejects sharp phone taps/bumps
        const val MIN_VALLEY_TO_PEAK = 1.45f     // requires genuine stride bounce
        const val MAX_STEP_TURN_DEG_S = 140f     // suppress steps during rapid aiming flicks
        const val MIN_STEP_NS = 320_000_000L     // at most ~3.1 steps/s
    }
}
