package com.example.lasertag.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Player profile, neon color palette, compact JPEG photo thumbnail (for Bluetooth/Nearby exchange),
 * and 48-bin YUV color signature for reliable cross-room clothing/player appearance matching.
 *
 * Signature layout (48 bytes total, quantized 0..255):
 *  - bytes [0..35]  : 6x6 (U, V) chroma histogram focused on [56..200] (sums to ~255)
 *  - bytes [36..47] : 12-bin Y luminance histogram over [0..255] (sums to ~255)
 *
 * All per-frame methods accept pre-allocated arrays and allocate zero objects.
 */
object PlayerIdentity {
    const val SIG_UV_DIM = 6
    const val SIG_UV_BINS = SIG_UV_DIM * SIG_UV_DIM   // 36
    const val SIG_Y_BINS = 12
    const val SIG_SIZE = SIG_UV_BINS + SIG_Y_BINS     // 48
    const val MAX_PHOTO_BYTES = 7600                  // safe for Bluetooth / Nearby BYTES payloads
    const val AVATAR_PX = 96

    /** High-contrast neon player colors (Cyan, Magenta, Gold, Lime). */
    val COLORS = intArrayOf(
        0xFF00E5FF.toInt(),
        0xFFFF2D78.toInt(),
        0xFFFFD600.toInt(),
        0xFF00E676.toInt()
    )

    val COLOR_NAMES = arrayOf("CYAN", "PINK", "GOLD", "LIME")

    private const val PREFS = "light_war_profile"
    private const val KEY_NAME = "name"
    private const val KEY_COLOR = "color"
    private const val KEY_SIG = "sig"
    private const val AVATAR_FILE = "my_avatar.jpg"

    class Profile(
        var name: String,
        var colorIndex: Int,
        var photoBytes: ByteArray?,
        var avatar: Bitmap?,
        var signature: ByteArray?
    )

    fun colorFor(index: Int): Int = COLORS[((index % COLORS.size) + COLORS.size) % COLORS.size]

    fun load(context: Context): Profile {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaultName = "P" + Integer.toHexString((Math.random() * 0xFFF).toInt()).uppercase().padStart(3, '0')
        val name = (sp.getString(KEY_NAME, defaultName) ?: defaultName).trim().take(12).ifEmpty { defaultName }
        val colorIdx = sp.getInt(KEY_COLOR, 0).coerceIn(0, COLORS.size - 1)
        val sigStr = sp.getString(KEY_SIG, null)
        val sig = decodeSig(sigStr)
        val f = File(context.filesDir, AVATAR_FILE)
        val bytes = if (f.exists() && f.length() in 100..20000L) f.readBytes() else null
        val bmp = bytes?.let { decodeAvatar(it) }
        return Profile(name, colorIdx, bytes, bmp, sig)
    }

    fun saveMeta(context: Context, name: String, colorIndex: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_NAME, name.trim().take(12))
            .putInt(KEY_COLOR, colorIndex.coerceIn(0, COLORS.size - 1))
            .apply()
    }

    fun savePhotoAndSig(context: Context, photoBytes: ByteArray, signature: ByteArray) {
        try { File(context.filesDir, AVATAR_FILE).writeBytes(photoBytes) } catch (_: Exception) { }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SIG, encodeSig(signature))
            .apply()
    }

    fun decodeAvatar(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeSig(sig: ByteArray): String {
        val sb = StringBuilder(sig.size * 2)
        for (b in sig) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    private fun decodeSig(hex: String?): ByteArray? {
        if (hex == null || hex.length != SIG_SIZE * 2) return null
        val out = ByteArray(SIG_SIZE)
        for (i in 0 until SIG_SIZE) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * Converts the center upright portrait region of a sensor YUV_420_888 frame (saved as flat Y + U + V buffers)
     * into a compact square avatar JPEG (<= MAX_PHOTO_BYTES). Called ONLY when the user taps SNAP or SCAN.
     */
    fun captureAvatarFromYuv(
        yBuf: ByteArray,
        uBuf: ByteArray,
        vBuf: ByteArray,
        w: Int,
        h: Int,
        uvW: Int,
        uvH: Int,
        rotationDeg: Int,
        mirrorX: Boolean
    ): Pair<Bitmap, ByteArray>? {
        if (w <= 0 || h <= 0 || uvW <= 0 || uvH <= 0) return null
        val quarter = rotationDeg == 90 || rotationDeg == 270
        val upW = if (quarter) h else w
        val upH = if (quarter) w else h
        val crop = min(upW, upH)
        val startX = (upW - crop) / 2
        val startY = ((upH - crop) * 0.42f).toInt().coerceIn(0, upH - crop)

        val pixels = IntArray(AVATAR_PX * AVATAR_PX)
        for (dy in 0 until AVATAR_PX) {
            val uy = startY + (dy * crop) / AVATAR_PX
            for (dx in 0 until AVATAR_PX) {
                val uxRaw = startX + (dx * crop) / AVATAR_PX
                val ux = if (mirrorX) (upW - 1 - uxRaw) else uxRaw

                val sx: Int
                val sy: Int
                when (rotationDeg) {
                    90 -> { sx = uy; sy = h - 1 - ux }
                    180 -> { sx = w - 1 - ux; sy = h - 1 - uy }
                    270 -> { sx = w - 1 - uy; sy = ux }
                    else -> { sx = ux; sy = uy }
                }
                val csx = sx.coerceIn(0, w - 1)
                val csy = sy.coerceIn(0, h - 1)
                val cuvx = (csx * uvW / w).coerceIn(0, uvW - 1)
                val cuvy = (csy * uvH / h).coerceIn(0, uvH - 1)

                val yVal = (yBuf[csy * w + csx].toInt() and 0xFF).toFloat()
                val uVal = (uBuf[cuvy * uvW + cuvx].toInt() and 0xFF) - 128f
                val vVal = (vBuf[cuvy * uvW + cuvx].toInt() and 0xFF) - 128f

                val r = (yVal + 1.402f * vVal).toInt().coerceIn(0, 255)
                val g = (yVal - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255)
                val b = (yVal + 1.772f * uVal).toInt().coerceIn(0, 255)
                pixels[dy * AVATAR_PX + dx] = Color.rgb(r, g, b)
            }
        }

        val bmp = Bitmap.createBitmap(pixels, AVATAR_PX, AVATAR_PX, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream(8192)
        var quality = 72
        var bytes = ByteArray(0)
        while (quality >= 24) {
            out.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            bytes = out.toByteArray()
            if (bytes.size <= MAX_PHOTO_BYTES) break
            quality -= 12
        }
        return Pair(bmp, bytes)
    }

    /**
     * Zero-alloc extraction of a 48-bin (U,V 6x6 + Y 12) normalized histogram from an upright region.
     * [x0f], [y0f], [x1f], [y1f] are normalized upright box coordinates in [0..1].
     */
    fun extractSignature(
        yBuf: ByteArray,
        uBuf: ByteArray,
        vBuf: ByteArray,
        w: Int,
        h: Int,
        uvW: Int,
        uvH: Int,
        rotationDeg: Int,
        x0f: Float,
        y0f: Float,
        x1f: Float,
        y1f: Float,
        stepPx: Int,
        smoothUv: Boolean,
        outSig: ByteArray,
        scratchCounts: IntArray
    ) {
        if (scratchCounts.size < SIG_SIZE || outSig.size < SIG_SIZE) return
        for (i in 0 until SIG_SIZE) scratchCounts[i] = 0

        val quarter = rotationDeg == 90 || rotationDeg == 270
        val upW = if (quarter) h else w
        val upH = if (quarter) w else h
        val x0 = (x0f * upW).toInt().coerceIn(0, upW - 1)
        val x1 = (x1f * upW).toInt().coerceIn(x0, upW - 1)
        val y0 = (y0f * upH).toInt().coerceIn(0, upH - 1)
        val y1 = (y1f * upH).toInt().coerceIn(y0, upH - 1)
        val step = max(1, stepPx)
        var total = 0

        var uy = y0
        while (uy <= y1) {
            var ux = x0
            while (ux <= x1) {
                val sx: Int
                val sy: Int
                when (rotationDeg) {
                    90 -> { sx = uy; sy = h - 1 - ux }
                    180 -> { sx = w - 1 - ux; sy = h - 1 - uy }
                    270 -> { sx = w - 1 - uy; sy = ux }
                    else -> { sx = ux; sy = uy }
                }
                val csx = sx.coerceIn(0, w - 1)
                val csy = sy.coerceIn(0, h - 1)
                val cuvx = (csx * uvW / w).coerceIn(0, uvW - 1)
                val cuvy = (csy * uvH / h).coerceIn(0, uvH - 1)

                val yv = yBuf[csy * w + csx].toInt() and 0xFF
                val uv = uBuf[cuvy * uvW + cuvx].toInt() and 0xFF
                val vv = vBuf[cuvy * uvW + cuvx].toInt() and 0xFF

                val bu = ((uv - 56) * SIG_UV_DIM / 144).coerceIn(0, SIG_UV_DIM - 1)
                val bv = ((vv - 56) * SIG_UV_DIM / 144).coerceIn(0, SIG_UV_DIM - 1)
                val by = (yv * SIG_Y_BINS / 256).coerceIn(0, SIG_Y_BINS - 1)

                scratchCounts[bv * SIG_UV_DIM + bu]++
                scratchCounts[SIG_UV_BINS + by]++
                total++
                ux += step
            }
            uy += step
        }

        if (total == 0) {
            for (i in 0 until SIG_SIZE) outSig[i] = 0
            return
        }

        if (smoothUv) {
            // Mild 3x3 smoothing in UV space for white-balance tolerance across different phones
            for (bv in 0 until SIG_UV_DIM) {
                for (bu in 0 until SIG_UV_DIM) {
                    var sum = 0f
                    var wSum = 0f
                    for (dv in -1..1) {
                        val nv = bv + dv
                        if (nv !in 0 until SIG_UV_DIM) continue
                        for (du in -1..1) {
                            val nu = bu + du
                            if (nu !in 0 until SIG_UV_DIM) continue
                            val wt = if (du == 0 && dv == 0) 4f else if (du == 0 || dv == 0) 1.2f else 0.5f
                            sum += scratchCounts[nv * SIG_UV_DIM + nu] * wt
                            wSum += wt
                        }
                    }
                    // Scale so total UV bins approximate 255
                    val avg = sum / max(1f, wSum)
                    outSig[bv * SIG_UV_DIM + bu] = ((avg / total) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        } else {
            for (i in 0 until SIG_UV_BINS) {
                outSig[i] = ((scratchCounts[i] * 255f) / total + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }

        // Normalize smoothed UV sum to ~255 so Bhattacharyya score stays calibrated in [0..1]
        if (smoothUv) {
            var uvSum = 0
            for (i in 0 until SIG_UV_BINS) uvSum += outSig[i].toInt() and 0xFF
            if (uvSum > 0) {
                val scale = 255f / uvSum
                for (i in 0 until SIG_UV_BINS) {
                    outSig[i] = (((outSig[i].toInt() and 0xFF) * scale) + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }

        for (i in 0 until SIG_Y_BINS) {
            val c = scratchCounts[SIG_UV_BINS + i]
            outSig[SIG_UV_BINS + i] = ((c * 255f) / total + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
    }

    /**
     * Zero-alloc Bhattacharyya similarity between two 48-byte color signatures in [0..1].
     * Weights chroma (U,V) higher in low light since color ratios persist longer than brightness.
     */
    fun similarity(a: ByteArray, b: ByteArray, lowLight: Boolean): Float {
        var uvDot = 0f
        var uvSumA = 0f
        var uvSumB = 0f
        for (i in 0 until SIG_UV_BINS) {
            val av = (a[i].toInt() and 0xFF).toFloat()
            val bv = (b[i].toInt() and 0xFF).toFloat()
            uvDot += sqrt(av * bv)
            uvSumA += av
            uvSumB += bv
        }
        val uvNorm = sqrt(uvSumA * uvSumB)
        val uvScore = if (uvNorm > 0.001f) (uvDot / uvNorm).coerceIn(0f, 1f) else 0f

        var yDot = 0f
        var ySumA = 0f
        var ySumB = 0f
        for (i in SIG_UV_BINS until SIG_SIZE) {
            val av = (a[i].toInt() and 0xFF).toFloat()
            val bv = (b[i].toInt() and 0xFF).toFloat()
            yDot += sqrt(av * bv)
            ySumA += av
            ySumB += bv
        }
        val yNorm = sqrt(ySumA * ySumB)
        val yScore = if (yNorm > 0.001f) (yDot / yNorm).coerceIn(0f, 1f) else 0f

        val uvW = if (lowLight) 0.80f else 0.70f
        return uvScore * uvW + yScore * (1f - uvW)
    }
}
