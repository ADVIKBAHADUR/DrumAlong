package drumalong.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin

/**
 * Recorded tabla strokes (from Naad by Oormi Creations, MIT License; see assets/tabla/LICENSE.txt),
 * pitch-shifted to the song's key. The takes come from tablas tuned to different notes, so for each
 * key the bank picks the octave of Sa and the takes that need the smallest shift (a few semitones at
 * most, which keeps them sounding natural). Bayan (bass) strokes are left at their own pitch.
 */
class TablaBank(private val takes: Map<Inst, List<Take>>) {
    /** One recording at [SR] Hz; [sa] is its measured tuning in Hz, 0 for an untuned bayan stroke. */
    class Take(val data: FloatArray, val sa: Double, val gain: Float)

    /** The Sa the last [render] actually used (the key's tonic in the octave that suits the takes). */
    @Volatile var renderedSa = 0.0
        private set

    /** Strokes tuned so the dayan's Sa is [sa] (any octave), resampled to [sr]. */
    fun render(sa: Double, sr: Int): Map<Inst, List<FloatArray>> {
        val target = chooseOctave(sa)
        renderedSa = target
        val out = HashMap<Inst, List<FloatArray>>()
        for ((inst, list) in takes) {
            val tuned = list.filter { it.sa > 0 }
            val chosen = if (tuned.isEmpty()) list else {
                val best = tuned.minOf { dist(target, it.sa) }
                tuned.filter { dist(target, it.sa) <= best + 0.15 } // within ~2 semitones of the closest
            }
            out[inst] = chosen.map { t ->
                val ratio = if (t.sa > 0) target / t.sa else 1.0
                val y = resample(t.data, ratio * SR / sr)
                for (i in y.indices) y[i] *= t.gain
                y
            }
        }
        return out
    }

    /** Octave of [sa] that needs the least pitch shifting over all tuned strokes. */
    fun chooseOctave(sa: Double): Double {
        var best = sa; var bestCost = Double.MAX_VALUE
        for (k in -2..2) {
            val t = sa * Math.pow(2.0, k.toDouble())
            if (t < 150 || t > 460) continue
            val cost = takes.values.sumOf { list ->
                list.filter { it.sa > 0 }.minOfOrNull { dist(t, it.sa) } ?: 0.0
            }
            if (cost < bestCost) { bestCost = cost; best = t }
        }
        return best
    }

    private fun dist(a: Double, b: Double) = abs(ln(a / b) / ln(2.0)) // octaves

    companion object {
        const val SR = 44100

        /** Loads index.txt and the WAVs it names; [open] opens a file of the tabla folder. */
        fun load(open: (String) -> InputStream): TablaBank {
            val map = LinkedHashMap<Inst, MutableList<Take>>()
            val index = open("index.txt").bufferedReader().readLines()
            for (line in index) {
                val p = line.trim().split(Regex("\\s+"))
                if (p.size < 4) continue
                val data = open(p[1]).use { wav(it.readBytes()) }
                map.getOrPut(Inst.valueOf(p[0])) { ArrayList() } += Take(data, p[2].toDouble(), p[3].toFloat())
            }
            return TablaBank(map)
        }

        /** 16-bit PCM mono WAV to floats. */
        fun wav(b: ByteArray): FloatArray {
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            while (pos + 8 <= b.size) {
                val id = String(b, pos, 4, Charsets.US_ASCII)
                val len = bb.getInt(pos + 4)
                if (id == "data") {
                    val n = minOf(len, b.size - pos - 8) / 2
                    return FloatArray(n) { bb.getShort(pos + 8 + it * 2) / 32768f }
                }
                pos += 8 + len + (len and 1)
            }
            error("no data chunk")
        }

        /**
         * Reads [x] at [step] input samples per output sample (step > 1 raises pitch / lowers the rate),
         * with a Hann-windowed sinc that also low-passes when the step is above 1.
         */
        fun resample(x: FloatArray, step: Double): FloatArray {
            if (abs(step - 1.0) < 1e-6) return x.copyOf()
            val n = floor((x.size - 1) / step).toInt()
            val cut = minOf(1.0, 1.0 / step) * 0.95
            val half = 16
            val w = half / cut
            val y = FloatArray(maxOf(n, 0))
            for (j in y.indices) {
                val t = j * step
                val c = floor(t).toInt()
                val lo = maxOf(0, (c - w).toInt()); val hi = minOf(x.size - 1, (c + w).toInt() + 1)
                var acc = 0.0; var norm = 0.0
                for (i in lo..hi) {
                    val d = (i - t) * cut
                    if (abs(d) >= half) continue
                    val s = if (abs(d) < 1e-9) 1.0 else sin(PI * d) / (PI * d)
                    val k = s * (0.5 + 0.5 * cos(PI * d / half))
                    acc += x[i] * k; norm += k
                }
                y[j] = if (norm > 0) (acc / norm).toFloat() else 0f
            }
            return y
        }
    }
}
