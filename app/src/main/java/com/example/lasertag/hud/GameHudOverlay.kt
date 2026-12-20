package com.example.lasertag.hud

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * One hardware-accelerated View draws the whole HUD. Rules that keep it jank-free on a Mali-G52:
 *  - onDraw allocates nothing: paints, rects, shaders, effects, popup text buffers and particles are pre-built.
 *  - It only requests another frame (postInvalidateOnAnimation) while something is animating,
 *    so an idle HUD costs 0 draws.
 *  - Camera shake moves the PreviewView's translation (a GPU transform), not the HUD pixels.
 *  - One full-screen vignette gradient, one alpha change. No blur, no layers, no bitmaps.
 *
 * Place it above PreviewView in a FrameLayout. It only intercepts touches while a result screen is up.
 */
class GameHudOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    class MatchStats(val shots: Int, val hits: Int, val damageDealt: Int, val survivalMs: Long) {
        val accuracyPct: Int get() = if (shots == 0) 0 else hits * 100 / shots
    }

    /** Set to the PreviewView so it can be shaken. */
    var shakeTarget: View? = null
    var onRematch: (() -> Unit)? = null
    /** From QualityTier.maxParticles. */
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
    private val hitHaptic = VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK) // API 29
    private val dealHaptic = VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
    private val loseHaptic = VibrationEffect.createWaveform(longArrayOf(0, 60, 40, 160), -1)

    private val overshoot = OvershootInterpolator(1.6f)

    // ---------------------------------------------------------------- paints / shapes
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * dp; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f * dp; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }
    private val barLagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; textSize = 24f * sp
        setShadowLayer(3f * dp, 0f, 1f * dp, 0xFF000000.toInt())
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val vignettePaint = Paint()
    private val scrimPaint = Paint().apply { color = Color.BLACK }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER; textSize = 44f * sp; color = Color.WHITE
    }
    private val statPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 18f * sp; color = Color.WHITE
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; textSize = 18f * sp; color = Color.WHITE
    }
    private val laserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88111827.toInt()
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        textSize = 10f * sp; color = 0xFF80DEEA.toInt()
    }
    private val rect = RectF()
    private val btnRect = RectF()

    // ---------------------------------------------------------------- animation state
    private var insetTop = 0f
    private var insetBottom = 0f
    private var lastFrame = 0L

    private var healthTarget = 1f
    private var healthShown = 1f
    private var healthLag = 1f

    private var vignetteStart = -10_000L
    private var shakeStart = -10_000L
    private var laserStart = -10_000L
    private var kick = 0f            // crosshair expansion
    private var hitFlash = 0f        // crosshair colour flash
    private var markerStart = -10_000L
    private var markerKill = false

    private var lockTarget = false
    private var lockStrength = 0f
    private var lockKind = 0         // 1 = marker blob, 2 = motion, 3 = body
    private var lockAnim = 0f
    private var lowLightMode = false
    private var matchActive = false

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
    private var resultStart = 0L
    private var statLines: Array<String> = emptyArray()
    private var btnPressed = false

    private var rng = 0x2545F491

    // ---------------------------------------------------------------- public API (any UI-thread caller)

    /** Plain health update, no damage feedback (heal, respawn, initial value). */
    fun setHealth(fraction: Float) {
        healthTarget = fraction.coerceIn(0f, 1f)
        if (healthTarget > healthShown) { healthShown = healthTarget; healthLag = healthTarget }
        invalidate()
    }

    fun setMatchActive(active: Boolean) {
        if (matchActive == active) return
        matchActive = active
        invalidate()
    }

    fun setLowLightMode(dark: Boolean) {
        if (lowLightMode == dark) return
        lowLightMode = dark
        invalidate()
    }

    /** Updates reticle lock state (only invalidates on visible change so idle HUD costs 0 draws). */
    fun setTargetLock(locked: Boolean, strength: Float, kind: Int) {
        val s = strength.coerceIn(0f, 1f)
        if (locked == lockTarget && kind == lockKind && abs(s - lockStrength) < 0.05f) return
        lockTarget = locked
        lockStrength = s
        lockKind = kind
        invalidate()
    }

    /** Player was hit: vignette + shake + haptic + bar drop. */
    fun onPlayerDamaged(newHealthFraction: Float) {
        val now = SystemClock.uptimeMillis()
        healthTarget = newHealthFraction.coerceIn(0f, 1f)
        vignetteStart = now
        if (!reduceMotion) shakeStart = now
        safeVibrate(hitHaptic)
        invalidate()
    }

    /** Local shot fired (muzzle sparks + laser beam tracer + crosshair kick). */
    fun onShotFired() {
        val now = SystemClock.uptimeMillis()
        kick = max(kick, 0.55f)
        laserStart = now
        val cx = width * 0.5f
        val by = height - insetBottom - 96f * dp
        spawn(cx, by, 6, 200f, -1.57f, 0.85f, 0xFFFFD54F.toInt(), 0.20f)
        invalidate()
    }

    /** Local hit landed on an enemy. */
    fun onHitDealt(damage: Int, kill: Boolean) {
        val now = SystemClock.uptimeMillis()
        kick = 1f
        hitFlash = 1f
        markerStart = now
        markerKill = kill
        val cx = width * 0.5f
        val cy = height * 0.5f
        val slot = popHead; popHead = (popHead + 1) % MAX_POPUPS
        popX[slot] = cx + (rand() - 0.5f) * 60f * dp
        popY[slot] = cy - 28f * dp
        popBorn[slot] = now
        popKill[slot] = kill
        popLen[slot] = writeInt(damage, popChars[slot])
        spawn(cx, cy, if (kill) 22 else 10, if (kill) 300f else 240f, 0f, 6.283f,
            if (kill) 0xFFFF5252.toInt() else 0xFFFFEB3B.toInt(), if (kill) 0.65f else 0.45f)
        safeVibrate(if (kill) hitHaptic else dealHaptic)
        invalidate()
    }

    fun showVictory(stats: MatchStats) {
        matchActive = false
        showResult(RESULT_WIN, "VICTORY", stats)
        if (!reduceMotion) {
            val cx = width * 0.5f
            val cy = height * 0.30f
            spawn(cx, cy, 18, 280f, -1.57f, 2.2f, 0xFF00E676.toInt(), 0.95f)
            spawn(cx, cy, 14, 240f, -1.57f, 2.5f, 0xFFFFD54F.toInt(), 0.85f)
        }
        safeVibrate(dealHaptic)
    }

    fun showDefeat(stats: MatchStats) {
        matchActive = false
        showResult(RESULT_LOSE, "DEFEATED", stats)
        if (!reduceMotion) {
            val cx = width * 0.5f
            val cy = height * 0.30f
            spawn(cx, cy, 18, 260f, 0f, 6.283f, 0xFFFF1744.toInt(), 0.75f)
        }
        safeVibrate(loseHaptic)
    }

    /** Hide the result screen and restore full health for a rematch. */
    fun reset() {
        resultKind = RESULT_NONE
        healthTarget = 1f; healthShown = 1f; healthLag = 1f
        vignetteStart = -10_000L; shakeStart = -10_000L; laserStart = -10_000L
        markerStart = -10_000L; kick = 0f; hitFlash = 0f
        lockTarget = false; lockStrength = 0f; lockKind = 0; lockAnim = 0f
        for (i in 0 until MAX_POPUPS) popBorn[i] = -10_000L
        for (i in 0 until MAX_PARTICLES) ptLife[i] = 0f
        resetShake()
        invalidate()
    }

    // ---------------------------------------------------------------- lifecycle / layout

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Edge-to-edge is enforced on API 36: keep HUD out of the status bar / cutout / gesture area.
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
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
            intArrayOf(0x00FF1A1A, 0x00FF1A1A, 0xE6FF1A1A.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
        lastFrame = now
        var animating = false

        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        // ---- health bar (eased, with a white "lag" trail) ----
        healthShown += (healthTarget - healthShown) * min(1f, dt * 14f)
        if (healthLag > healthShown) healthLag = max(healthShown, healthLag - dt * 0.35f) else healthLag = healthShown
        if (abs(healthTarget - healthShown) > 0.002f || healthLag > healthShown + 0.002f) animating = true

        val barW = w * 0.42f
        val barH = 10f * dp
        val bTop = insetTop + 12f * dp
        rect.set(cx - barW / 2, bTop, cx + barW / 2, bTop + barH)
        canvas.drawRoundRect(rect, barH / 2, barH / 2, barBgPaint)
        rect.right = rect.left + barW * healthLag
        canvas.drawRoundRect(rect, barH / 2, barH / 2, barLagPaint)
        rect.right = cx - barW / 2 + barW * healthShown
        barPaint.color = ColorUtils.blendARGB(0xFFE53935.toInt(), 0xFF43A047.toInt(), healthShown)
        canvas.drawRoundRect(rect, barH / 2, barH / 2, barPaint)

        // ---- subtle low-light badge ----
        if (lowLightMode && resultKind == RESULT_NONE) {
            val pillW = 72f * dp
            val pillH = 16f * dp
            val pTop = bTop + barH + 6f * dp
            rect.set(cx - pillW * 0.5f, pTop, cx + pillW * 0.5f, pTop + pillH)
            canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, badgeBgPaint)
            canvas.drawText(LOW_LIGHT_LABEL, cx, pTop + 11.5f * dp, badgeTextPaint)
        }

        // ---- laser beam tracer ----
        val lAge = now - laserStart
        if (lAge in 0 until LASER_MS) {
            animating = true
            val f = 1f - lAge / LASER_MS.toFloat()
            val by = h - insetBottom - 96f * dp
            laserPaint.strokeWidth = 6f * dp * f
            laserPaint.color = 0xFFFF1744.toInt()
            laserPaint.alpha = (150 * f).toInt()
            canvas.drawLine(cx, by, cx, cy, laserPaint)
            laserPaint.strokeWidth = 2f * dp * f
            laserPaint.color = 0xFFFFEBEE.toInt()
            laserPaint.alpha = (230 * f).toInt()
            canvas.drawLine(cx, by, cx, cy, laserPaint)
        }

        // ---- crosshair + target lock indicator ----
        kick = max(0f, kick - dt * 5f)
        hitFlash = max(0f, hitFlash - dt * 4f)
        val lockGoal = if (lockTarget) lockStrength.coerceIn(0.5f, 1f) else if (lockKind != 0) lockStrength * 0.45f else 0f
        lockAnim += (lockGoal - lockAnim) * min(1f, dt * 16f)
        if (kick > 0f || hitFlash > 0f || abs(lockGoal - lockAnim) > 0.01f) animating = true
        val gap = (6f - 2.2f * lockAnim) * dp + 14f * dp * kick
        val len = (10f + 2f * lockAnim) * dp
        val lockColor = when (lockKind) {
            3 -> 0xFF00E676.toInt()   // body pose lock
            2 -> 0xFFFFC107.toInt()   // dim moving target lock
            1 -> 0xFF00E5FF.toInt()   // bright marker / LED lock
            else -> Color.WHITE
        }
        val aimColor = ColorUtils.blendARGB(Color.WHITE, lockColor, lockAnim)
        crossPaint.color = ColorUtils.blendARGB(aimColor, 0xFFFF3B30.toInt(), hitFlash)
        canvas.drawLine(cx - gap - len, cy, cx - gap, cy, crossPaint)
        canvas.drawLine(cx + gap, cy, cx + gap + len, cy, crossPaint)
        canvas.drawLine(cx, cy - gap - len, cx, cy - gap, crossPaint)
        canvas.drawLine(cx, cy + gap, cx, cy + gap + len, crossPaint)
        dotPaint.color = crossPaint.color
        canvas.drawCircle(cx, cy, (1.6f + 0.8f * lockAnim) * dp, dotPaint)
        if (lockTarget && resultKind == RESULT_NONE) {
            ringPaint.color = lockColor
            ringPaint.alpha = (160 * lockAnim).toInt()
            canvas.drawCircle(cx, cy, 20f * dp - 4f * dp * lockAnim, ringPaint)
        }

        // ---- hit marker (four diagonal ticks + confirmation ring) ----
        val mAge = now - markerStart
        if (mAge in 0 until HIT_MARKER_MS) {
            animating = true
            val t = mAge / HIT_MARKER_MS.toFloat()
            val a = 1f - t
            val inner = (8f + 6f * t) * dp
            val outer = inner + 9f * dp
            markerPaint.color = if (markerKill) 0xFFFF1744.toInt() else Color.WHITE
            markerPaint.alpha = (255 * a).toInt()
            val k = 0.7071f
            canvas.drawLine(cx - inner * k, cy - inner * k, cx - outer * k, cy - outer * k, markerPaint)
            canvas.drawLine(cx + inner * k, cy - inner * k, cx + outer * k, cy - outer * k, markerPaint)
            canvas.drawLine(cx - inner * k, cy + inner * k, cx - outer * k, cy + outer * k, markerPaint)
            canvas.drawLine(cx + inner * k, cy + inner * k, cx + outer * k, cy + outer * k, markerPaint)
            ringPaint.color = if (markerKill) 0xFFFF1744.toInt() else 0xFFFFEB3B.toInt()
            ringPaint.alpha = (200 * a).toInt()
            canvas.drawCircle(cx, cy, (14f + 26f * t) * dp, ringPaint)
            if (markerKill) {
                ringPaint.alpha = (140 * a).toInt()
                canvas.drawCircle(cx, cy, (22f + 42f * t) * dp, ringPaint)
            }
        }

        // ---- floating damage numbers ----
        for (i in 0 until MAX_POPUPS) {
            val age = now - popBorn[i]
            if (age < 0 || age >= POPUP_MS) continue
            animating = true
            val t = age / POPUP_MS.toFloat()
            val pop = if (t < 0.15f) 0.6f + 0.6f * (t / 0.15f) else 1.2f - 0.2f * min(1f, (t - 0.15f) / 0.2f)
            popupPaint.color = if (popKill[i]) 0xFFFF5252.toInt() else 0xFFFFEB3B.toInt()
            popupPaint.alpha = (255 * (1f - t * t)).toInt()
            canvas.save()
            canvas.scale(pop, pop, popX[i], popY[i] - 64f * dp * t)
            canvas.drawText(popChars[i], 0, popLen[i], popX[i], popY[i] - 64f * dp * t, popupPaint)
            canvas.restore()
        }

        // ---- particles ----
        val limit = particleLimit
        for (i in 0 until limit) {
            if (ptLife[i] <= 0f) continue
            ptLife[i] -= dt
            if (ptLife[i] <= 0f) continue
            animating = true
            ptVY[i] += 520f * dp * dt          // gravity
            ptX[i] += ptVX[i] * dt
            ptY[i] += ptVY[i] * dt
            val f = ptLife[i] / ptMax[i]
            particlePaint.color = ptColor[i]
            particlePaint.alpha = (255 * f).toInt()
            canvas.drawCircle(ptX[i], ptY[i], ptSize[i] * (0.4f + 0.6f * f), particlePaint)
        }

        // ---- damage vignette + low-health pulse + camera shake ----
        val vAge = now - vignetteStart
        var vigAlpha = 0f
        if (vAge in 0 until VIGNETTE_MS) {
            animating = true
            val a = 1f - vAge / VIGNETTE_MS.toFloat()
            vigAlpha = a * a
        }
        if (matchActive && resultKind == RESULT_NONE && healthTarget <= 0.25f && healthTarget > 0f) {
            animating = true
            val pulse = 0.5f + 0.5f * sin(now * 0.006f)
            vigAlpha = max(vigAlpha, 0.22f + 0.26f * pulse)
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
                scaleX = 1.04f; scaleY = 1.04f      // hide the edges revealed by the translation
            }
        } else if (target != null && (target.scaleX != 1f || target.translationX != 0f)) {
            resetShake()
        }

        // ---- win / lose overlay ----
        if (resultKind != RESULT_NONE) {
            val t = (now - resultStart).toFloat()
            if (t < RESULT_ANIM_MS || btnPressed) animating = true

            scrimPaint.alpha = (0.78f * 255 * min(1f, t / 350f)).toInt()
            canvas.drawRect(0f, 0f, w, h, scrimPaint)

            val accent = if (resultKind == RESULT_WIN) 0xFF00E676.toInt() else 0xFFFF1744.toInt()
            val s = overshoot.getInterpolation(min(1f, t / 450f))
            titlePaint.color = accent
            titlePaint.alpha = (255 * min(1f, t / 200f)).toInt()
            canvas.save()
            canvas.scale(s, s, cx, h * 0.28f)
            canvas.drawText(resultTitle, cx, h * 0.28f, titlePaint)
            canvas.restore()

            for (i in statLines.indices) {
                val st = ((t - 350f - i * 120f) / 250f).coerceIn(0f, 1f)
                statPaint.alpha = (255 * st).toInt()
                canvas.drawText(statLines[i], cx, h * 0.40f + i * 34f * dp + (1f - st) * 14f * dp, statPaint)
            }

            val bt = ((t - 900f) / 250f).coerceIn(0f, 1f)
            btnRect.set(cx - 120f * dp, h * 0.40f + 4 * 34f * dp + 24f * dp,
                cx + 120f * dp, h * 0.40f + 4 * 34f * dp + 24f * dp + 56f * dp)
            btnPaint.color = if (btnPressed) ColorUtils.blendARGB(accent, Color.BLACK, 0.3f) else accent
            btnPaint.alpha = (255 * bt).toInt()
            canvas.drawRoundRect(btnRect, 28f * dp, 28f * dp, btnPaint)
            btnTextPaint.alpha = (255 * bt).toInt()
            canvas.drawText("REMATCH", cx, btnRect.centerY() + 6f * dp, btnTextPaint)
        }

        if (animating) postInvalidateOnAnimation()
    }

    // ---------------------------------------------------------------- touch (result screen only)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (resultKind == RESULT_NONE) return false
        if (SystemClock.uptimeMillis() - resultStart < 900L) return true   // ignore accidental taps
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { btnPressed = btnRect.contains(e.x, e.y); invalidate() }
            MotionEvent.ACTION_MOVE -> {
                val inside = btnRect.contains(e.x, e.y)
                if (inside != btnPressed) { btnPressed = inside && btnPressed; invalidate() }
            }
            MotionEvent.ACTION_UP -> {
                val fire = btnPressed && btnRect.contains(e.x, e.y)
                btnPressed = false
                invalidate()
                if (fire) performClick()
            }
            MotionEvent.ACTION_CANCEL -> { btnPressed = false; invalidate() }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onRematch?.invoke()
        return true
    }

    // ---------------------------------------------------------------- helpers

    private var resultTitle: String = ""

    private fun safeVibrate(effect: VibrationEffect) {
        if (!canVibrate) return
        try { vibrator?.vibrate(effect) } catch (_: Exception) { }
    }

    private fun showResult(kind: Int, title: String, s: MatchStats) {
        // Runs once per match, so allocating strings here is fine. Move to string resources for i18n.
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
        btnPressed = false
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
            ptVX[i] = kotlin.math.cos(a) * v
            ptVY[i] = kotlin.math.sin(a) * v
            ptLife[i] = life * (0.6f + 0.4f * rand()); ptMax[i] = life
            ptSize[i] = (2f + 2.5f * rand()) * dp
            ptColor[i] = color
        }
    }

    /** xorshift32 in [0,1): no java.util.Random, no allocation. */
    private fun rand(): Float {
        rng = rng xor (rng shl 13); rng = rng xor (rng ushr 17); rng = rng xor (rng shl 5)
        return (rng and 0x7FFFFF) / 8388608f
    }

    /** Writes a non-negative int as chars without creating a String. */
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
        const val HIT_MARKER_MS = 220L
        const val LASER_MS = 110L
        const val POPUP_MS = 750L
        const val VIGNETTE_MS = 450L
        const val SHAKE_MS = 260L
        const val RESULT_ANIM_MS = 1200f
        const val RESULT_NONE = 0
        const val RESULT_WIN = 1
        const val RESULT_LOSE = 2
        const val LOW_LIGHT_LABEL = "LOW LIGHT"
    }
}
