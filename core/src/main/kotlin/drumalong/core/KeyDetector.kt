package drumalong.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Estimates the song's key from the guitar: spectral peaks between 80 and 1500 Hz are folded into
 * a 12-note pitch-class profile (fading over ~30 s), which is matched against the Krumhansl-Kessler
 * major and minor key profiles. The tonic is what the tabla's dayan is tuned to.
 */
class KeyDetector(private val sr: Int = LogMel.SR) {
    companion object {
        const val N = 8192
        val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
        private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

        /** The dayan's Sa for a tonic pitch class, kept within a real tabla's range (about G#3 to G#4). */
        fun saHz(tonic: Int): Double {
            var f = 261.63 * 2.0.pow(tonic / 12.0)
            while (f > 415.4) f /= 2
            while (f < 207.6) f *= 2
            return f
        }

        private fun corr(a: DoubleArray, b: DoubleArray, shift: Int): Double {
            val ma = a.average(); val mb = b.average()
            var num = 0.0; var da = 0.0; var db = 0.0
            for (i in 0 until 12) {
                val x = a[(i + shift) % 12] - ma; val y = b[i] - mb
                num += x * y; da += x * x; db += y * y
            }
            return if (da == 0.0 || db == 0.0) 0.0 else num / sqrt(da * db)
        }
    }

    data class Key(val tonic: Int, val minor: Boolean, val confidence: Double) {
        val name get() = NAMES[tonic] + if (minor) " minor" else " major"
    }

    private val fft = FFT(N)
    private val win = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / N) }
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val chroma = DoubleArray(12)
    private var weight = 0.0

    @Volatile var key: Key? = null
        private set

    fun reset() { chroma.fill(0.0); weight = 0.0; key = null }

    /** Adds one analysis window (the newest N samples, oldest first). */
    fun add(x: FloatArray) {
        for (i in 0 until N) { re[i] = x[i] * win[i]; im[i] = 0.0 }
        fft.transform(re, im)
        val lo = (80.0 * N / sr).toInt()
        val hi = (1500.0 * N / sr).toInt()
        val mag = DoubleArray(hi + 2) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }
        val peak = (lo..hi).maxOf { mag[it] }
        if (peak <= 0) return
        for (i in chroma.indices) chroma[i] *= 0.97
        weight *= 0.97
        for (k in lo..hi) {
            val m = mag[k]
            if (m < 0.05 * peak || m <= mag[k - 1] || m < mag[k + 1]) continue
            val f = k.toDouble() * sr / N
            val pc = Math.floorMod((12 * ln(f / 261.63) / ln(2.0)).roundToInt(), 12)
            chroma[pc] += sqrt(m / peak)
        }
        weight += 1
        if (weight < 6) return // ~3 s of playing before a first guess
        var best = -2.0; var second = -2.0; var bk = 0; var bm = false
        for (t in 0 until 12) for (minor in listOf(false, true)) {
            // most guitar pop is in a major key: break near-ties towards major
            val c = corr(chroma, if (minor) MINOR else MAJOR, t) + if (minor) 0.0 else 0.03
            if (c > best) { second = best; best = c; bk = t; bm = minor } else if (c > second) second = c
        }
        key = Key(bk, bm, best - second)
    }
}
