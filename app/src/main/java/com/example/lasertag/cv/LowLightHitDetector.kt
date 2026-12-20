package com.example.lasertag.cv

import com.example.lasertag.player.PlayerIdentity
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
    @JvmField var sigScore = 0f
    @JvmField var matchedPeerIndex = -1 // index into opponent signature slots (0..MAX_OPPONENTS-1), or -1
    @JvmField var targetCenterX = 0.5f
    @JvmField var targetCenterY = 0.5f
    @JvmField var boxHeight = 0f
    @JvmField var boxComplete = false

    fun reset() {
        hit = false
        viaBlob = false
        hitKind = KIND_NONE
        score = 0f
        sigScore = 0f
        matchedPeerIndex = -1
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
        const val KIND_SIGNATURE = 4
    }
}

/**
 * Multi-signal AR laser-tag hit detector (zero per-frame allocations):
 *  1. Linked player color/appearance signature matching (from Bluetooth photo or live room SCAN)
 *     with left/right background contrast check so walls never false-positive.
 *  2. Bright-marker / LED / retro-reflector blob tracking with shape, fill-ratio, border-prominence,
 *     and static-blob (TV/screen/window/lamp) rejection.
 *  3. Dim/dark center-vs-surround localized motion + edge contrast for barely visible moving players.
 *  4. Optional BodyDetector plugin hook.
 *
 * Thread safety:
 *  - [processYuv] / [process] run on the CV analyzer thread only.
 *  - [setOpponentSignature] / [clearOpponentSignatures] synchronize briefly on [sigLock].
 *  - [testHit] reads a locked [HitSnapshot] updated once per frame.
 *  - [targetLocked], [lockStrength], [lockKind], and [lockPeerIndex] are @Volatile for lock-free HUD feedback.
 */
class LowLightHitDetector(
    private val bodyDetector: BodyDetector? = null,
    private val cfg: Config = Config()
) {
    class Config(
        val aw: Int = 320,
        val ah: Int = 240,
        val hitTolerance: Float = 0.04f,
        val minBlobArea: Int = 5,
        val maxBlobFraction: Float = 0.035f,
        val brightSigma: Float = 4.2f,
        val minBrightAbs: Int = 215,
        val minBrightDark: Int = 140,
        val minProminenceLight: Int = 40,
        val minProminenceDark: Int = 28,
        val maxAspectRatio: Float = 3.2f,
        val maxSolidFillRatio: Float = 0.86f,
        val staticSuppressArea: Int = 45,
        val staticSuppressFrames: Int = 10,
        val maxGyroForMotionDegS: Float = 115f,
        val maxGlobalMotion: Float = 30f,
        val confirmFramesDark: Int = 2,
        val confirmFramesLight: Int = 1,
        val bodyEveryN: Int = 2,
        val blobsInLight: Boolean = true,
        val motionInDark: Boolean = true,
        val motionInLight: Boolean = false,
        val expandSide: Float = 2.0f,
        val expandUp: Float = 1.0f,
        val expandDown: Float = 5.0f
    )

    private class BlobTrack {
        var cx = 0f; var cy = 0f; var area = 0
        var staticFrames = 0; var seenFrame = -1; var active = false
    }

    private class OpponentSigSlot {
        var active = false
        var localScan = false
        val sig = ByteArray(PlayerIdentity.SIG_SIZE)
    }

    private class HitSnapshot {
        var ready = false
        var kind = HitResult.KIND_NONE
        var viaBlob = false
        var score = 0f
        var sigScore = 0f
        var matchedPeerIndex = -1
        var cx = 0.5f; var cy = 0.5f
        var boxHeight = 0f; var boxComplete = false
    }

    val blobTargets = TargetBuffer(8)
    val bodyTargets = TargetBuffer(8)
    private val motionTarget = Target()
    private val sigTarget = Target()
    private var hasMotionTarget = false
    private var hasSigTarget = false
    private var bestSigPeerIndex = -1
    private var bestSigScore = 0f

    @Volatile var crosshairX = 0.5f
    @Volatile var crosshairY = 0.5f
    @Volatile var humanBoxHint = 0f

    // Lock-free HUD reticle feedback
    @Volatile var targetLocked = false
        private set
    @Volatile var lockStrength = 0f
        private set
    @Volatile var lockKind = HitResult.KIND_NONE
        private set
    @Volatile var lockPeerIndex = -1
        private set

    private val snapshotLock = Any()
    private val snapshot = HitSnapshot()

    private val sigLock = Any()
    private val oppSlots = Array(MAX_OPPONENTS) { OpponentSigSlot() }
    private val centerSig = ByteArray(PlayerIdentity.SIG_SIZE)
    private val bgLeftSig = ByteArray(PlayerIdentity.SIG_SIZE)
    private val bgRightSig = ByteArray(PlayerIdentity.SIG_SIZE)
    private val bgSig = ByteArray(PlayerIdentity.SIG_SIZE)
    private val sigScratch = IntArray(PlayerIdentity.SIG_SIZE)

    // Pre-allocated image buffers (~0.6 MB at 320x240)
    private val maxN = cfg.aw * cfg.ah
    private val small = ByteArray(maxN)
    private val enhanced = ByteArray(maxN)
    private val prevBuf = ByteArray(maxN)
    private val visited = ByteArray(maxN)
    private val stack = IntArray(maxN)
    private val hist = IntArray(256)
    private val lut = ByteArray(256)
    private val tracks = Array(8) { BlobTrack() }

    private var cw = cfg.ah
    private var ch = cfg.aw
    private var n = cw * ch
    private val mx = IntArray(max(cfg.aw, cfg.ah))
    private val my = IntArray(max(cfg.aw, cfg.ah))
    private var mapW = -1; private var mapH = -1; private var mapRot = -1

    private var statMean = 0f; private var statStd = 0f
    private var statLo = 0; private var statHi = 255

    private var hasPrev = false
    private var prevW = -1; private var prevH = -1
    private var prevLowLight = false; private var prevMean = 0f
    private var flashCooldown = 0

    private var frameNo = 0
    private var wasLowLight = false
    private var streak = 0
    private var lastLowLight = false
    private var lastKind = HitResult.KIND_NONE

    /** Register or update an opponent's 48-byte appearance signature (from Bluetooth photo or live SCAN). */
    fun setOpponentSignature(slotIndex: Int, signature: ByteArray?, isLocalScan: Boolean) {
        if (slotIndex !in 0 until MAX_OPPONENTS) return
        synchronized(sigLock) {
            val slot = oppSlots[slotIndex]
            if (signature == null || signature.size != PlayerIdentity.SIG_SIZE) {
                slot.active = false
                slot.localScan = false
            } else {
                System.arraycopy(signature, 0, slot.sig, 0, PlayerIdentity.SIG_SIZE)
                slot.active = true
                slot.localScan = isLocalScan
            }
        }
    }

    fun clearOpponentSignatures() {
        synchronized(sigLock) {
            for (i in 0 until MAX_OPPONENTS) {
                oppSlots[i].active = false
                oppSlots[i].localScan = false
            }
        }
    }

    /** Primary CV entry point with Y + compact U/V chroma planes (enables linked player photo matching). */
    fun processYuv(
        luma: ByteArray,
        u: ByteArray,
        v: ByteArray,
        w: Int,
        h: Int,
        uvW: Int,
        uvH: Int,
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
            hasSigTarget = false
            resetTracks()
            streak = 0
            hasPrev = false
            wasLowLight = lowLight
        }
        if (torchFlashSuppress) flashCooldown = 2 else if (flashCooldown > 0) flashCooldown--

        downsampleUpright(luma, w, h, rotationDeg)
        computeStats()

        val lightingJump = hasPrev && abs(statMean - prevMean) > 16f
        val suppressMotion = torchFlashSuppress || flashCooldown > 0 || lightingJump

        // 1. Player appearance signature matching (works even when opponent stands still in normal clothes!)
        hasSigTarget = if (!torchFlashSuppress) {
            detectSignatureMatch(luma, u, v, w, h, uvW, uvH, rotationDeg, lowLight)
        } else {
            bestSigPeerIndex = -1
            bestSigScore = 0f
            false
        }

        // 2. Bright markers + optional pose + dark motion cue
        val workBuf: ByteArray
        if (!lowLight) {
            workBuf = small
            if (cfg.blobsInLight) detectBlobs(lowLight = false, allowMotionCheck = !suppressMotion)
            else blobTargets.clear()
            val det = bodyDetector
            if (det != null && frameNo % cfg.bodyEveryN == 0) {
                bodyTargets.clear()
                det.detect(small, cw, ch, bodyTargets)
            }
            hasMotionTarget = if (cfg.motionInLight && !suppressMotion) {
                detectMotionTarget(workBuf, lowLight = false, gyroRateDegS = gyroRateDegS)
            } else false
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
            } else false
        }

        System.arraycopy(workBuf, 0, prevBuf, 0, n)
        hasPrev = true; prevW = cw; prevH = ch; prevLowLight = lowLight; prevMean = statMean
        lastLowLight = lowLight

        val current = findUnderCrosshair()
        streak = if (current != null) streak + 1 else 0
        val need = if (lastLowLight && lastKind != HitResult.KIND_SIGNATURE) cfg.confirmFramesDark else cfg.confirmFramesLight
        val confirmed = current != null && streak >= need

        val outPeer = if (hasSigTarget && bestSigPeerIndex >= 0) bestSigPeerIndex else -1
        val outSig = if (hasSigTarget) bestSigScore else 0f

        synchronized(snapshotLock) {
            if (confirmed && current != null) {
                snapshot.ready = true
                snapshot.kind = lastKind
                snapshot.viaBlob = lastKind == HitResult.KIND_BLOB || lastKind == HitResult.KIND_MOTION
                snapshot.score = current.score
                snapshot.sigScore = outSig
                snapshot.matchedPeerIndex = if (lastKind == HitResult.KIND_SIGNATURE || outSig >= 0.55f) outPeer else -1
                snapshot.cx = (current.left + current.right) * 0.5f
                snapshot.cy = (current.top + current.bottom) * 0.5f
                snapshot.boxHeight = current.bottom - current.top
                snapshot.boxComplete = !current.fromBlob && current.top > 0.02f && current.bottom < 0.98f
            } else {
                snapshot.ready = false
                snapshot.kind = HitResult.KIND_NONE
                snapshot.viaBlob = false
                snapshot.score = 0f
                snapshot.sigScore = outSig
                snapshot.matchedPeerIndex = -1
                snapshot.boxHeight = 0f
                snapshot.boxComplete = false
            }
        }

        if (current != null) {
            targetLocked = confirmed
            lockStrength = if (confirmed) current.score.coerceIn(0.45f, 1f) else (current.score * 0.5f).coerceIn(0.15f, 0.45f)
            lockKind = lastKind
            lockPeerIndex = outPeer
        } else {
            targetLocked = false
            lockStrength = 0f
            lockKind = HitResult.KIND_NONE
            lockPeerIndex = -1
        }
    }

    /** Thread-safe hit test. Reads only the latest snapshot written by [processYuv]. */
    fun testHit(out: HitResult): Boolean {
        out.reset()
        synchronized(snapshotLock) {
            if (!snapshot.ready) return false
            out.hit = true
            out.hitKind = snapshot.kind
            out.viaBlob = snapshot.viaBlob
            out.score = snapshot.score
            out.sigScore = snapshot.sigScore
            out.matchedPeerIndex = snapshot.matchedPeerIndex
            out.targetCenterX = snapshot.cx
            out.targetCenterY = snapshot.cy
            out.boxHeight = snapshot.boxHeight
            out.boxComplete = snapshot.boxComplete
            return true
        }
    }

    // ------------------------------------------------------------ signature matching

    private fun detectSignatureMatch(
        luma: ByteArray, u: ByteArray, v: ByteArray,
        w: Int, h: Int, uvW: Int, uvH: Int, rot: Int, lowLight: Boolean
    ): Boolean {
        var anyActive = false
        synchronized(sigLock) {
            for (i in 0 until MAX_OPPONENTS) if (oppSlots[i].active) { anyActive = true; break }
        }
        if (!anyActive || uvW <= 0 || uvH <= 0) {
            bestSigPeerIndex = -1; bestSigScore = 0f; return false
        }

        // Sample torso center box + left/right background margins (step 4 px -> <0.12 ms, zero alloc)
        PlayerIdentity.extractSignature(
            luma, u, v, w, h, uvW, uvH, rot,
            0.35f, 0.25f, 0.65f, 0.78f,
            stepPx = 4, smoothUv = false, outSig = centerSig, scratchCounts = sigScratch
        )
        PlayerIdentity.extractSignature(
            luma, u, v, w, h, uvW, uvH, rot,
            0.04f, 0.25f, 0.22f, 0.78f,
            stepPx = 5, smoothUv = false, outSig = bgLeftSig, scratchCounts = sigScratch
        )
        PlayerIdentity.extractSignature(
            luma, u, v, w, h, uvW, uvH, rot,
            0.78f, 0.25f, 0.96f, 0.78f,
            stepPx = 5, smoothUv = false, outSig = bgRightSig, scratchCounts = sigScratch
        )
        for (i in 0 until PlayerIdentity.SIG_SIZE) {
            bgSig[i] = (((bgLeftSig[i].toInt() and 0xFF) + (bgRightSig[i].toInt() and 0xFF)) / 2).toByte()
        }

        var winIdx = -1
        var winScore = 0f
        var winConf = 0f
        synchronized(sigLock) {
            for (i in 0 until MAX_OPPONENTS) {
                val slot = oppSlots[i]
                if (!slot.active) continue
                val cScore = PlayerIdentity.similarity(centerSig, slot.sig, lowLight)
                val bScore = PlayerIdentity.similarity(bgSig, slot.sig, lowLight)
                val contrast = cScore - bScore

                val minScore = when {
                    slot.localScan && lowLight -> 0.56f
                    slot.localScan -> 0.62f
                    lowLight -> 0.52f
                    else -> 0.58f
                }
                val minContrast = if (slot.localScan) 0.06f else 0.08f
                val closeOverride = if (slot.localScan) 0.78f else 0.80f

                if (cScore >= minScore && (contrast >= minContrast || cScore >= closeOverride)) {
                    val conf = (cScore * 0.7f + contrast.coerceAtLeast(0f) * 0.9f).coerceIn(0.4f, 1f)
                    if (conf > winConf) {
                        winConf = conf
                        winScore = cScore
                        winIdx = i
                    }
                }
            }
        }

        bestSigPeerIndex = winIdx
        bestSigScore = winScore
        if (winIdx < 0) return false

        sigTarget.left = 0.35f; sigTarget.right = 0.65f
        sigTarget.top = 0.25f; sigTarget.bottom = 0.78f
        sigTarget.score = winConf
        sigTarget.fromBlob = true
        sigTarget.isMotion = false
        return true
    }

    // ------------------------------------------------------------ internals

    private fun findUnderCrosshair(): Target? {
        val tol = cfg.hitTolerance
        val b = bodyTargets
        for (i in 0 until b.count) {
            val t = b.items[i]
            if (contains(t, tol)) { lastKind = HitResult.KIND_BODY; return t }
        }
        if (hasSigTarget && bestSigPeerIndex >= 0 && contains(sigTarget, tol)) {
            lastKind = HitResult.KIND_SIGNATURE
            return sigTarget
        }
        val s = blobTargets
        for (i in 0 until s.count) {
            val t = s.items[i]
            if (contains(t, tol)) { lastKind = HitResult.KIND_BLOB; return t }
        }
        if (hasMotionTarget && contains(motionTarget, tol * 0.7f)) {
            lastKind = HitResult.KIND_MOTION
            return motionTarget
        }
        lastKind = HitResult.KIND_NONE
        return null
    }

    private fun contains(t: Target, tol: Float): Boolean {
        val cx = crosshairX; val cy = crosshairY
        return cx >= t.left - tol && cx <= t.right + tol && cy >= t.top - tol && cy <= t.bottom + tol
    }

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
            0 -> for (y in 0 until ch) { val row = my[y] * w; for (x in 0 until cw) small[o++] = src[row + mx[x]] }
            90 -> for (y in 0 until ch) { val sx = my[y]; for (x in 0 until cw) small[o++] = src[(h - 1 - mx[x]) * w + sx] }
            180 -> for (y in 0 until ch) { val row = (h - 1 - my[y]) * w; for (x in 0 until cw) small[o++] = src[row + (w - 1 - mx[x])] }
            else -> for (y in 0 until ch) { val sx = w - 1 - my[y]; for (x in 0 until cw) small[o++] = src[mx[x] * w + sx] }
        }
    }

    private fun computeStats() {
        Arrays.fill(hist, 0)
        for (i in 0 until n) hist[small[i].toInt() and 0xFF]++
        var sum = 0L; var sumSq = 0L
        for (v in 0..255) { val c = hist[v]; sum += c.toLong() * v; sumSq += c.toLong() * v * v }
        statMean = sum.toFloat() / n
        statStd = sqrt(max(sumSq.toFloat() / n - statMean * statMean, 0f))
        var acc = 0; val loCut = n / 100; val hiCut = n - n / 200
        statLo = 0; statHi = 255; var loSet = false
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

    private fun detectBlobs(lowLight: Boolean, allowMotionCheck: Boolean) {
        blobTargets.clear()
        val minFloor = if (lowLight) cfg.minBrightDark else cfg.minBrightAbs
        val minProm = if (lowLight) cfg.minProminenceDark else cfg.minProminenceLight
        val sigma = if (lowLight) cfg.brightSigma * 0.9f else cfg.brightSigma
        val thr = min(250, max(minFloor, (statMean + sigma * statStd).toInt()))
        val maxArea = (n * cfg.maxBlobFraction).toInt()
        val hint = humanBoxHint
        Arrays.fill(visited, 0, n, 0)

        val w = cw; val h = ch
        for (sy in 0 until h) {
            val rowOff = sy * w
            for (sx in 0 until w) {
                val start = rowOff + sx
                if (visited[start].toInt() != 0 || (small[start].toInt() and 0xFF) < thr) continue
                var sp = 0
                stack[sp++] = sx or (sy shl 16)
                visited[start] = 1
                var area = 0
                var minX = w; var maxX = 0; var minY = h; var maxY = 0; var peak = 0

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
                val bw = maxX - minX + 1; val bh = maxY - minY + 1
                if (area > 20 && max(bw.toFloat() / bh, bh.toFloat() / bw) > cfg.maxAspectRatio) continue
                if (area > 90 && area.toFloat() / (bw * bh) > cfg.maxSolidFillRatio) continue
                val prom = borderProminence(minX, minY, maxX, maxY, peak)
                if (prom < minProm) continue

                val cxn = (minX + maxX + 1) * 0.5f / w
                val cyn = (minY + maxY + 1) * 0.5f / h
                val track = updateTrack(cxn, cyn, area)
                if (area > cfg.staticSuppressArea && track.staticFrames > cfg.staticSuppressFrames) {
                    if (!allowMotionCheck || !hasLocalMotion(minX, minY, maxX, maxY, lowLight)) continue
                }

                val t = blobTargets.next() ?: break
                if (hint > 0f) {
                    val topN = minY.toFloat() / h - 0.12f * hint
                    t.left = (cxn - hint * 0.22f).coerceIn(0f, 1f)
                    t.right = (cxn + hint * 0.22f).coerceIn(0f, 1f)
                    t.top = topN.coerceIn(0f, 1f)
                    t.bottom = (topN + hint).coerceIn(0f, 1f)
                } else {
                    val bwf = bw.toFloat(); val bhf = bh.toFloat()
                    t.left = ((minX - bwf * cfg.expandSide) / w).coerceIn(0f, 1f)
                    t.right = ((maxX + 1 + bwf * cfg.expandSide) / w).coerceIn(0f, 1f)
                    t.top = ((minY - bhf * cfg.expandUp) / h).coerceIn(0f, 1f)
                    t.bottom = ((maxY + 1 + bhf * cfg.expandDown) / h).coerceIn(0f, 1f)
                }
                t.score = ((peak / 255f) * 0.5f + (prom / 120f).coerceIn(0.2f, 1f) * 0.5f) * max(0.5f, min(1f, area / 28f))
                t.fromBlob = true
                t.isMotion = false
            }
        }
        pruneTracks()
    }

    private fun detectMotionTarget(work: ByteArray, lowLight: Boolean, gyroRateDegS: Float): Boolean {
        if (!hasPrev || prevW != cw || prevH != ch || prevLowLight != lowLight) return false
        if (gyroRateDegS > cfg.maxGyroForMotionDegS) return false
        val w = cw; val h = ch

        var gSum = 0L; var gCnt = 0; var yy = 4
        while (yy < h - 4) {
            val row = yy * w; var xx = 4
            while (xx < w - 4) {
                val idx = row + xx
                gSum += abs((work[idx].toInt() and 0xFF) - (prevBuf[idx].toInt() and 0xFF))
                gCnt++; xx += 4
            }
            yy += 4
        }
        if (gCnt == 0) return false
        val globalMotion = gSum.toFloat() / gCnt
        if (globalMotion > cfg.maxGlobalMotion) return false

        val cx = (crosshairX * w).toInt().coerceIn(8, w - 9)
        val cy = (crosshairY * h).toInt().coerceIn(8, h - 9)
        val innerR = (min(w, h) * 0.14f).toInt().coerceAtLeast(14)
        val outerR = (min(w, h) * 0.30f).toInt().coerceAtLeast(innerR + 12)

        val x0 = max(2, cx - outerR); val x1 = min(w - 3, cx + outerR)
        val y0 = max(2, cy - outerR); val y1 = min(h - 3, cy + outerR)
        val ix0 = cx - innerR; val ix1 = cx + innerR; val iy0 = cy - innerR; val iy1 = cy + innerR
        val diffThr = max(if (lowLight) 15 else 20, (globalMotion * 2.1f + 9f + gyroRateDegS * 0.1f).toInt())

        var cSum = 0L; var cEdge = 0L; var cActive = 0; var cCnt = 0
        var sSum = 0L; var sCnt = 0
        var y = y0
        while (y <= y1) {
            val row = y * w; val inY = y in iy0..iy1; var x = x0
            while (x <= x1) {
                val idx = row + x
                val cur = work[idx].toInt() and 0xFF
                val diff = abs(cur - (prevBuf[idx].toInt() and 0xFF))
                if (inY && x in ix0..ix1) {
                    cSum += diff
                    if (diff >= diffThr) cActive++
                    cEdge += abs(cur - (work[idx + 1].toInt() and 0xFF)) + abs(cur - (work[idx + w].toInt() and 0xFF))
                    cCnt++
                } else {
                    sSum += diff; sCnt++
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

        if (activeFrac < (if (lowLight) 0.07f else 0.09f)) return false
        if (edgeMean < (if (lowLight) 8f else 6f)) return false
        if (centerDiff < max(5f, surroundDiff * 1.4f + 3.5f)) return false

        val halfNormX = innerR.toFloat() / w
        val halfNormY = innerR.toFloat() / h
        motionTarget.left = (crosshairX - halfNormX).coerceIn(0f, 1f)
        motionTarget.right = (crosshairX + halfNormX).coerceIn(0f, 1f)
        motionTarget.top = (crosshairY - halfNormY * 1.15f).coerceIn(0f, 1f)
        motionTarget.bottom = (crosshairY + halfNormY * 1.35f).coerceIn(0f, 1f)
        motionTarget.fromBlob = true
        motionTarget.isMotion = true
        motionTarget.score = ((centerDiff - surroundDiff) / 28f).coerceIn(0.35f, 0.95f)
        return true
    }

    private fun borderProminence(minX: Int, minY: Int, maxX: Int, maxY: Int, peak: Int): Int {
        val w = cw; val h = ch
        val bx0 = max(0, minX - 2); val bx1 = min(w - 1, maxX + 2)
        val by0 = max(0, minY - 2); val by1 = min(h - 1, maxY + 2)
        var sum = 0; var cnt = 0
        val stepX = max(1, (bx1 - bx0) / 12); val stepY = max(1, (by1 - by0) / 12)
        var x = bx0
        while (x <= bx1) {
            sum += small[by0 * w + x].toInt() and 0xFF
            sum += small[by1 * w + x].toInt() and 0xFF
            cnt += 2; x += stepX
        }
        var y = by0 + stepY
        while (y < by1) {
            sum += small[y * w + bx0].toInt() and 0xFF
            sum += small[y * w + bx1].toInt() and 0xFF
            cnt += 2; y += stepY
        }
        return peak - (if (cnt == 0) 0 else sum / cnt)
    }

    private fun hasLocalMotion(minX: Int, minY: Int, maxX: Int, maxY: Int, lowLight: Boolean): Boolean {
        if (!hasPrev || prevW != cw || prevH != ch) return false
        val w = cw; val src = if (lowLight) enhanced else small
        val stepX = max(1, (maxX - minX + 1) / 8); val stepY = max(1, (maxY - minY + 1) / 8)
        var sum = 0; var cnt = 0; var y = minY
        while (y <= maxY) {
            val row = y * w; var x = minX
            while (x <= maxX) {
                val idx = row + x
                sum += abs((src[idx].toInt() and 0xFF) - (prevBuf[idx].toInt() and 0xFF))
                cnt++; x += stepX
            }
            y += stepY
        }
        return cnt > 0 && sum.toFloat() / cnt >= 10f
    }

    private fun updateTrack(cx: Float, cy: Float, area: Int): BlobTrack {
        var best: BlobTrack? = null; var bestDist = 0.06f * 0.06f
        for (i in tracks.indices) {
            val tr = tracks[i]; if (!tr.active) continue
            val dx = cx - tr.cx; val dy = cy - tr.cy; val d2 = dx * dx + dy * dy
            if (d2 < bestDist) { bestDist = d2; best = tr }
        }
        if (best != null) {
            if (bestDist < 0.012f * 0.012f) best.staticFrames++ else best.staticFrames = 0
            best.cx = cx; best.cy = cy; best.area = area; best.seenFrame = frameNo
            return best
        }
        var slot = tracks[0]
        for (i in tracks.indices) {
            if (!tracks[i].active) { slot = tracks[i]; break }
            if (tracks[i].seenFrame < slot.seenFrame) slot = tracks[i]
        }
        slot.active = true; slot.cx = cx; slot.cy = cy; slot.area = area; slot.staticFrames = 0; slot.seenFrame = frameNo
        return slot
    }

    private fun pruneTracks() {
        for (i in tracks.indices) if (tracks[i].active && frameNo - tracks[i].seenFrame > 3) tracks[i].active = false
    }

    private fun resetTracks() {
        for (i in tracks.indices) { tracks[i].active = false; tracks[i].staticFrames = 0; tracks[i].seenFrame = -1 }
    }

    private fun push(nx: Int, ny: Int, idx: Int, thr: Int, sp: Int): Int {
        if (visited[idx].toInt() != 0 || (small[idx].toInt() and 0xFF) < thr) return sp
        visited[idx] = 1
        stack[sp] = nx or (ny shl 16)
        return sp + 1
    }

    companion object {
        const val MAX_OPPONENTS = 8
    }
}
