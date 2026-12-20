package drumalong.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

enum class Inst {
    KICK, SNARE, GHOST, HAT, OPEN_HAT, CRASH, TOM_HI, TOM_MID, TOM_LO, STICK, CLICK,
    // tabla: dayan (right, tuned) strokes, then bayan (left, bass) strokes
    NA, TIN, TUN, TE, RE, GE, GE_BEND, KE,
    // both drums at once (recorded together)
    DHA, DHIN;

    val isTabla get() = ordinal >= NA.ordinal
    val isDayan get() = this == NA || this == TIN || this == TUN || this == TE || this == RE || this == DHA || this == DHIN
    val isBayan get() = this == GE || this == GE_BEND || this == KE || this == DHA || this == DHIN
    /** Strokes that stop the ringing of the same drum, as a hand pressing on the skin does. */
    val damps get() = this == TE || this == RE || this == KE || this == GE || this == GE_BEND
}

/** Synthesised drum kit (drum-machine style), rendered once at the given sample rate. */
class DrumKit(val sr: Int, private val bank: TablaBank? = null) {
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

    @Volatile private var tabla: Map<Inst, List<FloatArray>> = renderTabla(277.18)
    @Volatile var saHz = 277.18
        private set

    /** Recorded strokes when a bank is given, otherwise the synthesised fallback. */
    private fun renderTabla(hz: Double) = bank?.render(hz, sr) ?: TablaSynth(sr).render(hz)
    private var round = 0

    /** Re-tunes the tabla so the dayan rings at [hz] (its "Sa"). Takes a few ms; safe while playing. */
    fun retune(hz: Double) {
        if (kotlin.math.abs(hz - saHz) < 0.01) return
        tabla = renderTabla(hz)
        saHz = hz
    }

    operator fun get(i: Inst): FloatArray = if (i.isTabla) tabla.getValue(i)[0] else samples.getValue(i)

    /** A sample for this hit; tabla strokes rotate through slightly different takes. */
    fun pick(i: Inst): FloatArray {
        if (!i.isTabla) return samples.getValue(i)
        val v = tabla.getValue(i)
        return v[(round++ and 0x7fffffff) % v.size]
    }
}

/**
 * Modal tabla synthesis. The dayan's black spot (syahi) makes its overtones nearly harmonic, so each
 * dayan stroke is a set of damped partials at 1-5 x Sa, weighted by where the finger strikes: Na at
 * the rim (bright, fundamental damped), Tin between rim and spot (open), Tun on the spot (deep,
 * mostly fundamental), Te/Re closed (finger stays on the skin: a short dull thud). The bayan's Ge
 * is a low tone a fifth below the lower Sa that rises slightly as the palm presses; Ghe (GE_BEND)
 * rises further; Ke is a flat-palm slap.
 */
class TablaSynth(private val sr: Int, private val variants: Int = 3) {
    private class Partial(val ratio: Double, val amp: Double, val decay: Double)

    private fun lowpass(x: FloatArray, fc: Double): FloatArray {
        val a = 1.0 / (1.0 + sr / (2 * PI * fc)); var p = 0.0
        return FloatArray(x.size) { p += a * (x[it] - p); p.toFloat() }
    }

    private fun highpass(x: FloatArray, fc: Double): FloatArray {
        val lp = lowpass(x, fc)
        return FloatArray(x.size) { x[it] - lp[it] }
    }

    private fun normalize(x: FloatArray, peak: Float): FloatArray {
        val m = x.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-9f)
        for (i in x.indices) x[i] = x[i] / m * peak
        return x
    }

    /** Damped partials with a small pitch drop at the attack (the skin is briefly stretched). */
    private fun modal(f0: Double, partials: List<Partial>, len: Double, bend: Double, bendT: Double,
                      rnd: Random, click: Double, clickFc: Double): FloatArray {
        val n = (len * sr).toInt()
        val x = FloatArray(n)
        val detune = 1 + (rnd.nextDouble() - 0.5) * 0.008
        for (p in partials) {
            var ph = rnd.nextDouble() * 2 * PI
            val amp = p.amp * (0.9 + 0.2 * rnd.nextDouble())
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                val f = f0 * p.ratio * detune * (1 + bend * exp(-t / bendT))
                ph += 2 * PI * f / sr
                x[i] += (amp * sin(ph) * exp(-t / p.decay)).toFloat()
            }
        }
        if (click > 0) {
            val cn = (0.012 * sr).toInt()
            val noise = FloatArray(cn) { rnd.nextFloat() * 2 - 1 }
            val c = lowpass(highpass(noise, clickFc * 0.4), clickFc)
            for (i in 0 until cn) x[i] += (c[i] * click * exp(-i.toDouble() / sr / 0.0025)).toFloat()
        }
        // 1 ms fade-in so the start has no step
        val a = (0.001 * sr).toInt()
        for (i in 0 until minOf(a, n)) x[i] *= i.toFloat() / a
        return x
    }

    /** Bayan: low tone whose pitch rises by [rise] (fraction) over [riseT] s as the palm presses. */
    private fun bayan(fb: Double, rise: Double, riseT: Double, decay: Double, len: Double, rnd: Random): FloatArray {
        val n = (len * sr).toInt()
        val x = FloatArray(n)
        val parts = listOf(Partial(1.0, 1.0, decay), Partial(2.0, 0.25, decay * 0.5), Partial(2.92, 0.12, decay * 0.3))
        for (p in parts) {
            var ph = rnd.nextDouble() * 2 * PI
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                val f = fb * p.ratio * (1 + rise * (1 - exp(-t / riseT))) * (1 + 0.03 * exp(-t / 0.01))
                ph += 2 * PI * f / sr
                x[i] += (p.amp * sin(ph) * exp(-t / p.decay)).toFloat()
            }
        }
        // soft skin thump
        val tn = (0.03 * sr).toInt()
        val thump = lowpass(FloatArray(tn) { rnd.nextFloat() * 2 - 1 }, 500.0)
        for (i in 0 until tn) x[i] += (thump[i] * 0.6 * exp(-i.toDouble() / sr / 0.008)).toFloat()
        val a = (0.0015 * sr).toInt()
        for (i in 0 until minOf(a, n)) x[i] *= i.toFloat() / a
        return x
    }

    fun render(sa: Double): Map<Inst, List<FloatArray>> {
        val fb = (sa / 2 * Math.pow(2.0, -7.0 / 12)).coerceIn(70.0, 140.0) // Pa below the lower Sa
        val out = HashMap<Inst, List<FloatArray>>()
        fun take(inst: Inst, peak: Float, make: (Random) -> FloatArray) {
            out[inst] = List(variants) { v -> normalize(make(Random(inst.ordinal * 31 + v)), peak * (0.94f + 0.06f * v / variants)) }
        }
        take(Inst.NA, 0.75f) { r ->
            modal(sa, listOf(Partial(1.0, 0.25, 0.18), Partial(2.0, 1.0, 0.55), Partial(3.0, 0.65, 0.40),
                Partial(4.0, 0.40, 0.25), Partial(5.0, 0.22, 0.16), Partial(6.02, 0.10, 0.08)),
                0.9, 0.012, 0.015, r, 0.5, 6000.0)
        }
        take(Inst.TIN, 0.7f) { r ->
            modal(sa, listOf(Partial(1.0, 1.0, 0.85), Partial(2.0, 0.55, 0.55), Partial(3.0, 0.35, 0.35),
                Partial(4.0, 0.18, 0.22), Partial(5.0, 0.08, 0.12)),
                1.3, 0.01, 0.02, r, 0.25, 4000.0)
        }
        take(Inst.TUN, 0.7f) { r ->
            modal(sa, listOf(Partial(1.0, 1.0, 1.2), Partial(2.0, 0.22, 0.5), Partial(3.0, 0.08, 0.25)),
                1.6, 0.015, 0.03, r, 0.15, 2500.0)
        }
        take(Inst.TE, 0.55f) { r ->
            modal(sa, listOf(Partial(1.0, 0.6, 0.035), Partial(2.0, 0.4, 0.025), Partial(3.1, 0.25, 0.018)),
                0.12, 0.02, 0.01, r, 1.0, 2500.0)
        }
        take(Inst.RE, 0.42f) { r ->
            modal(sa, listOf(Partial(1.0, 0.4, 0.03), Partial(2.0, 0.45, 0.02), Partial(3.1, 0.3, 0.015)),
                0.1, 0.02, 0.01, r, 1.2, 4000.0)
        }
        take(Inst.GE, 0.85f) { r -> bayan(fb, 0.06, 0.09, 0.55, 1.0, r) }
        take(Inst.GE_BEND, 0.9f) { r -> bayan(fb, 0.38, 0.22, 0.75, 1.3, r) }
        take(Inst.KE, 0.55f) { r ->
            val n = (0.09 * sr).toInt()
            val slap = lowpass(highpass(FloatArray(n) { r.nextFloat() * 2 - 1 }, 150.0), 1200.0)
            FloatArray(n) { i ->
                val t = i.toDouble() / sr
                (slap[i] * exp(-t / 0.018) + 0.5 * sin(2 * PI * fb * 1.6 * t) * exp(-t / 0.02)).toFloat()
            }
        }
        fun mix(a: Inst, b: Inst, gb: Float) = out[a]!!.indices.map { v ->
            val x = out[a]!![v]; val y = out[b]!![v]
            FloatArray(maxOf(x.size, y.size)) { (if (it < x.size) x[it] else 0f) + gb * (if (it < y.size) y[it] else 0f) }
        }
        out[Inst.DHA] = mix(Inst.NA, Inst.GE, 0.85f)
        out[Inst.DHIN] = mix(Inst.TIN, Inst.GE, 0.8f)
        return out
    }
}
