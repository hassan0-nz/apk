package com.example.lasertag

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.lasertag.camera.GameCameraManager
import com.example.lasertag.camera.QualityTier
import com.example.lasertag.cv.HitResult
import com.example.lasertag.cv.HumanScale
import com.example.lasertag.cv.LowLightHitDetector
import com.example.lasertag.hud.GameHudOverlay
import com.example.lasertag.location.IndoorTracker
import com.example.lasertag.location.PlayerLocationTracker
import com.example.lasertag.net.MatchNetwork
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/**
 * Multiplayer laser tag, INDOOR (default, no GPS: step counting + gyro in a shared room frame) or OUTDOOR (GPS).
 *
 * Indoor setup: all players stand together at one spot, facing the same direction, and tap SYNC.
 * Then FIND to connect (Wi-Fi/BLE via Nearby), then START.
 *
 * Hit protocol: shooter claims -> victim re-checks geometry -> victim confirms -> shooter sees the hit marker.
 * Target choice combines camera cone + shared positions + average-human size (distance from body size).
 */
class MatchActivity : ComponentActivity(), MatchNetwork.Listener {

    private class Peer(val id: String, val name: String) {
        var heading = 0f; var acc = 999f; var health = 100
        var hasPos = false
        var e = 0.0; var n = 0.0
        var lastClaimMs = 0L
    }

    private lateinit var previewView: PreviewView
    private lateinit var hud: GameHudOverlay
    private lateinit var status: TextView
    private lateinit var lobby: TextView
    private lateinit var modeBtn: Button
    private lateinit var findBtn: Button
    private lateinit var syncBtn: Button
    private lateinit var startBtn: Button
    private lateinit var fireBtn: Button
    private lateinit var torchBtn: Button

    private lateinit var cam: GameCameraManager
    private lateinit var geo: PlayerLocationTracker
    private lateinit var room: IndoorTracker
    private lateinit var net: MatchNetwork
    private val detector = LowLightHitDetector(
        bodyDetector = null,   // plug a pose model in for normal-light body hits
        cfg = LowLightHitDetector.Config(
            blobsInLight = true,
            motionInDark = true,
            minBrightAbs = 215,
            minBrightDark = 140
        )
    )
    private val hit = HitResult()
    private val pose = PlayerLocationTracker.Pose()
    private val tmp = DoubleArray(2)
    private val main = Handler(Looper.getMainLooper())
    private val peers = LinkedHashMap<String, Peer>()
    private val lobbySb = StringBuilder(64)
    private val statusSb = StringBuilder(128)
    private var lastLobbyText = ""
    private var lastStatusText = ""

    @Volatile private var indoor = true
    private var cameraStarted = false
    private var canMultiplayer = false
    private var netStarted = false
    private var matchActive = false
    private var multiplayer = false
    private var health = 100
    private var enemyHealth = 100
    private var shots = 0
    private var hits = 0
    private var damageDealt = 0
    private var claimSeq = 0
    private var matchStartMs = 0L
    private var lastFireMs = 0L
    private var lastBackMs = 0L
    private var note = ""

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val camOk = granted(Manifest.permission.CAMERA)
        canMultiplayer = camOk && nearbyPerms().all { granted(it) }
        if (camOk) startCamera() else status.text = "Camera permission is required to play."
        if (!canMultiplayer) note = "Multiplayer needs Nearby/Bluetooth + Location permission."
        startTrackers()
    }

    private val botTick = object : Runnable {
        override fun run() {
            if (!matchActive || multiplayer) return
            damageMe(8)
            if (matchActive) main.postDelayed(this, 2500L)
        }
    }

    private val netTick = object : Runnable {      // 4 Hz
        override fun run() {
            readPose()
            if (netStarted) sendMyPose(if (matchActive) health else 100)
            detector.humanBoxHint = computeHint()
            refreshTexts()
            main.postDelayed(this, 250L)
        }
    }

    // Lightweight 15 Hz reticle/low-light sync (reads only @Volatile primitives, zero allocation)
    private val hudTick = object : Runnable {
        override fun run() {
            hud.setLowLightMode(cam.lowLight)
            hud.setTargetLock(detector.targetLocked, detector.lockStrength, detector.lockKind)
            main.postDelayed(this, 66L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        cam = GameCameraManager(this)
        geo = PlayerLocationTracker(this)
        room = IndoorTracker(this)
        net = MatchNetwork(this, this)

        previewView = PreviewView(this)
        hud = GameHudOverlay(this).apply { shakeTarget = previewView; particleLimit = cam.tier.maxParticles }
        hud.onRematch = { startMatch() }

        status = TextView(this).apply { setTextColor(-1); textSize = 12f; setShadowLayer(4f, 0f, 1f, -0x1000000) }
        lobby = TextView(this).apply { setTextColor(-1); textSize = 12f; setShadowLayer(4f, 0f, 1f, -0x1000000) }
        fun btn(t: String, click: () -> Unit) = Button(this).apply { text = t; textSize = 11f; setOnClickListener { click() } }
        modeBtn = btn("INDOOR") { toggleMode() }
        findBtn = btn("FIND") { findPlayers() }
        syncBtn = btn("SYNC") { syncRoom() }
        startBtn = btn("START") { onStartPressed() }
        torchBtn = btn("TORCH") { cam.toggleTorch() }
        fireBtn = btn("FIRE") { fire() }
        syncBtn.setOnLongClickListener {
            if (indoor) {
                room.recenterHeading()
                note = "Heading recentered to 0° (position preserved)."
                Toast.makeText(this, "Heading recentered", Toast.LENGTH_SHORT).show()
            }
            true
        }

        cam.onTorchChanged = { on ->
            torchBtn.text = if (on) "TORCH ON" else "TORCH"
            torchBtn.setTextColor(if (on) Color.YELLOW else Color.WHITE)
        }
        cam.onCameraError = { msg ->
            note = msg
            status.text = msg
        }
        cam.onThermalChange = { level ->
            if (level >= PowerManager.THERMAL_STATUS_SEVERE) {
                hud.particleLimit = 16
                note = "Device warm: reducing effects to stay smooth."
            } else if (level >= PowerManager.THERMAL_STATUS_MODERATE) {
                hud.particleLimit = QualityTier.LOW.maxParticles
            } else {
                hud.particleLimit = cam.tier.maxParticles
            }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(lobby); addView(status)
            addView(LinearLayout(context).apply { gravity = Gravity.CENTER; addView(modeBtn); addView(findBtn); addView(syncBtn); addView(startBtn) })
            addView(LinearLayout(context).apply { gravity = Gravity.CENTER; addView(torchBtn); addView(fireBtn) })
        }
        setContentView(FrameLayout(this).apply {
            addView(previewView, FrameLayout.LayoutParams(-1, -1))
            addView(hud, FrameLayout.LayoutParams(-1, -1))
            addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })

        val pad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left + pad, pad, b.right + pad, b.bottom + pad)
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackMs < 2000) finish()
                else { lastBackMs = now; Toast.makeText(this@MatchActivity, "Back again to exit", Toast.LENGTH_SHORT).show() }
            }
        })

        askPerms.launch((listOf(
            Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
        ) + nearbyPerms()).distinct().toTypedArray())
    }

    private fun nearbyPerms(): List<String> {
        val l = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT >= 31) {
            l += Manifest.permission.BLUETOOTH_ADVERTISE
            l += Manifest.permission.BLUETOOTH_CONNECT
            l += Manifest.permission.BLUETOOTH_SCAN
        }
        l += Manifest.permission.ACCESS_FINE_LOCATION
        return l
    }

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        cam.start(this, previewView, GameCameraManager.LumaFrameListener { luma, w, h, rot, dark, _, _ ->
            val gyroRate = if (indoor) room.angularSpeedDegS else geo.angularSpeedDegS
            detector.process(luma, w, h, rot, dark, gyroRate, cam.isPulseCoolingDown) // cv-analyzer thread
        }) { hasTorch -> torchBtn.visibility = if (hasTorch) View.VISIBLE else View.GONE }
    }

    // ----------------------------------------------------------------------------- positioning mode

    private fun startTrackers() {
        if (indoor) {
            geo.stop()
            val ok = room.start()
            if (!ok) note = "Indoor sensor unavailable (needs accelerometer + rotation sensor)."
        } else {
            room.stop()
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                geo.start()
            } else {
                // API 30+ / 36 approximate-only grant fallback
                indoor = true
                modeBtn.text = "INDOOR"
                syncBtn.visibility = View.VISIBLE
                note = "Outdoor mode needs Precise Location — using INDOOR mode."
                room.start()
            }
        }
    }

    private fun toggleMode() {
        if (matchActive) { Toast.makeText(this, "Change mode between matches", Toast.LENGTH_SHORT).show(); return }
        indoor = !indoor
        modeBtn.text = if (indoor) "INDOOR" else "OUTDOOR"
        syncBtn.visibility = if (indoor) View.VISIBLE else View.GONE
        peers.values.forEach { it.hasPos = false }
        startTrackers()
    }

    private fun syncRoom() {
        room.sync()
        note = if (room.headingValid) {
            "Synced. This spot is (0,0), this direction is 0°. Long-press SYNC to recenter heading."
        } else {
            "Synced (sensor warming up — tap SYNC again after holding steady 1s)."
        }
    }

    private fun readPose() { if (indoor) room.readPose(pose) else geo.readPose(pose) }

    private fun bearing(e: Double, n: Double) =
        if (indoor) room.relativeBearingDeg(pose, e, n) else geo.relativeBearingDeg(pose, e, n)

    private fun sendMyPose(h: Int) {
        val acc = if (pose.hasFix) pose.accuracyM else 999f
        if (indoor) net.sendPose(1, pose.eastM, pose.northM, pose.headingDeg, acc, h)
        else net.sendPose(0, pose.latDeg, pose.lonDeg, pose.headingDeg, acc, h)
    }

    private fun findPlayers() {
        if (!canMultiplayer) { Toast.makeText(this, "Grant Nearby/Bluetooth + Location permissions first", Toast.LENGTH_LONG).show(); return }
        val wifiOn = getSystemService(WifiManager::class.java)?.isWifiEnabled == true
        val locOn = getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        if (!wifiOn || !locOn) note = "Turn ON Wi-Fi, Bluetooth and Location (no internet needed)."
        if (!netStarted) { netStarted = true; net.start() }
    }

    // ----------------------------------------------------------------------------- match flow

    private fun onStartPressed() {
        if (indoor && peers.isNotEmpty() && !room.isSynced) {
            Toast.makeText(this, "Gather at one spot facing the same way, then tap SYNC", Toast.LENGTH_LONG).show(); return
        }
        startMatch()
    }

    private fun startMatch() {
        if (!cameraStarted) return
        multiplayer = peers.isNotEmpty()
        health = 100; enemyHealth = 100; shots = 0; hits = 0; damageDealt = 0
        matchStartMs = SystemClock.elapsedRealtime()
        hud.reset()
        matchActive = true
        hud.setMatchActive(true)
        main.removeCallbacks(botTick)
        if (!multiplayer) main.postDelayed(botTick, 3000L)
        readPose()
        if (netStarted) sendMyPose(100)
    }

    private fun endMatch(victory: Boolean) {
        if (!matchActive) return
        matchActive = false
        hud.setMatchActive(false)
        main.removeCallbacks(botTick)
        val stats = GameHudOverlay.MatchStats(shots, hits, damageDealt, SystemClock.elapsedRealtime() - matchStartMs)
        if (victory) hud.showVictory(stats) else hud.showDefeat(stats)
    }

    private fun damageMe(dmg: Int) {
        health = (health - dmg).coerceAtLeast(0)
        hud.onPlayerDamaged(health / 100f)
        if (health == 0) endMatch(false)
    }

    private fun fire() {
        val now = SystemClock.elapsedRealtime()
        if (!matchActive || now - lastFireMs < 250L) return
        lastFireMs = now
        shots++
        hud.onShotFired()
        if (cam.lowLight) cam.pulseTorch()
        if (!detector.testHit(hit)) return

        if (!multiplayer) {
            hits++; damageDealt += DAMAGE
            enemyHealth = (enemyHealth - DAMAGE).coerceAtLeast(0)
            hud.onHitDealt(DAMAGE, enemyHealth == 0)
            if (enemyHealth == 0) endMatch(true)
            return
        }
        readPose()
        val est = if (!hit.viaBlob && hit.boxComplete) HumanScale.distanceM(hit.boxHeight, cam.verticalFovDeg) else Float.NaN
        val target = chooseTarget(est)
        if (target == null) {
            note = if (indoor && !pose.hasFix) "Hit seen but you are not SYNCed." else "Hit seen but no player matched."
            return
        }
        net.sendClaim(target.id, ++claimSeq, est, DAMAGE)
    }

    /**
     * Best peer = inside the camera cone (slack grows with position error) and, when a full body is visible,
     * at a distance that agrees with the average-human size estimate. Score: off-axis angle + distance mismatch.
     */
    private fun chooseTarget(est: Float): Peer? {
        var best: Peer? = null
        var bestScore = Float.MAX_VALUE
        var usable = false
        val halfFov = cam.horizontalFovDeg / 2f
        for (p in peers.values) {
            if (p.health <= 0 || !pose.hasFix || !p.hasPos) continue
            usable = true
            val d = hypot(p.e - pose.eastM, p.n - pose.northM)
            val rel = abs(bearing(p.e, p.n))
            val err = pose.accuracyM + p.acc
            val slack = halfFov + Math.toDegrees(atan(err / max(d, 1.0))).toFloat()
            if (rel > slack) continue
            if (!hit.viaBlob && !HumanScale.consistent(d, err, hit.boxHeight, hit.boxComplete, cam.verticalFovDeg)) continue
            var score = rel / slack
            if (!est.isNaN()) score += (abs(est - d) / max(d, 1.0)).toFloat()
            if (score < bestScore) { bestScore = score; best = p }
        }
        if (best == null && !usable) {            // no shared positions at all: only unambiguous in a 1v1
            var singleAlive: Peer? = null
            var aliveCount = 0
            for (p in peers.values) {
                if (p.health > 0) {
                    singleAlive = p
                    aliveCount++
                    if (aliveCount > 1) break
                }
            }
            if (aliveCount == 1) return singleAlive
        }
        return best
    }

    private fun computeHint(): Float {
        if (!pose.hasFix) return 0f
        var bestRel = Float.MAX_VALUE
        var bestD = 0.0
        for (p in peers.values) {
            if (p.health <= 0 || !p.hasPos) continue
            val d = hypot(p.e - pose.eastM, p.n - pose.northM)
            if (d < 1.5 || d > 80.0) continue
            val rel = abs(bearing(p.e, p.n))
            if (rel < cam.horizontalFovDeg / 2f && rel < bestRel) { bestRel = rel; bestD = d }
        }
        return if (bestD > 0.0) HumanScale.expectedBoxFraction(bestD.toFloat(), cam.verticalFovDeg) else 0f
    }

    // ----------------------------------------------------------------------------- network callbacks

    override fun onStatus(msg: String) { note = msg }

    override fun onPeerJoined(id: String, name: String) { peers[id] = Peer(id, name); note = "$name joined" }

    override fun onPeerLeft(id: String) { peers.remove(id)?.let { note = "${it.name} left" } }

    override fun onPose(id: String, frame: Int, a: Double, b: Double, heading: Float, accuracyM: Float, health: Int) {
        val p = peers[id] ?: return
        p.heading = heading; p.acc = accuracyM; p.health = health
        p.hasPos = false
        if (accuracyM < 100f) {
            if (frame == 1 && indoor) { p.e = a; p.n = b; p.hasPos = true }                       // room frame
            else if (frame == 0 && !indoor && geo.toLocal(a, b, tmp)) { p.e = tmp[0]; p.n = tmp[1]; p.hasPos = true }
        }
        if (multiplayer && matchActive && this.health > 0 && peers.values.all { it.health <= 0 }) endMatch(true)
    }

    override fun onClaim(id: String, claimId: Int, estDistM: Float, damage: Int) {
        val now = SystemClock.elapsedRealtime()
        val shooter = peers[id]
        var ok = matchActive && health > 0 && shooter != null && damage in 1..DAMAGE
        if (ok && now - shooter!!.lastClaimMs < 200L) ok = false
        if (ok) {
            shooter!!.lastClaimMs = now
            readPose()
            if (pose.hasFix && shooter.hasPos) {
                val d = hypot(pose.eastM - shooter.e, pose.northM - shooter.n)
                val brg = Math.toDegrees(atan2(pose.eastM - shooter.e, pose.northM - shooter.n)).toFloat()
                var rel = (brg - shooter.heading) % 360f
                if (rel > 180f) rel -= 360f else if (rel < -180f) rel += 360f
                val err = pose.accuracyM + shooter.acc
                val slack = cam.horizontalFovDeg / 2f + Math.toDegrees(atan(err / max(d, 1.0))).toFloat() + 5f
                ok = abs(rel) <= slack && d <= 150.0
                if (ok && !estDistM.isNaN()) ok = estDistM >= d * 0.4 - err && estDistM <= d * 2.5 + err
            }                                              // no positions on either side: trust the camera
        }
        if (ok) {
            damageMe(damage)
            net.sendConfirm(id, claimId, damage, health == 0)
            sendMyPose(health)
        } else net.sendConfirm(id, claimId, 0, false)
    }

    override fun onConfirm(id: String, claimId: Int, damage: Int, killed: Boolean) {
        if (damage <= 0 || !matchActive) return
        hits++; damageDealt += damage
        hud.onHitDealt(damage, killed)
        peers[id]?.let { if (killed) it.health = 0 }
        if (multiplayer && health > 0 && peers.values.all { it.health <= 0 }) endMatch(true)
    }

    // ----------------------------------------------------------------------------- UI / lifecycle

    private fun refreshTexts() {
        lobbySb.setLength(0)
        if (peers.isEmpty()) {
            if (matchActive && !multiplayer) {
                lobbySb.append("Solo Bot ").append(enemyHealth).append("hp  |  You ").append(health).append("hp")
            } else {
                lobbySb.append(if (netStarted) "Searching for players..." else "Solo practice (tap FIND for multiplayer)")
            }
        } else {
            for (p in peers.values) {
                lobbySb.append(p.name).append(' ').append(p.health).append("hp  ")
            }
        }
        val lobbyStr = lobbySb.toString()
        if (lobbyStr != lastLobbyText) {
            lastLobbyText = lobbyStr
            lobby.text = lobbyStr
        }

        statusSb.setLength(0)
        statusSb.append("Heading ").append(pose.headingDeg.toInt()).append("°  ")
        statusSb.append(if (cam.lowLight) "LOW LIGHT" else "Normal light")
        if (cam.isTorchOn) statusSb.append("  [TORCH]")
        statusSb.append('\n')
        when {
            indoor && room.isSynced -> {
                statusSb.append("INDOOR synced, walked ").append(room.distanceWalkedM().toInt())
                    .append(" m (±").append(pose.accuracyM.toInt()).append(" m, ").append(room.steps).append(" steps)")
            }
            indoor && !room.hasRotationSensor -> statusSb.append("INDOOR: rotation sensor missing")
            indoor -> statusSb.append("INDOOR: gather, face the same way, tap SYNC")
            pose.hasFix -> statusSb.append("GPS ±").append(pose.accuracyM.toInt()).append(" m")
            else -> statusSb.append("waiting for GPS")
        }
        if (note.isNotEmpty()) statusSb.append('\n').append(note)
        val statusStr = statusSb.toString()
        if (statusStr != lastStatusText) {
            lastStatusText = statusStr
            status.text = statusStr
        }
    }

    override fun onStart() {
        super.onStart()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Re-check permissions on every onStart (API 30 one-time grants / auto-reset & API 36 privacy toggles)
        val camOk = granted(Manifest.permission.CAMERA)
        canMultiplayer = camOk && nearbyPerms().all { granted(it) }
        if (camOk && !cameraStarted) startCamera()
        startTrackers()
        main.post(netTick)
        main.post(hudTick)
    }

    override fun onStop() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cam.cancelTorchPulse()
        main.removeCallbacks(netTick)
        main.removeCallbacks(hudTick)
        geo.stop()
        room.stop()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val underPressure = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (underPressure) {
            cam.dropToLowQuality()
            hud.particleLimit = QualityTier.LOW.maxParticles
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        net.stop()
        cam.release()
        super.onDestroy()
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private companion object { const val DAMAGE = 20 }
}
