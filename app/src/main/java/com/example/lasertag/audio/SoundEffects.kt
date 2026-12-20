package com.example.lasertag.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Zero-dependency synthesized sci-fi laser-tag sound effects using SoundPool (USAGE_GAME).
 * Generates tiny 16-bit mono 22.05 kHz WAV files once on a background thread into cacheDir
 * so the APK stays tiny, needs zero external audio assets, and playback allocates nothing.
 */
class SoundEffects(context: Context) {

    @Volatile var muted = false
    @Volatile private var released = false

    private val pool: SoundPool
    private val genExec = Executors.newSingleThreadExecutor { r -> Thread(r, "sfx-init") }
    private val cacheDir = File(context.cacheDir, "lw_sfx")

    @Volatile private var idLaser = 0
    @Volatile private var idLock = 0
    @Volatile private var idHit = 0
    @Volatile private var idKill = 0
    @Volatile private var idDamage = 0
    @Volatile private var idLink = 0
    @Volatile private var idSnap = 0
    @Volatile private var idTick = 0
    @Volatile private var idGo = 0
    @Volatile private var idVictory = 0
    @Volatile private var idDefeat = 0
    @Volatile private var idMiss = 0
    @Volatile private var idTorch = 0

    init {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        pool = SoundPool.Builder()
            .setMaxStreams(6)
            .setAudioAttributes(attrs)
            .build()

        genExec.execute {
            if (released) return@execute
            try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                idLaser = load("laser.wav", genLaser())
                idLock = load("lock.wav", genLockChirp())
                idHit = load("hit.wav", genHitConfirm())
                idKill = load("kill.wav", genKillChime())
                idDamage = load("damage.wav", genDamageTaken())
                idLink = load("link.wav", genLinkChime())
                idSnap = load("snap.wav", genShutterSnap())
                idTick = load("tick.wav", genCountdownTick())
                idGo = load("go.wav", genCountdownGo())
                idVictory = load("victory.wav", genVictory())
                idDefeat = load("defeat.wav", genDefeat())
                idMiss = load("miss.wav", genMissClick())
                idTorch = load("torch.wav", genTorchClick())
            } catch (_: Exception) { /* keep silent if cache write unavailable */ }
        }
    }

    fun playLaser() = play(idLaser, 0.90f, 1.0f)
    fun playLock() = play(idLock, 0.35f, 1.0f)
    fun playHit() = play(idHit, 0.95f, 1.0f)
    fun playKill() = play(idKill, 1.0f, 1.0f)
    fun playDamage() = play(idDamage, 0.95f, 1.0f)
    fun playLink() = play(idLink, 0.80f, 1.0f)
    fun playSnap() = play(idSnap, 0.75f, 1.0f)
    fun playTick() = play(idTick, 0.70f, 1.0f)
    fun playGo() = play(idGo, 0.90f, 1.0f)
    fun playVictory() = play(idVictory, 0.90f, 1.0f)
    fun playDefeat() = play(idDefeat, 0.90f, 1.0f)
    fun playMiss() = play(idMiss, 0.45f, 1.0f)
    fun playTorch() = play(idTorch, 0.55f, 1.0f)

    private fun play(id: Int, vol: Float, rate: Float) {
        if (muted || released || id == 0) return
        pool.play(id, vol, vol, 1, 0, rate)
    }

    fun release() {
        released = true
        genExec.shutdownNow()
        try { pool.release() } catch (_: Exception) { }
    }

    private fun load(name: String, pcm: ShortArray): Int {
        if (released) return 0
        val file = File(cacheDir, name)
        writeWav(file, pcm)
        return pool.load(file.absolutePath, 1)
    }

    // --------------------------------------------------------- synthesis (22050 Hz mono)

    private fun samples(ms: Int): Int = SR * ms / 1000

    private fun genLaser(): ShortArray {
        val n = samples(145)
        val out = ShortArray(n)
        var phase = 0.0
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val p = i.toFloat() / n
            val freq = 1480.0 * exp(-p * 2.9) + 190.0
            phase += 2.0 * PI * freq / SR
            val env = (if (p < 0.06f) p / 0.06f else 1f) * exp(-t * 18.0).toFloat()
            val body = sin(phase) + 0.35 * sin(phase * 2.03)
            out[i] = (body * env * 20000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genLockChirp(): ShortArray {
        val n = samples(85)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val p = i.toFloat() / n
            val freq = if (p < 0.45f) 1180.0 else 1560.0
            val localP = if (p < 0.45f) p / 0.45f else (p - 0.45f) / 0.55f
            val env = if (p in 0.40f..0.46f) 0.1f else (1f - localP) * 0.7f
            out[i] = (sin(2.0 * PI * freq * i / SR) * env * 14000.0).toInt().toShort()
        }
        return out
    }

    private fun genHitConfirm(): ShortArray {
        val n = samples(155)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val env = exp(-t * 19.0).toFloat()
            val s = 0.65 * sin(2.0 * PI * 987.77 * t) + 0.45 * sin(2.0 * PI * 1480.0 * t)
            out[i] = (s * env * 22000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genKillChime(): ShortArray {
        val notes = doubleArrayOf(587.33, 880.0, 1174.66, 1760.0)
        val n = samples(420)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            var s = 0.0
            for (k in notes.indices) {
                val start = k * 0.065f
                if (t >= start) {
                    val lt = t - start
                    s += sin(2.0 * PI * notes[k] * lt) * exp(-lt * 10.0) * 0.45
                }
            }
            out[i] = (s * 24000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genDamageTaken(): ShortArray {
        val n = samples(190)
        val out = ShortArray(n)
        var phase = 0.0
        var noiseSeed = 0x1337ABCD
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val freq = 155.0 * exp(-t * 9.0) + 46.0
            phase += 2.0 * PI * freq / SR
            noiseSeed = noiseSeed * 1664525 + 1013904223
            val nz = ((noiseSeed ushr 16) and 0xFFFF) / 32768.0 - 1.0
            val env = exp(-t * 14.0).toFloat()
            val s = 0.85 * sin(phase) + 0.25 * nz * exp(-t * 32.0)
            out[i] = (s * env * 28000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genLinkChime(): ShortArray {
        val n = samples(220)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val f1 = if (t < 0.095f) 659.25 else 987.77
            val lt = if (t < 0.095f) t else t - 0.095f
            val env = exp(-lt * 14.0).toFloat()
            out[i] = (sin(2.0 * PI * f1 * t) * env * 19000.0).toInt().toShort()
        }
        return out
    }

    private fun genShutterSnap(): ShortArray {
        val n = samples(95)
        val out = ShortArray(n)
        var seed = 0x55AA1122
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            seed = seed * 1664525 + 1013904223
            val nz = ((seed ushr 16) and 0xFFFF) / 32768.0 - 1.0
            val click1 = exp(-t * 120.0)
            val click2 = if (t > 0.032f) exp(-(t - 0.032) * 95.0) else 0.0
            val s = (nz * 0.6 + sin(2.0 * PI * 1800.0 * t) * 0.4) * (click1 + click2)
            out[i] = (s * 22000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genCountdownTick(): ShortArray {
        val n = samples(110)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val env = exp(-t * 22.0).toFloat()
            out[i] = (sin(2.0 * PI * 784.0 * t) * env * 19000.0).toInt().toShort()
        }
        return out
    }

    private fun genCountdownGo(): ShortArray {
        val n = samples(300)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val env = exp(-t * 6.5).toFloat()
            val s = 0.45 * sin(2.0 * PI * 523.25 * t) +
                0.4 * sin(2.0 * PI * 659.25 * t) +
                0.45 * sin(2.0 * PI * 1046.5 * t)
            out[i] = (s * env * 22000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genVictory(): ShortArray {
        val notes = doubleArrayOf(523.25, 659.25, 783.99, 1046.50)
        val n = samples(650)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            var s = 0.0
            for (k in notes.indices) {
                val start = k * 0.11f
                if (t >= start) {
                    val lt = t - start
                    s += sin(2.0 * PI * notes[k] * lt) * exp(-lt * 4.8) * 0.42
                }
            }
            out[i] = (s * 24000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genDefeat(): ShortArray {
        val notes = doubleArrayOf(392.0, 349.23, 293.66, 220.0)
        val n = samples(600)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            var s = 0.0
            for (k in notes.indices) {
                val start = k * 0.12f
                if (t >= start) {
                    val lt = t - start
                    s += (sin(2.0 * PI * notes[k] * lt) + 0.25 * sin(4.0 * PI * notes[k] * lt)) * exp(-lt * 5.2) * 0.38
                }
            }
            out[i] = (s * 23000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun genMissClick(): ShortArray {
        val n = samples(55)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val env = exp(-t * 85.0).toFloat()
            out[i] = (sin(2.0 * PI * 320.0 * t) * env * 12000.0).toInt().toShort()
        }
        return out
    }

    private fun genTorchClick(): ShortArray {
        val n = samples(45)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / SR
            val env = exp(-t * 110.0).toFloat()
            out[i] = (sin(2.0 * PI * 2100.0 * t) * env * 14000.0).toInt().toShort()
        }
        return out
    }

    private fun writeWav(file: File, pcm: ShortArray) {
        val dataBytes = pcm.size * 2
        val total = 44 + dataBytes
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        putIntLE(header, 4, total - 8)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        putIntLE(header, 16, 16)           // PCM chunk size
        putShortLE(header, 20, 1)          // PCM format
        putShortLE(header, 22, 1)          // mono
        putIntLE(header, 24, SR)           // sample rate
        putIntLE(header, 28, SR * 2)       // byte rate
        putShortLE(header, 32, 2)          // block align
        putShortLE(header, 34, 16)         // bits per sample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        putIntLE(header, 40, dataBytes)

        val raw = ByteArray(dataBytes)
        var o = 0
        for (s in pcm) {
            val v = s.toInt()
            raw[o++] = (v and 0xFF).toByte()
            raw[o++] = ((v ushr 8) and 0xFF).toByte()
        }
        FileOutputStream(file).use {
            it.write(header)
            it.write(raw)
        }
    }

    private fun putIntLE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun putShortLE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private companion object {
        const val SR = 22050
    }
}
