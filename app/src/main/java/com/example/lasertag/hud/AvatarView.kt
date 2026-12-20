package com.example.lasertag.hud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import kotlin.math.min

/**
 * Lightweight circular player avatar View with a neon ring border and optional radial HP arc.
 * Zero per-frame allocations (BitmapShader and Matrix are rebuilt only when the bitmap or size changes).
 */
class AvatarView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private var initial = "?"
    private var ringColor = 0xFF00E5FF.toInt()
    private var healthFrac = 1f
    private var showHealthArc = false

    private val dp = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF151C28.toInt() }
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val hpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val matrix = Matrix()
    private val arcRect = RectF()
    private var shader: BitmapShader? = null

    fun setData(bmp: Bitmap?, name: String, accentColor: Int, hpFraction: Float = 1f, showHp: Boolean = false) {
        val bmpChanged = bmp !== bitmap
        bitmap = bmp
        initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        ringColor = accentColor
        healthFrac = hpFraction.coerceIn(0f, 1f)
        showHealthArc = showHp
        if (bmpChanged) rebuildShader()
        invalidate()
    }

    fun setHealth(hpFraction: Float) {
        val clamped = hpFraction.coerceIn(0f, 1f)
        if (clamped == healthFrac) return
        healthFrac = clamped
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rebuildShader()
    }

    private fun rebuildShader() {
        val bmp = bitmap
        if (bmp == null || width <= 0 || height <= 0) {
            shader = null
            imgPaint.shader = null
            return
        }
        val sh = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = maxOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val dx = (width - bmp.width * scale) * 0.5f
        val dy = (height - bmp.height * scale) * 0.5f
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        sh.setLocalMatrix(matrix)
        shader = sh
        imgPaint.shader = sh
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.5f
        val stroke = 2.6f * dp
        val imgR = (r - stroke - 1f * dp).coerceAtLeast(1f)

        canvas.drawCircle(cx, cy, imgR, bgPaint)
        if (shader != null) {
            canvas.drawCircle(cx, cy, imgR, imgPaint)
        } else {
            textPaint.textSize = imgR * 0.95f
            val fm = textPaint.fontMetrics
            canvas.drawText(initial, cx, cy - (fm.ascent + fm.descent) * 0.5f, textPaint)
        }

        // Base ring
        ringPaint.strokeWidth = stroke
        ringPaint.color = ringColor
        ringPaint.alpha = if (showHealthArc) 90 else 255
        canvas.drawCircle(cx, cy, r - stroke * 0.5f, ringPaint)

        // Optional radial HP arc
        if (showHealthArc) {
            val pad = stroke * 0.5f
            arcRect.set(cx - r + pad, cy - r + pad, cx + r - pad, cy + r - pad)
            hpPaint.strokeWidth = stroke
            hpPaint.color = if (healthFrac > 0.35f) ringColor else 0xFFFF1744.toInt()
            canvas.drawArc(arcRect, -90f, 360f * healthFrac, false, hpPaint)
        }
    }
}
