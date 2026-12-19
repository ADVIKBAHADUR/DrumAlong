package drumalong.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong

/** Beat clock: beat number n (a "pulse" at the tracker's level) happens at tA + (n - nA) * period. */
data class Clock(val tA: Double, val nA: Long, val period: Double, val serial: Int) {
    fun beatTime(n: Double) = tA + (n - nA) * period
    fun beatPos(t: Double) = nA + (t - tA) / period
}

/**
 * Turns the neural net's beats/downbeats into a beat clock ("direct steering"): every update fits a
 * line through the recent beats and sets the clock straight from it. Small phase errors are applied
 * immediately; a jump of more than 0.3 beat must be reported by two consecutive updates, and a tempo
 * change of more than 20 % by two (four once the clock is well locked), before it is accepted. Downbeats vote for where beat "1" falls, and the
 * spacing between downbeats votes for 3/4 versus 4/4.
 */
class Tracker {
    @Volatile var clock: Clock? = null
        private set
    @Volatile var confidence = 0
        private set
    @Volatile var meterAuto = 4
        private set

    private val votes = mapOf(3 to DoubleArray(3), 4 to DoubleArray(4))
    private var meter3 = 0.0
    private var meter4 = 0.0
    private var pendingErr = 0.0
    private var pendingCount = 0
    private var pendingTempo = Double.NaN
    private var pendingTempoCount = 0
    private var misses = 0
    private var serial = 0

    @Synchronized fun reset() {
        clock = null; confidence = 0; meterAuto = 4
        votes.values.forEach { it.fill(0.0) }
        meter3 = 0.0; meter4 = 0.0; pendingCount = 0; pendingTempo = Double.NaN; misses = 0
    }

    @Synchronized fun barOffset(meter: Int): Int {
        val v = votes.getValue(meter)
        return v.indices.maxByOrNull { v[it] } ?: 0
    }

    @Synchronized fun update(beatsIn: DoubleArray, downsIn: DoubleArray, windowEnd: Double) {
        val lo = windowEnd - 8.0
        val hi = windowEnd - 0.08 // peaks at the very edge may still be rising
        val beats = beatsIn.filter { it in lo..hi }
        if (beats.size < 4) {
            if (++misses > 4) confidence = 0
            return
        }
        misses = 0
        val recent = beats.takeLast(9)
        val ibis = recent.zipWithNext { a, b -> b - a }.sorted()
        val p0 = ibis[ibis.size / 2]
        if (p0 !in 0.25..1.6) return
        val tLast = beats.last()
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        val used = HashSet<Long>()
        for (b in beats.asReversed()) {
            val k = ((b - tLast) / p0).roundToLong()
            val r = b - (tLast + k * p0)
            if (abs(r) > 0.25 * p0 || !used.add(k)) continue
            val w = exp(k / 8.0) // recent beats count most
            sw += w; sx += w * k; sy += w * b; sxx += w * k * k; sxy += w * k * b
        }
        if (used.size < 4) return
        val det = sw * sxx - sx * sx
        var slope = if (det > 1e-9) (sw * sxy - sx * sy) / det else p0
        if (slope / p0 !in 0.85..1.15) slope = p0
        val t0 = (sy - slope * sx) / sw
        apply(t0, slope)
        updateDownbeats(downsIn, lo, hi)
    }

    private val trace = System.getProperty("trace") != null

    private fun apply(t0: Double, p: Double) {
        val c = clock
        if (trace && c != null) println(String.format("TRACE t0=%.3f p=%.3f cp=%.3f err=%.2f pend=%d conf=%d", t0, p, c.period, c.beatPos(t0) - Math.round(c.beatPos(t0)), pendingCount, confidence))
        if (c == null) {
            clock = Clock(t0, 0, p, ++serial); confidence = 1; return
        }
        if (abs(p / c.period - 1) > 0.2) {
            if (!pendingTempo.isNaN() && abs(p / pendingTempo - 1) < 0.1) pendingTempoCount++
            else { pendingTempo = p; pendingTempoCount = 1 }
            // a well-locked clock needs 2 s of agreement before it changes tempo level
            if (pendingTempoCount >= (if (confidence >= 8) 4 else 2)) {
                clock = Clock(t0, 0, p, ++serial); confidence = 1; pendingTempo = Double.NaN
                votes.values.forEach { it.fill(0.0) }
            }
            return
        }
        pendingTempo = Double.NaN
        val nf = c.beatPos(t0)
        val n = nf.roundToLong()
        val err = nf - n
        val newP = 0.4 * c.period + 0.6 * p
        if (abs(err) < 0.3) {
            pendingCount = 0
            clock = Clock(t0, n, newP, c.serial); confidence++
        } else {
            if (pendingCount > 0 && abs(err - pendingErr) < 0.15) pendingCount++
            else { pendingErr = err; pendingCount = 1 }
            if (pendingCount >= 2) {
                clock = Clock(t0, n, newP, c.serial); confidence = 1; pendingCount = 0
            }
        }
    }

    private fun updateDownbeats(downs: DoubleArray, lo: Double, hi: Double) {
        val c = clock ?: return
        votes.values.forEach { v -> for (i in v.indices) v[i] *= 0.85 }
        meter3 *= 0.9; meter4 *= 0.9
        var prev = Long.MIN_VALUE
        for (d in downs) {
            if (d !in lo..hi) continue
            val pf = c.beatPos(d)
            val n = pf.roundToLong()
            if (abs(pf - n) > 0.25) continue
            for ((m, v) in votes) v[Math.floorMod(n, m.toLong()).toInt()] += 1.0
            if (prev != Long.MIN_VALUE) {
                when (n - prev) { 3L -> meter3 += 1.0; 4L -> meter4 += 1.0 }
            }
            prev = n
        }
        meterAuto = if (meterAuto == 4) { if (meter3 > 1.5 * meter4 + 1) 3 else 4 }
        else { if (meter4 > 1.5 * meter3 + 1) 4 else 3 }
    }
}
