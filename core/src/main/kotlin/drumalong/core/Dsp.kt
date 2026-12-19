package drumalong.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** In-place iterative radix-2 complex FFT of a fixed power-of-two size. */
class FFT(val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosT = DoubleArray(n / 2) { cos(2 * PI * it / n) }
    private val sinT = DoubleArray(n / 2) { sin(2 * PI * it / n) }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init {
        require(n >= 2 && (n and (n - 1)) == 0) { "FFT size must be a power of two" }
    }

    fun transform(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val l = j + half
                    val tre = re[l] * cosT[k] + im[l] * sinT[k]
                    val tim = -re[l] * sinT[k] + im[l] * cosT[k]
                    re[l] = re[j] - tre; im[l] = im[j] - tim
                    re[j] += tre; im[j] += tim
                    k += step
                }
                i += size
            }
            size *= 2
        }
    }
}

/**
 * Log-mel spectrogram identical to beat_this' LogMelSpect (torchaudio MelSpectrogram):
 * 22050 Hz, n_fft 1024, hop 441 (50 fps), periodic Hann, magnitude (power 1),
 * "frame_length" normalisation (1/sqrt(n_fft)), 128 slaney mel bands 30-11000 Hz, log1p(1000 * x).
 *
 * @param filterbank row-major (513 x 128) matrix exported from torchaudio.
 */
class LogMel(private val filterbank: FloatArray) {
    companion object {
        const val SR = 22050
        const val NFFT = 1024
        const val HOP = 441
        const val NMELS = 128
        const val NFREQ = NFFT / 2 + 1
        const val FPS = 50.0
    }

    init {
        require(filterbank.size == NFREQ * NMELS) { "bad filterbank size ${filterbank.size}" }
    }

    private val window = DoubleArray(NFFT) { 0.5 - 0.5 * cos(2 * PI * it / NFFT) }
    private val norm = 1.0 / sqrt(NFFT.toDouble()) // torch.stft(normalized=True): frame_length^-0.5
    private val fft = FFT(NFFT)
    private val re = DoubleArray(NFFT)
    private val im = DoubleArray(NFFT)
    private val mag = DoubleArray(NFREQ)

    /** Computes one frame from src[start until start + 1024] into dst[off until off + 128]. */
    fun frame(src: FloatArray, start: Int, dst: FloatArray, off: Int) {
        for (i in 0 until NFFT) {
            re[i] = src[start + i] * window[i]
            im[i] = 0.0
        }
        fft.transform(re, im)
        for (k in 0 until NFREQ) mag[k] = sqrt(re[k] * re[k] + im[k] * im[k]) * norm
        for (m in 0 until NMELS) dst[off + m] = 0f
        for (k in 0 until NFREQ) {
            val a = mag[k]
            if (a == 0.0) continue
            val row = k * NMELS
            for (m in 0 until NMELS) {
                val w = filterbank[row + m]
                if (w != 0f) dst[off + m] += (a * w).toFloat()
            }
        }
        for (m in 0 until NMELS) dst[off + m] = ln(1.0 + 1000.0 * dst[off + m]).toFloat()
    }

    /** Whole-signal version with torchaudio's centre/reflect padding (used for offline checks). */
    fun full(x: FloatArray): Pair<FloatArray, Int> {
        val pad = NFFT / 2
        val p = FloatArray(x.size + 2 * pad)
        for (i in p.indices) {
            var j = i - pad
            if (j < 0) j = -j
            if (j >= x.size) j = 2 * (x.size - 1) - j
            p[i] = x[j]
        }
        val frames = 1 + x.size / HOP
        val out = FloatArray(frames * NMELS)
        for (f in 0 until frames) frame(p, f * HOP, out, f * NMELS)
        return out to frames
    }
}

/**
 * Streaming 2:1 decimator (44100 -> 22050 Hz) with a 63-tap Blackman-windowed sinc low-pass.
 * Output sample j corresponds to input sample 2j - DELAY.
 */
class Decimator {
    companion object {
        const val TAPS = 63
        const val DELAY = (TAPS - 1) / 2
    }

    private val h = DoubleArray(TAPS).also { h ->
        val fc = 10500.0 / 44100.0
        val mid = DELAY
        for (i in 0 until TAPS) {
            val x = (i - mid).toDouble()
            val sinc = if (x == 0.0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
            val w = 0.42 - 0.5 * cos(2 * PI * i / (TAPS - 1)) + 0.08 * cos(4 * PI * i / (TAPS - 1))
            h[i] = sinc * w
        }
        val s = h.sum()
        for (i in h.indices) h[i] /= s
    }
    private val hist = DoubleArray(TAPS)
    private var pos = 0
    private var phase = 0

    /** Pushes n input samples; writes outputs to out and returns how many were written. */
    fun process(input: FloatArray, n: Int, out: FloatArray): Int {
        var o = 0
        for (i in 0 until n) {
            hist[pos] = input[i].toDouble()
            if (phase == 0) {
                var acc = 0.0
                var idx = pos
                for (k in 0 until TAPS) {
                    acc += h[k] * hist[idx]
                    idx = if (idx == 0) TAPS - 1 else idx - 1
                }
                out[o++] = acc.toFloat()
            }
            phase = phase xor 1
            pos = if (pos == TAPS - 1) 0 else pos + 1
        }
        return o
    }
}

/** Minimal beat_this postprocessing: peak picking within +/-70 ms, logit > 0, dedupe, snap downbeats. */
object Postprocess {
    fun peaks(logits: FloatArray, from: Int = 0, until: Int = logits.size): DoubleArray {
        val raw = ArrayList<Int>()
        for (t in from until until) {
            val v = logits[t]
            if (v <= 0f) continue
            var isMax = true
            for (k in maxOf(0, t - 3)..minOf(logits.size - 1, t + 3)) {
                if (logits[k] > v) { isMax = false; break }
            }
            if (isMax) raw.add(t)
        }
        // deduplicate adjacent peaks (width 1) by averaging
        val out = ArrayList<Double>()
        var i = 0
        while (i < raw.size) {
            var p = raw[i].toDouble()
            var c = 1
            var last = raw[i]
            var j = i + 1
            while (j < raw.size && raw[j] - last <= 1) {
                c++; p += (raw[j] - p) / c; last = raw[j]; j++
            }
            out.add(p); i = j
        }
        return out.toDoubleArray()
    }

    fun snapDownbeats(beats: DoubleArray, downs: DoubleArray): DoubleArray {
        if (beats.isEmpty()) return DoubleArray(0)
        return downs.map { d -> beats.minByOrNull { kotlin.math.abs(it - d) }!! }.distinct().sorted().toDoubleArray()
    }
}
