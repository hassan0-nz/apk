package com.example.lasertag

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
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
import com.example.lasertag.audio.SoundEffects
import com.example.lasertag.camera.GameCameraManager
import com.example.lasertag.camera.QualityTier
import com.example.lasertag.cv.HitResult
import com.example.lasertag.cv.HumanScale
import com.example.lasertag.cv.LowLightHitDetector
import com.example.lasertag.hud.AvatarView
import com.example.lasertag.hud.GameHudOverlay
import com.example.lasertag.location.IndoorTracker
import com.example.lasertag.location.PlayerLocationTracker
import com.example.lasertag.net.MatchNetwork
import com.example.lasertag.player.PlayerIdentity
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/**
 * Light War — Pure Multiplayer AR Laser Tag (NO bot).
 *
 * Flow:
 *  1. Snap your avatar photo (selfie or back camera), pick your callsign & neon color.
 *  2. Bluetooth/Nearby auto-links players nearby and exchanges photos + clothing color signatures.
 *  3. Optional (recommended): tap SCAN on an opponent's card while aiming at them so your camera
 *     locks their exact photo & outfit colors under your room's lighting.
 *  4. Tap START MATCH -> synced 3-2-1-GO countdown across all linked phones!
 */
class MatchActivity : ComponentActivity(), MatchNetwork.Listener {

    private class Peer(val id: String, var name: String, val slotIndex: Int) {
        var colorIndex = slotIndex % PlayerIdentity.COLORS.size
        var avatar: Bitmap? = null
        var remoteSig: ByteArray? = null
        var localScanSig: ByteArray? = null
        var heading = 0f
        var acc = 999f
        var health = 100
        var hasPos = false
        var e = 0.0
        var n = 0.0
        var lastClaimMs = 0L

        val activeSig: ByteArray? get() = localScanSig ?: remoteSig
        val accentColor: Int get() = PlayerIdentity.colorFor(colorIndex)
        val badgeText: String
            get() = when {
                localScanSig != null -> "SCANNED"
                remoteSig != null -> "BT PHOTO"
                else -> "LINKED"
            }
    }

    private class MiniOppWidget(
        val root: LinearLayout,
        val avatar: AvatarView,
        val arrow: TextView
    )

    // Core systems
    private lateinit var cam: GameCameraManager
    private lateinit var geo: PlayerLocationTracker
    private lateinit var room: IndoorTracker
    private lateinit var net: MatchNetwork
    private lateinit var sfx: SoundEffects
    private lateinit var myProfile: PlayerIdentity.Profile

    private val detector = LowLightHitDetector(
        bodyDetector = null,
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
    private val oppSlots = arrayOfNulls<Peer>(LowLightHitDetector.MAX_OPPONENTS)
    private val oppWidgets = HashMap<String, MiniOppWidget>()

    // Views
    private lateinit var previewView: PreviewView
    private lateinit var hud: GameHudOverlay
    private lateinit var topBar: LinearLayout
    private lateinit var titleBadge: TextView
    private lateinit var myMatchChip: LinearLayout
    private lateinit var myMatchAvatar: AvatarView
    private lateinit var myMatchHp: TextView
    private lateinit var oppStrip: LinearLayout
    private lateinit var muteBtn: TextView
    private lateinit var flipBtn: TextView
    private lateinit var torchTopBtn: TextView
    private lateinit var leaveBtn: TextView

    // Lobby overlay
    private lateinit var lobbyPanel: LinearLayout
    private lateinit var myLobbyAvatar: AvatarView
    private lateinit var nameInput: EditText
    private lateinit var colorSwatches: Array<View>
    private lateinit var snapBtn: Button
    private lateinit var linkBtn: Button
    private lateinit var linkStatus: TextView
    private lateinit var peerListContainer: LinearLayout
    private lateinit var modeBtn: Button
    private lateinit var syncBtn: Button
    private lateinit var startMatchBtn: Button

    // In-match bottom dock
    private lateinit var combatDock: LinearLayout
    private lateinit var fireBtn: FrameLayout
    private lateinit var fireBtnInner: TextView
    private lateinit var combatHint: TextView

    // State
    @Volatile private var indoor = true
    private var cameraStarted = false
    private var canMultiplayer = false
    private var netStarted = false
    private var matchState = STATE_LOBBY
    private var health = 100
    private var shots = 0
    private var hits = 0
    private var damageDealt = 0
    private var claimSeq = 0
    private var matchStartMs = 0L
    private var lastFireMs = 0L
    private var lastLockChirpMs = 0L
    private var wasLocked = false
    private var lastBackMs = 0L
    private var lastStatusNote = ""
    private var dp = 1f

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val camOk = granted(Manifest.permission.CAMERA)
        canMultiplayer = camOk && nearbyPerms().all { granted(it) }
        if (camOk) startCamera() else showLinkStatus("Camera permission is required to play.")
        startTrackers()
        if (canMultiplayer && !netStarted) startLinking()
    }

    private val netTick = object : Runnable {
        override fun run() {
            readPose()
            if (netStarted && peers.isNotEmpty()) {
                sendMyPose(if (matchState == STATE_PLAYING) health else 100)
            }
            detector.humanBoxHint = computeHint()
            if (matchState == STATE_PLAYING) updateOpponentArrows()
            main.postDelayed(this, 250L)
        }
    }

    private val hudTick = object : Runnable {
        override fun run() {
            hud.setLowLightMode(cam.lowLight)
            if (matchState == STATE_PLAYING) {
                val locked = detector.targetLocked
                val kind = detector.lockKind
                val peerIdx = detector.lockPeerIndex
                val matchedPeer = if (peerIdx in 0 until LowLightHitDetector.MAX_OPPONENTS) oppSlots[peerIdx] else null
                val label = when {
                    matchedPeer != null -> matchedPeer.name.uppercase()
                    kind == HitResult.KIND_BLOB -> "MARKER"
                    kind == HitResult.KIND_MOTION -> "MOTION"
                    kind == HitResult.KIND_BODY -> "TARGET"
                    else -> ""
                }
                val accent = matchedPeer?.accentColor ?: 0xFF00E5FF.toInt()
                hud.setTargetLock(locked, detector.lockStrength, kind, label, accent)
                if (locked && !wasLocked) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLockChirpMs > 700L) {
                        lastLockChirpMs = now
                        sfx.playLock()
                    }
                }
                wasLocked = locked
            } else {
                hud.setTargetLock(false, 0f, 0, "", 0xFF00E5FF.toInt())
                wasLocked = false
            }
            main.postDelayed(this, 66L)
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density

        myProfile = PlayerIdentity.load(this)
        cam = GameCameraManager(this)
        geo = PlayerLocationTracker(this)
        room = IndoorTracker(this)
        net = MatchNetwork(this, this)
        sfx = SoundEffects(this)

        buildUi()
        applyMyColorTheme()

        cam.onTorchChanged = { on ->
            torchTopBtn.text = if (on) "⚡ON" else "⚡"
            torchTopBtn.setTextColor(if (on) 0xFFFFD600.toInt() else Color.WHITE)
        }
        cam.onCameraError = { msg ->
            showLinkStatus(msg)
            combatHint.text = msg
        }
        cam.onThermalChange = { level ->
            hud.particleLimit = when {
                level >= PowerManager.THERMAL_STATUS_SEVERE -> 16
                level >= PowerManager.THERMAL_STATUS_MODERATE -> QualityTier.LOW.maxParticles
                else -> cam.tier.maxParticles
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (matchState != STATE_LOBBY) {
                    leaveMatchToLobby(notifyPeers = true)
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackMs < 2000) finish()
                else {
                    lastBackMs = now
                    Toast.makeText(this@MatchActivity, "Back again to exit", Toast.LENGTH_SHORT).show()
                }
            }
        })

        askPerms.launch(
            (listOf(
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) + nearbyPerms()).distinct().toTypedArray()
        )
    }

    override fun onStart() {
        super.onStart()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        net.stop()
        cam.release()
        sfx.release()
        super.onDestroy()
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

    // ---------------------------------------------------------------- UI construction

    private fun buildUi() {
        val root = FrameLayout(this)

        previewView = PreviewView(this)
        // Tap anywhere on the open camera feed during combat to fire!
        previewView.setOnTouchListener { _, ev ->
            if (matchState == STATE_PLAYING && ev.actionMasked == MotionEvent.ACTION_DOWN) {
                fire()
                true
            } else false
        }

        hud = GameHudOverlay(this).apply {
            shakeTarget = previewView
            particleLimit = cam.tier.maxParticles
            playerLaserColor = PlayerIdentity.colorFor(myProfile.colorIndex)
            setShowScanGuide(true)
            onRematch = { requestStartMatch(isRematch = true) }
            onBackToLobby = { leaveMatchToLobby(notifyPeers = false) }
        }

        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(hud, FrameLayout.LayoutParams(-1, -1))

        // ---- Top bar ----
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(0xB8090F1A.toInt(), 0x44334155, 22f, 1f)
            val hp = (10 * dp).toInt()
            val vp = (6 * dp).toInt()
            setPadding(hp, vp, hp, vp)
        }

        titleBadge = TextView(this).apply {
            text = "LIGHT WAR"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(0xFF00E5FF.toInt())
            letterSpacing = 0.08f
        }

        myMatchChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        myMatchAvatar = AvatarView(this)
        myMatchHp = TextView(this).apply {
            text = "100"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding((6 * dp).toInt(), 0, (4 * dp).toInt(), 0)
        }
        myMatchChip.addView(myMatchAvatar, LinearLayout.LayoutParams((34 * dp).toInt(), (34 * dp).toInt()))
        myMatchChip.addView(myMatchHp)

        oppStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

        fun iconBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pillBg(0xCC162032.toInt(), 0x66475569, 16f, 1f)
            val p = (7 * dp).toInt()
            setPadding(p + (3 * dp).toInt(), p - (1 * dp).toInt(), p + (3 * dp).toInt(), p - (1 * dp).toInt())
            setOnClickListener { onClick() }
        }

        muteBtn = iconBtn("SFX") {
            sfx.muted = !sfx.muted
            muteBtn.text = if (sfx.muted) "MUTE" else "SFX"
            muteBtn.setTextColor(if (sfx.muted) 0xFF94A3B8.toInt() else Color.WHITE)
        }
        flipBtn = iconBtn("FLIP") {
            cam.flipCamera()
            torchTopBtn.visibility = if (cam.useFrontCamera) View.GONE else View.VISIBLE
            sfx.playTorch()
        }
        torchTopBtn = iconBtn("⚡") {
            cam.toggleTorch()
            sfx.playTorch()
        }
        leaveBtn = iconBtn("✕") {
            leaveMatchToLobby(notifyPeers = true)
        }.apply { visibility = View.GONE }

        val gap = (5 * dp).toInt()
        topBar.addView(titleBadge)
        topBar.addView(myMatchChip)
        topBar.addView(oppStrip)
        topBar.addView(flipBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
        topBar.addView(torchTopBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
        topBar.addView(muteBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
        topBar.addView(leaveBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })

        val topWrap = FrameLayout(this).apply {
            addView(topBar, FrameLayout.LayoutParams(-1, -2))
        }
        root.addView(topWrap, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // ---- Lobby / Bluetooth + Photo Linking panel ----
        lobbyPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xD90A101D.toInt(), 0x8824334B.toInt(), 22f, 1.5f)
            val p = (12 * dp).toInt()
            setPadding(p, p, p, p)
        }

        // Row 1: My player card (photo + editable name + neon color + SNAP)
        val meCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(0xBB111A2B.toInt(), 0x66334155, 16f, 1f)
            val p = (8 * dp).toInt()
            setPadding(p, p, p, p)
        }
        myLobbyAvatar = AvatarView(this).apply {
            setData(myProfile.avatar, myProfile.name, PlayerIdentity.colorFor(myProfile.colorIndex))
            setOnClickListener { snapMyPhoto() }
        }
        meCard.addView(myLobbyAvatar, LinearLayout.LayoutParams((50 * dp).toInt(), (50 * dp).toInt()))

        val meMid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }
        nameInput = EditText(this).apply {
            setText(myProfile.name)
            hint = "Your name"
            setHintTextColor(0xFF64748B.toInt())
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(12))
            background = null
            setPadding(0, 0, 0, (2 * dp).toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val cleaned = s?.toString()?.trim()?.take(12).orEmpty()
                    if (cleaned.isNotEmpty() && cleaned != myProfile.name) {
                        myProfile.name = cleaned
                        PlayerIdentity.saveMeta(this@MatchActivity, cleaned, myProfile.colorIndex)
                        myLobbyAvatar.setData(myProfile.avatar, cleaned, PlayerIdentity.colorFor(myProfile.colorIndex))
                        broadcastMyProfile()
                    }
                }
            })
        }
        meMid.addView(nameInput)

        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (3 * dp).toInt(), 0, 0)
        }
        colorSwatches = Array(PlayerIdentity.COLORS.size) { idx ->
            View(this).apply {
                setOnClickListener {
                    myProfile.colorIndex = idx
                    PlayerIdentity.saveMeta(this@MatchActivity, myProfile.name, idx)
                    applyMyColorTheme()
                    broadcastMyProfile()
                    sfx.playTorch()
                }
            }.also { v ->
                val sz = (22 * dp).toInt()
                swatchRow.addView(v, LinearLayout.LayoutParams(sz, sz).apply { rightMargin = (8 * dp).toInt() })
            }
        }
        meMid.addView(swatchRow)
        meCard.addView(meMid, LinearLayout.LayoutParams(0, -2, 1f))

        snapBtn = Button(this).apply {
            text = "SNAP\nPHOTO"
            textSize = 10f
            isAllCaps = true
            setTextColor(0xFF061018.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = pillBg(0xFF00E5FF.toInt(), 0xFFFFFFFF.toInt(), 14f, 0f)
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { snapMyPhoto() }
        }
        meCard.addView(snapBtn, LinearLayout.LayoutParams(-2, (46 * dp).toInt()))
        lobbyPanel.addView(meCard)

        // Row 2: Bluetooth link bar + status
        val linkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }
        linkStatus = TextView(this).apply {
            text = "Tap LINK to connect nearby via Bluetooth"
            textSize = 11.5f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, (8 * dp).toInt(), 0)
        }
        linkBtn = Button(this).apply {
            text = "LINK"
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = pillBg(0xFF1E3A8A.toInt(), 0xFF60A5FA.toInt(), 12f, 1f)
            setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt())
            setOnClickListener { startLinking() }
        }
        linkRow.addView(linkStatus, LinearLayout.LayoutParams(0, -2, 1f))
        linkRow.addView(linkBtn, LinearLayout.LayoutParams(-2, (34 * dp).toInt()))
        lobbyPanel.addView(linkRow)

        // Row 3: Scrollable list of linked players with photo + SCAN button
        val peerScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        peerListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        peerScroll.addView(peerListContainer)
        lobbyPanel.addView(peerScroll, LinearLayout.LayoutParams(-1, (104 * dp).toInt()))
        rebuildPeerCards()

        // Row 4: Mode / Sync / Start Match
        val footRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        modeBtn = Button(this).apply {
            text = "INDOOR"
            textSize = 11f
            setTextColor(Color.WHITE)
            background = pillBg(0xFF1E293B.toInt(), 0xFF475569.toInt(), 14f, 1f)
            setOnClickListener { toggleMode() }
        }
        syncBtn = Button(this).apply {
            text = "SYNC"
            textSize = 11f
            setTextColor(Color.WHITE)
            background = pillBg(0xFF1E293B.toInt(), 0xFF475569.toInt(), 14f, 1f)
            setOnClickListener { syncRoom() }
            setOnLongClickListener {
                if (indoor) {
                    room.recenterHeading()
                    showLinkStatus("Heading recentered to 0°.")
                    sfx.playTorch()
                }
                true
            }
        }
        startMatchBtn = Button(this).apply {
            text = "START MATCH"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(0xFF061018.toInt())
            background = pillBg(0xFF00E676.toInt(), 0xFF86EFAC.toInt(), 16f, 0f)
            setOnClickListener { requestStartMatch(isRematch = false) }
        }
        footRow.addView(modeBtn, LinearLayout.LayoutParams(-2, (44 * dp).toInt()).apply { rightMargin = (6 * dp).toInt() })
        footRow.addView(syncBtn, LinearLayout.LayoutParams(-2, (44 * dp).toInt()).apply { rightMargin = (8 * dp).toInt() })
        footRow.addView(startMatchBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f))
        lobbyPanel.addView(footRow)

        val lobbyWrap = FrameLayout(this).apply {
            addView(lobbyPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        root.addView(lobbyWrap, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // ---- Combat bottom dock (shown only while playing) ----
        combatDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        combatHint = TextView(this).apply {
            text = ""
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setShadowLayer(4f * dp, 0f, 1f * dp, Color.BLACK)
            setPadding(0, 0, 0, (6 * dp).toInt())
        }
        fireBtn = FrameLayout(this).apply {
            val sz = (86 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            background = ovalBg(0xD90E1726.toInt(), PlayerIdentity.colorFor(myProfile.colorIndex), 4f)
            fireBtnInner = TextView(context).apply {
                text = "FIRE"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            addView(fireBtnInner, FrameLayout.LayoutParams(-1, -1))
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(55).start()
                        fire()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                        true
                    }
                    else -> false
                }
            }
        }
        combatDock.addView(combatHint)
        combatDock.addView(fireBtn)
        val dockWrap = FrameLayout(this).apply {
            addView(combatDock, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        }
        root.addView(dockWrap, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)

        val side = (12 * dp).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topWrap.setPadding(b.left + side, b.top + (8 * dp).toInt(), b.right + side, 0)
            lobbyWrap.setPadding(b.left + side, 0, b.right + side, b.bottom + (10 * dp).toInt())
            dockWrap.setPadding(b.left + side, 0, b.right + side, b.bottom + (16 * dp).toInt())
            insets
        }
        updateStartButtonState()
    }

    private fun applyMyColorTheme() {
        val c = PlayerIdentity.colorFor(myProfile.colorIndex)
        titleBadge.setTextColor(c)
        hud.playerLaserColor = c
        myLobbyAvatar.setData(myProfile.avatar, myProfile.name, c)
        myMatchAvatar.setData(myProfile.avatar, myProfile.name, c, health / 100f, showHp = true)
        snapBtn.background = pillBg(c, Color.WHITE, 14f, 0f)
        fireBtn.background = ovalBg(0xD90E1726.toInt(), c, 4f)
        for (i in colorSwatches.indices) {
            val selected = i == myProfile.colorIndex
            colorSwatches[i].background = ovalBg(
                PlayerIdentity.COLORS[i],
                if (selected) Color.WHITE else 0x00000000,
                if (selected) 3f else 0f
            )
            colorSwatches[i].alpha = if (selected) 1f else 0.6f
        }
    }

    private fun updateStartButtonState() {
        val ready = peers.isNotEmpty()
        startMatchBtn.alpha = if (ready) 1f else 0.50f
        startMatchBtn.text = if (ready) "START (${peers.size + 1}P)" else "LINK FIRST"
    }

    private fun rebuildPeerCards() {
        peerListContainer.removeAllViews()
        oppStrip.removeAllViews()
        oppWidgets.clear()

        if (peers.isEmpty()) {
            peerListContainer.addView(TextView(this).apply {
                text = "No players linked yet.\nTurn ON Bluetooth & Location on all phones and tap LINK."
                textSize = 11.5f
                gravity = Gravity.CENTER
                setTextColor(0xFF94A3B8.toInt())
                setPadding(0, (18 * dp).toInt(), 0, (12 * dp).toInt())
            })
            updateStartButtonState()
            return
        }

        for (p in peers.values) {
            // Lobby card
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg(0xCC111C2D.toInt(), p.accentColor, 14f, 1.2f)
                val pad = (7 * dp).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val av = AvatarView(this).apply {
                setData(p.avatar, p.name, p.accentColor)
            }
            card.addView(av, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()))

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((8 * dp).toInt(), 0, (6 * dp).toInt(), 0)
            }
            infoCol.addView(TextView(this).apply {
                text = p.name
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            infoCol.addView(TextView(this).apply {
                text = p.badgeText
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (p.localScanSig != null) 0xFF00E676.toInt() else if (p.remoteSig != null) 0xFF38BDF8.toInt() else 0xFFFBBF24.toInt())
            })
            card.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))

            val scanOppBtn = Button(this).apply {
                text = if (p.localScanSig != null) "RESCAN" else "SCAN"
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(0xFF061018.toInt())
                background = pillBg(p.accentColor, Color.WHITE, 12f, 0f)
                setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                setOnClickListener { scanOpponent(p) }
            }
            card.addView(scanOppBtn, LinearLayout.LayoutParams(-2, (34 * dp).toInt()))
            peerListContainer.addView(
                card,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (6 * dp).toInt() }
            )

            // In-match top mini avatar + direction arrow
            val miniWrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
            }
            val miniAv = AvatarView(this).apply {
                setData(p.avatar, p.name, p.accentColor, p.health / 100f, showHp = true)
            }
            val arrow = TextView(this).apply {
                text = ""
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(p.accentColor)
                setPadding((2 * dp).toInt(), 0, 0, 0)
            }
            miniWrap.addView(miniAv, LinearLayout.LayoutParams((30 * dp).toInt(), (30 * dp).toInt()))
            miniWrap.addView(arrow)
            oppStrip.addView(miniWrap)
            oppWidgets[p.id] = MiniOppWidget(miniWrap, miniAv, arrow)
        }
        updateStartButtonState()
    }

    private fun updateOpponentArrows() {
        for (p in peers.values) {
            val w = oppWidgets[p.id] ?: continue
            w.avatar.setHealth(p.health / 100f)
            if (p.health <= 0 || !pose.hasFix || !p.hasPos) {
                w.arrow.text = if (p.health <= 0) "✕" else ""
                continue
            }
            val rel = bearing(p.e, p.n)
            w.arrow.text = when {
                abs(rel) <= 28f -> "▲"
                rel < 0f -> "◀"
                else -> "▶"
            }
        }
    }

    // ---------------------------------------------------------------- camera & photo capture

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        cam.start(
            this,
            previewView,
            GameCameraManager.YuvFrameListener { y, u, v, w, h, uvW, uvH, rot, dark, _, _ ->
                val gyroRate = if (indoor) room.angularSpeedDegS else geo.angularSpeedDegS
                detector.processYuv(y, u, v, w, h, uvW, uvH, rot, dark, gyroRate, cam.isPulseCoolingDown)
            },
            frontCamera = false
        ) { hasTorch ->
            torchTopBtn.visibility = if (hasTorch && !cam.useFrontCamera) View.VISIBLE else View.GONE
        }
    }

    private fun snapMyPhoto() {
        if (!cameraStarted) {
            showLinkStatus("Grant camera permission first.")
            return
        }
        sfx.playSnap()
        cam.captureSnapshot(mirrorX = cam.useFrontCamera) { bmp, jpeg, sig ->
            if (isDestroyed || isFinishing) return@captureSnapshot
            if (bmp == null || jpeg == null || sig == null) {
                showLinkStatus("Photo capture failed — try again.")
                return@captureSnapshot
            }
            myProfile.avatar = bmp
            myProfile.photoBytes = jpeg
            myProfile.signature = sig
            PlayerIdentity.savePhotoAndSig(this, jpeg, sig)
            applyMyColorTheme()
            broadcastMyProfile()
            sfx.playLink()
            showLinkStatus("Photo & colors saved — shared with linked players!")
        }
    }

    private fun scanOpponent(p: Peer) {
        if (!cameraStarted) return
        if (cam.useFrontCamera) {
            cam.setFrontCamera(false)
            showLinkStatus("Switched to back camera — point at ${p.name} and tap SCAN again.")
            return
        }
        sfx.playSnap()
        cam.captureSnapshot(
            mirrorX = false,
            sigBoxX0 = 0.32f, sigBoxY0 = 0.22f, sigBoxX1 = 0.68f, sigBoxY1 = 0.80f
        ) { bmp, _, sig ->
            if (isDestroyed || isFinishing) return@captureSnapshot
            if (sig == null) return@captureSnapshot
            p.localScanSig = sig
            if (bmp != null) p.avatar = bmp
            detector.setOpponentSignature(p.slotIndex, sig, isLocalScan = true)
            rebuildPeerCards()
            sfx.playLink()
            showLinkStatus("Locked ${p.name}'s photo & outfit colors!")
        }
    }

    private fun broadcastMyProfile() {
        if (!netStarted) return
        net.sendProfile(null, myProfile.name, myProfile.colorIndex, myProfile.signature, myProfile.photoBytes)
    }

    // ---------------------------------------------------------------- trackers & linking

    private fun startTrackers() {
        if (indoor) {
            geo.stop()
            if (!room.start()) showLinkStatus("Indoor sensor missing (needs accel + rotation sensor).")
        } else {
            room.stop()
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                geo.start()
            } else {
                indoor = true
                modeBtn.text = "INDOOR"
                syncBtn.visibility = View.VISIBLE
                showLinkStatus("Outdoor mode needs Precise Location — using INDOOR.")
                room.start()
            }
        }
    }

    private fun toggleMode() {
        if (matchState != STATE_LOBBY) return
        indoor = !indoor
        modeBtn.text = if (indoor) "INDOOR" else "OUTDOOR"
        syncBtn.visibility = if (indoor) View.VISIBLE else View.GONE
        for (p in peers.values) p.hasPos = false
        startTrackers()
        sfx.playTorch()
    }

    private fun syncRoom() {
        room.sync()
        sfx.playLink()
        showLinkStatus(
            if (room.headingValid) "Room synced: this spot is (0,0), this direction is 0°."
            else "Synced (hold steady 1s & tap SYNC again once sensors settle)."
        )
    }

    private fun startLinking() {
        if (!canMultiplayer) {
            Toast.makeText(this, "Grant Bluetooth / Nearby + Location permissions first", Toast.LENGTH_LONG).show()
            return
        }
        val wifiOn = getSystemService(WifiManager::class.java)?.isWifiEnabled == true
        val locOn = getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        if (!locOn) showLinkStatus("Turn ON Location & Bluetooth so phones find each other.")
        else if (!wifiOn) showLinkStatus("Tip: Wi-Fi ON boosts speed (Bluetooth works too, no internet needed).")
        if (!netStarted) {
            netStarted = true
            net.start()
        }
        linkBtn.text = "SCANNING"
    }

    private fun readPose() {
        if (indoor) room.readPose(pose) else geo.readPose(pose)
    }

    private fun bearing(e: Double, n: Double) =
        if (indoor) room.relativeBearingDeg(pose, e, n) else geo.relativeBearingDeg(pose, e, n)

    private fun sendMyPose(h: Int) {
        val acc = if (pose.hasFix) pose.accuracyM else 999f
        if (indoor) net.sendPose(1, pose.eastM, pose.northM, pose.headingDeg, acc, h)
        else net.sendPose(0, pose.latDeg, pose.lonDeg, pose.headingDeg, acc, h)
    }

    // ---------------------------------------------------------------- match flow (synced PvP, NO BOT)

    private fun requestStartMatch(isRematch: Boolean) {
        if (!cameraStarted) {
            showLinkStatus("Camera permission required.")
            return
        }
        if (peers.isEmpty()) {
            sfx.playMiss()
            Toast.makeText(this, "Link at least 1 player via Bluetooth to start!", Toast.LENGTH_LONG).show()
            return
        }
        if (cam.useFrontCamera) cam.setFrontCamera(false)
        net.sendMatchControl(if (isRematch) MatchNetwork.CTRL_REMATCH else MatchNetwork.CTRL_START, COUNTDOWN_TOTAL_MS)
        beginCountdown(COUNTDOWN_TOTAL_MS)
    }

    private fun beginCountdown(totalMs: Int) {
        if (matchState == STATE_COUNTDOWN) return
        matchState = STATE_COUNTDOWN
        health = 100; shots = 0; hits = 0; damageDealt = 0
        for (p in peers.values) p.health = 100

        hud.reset()
        hud.setMatchActive(false)
        hud.setShowScanGuide(false)
        myMatchAvatar.setData(myProfile.avatar, myProfile.name, PlayerIdentity.colorFor(myProfile.colorIndex), 1f, showHp = true)
        myMatchHp.text = "100"
        rebuildPeerCards()

        lobbyPanel.visibility = View.GONE
        titleBadge.visibility = View.GONE
        flipBtn.visibility = View.GONE
        myMatchChip.visibility = View.VISIBLE
        leaveBtn.visibility = View.VISIBLE
        combatDock.visibility = View.VISIBLE
        combatHint.text = "GET READY!"

        val stepMs = max(500L, (totalMs / 3).toLong())
        main.removeCallbacksAndMessages(COUNTDOWN_TOKEN)
        main.postAtTime({ if (matchState == STATE_COUNTDOWN) { hud.showCountdown("3"); sfx.playTick() } }, COUNTDOWN_TOKEN, SystemClock.uptimeMillis())
        main.postAtTime({ if (matchState == STATE_COUNTDOWN) { hud.showCountdown("2"); sfx.playTick() } }, COUNTDOWN_TOKEN, SystemClock.uptimeMillis() + stepMs)
        main.postAtTime({ if (matchState == STATE_COUNTDOWN) { hud.showCountdown("1"); sfx.playTick() } }, COUNTDOWN_TOKEN, SystemClock.uptimeMillis() + stepMs * 2)
        main.postAtTime({
            if (matchState == STATE_COUNTDOWN) {
                hud.showCountdown("GO!")
                sfx.playGo()
                matchState = STATE_PLAYING
                matchStartMs = SystemClock.elapsedRealtime()
                combatHint.text = if (peers.size == 1) "AIM AT ${peers.values.first().name.uppercase()} & FIRE" else "AIM & FIRE"
                hud.setMatchActive(true)
                readPose()
                if (netStarted) sendMyPose(100)
            }
        }, COUNTDOWN_TOKEN, SystemClock.uptimeMillis() + stepMs * 3)
    }

    private fun leaveMatchToLobby(notifyPeers: Boolean) {
        main.removeCallbacksAndMessages(COUNTDOWN_TOKEN)
        matchState = STATE_LOBBY
        if (notifyPeers && netStarted) net.sendMatchControl(MatchNetwork.CTRL_ABORT, 0)
        hud.reset()
        hud.setMatchActive(false)
        hud.setShowScanGuide(true)
        combatDock.visibility = View.GONE
        myMatchChip.visibility = View.GONE
        leaveBtn.visibility = View.GONE
        titleBadge.visibility = View.VISIBLE
        flipBtn.visibility = View.VISIBLE
        lobbyPanel.visibility = View.VISIBLE
        for (p in peers.values) p.health = 100
        rebuildPeerCards()
    }

    private fun endMatch(victory: Boolean) {
        if (matchState != STATE_PLAYING) return
        matchState = STATE_RESULT
        hud.setMatchActive(false)
        combatDock.visibility = View.GONE
        val stats = GameHudOverlay.MatchStats(shots, hits, damageDealt, SystemClock.elapsedRealtime() - matchStartMs)
        if (victory) {
            sfx.playVictory()
            hud.showVictory(stats)
        } else {
            sfx.playDefeat()
            hud.showDefeat(stats)
        }
    }

    private fun damageMe(dmg: Int) {
        health = (health - dmg).coerceAtLeast(0)
        myMatchHp.text = health.toString()
        myMatchAvatar.setHealth(health / 100f)
        hud.onPlayerDamaged(health / 100f)
        sfx.playDamage()
        if (health == 0) endMatch(false)
    }

    // ---------------------------------------------------------------- combat / hit detection

    private fun fire() {
        val now = SystemClock.elapsedRealtime()
        if (matchState != STATE_PLAYING || now - lastFireMs < 240L) return
        lastFireMs = now
        shots++
        sfx.playLaser()
        hud.onShotFired()
        if (cam.lowLight) cam.pulseTorch()

        val hasVisualHit = detector.testHit(hit)
        readPose()

        // Determine target peer:
        // 1. Exact opponent matched by photo/color signature!
        var target: Peer? = if (hasVisualHit && hit.matchedPeerIndex in 0 until LowLightHitDetector.MAX_OPPONENTS) {
            oppSlots[hit.matchedPeerIndex]?.takeIf { it.health > 0 }
        } else null

        // 2. Otherwise best alive peer in camera cone (or sole opponent in 1v1 on valid visual lock!)
        val estDist = if (hasVisualHit && !hit.viaBlob && hit.boxComplete) {
            HumanScale.distanceM(hit.boxHeight, cam.verticalFovDeg)
        } else Float.NaN

        if (target == null) {
            target = chooseTarget(estDist, requireTightCone = !hasVisualHit)
        }

        if (target == null) {
            sfx.playMiss()
            combatHint.text = when {
                !hasVisualHit -> "No target lock — aim at opponent"
                indoor && !pose.hasFix -> "No match — tap SCAN on opponent in lobby"
                else -> "Target out of cone"
            }
            return
        }

        val kind = if (hasVisualHit) hit.hitKind else HitResult.KIND_NONE
        val sigScore = if (hasVisualHit) hit.sigScore else 0f
        net.sendClaim(target.id, ++claimSeq, estDist, DAMAGE, kind, sigScore)
    }

    private fun chooseTarget(est: Float, requireTightCone: Boolean): Peer? {
        var best: Peer? = null
        var bestScore = Float.MAX_VALUE
        var usablePos = false
        val halfFov = if (requireTightCone) 18f else (cam.horizontalFovDeg * 0.5f)
        for (p in peers.values) {
            if (p.health <= 0 || !pose.hasFix || !p.hasPos) continue
            usablePos = true
            val d = hypot(p.e - pose.eastM, p.n - pose.northM)
            val rel = abs(bearing(p.e, p.n))
            val err = pose.accuracyM + p.acc
            val slack = halfFov + Math.toDegrees(atan(err / max(d, 1.0))).toFloat()
            if (rel > slack) continue
            if (!requireTightCone && !hit.viaBlob && !HumanScale.consistent(d, err, hit.boxHeight, hit.boxComplete, cam.verticalFovDeg)) continue
            var score = rel / slack
            if (!est.isNaN()) score += (abs(est - d) / max(d, 1.0)).toFloat()
            if (score < bestScore) { bestScore = score; best = p }
        }
        // In a 1v1 without usable room positions, allow visual hits directly!
        if (best == null && !usablePos && !requireTightCone) {
            var single: Peer? = null; var count = 0
            for (p in peers.values) if (p.health > 0) { single = p; count++; if (count > 1) break }
            if (count == 1) return single
        }
        return best
    }

    private fun computeHint(): Float {
        if (!pose.hasFix) return 0f
        var bestRel = Float.MAX_VALUE; var bestD = 0.0
        for (p in peers.values) {
            if (p.health <= 0 || !p.hasPos) continue
            val d = hypot(p.e - pose.eastM, p.n - pose.northM)
            if (d < 1.2 || d > 80.0) continue
            val rel = abs(bearing(p.e, p.n))
            if (rel < cam.horizontalFovDeg * 0.5f && rel < bestRel) { bestRel = rel; bestD = d }
        }
        return if (bestD > 0.0) HumanScale.expectedBoxFraction(bestD.toFloat(), cam.verticalFovDeg) else 0f
    }

    // ---------------------------------------------------------------- network callbacks

    override fun onStatus(msg: String) = showLinkStatus(msg)

    override fun onPeerJoined(id: String, name: String) {
        val slot = allocateSlot()
        val peer = Peer(id, name, slot)
        peers[id] = peer
        if (slot >= 0) oppSlots[slot] = peer
        sfx.playLink()
        showLinkStatus("Linked with $name! Sharing photo...")
        // Immediately exchange our photo + signature + color
        net.sendProfile(id, myProfile.name, myProfile.colorIndex, myProfile.signature, myProfile.photoBytes)
        rebuildPeerCards()
    }

    override fun onPeerLeft(id: String) {
        val removed = peers.remove(id) ?: return
        if (removed.slotIndex in 0 until LowLightHitDetector.MAX_OPPONENTS) {
            oppSlots[removed.slotIndex] = null
            detector.setOpponentSignature(removed.slotIndex, null, false)
        }
        showLinkStatus("${removed.name} disconnected")
        rebuildPeerCards()
        if (matchState == STATE_PLAYING && peers.isEmpty()) {
            leaveMatchToLobby(notifyPeers = false)
            Toast.makeText(this, "Opponent disconnected", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onProfile(id: String, name: String, colorIndex: Int, signature: ByteArray?, photoBytes: ByteArray?) {
        val p = peers[id] ?: return
        p.name = name
        p.colorIndex = colorIndex % PlayerIdentity.COLORS.size
        if (signature != null && signature.size == PlayerIdentity.SIG_SIZE) {
            p.remoteSig = signature
            // Prefer local back-camera scan if user already scanned this opponent in this room
            if (p.localScanSig == null) {
                detector.setOpponentSignature(p.slotIndex, signature, isLocalScan = false)
            }
        }
        if (photoBytes != null && p.localScanSig == null) {
            PlayerIdentity.decodeAvatar(photoBytes)?.let { p.avatar = it }
        }
        rebuildPeerCards()
    }

    override fun onMatchControl(id: String, action: Int, countdownMs: Int) {
        when (action) {
            MatchNetwork.CTRL_START, MatchNetwork.CTRL_REMATCH -> {
                if (cam.useFrontCamera) cam.setFrontCamera(false)
                beginCountdown(countdownMs.coerceIn(1000, 5000))
            }
            MatchNetwork.CTRL_ABORT -> {
                if (matchState != STATE_LOBBY) {
                    leaveMatchToLobby(notifyPeers = false)
                    showLinkStatus("${peers[id]?.name ?: "Opponent"} returned to lobby.")
                }
            }
        }
    }

    override fun onPose(id: String, frame: Int, a: Double, b: Double, heading: Float, accuracyM: Float, health: Int) {
        val p = peers[id] ?: return
        p.heading = heading; p.acc = accuracyM; p.health = health
        p.hasPos = false
        if (accuracyM < 100f) {
            if (frame == 1 && indoor) { p.e = a; p.n = b; p.hasPos = true }
            else if (frame == 0 && !indoor && geo.toLocal(a, b, tmp)) { p.e = tmp[0]; p.n = tmp[1]; p.hasPos = true }
        }
        if (matchState == STATE_PLAYING && this.health > 0 && peers.isNotEmpty() && peers.values.all { it.health <= 0 }) {
            endMatch(true)
        }
    }

    override fun onClaim(id: String, claimId: Int, estDistM: Float, damage: Int, hitKind: Int, sigScore: Float) {
        val now = SystemClock.elapsedRealtime()
        val shooter = peers[id] ?: return
        if (matchState != STATE_PLAYING) {
            net.sendConfirm(id, claimId, 0, false, MatchNetwork.REASON_NOT_IN_MATCH); return
        }
        if (health <= 0) {
            net.sendConfirm(id, claimId, 0, false, MatchNetwork.REASON_DEAD); return
        }
        if (damage !in 1..DAMAGE || now - shooter.lastClaimMs < 180L) {
            net.sendConfirm(id, claimId, 0, false, MatchNetwork.REASON_RATE_LIMIT); return
        }
        shooter.lastClaimMs = now

        // Trust strong photo-signature matches even if indoor PDR drifted; otherwise verify cone loosely
        val trustedVisual = hitKind == HitResult.KIND_SIGNATURE && sigScore >= 0.56f
        var ok = true
        if (!trustedVisual) {
            readPose()
            if (pose.hasFix && shooter.hasPos) {
                val d = hypot(pose.eastM - shooter.e, pose.northM - shooter.n)
                val brg = Math.toDegrees(atan2(pose.eastM - shooter.e, pose.northM - shooter.n)).toFloat()
                var rel = (brg - shooter.heading) % 360f
                if (rel > 180f) rel -= 360f else if (rel < -180f) rel += 360f
                val err = pose.accuracyM + shooter.acc
                val slack = cam.horizontalFovDeg * 0.5f + Math.toDegrees(atan(err / max(d, 1.0))).toFloat() + 18f
                ok = abs(rel) <= slack && d <= 150.0
                if (ok && !estDistM.isNaN()) ok = estDistM >= d * 0.35 - err && estDistM <= d * 2.8 + err
            }
        }

        if (ok) {
            damageMe(damage)
            net.sendConfirm(id, claimId, damage, health == 0, MatchNetwork.REASON_OK)
            sendMyPose(health)
        } else {
            net.sendConfirm(id, claimId, 0, false, MatchNetwork.REASON_OFF_ANGLE)
        }
    }

    override fun onConfirm(id: String, claimId: Int, damage: Int, killed: Boolean, reason: Int) {
        if (matchState != STATE_PLAYING) return
        val p = peers[id]
        if (damage <= 0) {
            combatHint.text = when (reason) {
                MatchNetwork.REASON_NOT_IN_MATCH -> "Opponent isn't in match yet"
                MatchNetwork.REASON_OFF_ANGLE -> "Blocked: out of angle"
                else -> ""
            }
            return
        }
        hits++
        damageDealt += damage
        if (killed) sfx.playKill() else sfx.playHit()
        val vName = p?.name ?: "TARGET"
        val vColor = p?.accentColor ?: 0xFF00E5FF.toInt()
        hud.onHitDealt(damage, killed, vName, p?.avatar, vColor)
        combatHint.text = if (killed) "ELIMINATED ${vName.uppercase()}!" else "HIT ${vName.uppercase()}! -$damage"
        p?.let {
            it.health = (it.health - damage).coerceAtLeast(0)
            if (killed) it.health = 0
            oppWidgets[id]?.avatar?.setHealth(it.health / 100f)
        }
        if (health > 0 && peers.isNotEmpty() && peers.values.all { it.health <= 0 }) endMatch(true)
    }

    // ---------------------------------------------------------------- helpers

    private fun allocateSlot(): Int {
        for (i in 0 until LowLightHitDetector.MAX_OPPONENTS) {
            if (oppSlots[i] == null) return i
        }
        return -1
    }

    private fun showLinkStatus(msg: String) {
        if (msg == lastStatusNote) return
        lastStatusNote = msg
        linkStatus.text = msg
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

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun pillBg(fill: Int, stroke: Int, radiusDp: Float, strokeDp: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * dp
        setColor(fill)
        if (strokeDp > 0f) setStroke((strokeDp * dp).toInt(), stroke)
    }

    private fun ovalBg(fill: Int, stroke: Int, strokeDp: Float) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (strokeDp > 0f) setStroke((strokeDp * dp).toInt(), stroke)
    }

    private companion object {
        const val DAMAGE = 20
        const val COUNTDOWN_TOTAL_MS = 3000
        const val STATE_LOBBY = 0
        const val STATE_COUNTDOWN = 1
        const val STATE_PLAYING = 2
        const val STATE_RESULT = 3
        val COUNTDOWN_TOKEN = Any()
    }
}
