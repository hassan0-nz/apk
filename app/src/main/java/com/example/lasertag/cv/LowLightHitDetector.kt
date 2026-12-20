package com.example.lasertag.cv

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Axis-aligned box in NORMALISED UPRIGHT image coords (0..1), origin top-left. Pooled, mutated in place. */
class Target {
    @JvmField var left = 0f
    @JvmField var top = 0f
    @JvmField var right = 0f
    @JvmField var bottom = 0f
    @JvmField var score = 0f
    @JvmField var fromBlob = false
    @JvmField var isMotion = false
}

class TargetBuffer(capacity: Int = 8) {
    @JvmField val items = Array(capacity) { Target() }
    @JvmField var count = 0
    fun clear() { count = 0 }
    fun next(): Target? = if (count < items.size) items[count++] else null
}

/** Plug a pose / person model in here. Receives an UPRIGHT gray image; append normalised boxes via out.next(). */
fun interface BodyDetector {
    fun detect(luma: ByteArray, width: Int, height: Int, out: TargetBuffer)
}

class HitResult {
    @JvmField var hit = false
    @JvmField var viaBlob = false
    @JvmField var hitKind = KIND_NONE
    @JvmField var score = 0f
    @JvmField var targetCenterX = 0.5f
    @JvmField var targetCenterY = 0.5f
    @JvmField var boxHeight = 0f        // normalised, fraction of upright image height
    @JvmField var boxComplete = false   // box fully inside frame (head and feet visible) -> distance estimate is trustworthy

    fun reset() {
        hit = false
        viaBlob = false
        hitKind = KIND_NONE
        score = 0f
        targetCenterX = 0.5f
        targetCenterY = 0.5f
        boxHeight = 0f
        boxComplete = false
    }

    companion object {
        const val KIND_NONE = 0
        const val KIND_BLOB = 1
        const val KIND_MOTION = 2
        const val KIND_BODY = 3
    }
}

/**
 * Dual-mode detector tuned for indoor winter play (zero per-frame allocations):
 *  - Normal light: optional pose model + prominent compact bright markers (with screen/window rejection).
 *  - Dim / dark rooms: percentile stretch + gamma enhancement, adaptive bright-blob tracking with
 *    border-prominence & shape filtering, plus center-vs-surround localized motion/edge cues so barely
 *    visible moving players can still register hits without false positives from walls, TVs, or windows.
 *
 * Thread safety:
 *  - [process] runs on the CV analyzer thread only.
 *  - [testHit] may be called from any thread (reads a tiny locked snapshot updated once per frame).
 *  - [targetLocked], [lockStrength], and [lockKind] are @Volatile for lock-free HUD reticle feedback.
 */
class LowLightHitDetector(
    private val bodyDetector: BodyDetector? = null,
    private val cfg: Config = Config()
) {
    class Config(
        val aw: Int = 320,                      // analysis size in SENSOR orientation (long side)
        val ah: Int = 240,
        val hitTolerance: Float = 0.035f,
        val minBlobArea: Int = 5,
        val maxBlobFraction: Float = 0.035f,
        val brightSigma: Float = 4.2f,
        val minBrightAbs: Int = 210,            // normal-light floor
        val minBrightDark: Int = 140,           // dim/dark indoor floor (LEDs, headlamps, retro-reflectors)
        val minProminenceLight: Int = 40,       // peak - immediate border luma
        val minProminenceDark: Int = 30,
        val maxAspectRatio: Float = 3.2f,       // reject strip lights / window ledges
        val maxSolidFillRatio: Float = 0.86f,   // reject flat rectangular TVs/monitors/windows when large
        val staticSuppressArea: Int = 45,       // large motionless blobs (>10 frames) treated as lamps/screens
        val staticSuppressFrames: Int = 10,
        val maxGyroForMotionDegS: Float = 110f, // suppress motion hits during fast camera pans
        val maxGlobalMotion: Float = 28f,       // suppress motion hits on sudden lighting/shake jumps
        val confirmFramesDark: Int = 2,
        val confirmFramesLight: Int = 1,
        val bodyEveryN: Int = 2,
        val blobsInLight: Boolean = true,
        val motionInDark: Boolean = true,
        val motionInLight: Boolean = false,
        val expandSide: Float = 2.0f,           // used when no human-scale hint is available
        val expandUp: Float = 1.0f,
        val expandDown: Float = 5.0f
    )

    private class BlobTrack {
        var cx = 0f
        var cy = 0f
        var area = 0
        var staticFrames = 0
        var seenFrame = -1
        var active = false
    }

    private class HitSnapshot {
        var ready = false
        var kind = HitResult.KIND_NONE
        var viaBlob = false
        var score = 0f
        var cx = 0.5f
        var cy = 0.5f
        var boxHeight = 0f
        var boxComplete = false
    }

    val blobTargets = TargetBuffer(8)
    val bodyTargets = TargetBuffer(8)
    private val motionTarget = Target()
    private var hasMotionTarget = false

    @Volatile var crosshairX = 0.5f
    @Volatile var crosshairY = 0.5f

    /**
     * Average-human hint: expected body height as a fraction of image height at the distance of the most
     * plausible peer (from PDR/GPS + HumanScale). >0 makes blob boxes body-sized instead of guessed.
     */
    @Volatile var humanBoxHint = 0f

    // Lock-free UI reticle state (written on CV thread, read on UI thread)
    @Volatile var targetLocked = false
        private set
    @Volatile var lockStrength = 0f
        private set
    @Volatile var lockKind = HitResult.KIND_NONE
        private set

    private val snapshotLock = Any()
    private val snapshot = HitSnapshot()

    // Pre-allocated image buffers (~0.6 MB total at 320x240, allocated once)
    private val maxN = cfg.aw * cfg.ah
    private val small = ByteArray(maxN)
    private val enhanced = ByteArray(maxN)
    private val prevBuf = ByteArray(maxN)
    private val visited = ByteArray(maxN)
    private val stack = IntArray(maxN)
    private val hist = IntArray(256)
    private val lut = ByteArray(256)
    private val tracks = Array(8) { BlobTrack() }

    private var cw = cfg.ah       // current upright size (portrait default)
    private var ch = cfg.aw
    private var n = cw * ch
    private val mx = IntArray(max(cfg.aw, cfg.ah))
    private val my = IntArray(max(cfg.aw, cfg.ah))
    private var mapW = -1
    private var mapH = -1
    private var mapRot = -1

    private var statMean = 0f
    private var statStd = 0f
    private var statLo = 0
    private var statHi = 255

    private var hasPrev = false
    private var prevW = -1
    private var prevH = -1
    private var prevLowLight = false
    private var prevMean = 0f
    private var flashCooldown = 0

    private var frameNo = 0
    private var wasLowLight = false
    private var streak = 0
    private var lastLowLight = false
    private var lastKind = HitResult.KIND_NONE

    /**
     * CV analyzer thread entry point.
     * @param rotationDeg ImageInfo.rotationDegrees (clockwise degrees to make the frame upright).
     * @param gyroRateDegS instantaneous camera angular speed in deg/s (suppresses pan false positives).
     * @param torchFlashSuppress true while a torch pulse is firing or cooling down (suppresses flash spikes).
     */
    fun process(
        luma: ByteArray,
        w: Int,
        h: Int,
        rotationDeg: Int,
        lowLight: Boolean,
        gyroRateDegS: Float = 0f,
        torchFlashSuppress: Boolean = false
    ) {
        frameNo++
        if (lowLight != wasLowLight) {
            blobTargets.clear()
            bodyTargets.clear()
            hasMotionTarget = false
            resetTracks()
            streak = 0
            hasPrev = false
            wasLowLight = lowLight
        }
        if (torchFlashSuppress) {
            flashCooldown = 2
        } else if (flashCooldown > 0) {
            flashCooldown--
        }

        downsampleUpright(luma, w, h, rotationDeg)
        computeStats()

        val lightingJump = hasPrev && abs(statMean - prevMean) > 16f
        val suppressMotion = torchFlashSuppress || flashCooldown > 0 || lightingJump

        val workBuf: ByteArray
        if (!lowLight) {
            workBuf = small
            if (cfg.blobsInLight) {
                detectBlobs(lowLight = false, allowMotionCheck = !suppressMotion)
            } else {
                blobTargets.clear()
            }
            val det = bodyDetector
            if (det != null && frameNo % cfg.bodyEveryN == 0) {
                bodyTargets.clear()
                det.detect(small, cw, ch, bodyTargets)
            }
            hasMotionTarget = if (cfg.motionInLight && !suppressMotion) {
                detectMotionTarget(workBuf, lowLight = false, gyroRateDegS = gyroRateDegS)
            } else {
                false
            }
        } else {
            buildEnhanced()
            workBuf = enhanced
            detectBlobs(lowLight = true, allowMotionCheck = !suppressMotion)
            val det = bodyDetector
            if (det != null && frameNo % (cfg.bodyEveryN * 2) == 0) {
                bodyTargets.clear()
                det.detect(enhanced, cw, ch, bodyTargets)
            }
            hasMotionTarget = if (cfg.motionInDark && !suppressMotion) {
                detectMotionTarget(workBuf, lowLight = true, gyroRateDegS = gyroRateDegS)
            } else {
                false
            }
        }

        // Persist current frame for next-frame motion differencing (one fast memcpy, ~0.02 ms)
        System.arraycopy(workBuf, 0, prevBuf, 0, n)
        hasPrev = true
        prevW = cw
        prevH = ch
        prevLowLight = lowLight
        prevMean = statMean

        lastLowLight = lowLight
        val current = findUnderCrosshair()
        streak = if (current != null) streak + 1 else 0
        val need = if (lastLowLight) cfg.confirmFramesDark else cfg.confirmFramesLight
        val confirmed = current != null && streak >= need

        // Publish thread-safe hit snapshot for fire() on the UI thread
        synchronized(snapshotLock) {
            if (confirmed && current != null) {
                snapshot.ready = true
                snapshot.kind = lastKind
                snapshot.viaBlob = lastKind == HitResult.KIND_BLOB || lastKind == HitResult.KIND_MOTION
                snapshot.score = current.score
                snapshot.cx = (current.left + current.right) * 0.5f
                snapshot.cy = (current.top + current.bottom) * 0.5f
                snapshot.boxHeight = current.bottom - current.top
                snapshot.boxComplete = !current.fromBlob && current.top > 0.02f && current.bottom < 0.98f
            } else {
                snapshot.ready = false
                snapshot.kind = HitResult.KIND_NONE
                snapshot.viaBlob = false
                snapshot.score = 0f
                snapshot.boxHeight = 0f
                snapshot.boxComplete = false
            }
        }

        // Publish lock-free reticle lock state for the HUD
        if (current != null) {
            val strength = if (confirmed) current.score.coerceIn(0.45f, 1f) else (current.score * 0.5f).coerceIn(0.15f, 0.45f)
            targetLocked = confirmed
            lockStrength = strength
            lockKind = lastKind
        } else {
            targetLocked = false
            lockStrength = 0f
            lockKind = HitResult.KIND_NONE
        }
    }

    /** Thread-safe hit test. Reads only the latest snapshot written by [process]. */
    fun testHit(out: HitResult): Boolean {
        out.reset()
        synchronized(snapshotLock) {
            if (!snapshot.ready) return false
            out.hit = true
            out.hitKind = snapshot.kind
            out.viaBlob = snapshot.viaBlob
            out.score = snapshot.score
            out.targetCenterX = snapshot.cx
            out.targetCenterY = snapshot.cy
            out.boxHeight = snapshot.boxHeight
            out.boxComplete = snapshot.boxComplete
            return true
        }
    }

    // ------------------------------------------------------------ internals

    private fun findUnderCrosshair(): Target? {
        val tol = cfg.hitTolerance
        val b = bodyTargets
        for (i in 0 until b.count) {
            val t = b.items[i]
            if (contains(t, tol)) {
                lastKind = HitResult.KIND_BODY
                return t
            }
        }
        val s = blobTargets
        for (i in 0 until s.count) {
            val t = s.items[i]
            if (contains(t, tol)) {
                lastKind = HitResult.KIND_BLOB
                return t
            }
        }
        if (hasMotionTarget && contains(motionTarget, tol * 0.6f)) {
            lastKind = HitResult.KIND_MOTION
            return motionTarget
        }
        lastKind = HitResult.KIND_NONE
        return null
    }

    private fun contains(t: Target, tol: Float): Boolean {
        val cx = crosshairX
        val cy = crosshairY
        return cx >= t.left - tol && cx <= t.right + tol &&
            cy >= t.top - tol && cy <= t.bottom + tol
    }

    /** Rotate + downsample in one pass into `small` (size cw x ch). */
    private fun downsampleUpright(src: ByteArray, w: Int, h: Int, rot: Int) {
        val quarter = rot == 90 || rot == 270
        if (w != mapW || h != mapH || rot != mapRot) {
            cw = if (quarter) cfg.ah else cfg.aw
            ch = if (quarter) cfg.aw else cfg.ah
            n = cw * ch
            val across = if (quarter) h else w
            val down = if (quarter) w else h
            for (x in 0 until cw) mx[x] = min(across - 1, x * across / cw)
            for (y in 0 until ch) my[y] = min(down - 1, y * down / ch)
            mapW = w; mapH = h; mapRot = rot
            hasPrev = false
        }
        var o = 0
        when (rot) {
            0 -> for (y in 0 until ch) {
                val row = my[y] * w
                for (x in 0 until cw) small[o++] = src[row + mx[x]]
            }
            90 -> for (y in 0 until ch) {
                val sx = my[y]
                for (x in 0 until cw) small[o++] = src[(h - 1 - mx[x]) * w + sx]
            }
            180 -> for (y in 0 until ch) {
                val row = (h - 1 - my[y]) * w
                for (x in 0 until cw) small[o++] = src[row + (w - 1 - mx[x])]
            }
            else -> for (y in 0 until ch) {
                val sx = w - 1 - my[y]
                for (x in 0 until cw) small[o++] = src[mx[x] * w + sx]
            }
        }
    }

    private fun computeStats() {
        Arrays.fill(hist, 0)
        for (i in 0 until n) hist[small[i].toInt() and 0xFF]++
        var sum = 0L; var sumSq = 0L
        for (v in 0..255) {
            val c = hist[v]
            sum += c.toLong() * v
            sumSq += c.toLong() * v * v
        }
        statMean = sum.toFloat() / n
        statStd = sqrt(max(sumSq.toFloat() / n - statMean * statMean, 0f))
        var acc = 0
        val loCut = n / 100
        val hiCut = n - n / 200
        statLo = 0
        statHi = 255
        var loSet = false
        for (v in 0..255) {
            acc += hist[v]
            if (!loSet && acc >= loCut) { statLo = v; loSet = true }
            if (acc >= hiCut) { statHi = v; break }
        }
        if (statHi - statLo < 8) statHi = min(255, statLo + 8)
    }

    private fun buildEnhanced() {
        val range = (statHi - statLo).toFloat()
        val meanNorm = ((statMean - statLo) / range).coerceIn(0.02f, 0.98f)
        val gamma = (ln(0.45f) / ln(meanNorm)).coerceIn(0.35f, 1.0f)
        for (v in 0..255) {
            val x = ((v - statLo) / range).coerceIn(0f, 1f)
            lut[v] = (x.pow(gamma) * 255f + 0.5f).toInt().toByte()
        }
        for (i in 0 until n) enhanced[i] = lut[small[i].toInt() and 0xFF]
    }

    /**
     * Bright-marker detector with false-positive filtering for walls, TV screens, strip lights, and windows:
     *  - Uses packed (py shl 16) | px stack entries to avoid integer division in the inner loop (Cortex-A55).
     *  - Checks aspect ratio, rectangular fill ratio, and border prominence (peak - perimeter mean).
     *  - Tracks blobs across frames and suppresses large motionless blobs (screens/lamps/windows)
     *    while keeping compact headlamps/LED markers hittable even when a player holds still.
     */
    private fun detectBlobs(lowLight: Boolean, allowMotionCheck: Boolean) {
        blobTargets.clear()
        val minFloor = if (lowLight) cfg.minBrightDark else cfg.minBrightAbs
        val minProm = if (lowLight) cfg.minProminenceDark else cfg.minProminenceLight
        val sigma = if (lowLight) cfg.brightSigma * 0.9f else cfg.brightSigma
        val thr = min(250, max(minFloor, (statMean + sigma * statStd).toInt()))
        val maxArea = (n * cfg.maxBlobFraction).toInt()
        val hint = humanBoxHint
        Arrays.fill(visited, 0, n, 0)

        val w = cw
        val h = ch
        for (sy in 0 until h) {
            val rowOff = sy * w
            for (sx in 0 until w) {
                val start = rowOff + sx
                if (visited[start].toInt() != 0 || (small[start].toInt() and 0xFF) < thr) continue

                var sp = 0
                stack[sp++] = sx or (sy shl 16)
                visited[start] = 1
                var area = 0
                var minX = w; var maxX = 0; var minY = h; var maxY = 0
                var peak = 0

                while (sp > 0) {
                    val packed = stack[--sp]
                    val px = packed and 0xFFFF
                    val py = packed ushr 16
                    val p = py * w + px
                    area++
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py
                    val lum = small[p].toInt() and 0xFF
                    if (lum > peak) peak = lum
                    if (px > 0) sp = push(px - 1, py, p - 1, thr, sp)
                    if (px < w - 1) sp = push(px + 1, py, p + 1, thr, sp)
                    if (py > 0) sp = push(px, py - 1, p - w, thr, sp)
                    if (py < h - 1) sp = push(px, py + 1, p + w, thr, sp)
                }

                if (area < cfg.minBlobArea || area > maxArea) continue

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                // Reject fluorescent tubes / bright door gaps / window ledges
                if (area > 20) {
                    val aspect = max(bw.toFloat() / bh, bh.toFloat() / bw)
                    if (aspect > cfg.maxAspectRatio) continue
                }
                // Reject large solid rectangular screens / monitors / windows
                val bboxArea = bw * bh
                if (area > 90 && bboxArea > 0 && area.toFloat() / bboxArea > cfg.maxSolidFillRatio) continue

                // Reject soft bright wall patches / sunlit gradients lacking sharp local prominence
                val prom = borderProminence(minX, minY, maxX, maxY, peak)
                if (prom < minProm) continue

                // Update temporal track & suppress large completely-static lamps/TVs/windows
                val cxn = (minX + maxX + 1) * 0.5f / w
                val cyn = (minY + maxY + 1) * 0.5f / h
                val track = updateTrack(cxn, cyn, area)
                if (area > cfg.staticSuppressArea && track.staticFrames > cfg.staticSuppressFrames) {
                    // Allow it only if local pixels are actually moving (player waving phone/lamp)
                    if (!allowMotionCheck || !hasLocalMotion(minX, minY, maxX, maxY)) continue
                }

                val t = blobTargets.next() ?: break
                if (hint > 0f) {
                    // Average-human sized box: marker assumed near head/chest, body extends downward.
                    val topN = minY.toFloat() / h - 0.12f * hint
                    t.left = (cxn - hint * 0.22f).coerceIn(0f, 1f)
                    t.right = (cxn + hint * 0.22f).coerceIn(0f, 1f)
                    t.top = topN.coerceIn(0f, 1f)
                    t.bottom = (topN + hint).coerceIn(0f, 1f)
                } else {
                    val bwf = bw.toFloat()
                    val bhf = bh.toFloat()
                    t.left = ((minX - bwf * cfg.expandSide) / w).coerceIn(0f, 1f)
                    t.right = ((maxX + 1 + bwf * cfg.expandSide) / w).coerceIn(0f, 1f)
                    t.top = ((minY - bhf * cfg.expandUp) / h).coerceIn(0f, 1f)
                    t.bottom = ((maxY + 1 + bhf * cfg.expandDown) / h).coerceIn(0f, 1f)
                }
                val promScore = (prom / 120f).coerceIn(0.2f, 1f)
                val sizeScore = min(1f, area / 28f)
                t.score = ((peak / 255f) * 0.5f + promScore * 0.5f) * max(0.5f, sizeScore)
                t.fromBlob = true
                t.isMotion = false
            }
        }
        pruneTracks()
    }

    /**
     * Center-vs-surround temporal motion + spatial edge contrast detector for barely visible moving players.
     * Rejects uniform flickering walls, flat surfaces, and camera pan/shake.
     */
    private fun detectMotionTarget(work: ByteArray, lowLight: Boolean, gyroRateDegS: Float): Boolean {
        if (!hasPrev || prevW != cw || prevH != ch || prevLowLight != lowLight) return false
        if (gyroRateDegS > cfg.maxGyroForMotionDegS) return false

        val w = cw
        val h = ch

        // 1. Estimate global frame delta (4x4 subsample) to reject shake/pan
        var gSum = 0L
        var gCnt = 0
        var yy = 4
        while (yy < h - 4) {
            val row = yy * w
            var xx = 4
            while (xx < w - 4) {
                val idx = row + xx
                val d = abs((work[idx].toInt() and 0xFF) - (prevBuf[idx].toInt() and 0xFF))
                gSum += d
                gCnt++
                xx += 4
            }
            yy += 4
        }
        if (gCnt == 0) return false
        val globalMotion = gSum.toFloat() / gCnt
        if (globalMotion > cfg.maxGlobalMotion) return false

        // 2. Compare aim center patch against surrounding ring (step 2 px)
        val cx = (crosshairX * w).toInt().coerceIn(8, w - 9)
        val cy = (crosshairY * h).toInt().coerceIn(8, h - 9)
        val innerR = (min(w, h) * 0.13f).toInt().coerceAtLeast(14)
        val outerR = (min(w, h) * 0.30f).toInt().coerceAtLeast(innerR + 12)

        val x0 = max(2, cx - outerR)
        val x1 = min(w - 3, cx + outerR)
        val y0 = max(2, cy - outerR)
        val y1 = min(h - 3, cy + outerR)
        val ix0 = cx - innerR
        val ix1 = cx + innerR
        val iy0 = cy - innerR
        val iy1 = cy + innerR

        val diffThr = max(if (lowLight) 16 else 22, (globalMotion * 2.2f + 10f + gyroRateDegS * 0.12f).toInt())

        var cSum = 0L; var cEdge = 0L; var cActive = 0; var cCnt = 0
        var sSum = 0L; var sCnt = 0

        var y = y0
        while (y <= y1) {
            val row = y * w
            val inY = y in iy0..iy1
            var x = x0
            while (x <= x1) {
                val idx = row + x
                val cur = work[idx].toInt() and 0xFF
                val diff = abs(cur - (prevBuf[idx].toInt() and 0xFF))
                if (inY && x in ix0..ix1) {
                    cSum += diff
                    if (diff >= diffThr) cActive++
                    // Local spatial gradient (rejects smooth/flat walls)
                    val gx = abs(cur - (work[idx + 1].toInt() and 0xFF))
                    val gy = abs(cur - (work[idx + w].toInt() and 0xFF))
                    cEdge += (gx + gy)
                    cCnt++
                } else {
                    sSum += diff
                    sCnt++
                }
                x += 2
            }
            y += 2
        }
        if (cCnt == 0 || sCnt == 0) return false

        val centerDiff = cSum.toFloat() / cCnt
        val surroundDiff = sSum.toFloat() / sCnt
        val activeFrac = cActive.toFloat() / cCnt
        val edgeMean = cEdge.toFloat() / cCnt

        val minActive = if (lowLight) 0.08f else 0.10f
        val minEdge = if (lowLight) 9f else 7f
        val minContrast = max(6f, surroundDiff * 1.45f + 4f)
        if (activeFrac < minActive || edgeMean < minEdge || centerDiff < minContrast) return false

        val halfNormX = innerR.toFloat() / w
        val halfNormY = innerR.toFloat() / h
        motionTarget.left = (crosshairX - halfNormX).coerceIn(0f, 1f)
        motionTarget.right = (crosshairX + halfNormX).coerceIn(0f, 1f)
        motionTarget.top = (crosshairY - halfNormY * 1.15f).coerceIn(0f, 1f)
        motionTarget.bottom = (crosshairY + halfNormY * 1.35f).coerceIn(0f, 1f)
        motionTarget.fromBlob = true
        motionTarget.isMotion = true
        motionTarget.score = ((centerDiff - surroundDiff) / 30f).coerceIn(0.35f, 0.95f)
        return true
    }

    /** Samples a 2px-out border ring around the blob bbox on `small`. Returns peak - borderMean. */
    private fun borderProminence(minX: Int, minY: Int, maxX: Int, maxY: Int, peak: Int): Int {
        val w = cw
        val h = ch
        val bx0 = max(0, minX - 2)
        val bx1 = min(w - 1, maxX + 2)
        val by0 = max(0, minY - 2)
        val by1 = min(h - 1, maxY + 2)
        var sum = 0
        var cnt = 0
        val stepX = max(1, (bx1 - bx0) / 12)
        val stepY = max(1, (by1 - by0) / 12)
        var x = bx0
        while (x <= bx1) {
            sum += small[by0 * w + x].toInt() and 0xFF
            sum += small[by1 * w + x].toInt() and 0xFF
            cnt += 2
            x += stepX
        }
        var y = by0 + stepY
        while (y < by1) {
            sum += small[y * w + bx0].toInt() and 0xFF
            sum += small[y * w + bx1].toInt() and 0xFF
            cnt += 2
            y += stepY
        }
        val borderMean = if (cnt == 0) 0 else sum / cnt
        return peak - borderMean
    }

    private fun hasLocalMotion(minX: Int, minY: Int, maxX: Int, maxY: Int): Boolean {
        if (!hasPrev || prevW != cw || prevH != ch) return false
        val w = cw
        val src = if (lastLowLight) enhanced else small
        val stepX = max(1, (maxX - minX + 1) / 8)
        val stepY = max(1, (maxY - minY + 1) / 8)
        var sum = 0
        var cnt = 0
        var y = minY
        while (y <= maxY) {
            val row = y * w
            var x = minX
            while (x <= maxX) {
                val idx = row + x
                sum += abs((src[idx].toInt() and 0xFF) - (prevBuf[idx].toInt() and 0xFF))
                cnt++
                x += stepX
            }
            y += stepY
        }
        return cnt > 0 && sum.toFloat() / cnt >= 10f
    }

    private fun updateTrack(cx: Float, cy: Float, area: Int): BlobTrack {
        var best: BlobTrack? = null
        var bestDist = 0.06f * 0.06f
        for (i in tracks.indices) {
            val tr = tracks[i]
            if (!tr.active) continue
            val dx = cx - tr.cx
            val dy = cy - tr.cy
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = tr
            }
        }
        if (best != null) {
            if (bestDist < 0.012f * 0.012f) best.staticFrames++ else best.staticFrames = 0
            best.cx = cx
            best.cy = cy
            best.area = area
            best.seenFrame = frameNo
            return best
        }
        // Allocate an unused or oldest slot
        var slot = tracks[0]
        for (i in tracks.indices) {
            if (!tracks[i].active) { slot = tracks[i]; break }
            if (tracks[i].seenFrame < slot.seenFrame) slot = tracks[i]
        }
        slot.active = true
        slot.cx = cx
        slot.cy = cy
        slot.area = area
        slot.staticFrames = 0
        slot.seenFrame = frameNo
        return slot
    }

    private fun pruneTracks() {
        for (i in tracks.indices) {
            val tr = tracks[i]
            if (tr.active && frameNo - tr.seenFrame > 3) tr.active = false
        }
    }

    private fun resetTracks() {
        for (i in tracks.indices) {
            tracks[i].active = false
            tracks[i].staticFrames = 0
            tracks[i].seenFrame = -1
        }
    }

    private fun push(nx: Int, ny: Int, idx: Int, thr: Int, sp: Int): Int {
        if (visited[idx].toInt() != 0 || (small[idx].toInt() and 0xFF) < thr) return sp
        visited[idx] = 1
        stack[sp] = nx or (ny shl 16)
        return sp + 1
    }
}
