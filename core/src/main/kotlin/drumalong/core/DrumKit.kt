package drumalong.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

enum class Inst { KICK, SNARE, GHOST, HAT, OPEN_HAT, CRASH, TOM_HI, TOM_MID, TOM_LO, STICK, CLICK }

/** Synthesised drum kit (drum-machine style), rendered once at the given sample rate. */
class DrumKit(val sr: Int) {
    private val rnd = Random(7)
    private fun buf(sec: Double) = FloatArray((sec * sr).toInt())

    private fun noise(n: Int) = FloatArray(n) { rnd.nextFloat() * 2f - 1f }

    private fun highpass(x: FloatArray, fc: Double): FloatArray {
        val rc = 1.0 / (2 * PI * fc); val dt = 1.0 / sr; val a = rc / (rc + dt)
        val y = FloatArray(x.size); var py = 0.0; var px = 0.0
        for (i in x.indices) { py = a * (py + x[i] - px); px = x[i].toDouble(); y[i] = py.toFloat() }
        return y
    }

    private fun lowpass(x: FloatArray, fc: Double): FloatArray {
        val dt = 1.0 / sr; val rc = 1.0 / (2 * PI * fc); val a = dt / (rc + dt)
        val y = FloatArray(x.size); var p = 0.0
        for (i in x.indices) { p += a * (x[i] - p); y[i] = p.toFloat() }
        return y
    }

    private fun normalize(x: FloatArray, peak: Float): FloatArray {
        val m = x.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-9f)
        for (i in x.indices) x[i] = x[i] / m * peak
        return x
    }

    private fun sweep(f0: Double, f1: Double, sweepT: Double, decay: Double, len: Double): FloatArray {
        val x = buf(len); var ph = 0.0
        for (i in x.indices) {
            val t = i.toDouble() / sr
            val f = f1 + (f0 - f1) * exp(-t / sweepT)
            ph += 2 * PI * f / sr
            x[i] = (sin(ph) * exp(-t / decay)).toFloat()
        }
        return x
    }

    private fun env(x: FloatArray, decay: Double, attack: Double = 0.0005): FloatArray {
        for (i in x.indices) {
            val t = i.toDouble() / sr
            val a = if (t < attack) t / attack else 1.0
            x[i] = (x[i] * a * exp(-t / decay)).toFloat()
        }
        return x
    }

    private fun metal(len: Double): FloatArray {
        // six detuned square waves, the classic analog cymbal recipe
        val freqs = doubleArrayOf(205.3, 304.4, 369.6, 522.7, 540.0, 800.0).map { it * 1.6 }
        val x = buf(len)
        for (i in x.indices) {
            val t = i.toDouble() / sr
            var s = 0.0
            for (f in freqs) s += if (sin(2 * PI * f * t) >= 0) 1.0 else -1.0
            x[i] = (s / 6 + 0.6 * (rnd.nextDouble() * 2 - 1)).toFloat()
        }
        return highpass(highpass(x, 6000.0), 6000.0)
    }

    private fun mix(a: FloatArray, b: FloatArray, gb: Float): FloatArray {
        val y = FloatArray(maxOf(a.size, b.size))
        for (i in a.indices) y[i] += a[i]
        for (i in b.indices) y[i] += b[i] * gb
        return y
    }

    val samples: Map<Inst, FloatArray> = buildMap {
        val click = env(highpass(noise((0.004 * sr).toInt()), 2000.0), 0.002)
        put(Inst.KICK, normalize(mix(sweep(160.0, 48.0, 0.03, 0.28, 0.5), click, 0.25f), 0.95f))
        val snareBody = sweep(260.0, 185.0, 0.02, 0.09, 0.3)
        val snareNoise = env(lowpass(highpass(noise((0.3 * sr).toInt()), 1500.0), 9000.0), 0.12)
        val snare = normalize(mix(snareBody, snareNoise, 1.4f), 0.8f)
        put(Inst.SNARE, snare)
        put(Inst.GHOST, FloatArray(snare.size) { snare[it] * 0.22f })
        put(Inst.HAT, normalize(env(metal(0.12), 0.03), 0.38f))
        put(Inst.OPEN_HAT, normalize(env(metal(0.6), 0.22), 0.38f))
        put(Inst.CRASH, normalize(env(mix(metal(2.0), highpass(noise(2 * sr), 3000.0), 0.8f), 0.8), 0.55f))
        put(Inst.TOM_HI, normalize(sweep(260.0, 200.0, 0.05, 0.25, 0.5), 0.7f))
        put(Inst.TOM_MID, normalize(sweep(200.0, 150.0, 0.05, 0.28, 0.55), 0.7f))
        put(Inst.TOM_LO, normalize(sweep(150.0, 105.0, 0.05, 0.32, 0.6), 0.75f))
        put(Inst.STICK, normalize(env(mix(highpass(noise((0.04 * sr).toInt()), 2500.0),
            sweep(1800.0, 1600.0, 0.01, 0.008, 0.04), 2f), 0.012), 0.5f))
        // calibration click: sharp broadband onset
        val c = buf(0.02)
        for (i in c.indices) c[i] = (sin(2 * PI * 2000.0 * i / sr) * exp(-i.toDouble() / sr / 0.004)).toFloat()
        put(Inst.CLICK, normalize(c, 0.9f))
    }

    operator fun get(i: Inst) = samples.getValue(i)
}
