package com.example.lasertag.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Hardware-accelerated Light War AR HUD overlay (zero per-frame allocations in onDraw).
 * Features:
 *  - Neon player-colored tactical reticle with live target-lock ring & opponent name label
 *  - Laser beam tracer, hit/kill confirmation rings, floating damage popups, sparks/confetti
 *  - Photo hit-card toast popup when tagging a linked opponent (Light War AR / Beamster style)
 *  - Synced 3-2-1-GO match countdown
 *  - Scan-box framing guide during Lobby / opponent photo linking
 *  - Victory / Defeat animated overlay with REMATCH + LOBBY buttons
 */
class GameHudOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    class MatchStats(val shots: Int, val hits: Int, val damageDealt: Int, val survivalMs: Long) {
        val accuracyPct: Int get() = if (shots == 0) 0 else hits * 100 / shots
    }

    var shakeTarget: View? = null
    var onRematch: (() -> Unit)? = null
    var onBackToLobby: (() -> Unit)? = null
    var playerLaserColor: Int = 0xFF00E5FF.toInt()
    var particleLimit = 64
        set(v) {
            val clamped = v.coerceIn(8, MAX_PARTICLES)
            if (clamped < field) {
                for (i in clamped until MAX_PARTICLES) ptLife[i] = 0f
                ptHead %= clamped
            }
            field = clamped
        }

    // ---------------------------------------------------------------- resources
    private val dp = resources.displayMetrics.density
    private val sp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, resources.displayMetrics)
    private val reduceMotion =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
    private val canVibrate = vibrator?.hasVibrator() == true
    private val hitHaptic = VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
    private val dealHaptic = VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
    private val loseHaptic = VibrationEffect.createWaveform(longArrayOf(0, 60, 40, 160), -1)
    private val overshoot = OvershootInterpolator(1.6f)

    // ---------------------------------------------------------------- paints
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.6f * dp; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f * dp; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val lockLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; textSize = 12f * sp
        setShadowLayer(4f * dp, 0f, 1f * dp, Color.BLACK)
    }
    private val lockPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAA0C1320.toInt() }
    private val scanFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f * dp; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val popupPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; textSize = 26f * sp
        setShadowLayer(4f * dp, 0f, 1f * dp, Color.BLACK)
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val vignettePaint = Paint()
    private val scrimPaint = Paint().apply { color = 0xFF070B12.toInt() }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER; textSize = 44f * sp; color = Color.WHITE
    }
    private val countdownPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER; textSize = 84f * sp; color = Color.WHITE
        setShadowLayer(12f * dp, 0f, 0f, 0xFF00E5FF.toInt())
    }
    private val statPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 17f * sp; color = 0xFFE2E8F0.toInt()
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * dp
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; textSize = 16f * sp; color = Color.WHITE
    }
    private val laserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.6f * dp; style = Paint.Style.STROKE
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAA0C1320.toInt() }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        textSize = 10f * sp; color = 0xFF80DEEA.toInt()
    }
    private val hitCardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDD0B1220.toInt() }
    private val hitCardRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f * dp
    }
    private val hitCardImgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hitCardTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT; textSize = 14f * sp; color = Color.WHITE
    }
    private val hitCardSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT; textSize = 11f * sp
    }
    private val avatarMatrix = Matrix()
    private val rect = RectF()
    private val rematchRect = RectF()
    private val lobbyBtnRect = RectF()

    // ---------------------------------------------------------------- state
    private var insetTop = 0f
    private var insetBottom = 0f
    private var lastFrame = 0L

    private var healthTarget = 1f
    private var vignetteStart = -10_000L
    private var shakeStart = -10_000L
    private var laserStart = -10_000L
    private var kick = 0f
    private var hitFlash = 0f
    private var markerStart = -10_000L
    private var markerKill = false

    private var lockTarget = false
    private var lockStrength = 0f
    private var lockKind = 0
    private var lockLabel = ""
    private var lockAccent = 0xFF00E5FF.toInt()
    private var lockAnim = 0f

    private var lowLightMode = false
    private var matchActive = false
    private var showScanGuide = false

    // Hit card popup (shows tagged opponent's photo avatar!)
    private var hitCardStart = -10_000L
    private var hitCardText = ""
    private var hitCardSub = ""
    private var hitCardColor = 0xFF00E5FF.toInt()
    private var hitCardAvatar: Bitmap? = null
    private var hitCardShader: BitmapShader? = null

    // Countdown (3, 2, 1, GO!)
    private var countdownText = ""
    private var countdownStart = -10_000L

    private val popX = FloatArray(MAX_POPUPS)
    private val popY = FloatArray(MAX_POPUPS)
    private val popBorn = LongArray(MAX_POPUPS) { -10_000L }
    private val popLen = IntArray(MAX_POPUPS)
    private val popKill = BooleanArray(MAX_POPUPS)
    private val popChars = Array(MAX_POPUPS) { CharArray(8) }
    private var popHead = 0

    private val ptX = FloatArray(MAX_PARTICLES)
    private val ptY = FloatArray(MAX_PARTICLES)
    private val ptVX = FloatArray(MAX_PARTICLES)
    private val ptVY = FloatArray(MAX_PARTICLES)
    private val ptLife = FloatArray(MAX_PARTICLES)
    private val ptMax = FloatArray(MAX_PARTICLES)
    private val ptSize = FloatArray(MAX_PARTICLES)
    private val ptColor = IntArray(MAX_PARTICLES)
    private var ptHead = 0

    private var resultKind = RESULT_NONE
    private var resultTitle = ""
    private var resultStart = 0L
    private var statLines: Array<String> = emptyArray()
    private var rematchPressed = false
    private var lobbyPressed = false

    private var rng = 0x2545F491

    // ---------------------------------------------------------------- public API

    fun setMatchActive(active: Boolean) {
        if (matchActive == active) return
        matchActive = active
        invalidate()
    }

    fun setShowScanGuide(show: Boolean) {
        if (showScanGuide == show) return
        showScanGuide = show
        invalidate()
    }

    fun setLowLightMode(dark: Boolean) {
        if (lowLightMode == dark) return
        lowLightMode = dark
        invalidate()
    }

    fun setHealth(fraction: Float) {
        healthTarget = fraction.coerceIn(0f, 1f)
        invalidate()
    }

    fun showCountdown(label: String) {
        countdownText = label
        countdownStart = SystemClock.uptimeMillis()
        invalidate()
    }

    fun setTargetLock(locked: Boolean, strength: Float, kind: Int, label: String, accentColor: Int) {
        val s = strength.coerceIn(0f, 1f)
        if (locked == lockTarget && kind == lockKind && label == lockLabel && abs(s - lockStrength) < 0.05f) return
        lockTarget = locked
        lockStrength = s
        lockKind = kind
        lockLabel = label
        lockAccent = accentColor
        invalidate()
    }

    fun onPlayerDamaged(newHealthFraction: Float) {
        val now = SystemClock.uptimeMillis()
        healthTarget = newHealthFraction.coerceIn(0f, 1f)
        vignetteStart = now
        if (!reduceMotion) shakeStart = now
        safeVibrate(hitHaptic)
        invalidate()
    }

    fun onShotFired() {
        val now = SystemClock.uptimeMillis()
        kick = max(kick, 0.55f)
        laserStart = now
        val cx = width * 0.5f
        val by = height - insetBottom - 118f * dp
        spawn(cx, by, 7, 210f, -1.57f, 0.85f, playerLaserColor, 0.22f)
        invalidate()
    }

    fun onHitDealt(damage: Int, kill: Boolean, victimName: String, victimAvatar: Bitmap?, victimColor: Int) {
        val now = SystemClock.uptimeMillis()
        kick = 1f
        hitFlash = 1f
        markerStart = now
        markerKill = kill
        val cx = width * 0.5f
        val cy = height * 0.5f
        val slot = popHead; popHead = (popHead + 1) % MAX_POPUPS
        popX[slot] = cx + (rand() - 0.5f) * 64f * dp
        popY[slot] = cy - 34f * dp
        popBorn[slot] = now
        popKill[slot] = kill
        popLen[slot] = writeInt(damage, popChars[slot])
        spawn(
            cx, cy, if (kill) 24 else 11, if (kill) 310f else 250f, 0f, 6.283f,
            if (kill) 0xFFFF2D78.toInt() else victimColor, if (kill) 0.68f else 0.45f
        )

        // Photo hit-card popup!
        hitCardStart = now
        hitCardText = if (kill) "ELIMINATED" else "HIT  -$damage"
        hitCardSub = victimName.uppercase()
        hitCardColor = if (kill) 0xFFFF2D78.toInt() else victimColor
        if (victimAvatar !== hitCardAvatar) {
            hitCardAvatar = victimAvatar
            hitCardShader = victimAvatar?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            hitCardImgPaint.shader = hitCardShader
        }
        safeVibrate(if (kill) hitHaptic else dealHaptic)
        invalidate()
    }

    fun showVictory(stats: MatchStats) {
        matchActive = false
        showResult(RESULT_WIN, "VICTORY", stats)
        if (!reduceMotion) {
            spawn(width * 0.5f, height * 0.28f, 20, 290f, -1.57f, 2.3f, 0xFF00E676.toInt(), 1.0f)
            spawn(width * 0.5f, height * 0.28f, 14, 240f, -1.57f, 2.6f, 0xFFFFD600.toInt(), 0.9f)
        }
        safeVibrate(dealHaptic)
    }

    fun showDefeat(stats: MatchStats) {
        matchActive = false
        showResult(RESULT_LOSE, "DEFEATED", stats)
        if (!reduceMotion) {
            spawn(width * 0.5f, height * 0.28f, 20, 260f, 0f, 6.283f, 0xFFFF2D78.toInt(), 0.8f)
        }
        safeVibrate(loseHaptic)
    }

    fun reset() {
        resultKind = RESULT_NONE
        healthTarget = 1f
        vignetteStart = -10_000L; shakeStart = -10_000L; laserStart = -10_000L
        markerStart = -10_000L; hitCardStart = -10_000L; countdownStart = -10_000L
        kick = 0f; hitFlash = 0f
        lockTarget = false; lockStrength = 0f; lockKind = 0; lockLabel = ""; lockAnim = 0f
        for (i in 0 until MAX_POPUPS) popBorn[i] = -10_000L
        for (i in 0 until MAX_PARTICLES) ptLife[i] = 0f
        resetShake()
        invalidate()
    }

    // ---------------------------------------------------------------- layout

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            insetTop = bars.top.toFloat(); insetBottom = bars.bottom.toFloat()
            invalidate()
            insets
        }
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        resetShake()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        vignettePaint.shader = RadialGradient(
            w / 2f, h / 2f, hypot(w.toFloat(), h.toFloat()) / 2f,
            intArrayOf(0x00FF1A1A, 0x00FF1A1A, 0xE6FF1744.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
    }

    // ---------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
        lastFrame = now
        var animating = false

        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        // ---- Lobby / photo framing brackets (helps align player when snapping/scanning) ----
        if (showScanGuide && resultKind == RESULT_NONE && !matchActive) {
            val fw = w * 0.56f
            val fh = h * 0.36f
            val fx0 = cx - fw * 0.5f; val fx1 = cx + fw * 0.5f
            val fy0 = h * 0.14f; val fy1 = fy0 + fh
            val arm = 24f * dp
            scanFramePaint.color = playerLaserColor
            scanFramePaint.alpha = 185
            canvas.drawLine(fx0, fy0, fx0 + arm, fy0, scanFramePaint)
            canvas.drawLine(fx0, fy0, fx0, fy0 + arm, scanFramePaint)
            canvas.drawLine(fx1 - arm, fy0, fx1, fy0, scanFramePaint)
            canvas.drawLine(fx1, fy0, fx1, fy0 + arm, scanFramePaint)
            canvas.drawLine(fx0, fy1 - arm, fx0, fy1, scanFramePaint)
            canvas.drawLine(fx0, fy1, fx0 + arm, fy1, scanFramePaint)
            canvas.drawLine(fx1, fy1 - arm, fx1, fy1, scanFramePaint)
            canvas.drawLine(fx1 - arm, fy1, fx1, fy1, scanFramePaint)
        }

        // ---- In-match HUD ----
        if (matchActive || resultKind != RESULT_NONE) {
            // Subtle low-light pill below top bar
            if (lowLightMode && resultKind == RESULT_NONE) {
                val pillW = 74f * dp; val pillH = 16f * dp
                val pTop = insetTop + 68f * dp
                rect.set(cx - pillW * 0.5f, pTop, cx + pillW * 0.5f, pTop + pillH)
                canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, badgeBgPaint)
                canvas.drawText(LOW_LIGHT_LABEL, cx, pTop + 11.5f * dp, badgeTextPaint)
            }

            // Laser tracer beam
            val lAge = now - laserStart
            if (lAge in 0 until LASER_MS) {
                animating = true
                val f = 1f - lAge / LASER_MS.toFloat()
                val by = h - insetBottom - 118f * dp
                laserPaint.strokeWidth = 7f * dp * f
                laserPaint.color = playerLaserColor
                laserPaint.alpha = (165 * f).toInt()
                canvas.drawLine(cx, by, cx, cy, laserPaint)
                laserPaint.strokeWidth = 2.2f * dp * f
                laserPaint.color = Color.WHITE
                laserPaint.alpha = (240 * f).toInt()
                canvas.drawLine(cx, by, cx, cy, laserPaint)
            }

            // Crosshair + target lock indicator
            if (resultKind == RESULT_NONE) {
                kick = max(0f, kick - dt * 5f)
                hitFlash = max(0f, hitFlash - dt * 4f)
                val lockGoal = if (lockTarget) lockStrength.coerceIn(0.55f, 1f) else if (lockKind != 0) lockStrength * 0.45f else 0f
                lockAnim += (lockGoal - lockAnim) * min(1f, dt * 16f)
                if (kick > 0f || hitFlash > 0f || abs(lockGoal - lockAnim) > 0.01f) animating = true

                val gap = (8f - 2.6f * lockAnim) * dp + 15f * dp * kick
                val len = (11f + 3f * lockAnim) * dp
                val targetCol = when (lockKind) {
                    4 -> lockAccent             // linked player photo signature match
                    3 -> 0xFF00E676.toInt()     // body pose
                    2 -> 0xFFFFC107.toInt()     // dark motion silhouette
                    1 -> 0xFF00E5FF.toInt()     // bright marker / LED
                    else -> Color.WHITE
                }
                val baseCol = ColorUtils.blendARGB(Color.WHITE, targetCol, lockAnim)
                crossPaint.color = ColorUtils.blendARGB(baseCol, 0xFFFF2D78.toInt(), hitFlash)
                canvas.drawLine(cx - gap - len, cy, cx - gap, cy, crossPaint)
                canvas.drawLine(cx + gap, cy, cx + gap + len, cy, crossPaint)
                canvas.drawLine(cx, cy - gap - len, cx, cy - gap, crossPaint)
                canvas.drawLine(cx, cy + gap, cx, cy + gap + len, crossPaint)
                dotPaint.color = crossPaint.color
                canvas.drawCircle(cx, cy, (2f + 1f * lockAnim) * dp, dotPaint)

                if (lockTarget && lockAnim > 0.2f) {
                    ringPaint.color = targetCol
                    ringPaint.alpha = (180 * lockAnim).toInt()
                    val r = 28f * dp - 6f * dp * lockAnim
                    canvas.drawCircle(cx, cy, r, ringPaint)
                    if (lockLabel.isNotEmpty()) {
                        val lw = max(68f * dp, lockLabelPaint.measureText(lockLabel) + 18f * dp)
                        val ly = cy + r + 10f * dp
                        rect.set(cx - lw * 0.5f, ly, cx + lw * 0.5f, ly + 20f * dp)
                        lockPillPaint.alpha = (195 * lockAnim).toInt()
                        canvas.drawRoundRect(rect, 10f * dp, 10f * dp, lockPillPaint)
                        lockLabelPaint.color = targetCol
                        lockLabelPaint.alpha = (255 * lockAnim).toInt()
                        canvas.drawText(lockLabel, cx, ly + 14f * dp, lockLabelPaint)
                    }
                }
            }
        }

        // ---- Hit marker + expanding confirmation ring ----
        val mAge = now - markerStart
        if (mAge in 0 until HIT_MARKER_MS) {
            animating = true
            val t = mAge / HIT_MARKER_MS.toFloat()
            val a = 1f - t
            val inner = (8f + 7f * t) * dp
            val outer = inner + 10f * dp
            markerPaint.color = if (markerKill) 0xFFFF2D78.toInt() else Color.WHITE
            markerPaint.alpha = (255 * a).toInt()
            val k = 0.7071f
            canvas.drawLine(cx - inner * k, cy - inner * k, cx - outer * k, cy - outer * k, markerPaint)
            canvas.drawLine(cx + inner * k, cy - inner * k, cx + outer * k, cy - outer * k, markerPaint)
            canvas.drawLine(cx - inner * k, cy + inner * k, cx - outer * k, cy + outer * k, markerPaint)
            canvas.drawLine(cx + inner * k, cy + inner * k, cx + outer * k, cy + outer * k, markerPaint)
            ringPaint.color = if (markerKill) 0xFFFF2D78.toInt() else 0xFFFFD600.toInt()
            ringPaint.alpha = (210 * a).toInt()
            canvas.drawCircle(cx, cy, (14f + 32f * t) * dp, ringPaint)
            if (markerKill) {
                ringPaint.alpha = (150 * a).toInt()
                canvas.drawCircle(cx, cy, (22f + 50f * t) * dp, ringPaint)
            }
        }

        // ---- Photo hit-card popup ----
        val hcAge = now - hitCardStart
        if (hcAge in 0 until HIT_CARD_MS) {
            animating = true
            val t = hcAge / HIT_CARD_MS.toFloat()
            val alpha = if (t < 0.15f) t / 0.15f else if (t > 0.75f) (1f - t) / 0.25f else 1f
            val slide = if (t < 0.15f) (1f - t / 0.15f) * 14f * dp else 0f
            val cw = 166f * dp; val ch = 46f * dp
            val top = insetTop + 88f * dp - slide
            rect.set(cx - cw * 0.5f, top, cx + cw * 0.5f, top + ch)
            hitCardBgPaint.alpha = (220 * alpha).toInt()
            canvas.drawRoundRect(rect, ch * 0.5f, ch * 0.5f, hitCardBgPaint)
            hitCardRingPaint.color = hitCardColor
            hitCardRingPaint.alpha = (255 * alpha).toInt()
            canvas.drawRoundRect(rect, ch * 0.5f, ch * 0.5f, hitCardRingPaint)

            val avR = 17f * dp
            val avCx = rect.left + 23f * dp
            val avCy = rect.centerY()
            val bmp = hitCardAvatar
            if (bmp != null && hitCardShader != null) {
                val sc = max(avR * 2f / bmp.width, avR * 2f / bmp.height)
                avatarMatrix.setScale(sc, sc)
                avatarMatrix.postTranslate(avCx - bmp.width * sc * 0.5f, avCy - bmp.height * sc * 0.5f)
                hitCardShader!!.setLocalMatrix(avatarMatrix)
                hitCardImgPaint.alpha = (255 * alpha).toInt()
                canvas.drawCircle(avCx, avCy, avR, hitCardImgPaint)
            } else {
                hitCardRingPaint.alpha = (180 * alpha).toInt()
                canvas.drawCircle(avCx, avCy, avR, hitCardRingPaint)
            }
            canvas.drawCircle(avCx, avCy, avR, hitCardRingPaint)
            hitCardTextPaint.color = hitCardColor
            hitCardTextPaint.alpha = (255 * alpha).toInt()
            canvas.drawText(hitCardText, rect.left + 48f * dp, rect.top + 20f * dp, hitCardTextPaint)
            hitCardSubPaint.color = Color.WHITE
            hitCardSubPaint.alpha = (230 * alpha).toInt()
            canvas.drawText(hitCardSub, rect.left + 48f * dp, rect.top + 35f * dp, hitCardSubPaint)
        }

        // ---- Floating damage numbers ----
        for (i in 0 until MAX_POPUPS) {
            val age = now - popBorn[i]
            if (age < 0 || age >= POPUP_MS) continue
            animating = true
            val t = age / POPUP_MS.toFloat()
            val pop = if (t < 0.15f) 0.6f + 0.6f * (t / 0.15f) else 1.2f - 0.2f * min(1f, (t - 0.15f) / 0.2f)
            popupPaint.color = if (popKill[i]) 0xFFFF2D78.toInt() else 0xFFFFD600.toInt()
            popupPaint.alpha = (255 * (1f - t * t)).toInt()
            canvas.save()
            canvas.scale(pop, pop, popX[i], popY[i] - 66f * dp * t)
            canvas.drawText(popChars[i], 0, popLen[i], popX[i], popY[i] - 66f * dp * t, popupPaint)
            canvas.restore()
        }

        // ---- Particles ----
        val limit = particleLimit
        for (i in 0 until limit) {
            if (ptLife[i] <= 0f) continue
            ptLife[i] -= dt
            if (ptLife[i] <= 0f) continue
            animating = true
            ptVY[i] += 520f * dp * dt
            ptX[i] += ptVX[i] * dt
            ptY[i] += ptVY[i] * dt
            val f = ptLife[i] / ptMax[i]
            particlePaint.color = ptColor[i]
            particlePaint.alpha = (255 * f).toInt()
            canvas.drawCircle(ptX[i], ptY[i], ptSize[i] * (0.4f + 0.6f * f), particlePaint)
        }

        // ---- Damage vignette + low-HP pulse + camera shake ----
        val vAge = now - vignetteStart
        var vigAlpha = 0f
        if (vAge in 0 until VIGNETTE_MS) {
            animating = true
            val a = 1f - vAge / VIGNETTE_MS.toFloat()
            vigAlpha = a * a
        }
        if (matchActive && resultKind == RESULT_NONE && healthTarget <= 0.25f && healthTarget > 0f) {
            animating = true
            vigAlpha = max(vigAlpha, 0.20f + 0.28f * (0.5f + 0.5f * sin(now * 0.0065f)))
        }
        if (vigAlpha > 0f) {
            vignettePaint.alpha = (255 * vigAlpha).toInt()
            canvas.drawRect(0f, 0f, w, h, vignettePaint)
        }

        val sAge = now - shakeStart
        val target = shakeTarget
        if (sAge in 0 until SHAKE_MS) {
            animating = true
            val d = 1f - sAge / SHAKE_MS.toFloat()
            val amp = 9f * dp * d * d
            val tt = sAge.toFloat()
            target?.apply {
                translationX = sin(tt * 0.11f) * amp
                translationY = sin(tt * 0.17f + 1.3f) * amp
                scaleX = 1.04f; scaleY = 1.04f
            }
        } else if (target != null && (target.scaleX != 1f || target.translationX != 0f)) {
            resetShake()
        }

        // ---- Synced 3-2-1-GO countdown ----
        val cdAge = now - countdownStart
        if (cdAge in 0 until COUNTDOWN_MS && countdownText.isNotEmpty()) {
            animating = true
            val t = cdAge / COUNTDOWN_MS.toFloat()
            val s = overshoot.getInterpolation(min(1f, t / 0.35f)) * (1f + 0.12f * t)
            countdownPaint.color = if (countdownText == "GO!") 0xFF00E676.toInt() else Color.WHITE
            countdownPaint.alpha = (255 * (1f - t * t)).toInt()
            canvas.save()
            canvas.scale(s, s, cx, cy)
            canvas.drawText(countdownText, cx, cy + 28f * dp, countdownPaint)
            canvas.restore()
        }

        // ---- Victory / Defeat overlay ----
        if (resultKind != RESULT_NONE) {
            val t = (now - resultStart).toFloat()
            if (t < RESULT_ANIM_MS || rematchPressed || lobbyPressed) animating = true

            scrimPaint.alpha = (0.82f * 255 * min(1f, t / 320f)).toInt()
            canvas.drawRect(0f, 0f, w, h, scrimPaint)

            val accent = if (resultKind == RESULT_WIN) 0xFF00E676.toInt() else 0xFFFF2D78.toInt()
            val s = overshoot.getInterpolation(min(1f, t / 420f))
            titlePaint.color = accent
            titlePaint.alpha = (255 * min(1f, t / 200f)).toInt()
            canvas.save()
            canvas.scale(s, s, cx, h * 0.27f)
            canvas.drawText(resultTitle, cx, h * 0.27f, titlePaint)
            canvas.restore()

            for (i in statLines.indices) {
                val st = ((t - 300f - i * 110f) / 240f).coerceIn(0f, 1f)
                statPaint.alpha = (255 * st).toInt()
                canvas.drawText(statLines[i], cx, h * 0.39f + i * 34f * dp + (1f - st) * 14f * dp, statPaint)
            }

            val bt = ((t - 760f) / 240f).coerceIn(0f, 1f)
            val btnTop = h * 0.39f + 4 * 34f * dp + 24f * dp
            rematchRect.set(cx - 122f * dp, btnTop, cx + 122f * dp, btnTop + 54f * dp)
            btnPaint.color = if (rematchPressed) ColorUtils.blendARGB(accent, Color.BLACK, 0.3f) else accent
            btnPaint.alpha = (255 * bt).toInt()
            canvas.drawRoundRect(rematchRect, 27f * dp, 27f * dp, btnPaint)
            btnTextPaint.color = 0xFF071019.toInt()
            btnTextPaint.alpha = (255 * bt).toInt()
            canvas.drawText("REMATCH", cx, rematchRect.centerY() + 6f * dp, btnTextPaint)

            val lTop = btnTop + 68f * dp
            lobbyBtnRect.set(cx - 122f * dp, lTop, cx + 122f * dp, lTop + 48f * dp)
            btnPaint.color = if (lobbyPressed) 0xFF263244.toInt() else 0xFF141C2A.toInt()
            btnPaint.alpha = (235 * bt).toInt()
            canvas.drawRoundRect(lobbyBtnRect, 24f * dp, 24f * dp, btnPaint)
            btnStrokePaint.color = 0xFF475569.toInt()
            btnStrokePaint.alpha = (255 * bt).toInt()
            canvas.drawRoundRect(lobbyBtnRect, 24f * dp, 24f * dp, btnStrokePaint)
            btnTextPaint.color = Color.WHITE
            btnTextPaint.alpha = (255 * bt).toInt()
            canvas.drawText("BACK TO LOBBY", cx, lobbyBtnRect.centerY() + 6f * dp, btnTextPaint)
        }

        if (animating) postInvalidateOnAnimation()
    }

    // ---------------------------------------------------------------- touch (result screen only)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (resultKind == RESULT_NONE) return false
        if (SystemClock.uptimeMillis() - resultStart < 760L) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                rematchPressed = rematchRect.contains(e.x, e.y)
                lobbyPressed = !rematchPressed && lobbyBtnRect.contains(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                rematchPressed = rematchPressed && rematchRect.contains(e.x, e.y)
                lobbyPressed = lobbyPressed && lobbyBtnRect.contains(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val fireRematch = rematchPressed && rematchRect.contains(e.x, e.y)
                val fireLobby = lobbyPressed && lobbyBtnRect.contains(e.x, e.y)
                rematchPressed = false
                lobbyPressed = false
                invalidate()
                if (fireRematch) { performClick(); onRematch?.invoke() }
                else if (fireLobby) { performClick(); onBackToLobby?.invoke() }
            }
            MotionEvent.ACTION_CANCEL -> {
                rematchPressed = false; lobbyPressed = false; invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // ---------------------------------------------------------------- helpers

    private fun safeVibrate(effect: VibrationEffect) {
        if (!canVibrate) return
        try { vibrator?.vibrate(effect) } catch (_: Exception) { }
    }

    private fun showResult(kind: Int, title: String, s: MatchStats) {
        val secs = s.survivalMs / 1000
        resultTitle = title
        statLines = arrayOf(
            "Hits landed   ${s.hits}",
            "Accuracy   ${s.accuracyPct}%",
            "Damage dealt   ${s.damageDealt}",
            "Survived   ${secs / 60}:${(secs % 60).toString().padStart(2, '0')}"
        )
        resultKind = kind
        resultStart = SystemClock.uptimeMillis()
        rematchPressed = false
        lobbyPressed = false
        invalidate()
    }

    private fun resetShake() {
        shakeTarget?.apply { translationX = 0f; translationY = 0f; scaleX = 1f; scaleY = 1f }
    }

    private fun spawn(x: Float, y: Float, count: Int, speedDp: Float, angle: Float, spread: Float, color: Int, life: Float) {
        val limit = particleLimit
        repeat(count) {
            val i = ptHead; ptHead = (ptHead + 1) % limit
            val a = angle + (rand() - 0.5f) * spread
            val v = speedDp * dp * (0.4f + 0.6f * rand())
            ptX[i] = x; ptY[i] = y
            ptVX[i] = cos(a) * v
            ptVY[i] = sin(a) * v
            ptLife[i] = life * (0.6f + 0.4f * rand()); ptMax[i] = life
            ptSize[i] = (2.2f + 2.6f * rand()) * dp
            ptColor[i] = color
        }
    }

    private fun rand(): Float {
        rng = rng xor (rng shl 13); rng = rng xor (rng ushr 17); rng = rng xor (rng shl 5)
        return (rng and 0x7FFFFF) / 8388608f
    }

    private fun writeInt(value: Int, dst: CharArray): Int {
        var v = value.coerceIn(0, 9_999_999)
        if (v == 0) { dst[0] = '0'; return 1 }
        var len = 0; var t = v
        while (t > 0) { len++; t /= 10 }
        var i = len - 1
        while (v > 0) { dst[i--] = '0' + (v % 10); v /= 10 }
        return len
    }

    private companion object {
        const val MAX_POPUPS = 16
        const val MAX_PARTICLES = 128
        const val HIT_MARKER_MS = 240L
        const val HIT_CARD_MS = 1050L
        const val LASER_MS = 115L
        const val POPUP_MS = 780L
        const val VIGNETTE_MS = 450L
        const val SHAKE_MS = 260L
        const val COUNTDOWN_MS = 850L
        const val RESULT_ANIM_MS = 1200f
        const val RESULT_NONE = 0
        const val RESULT_WIN = 1
        const val RESULT_LOSE = 2
        const val LOW_LIGHT_LABEL = "LOW LIGHT"
    }
}
