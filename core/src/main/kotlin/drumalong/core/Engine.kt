package drumalong.core

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** A drum hit to be heard at [time] (seconds on the mic clock, latency compensation is the caller's job). */
data class Event(val time: Double, val inst: Inst, val vel: Float)

enum class Feel(val pulsesPerBeat: Double, val label: String) {
    HALF(2.0, "half-time"), NORMAL(1.0, "normal"), DOUBLE(0.5, "double-time")
}

data class Status(
    val playing: Boolean,
    val listened: Double,
    val required: Double,
    val bpm: Double,
    val meter: Int,
    val meterIsAuto: Boolean,
    val stage: Stage?,
    val bar: Int,
    val swing: Boolean,
    val confidence: Int,
    val level: Double,
    val active: Boolean,
    val inferenceMs: Double,
)

/**
 * DrumAlong's live engine, platform independent. Feed it mic audio (44.1 kHz mono) with capture
 * times, call [runInference] about every 0.5 s from a worker thread, and ask [eventsBetween] for the
 * drum hits that should be heard in each output block.
 */
class DrumAlongEngine(private val model: BeatModel, filterbank: FloatArray) {
    companion object {
        const val IN_SR = 44100.0
        private const val RING = 1 shl 15
        private const val MEL_CAP = 1024
        const val WINDOW_FRAMES = 500 // 10 s
        const val MIN_FRAMES = 150 // 3 s
    }

    // ---- settings (set from the UI thread) ----
    @Volatile var listenSeconds = 15.0
    @Volatile var rejoinSeconds = 5.0
    @Volatile var meterOverride = 0 // 0 = auto, otherwise 3 or 4
    @Volatile var feel = Feel.NORMAL
    @Volatile var halfBeatShift = false
    @Volatile var forceStart = false
    @Volatile var style = Style.KIT
    @Volatile var complexity = Complexity.SIMPLE

    val tracker = Tracker()
    val keyDetector = KeyDetector()
    private val keyBuf = FloatArray(KeyDetector.N)
    private var nextKeyAt = KeyDetector.N.toLong()
    private val arranger = Arranger()
    private val lock = Any()

    // ---- mic analysis state (guarded by lock) ----
    private val logMel = LogMel(filterbank)
    private var dec = Decimator()
    private var decOut = FloatArray(4096)
    private val audio = FloatArray(RING)
    private var audioCount = 0L
    private val mel = FloatArray(MEL_CAP * LogMel.NMELS)
    private val onset = FloatArray(MEL_CAP)
    private var melCount = 2L
    private val frame = FloatArray(LogMel.NFFT)
    private var inputSamples = 0L
    @Volatile private var inputOffset = 0.0
    var micListener: ((FloatArray, Int) -> Unit)? = null

    private var noiseFloor = 0.003
    private var energy = 0.0
    private var peakEnergy = 1e-4
    @Volatile private var level = 0.0
    private var lastActive = -1e9
    @Volatile private var nowMic = 0.0

    // ---- performance state ----
    @Volatile private var playing = false
    @Volatile private var startM = 0L
    @Volatile private var listened = 0.0
    private var firstJoin = true
    @Volatile private var swing = false
    @Volatile private var accent16 = -1
    @Volatile private var inferenceMs = 0.0
    private var lastSerial = -1
    private val played = LinkedHashSet<Long>()
    private val hitBuf = ArrayList<Hit>()

    /** Time on the mic clock of decimated mel frame i (frames are centred on sample i * 441 at 22.05 kHz). */
    fun frameTime(i: Long) = inputOffset + (2.0 * i * LogMel.HOP - Decimator.DELAY) / IN_SR

    private fun frameAt(t: Double) = (((t - inputOffset) * IN_SR + Decimator.DELAY) / (2.0 * LogMel.HOP)).roundToLong()

    /** Index (at 22.05 kHz, counted from the first mic sample) of the decimated mic sample heard at mic time t. */
    fun micIndex22k(t: Double) = ((t - inputOffset) * IN_SR + Decimator.DELAY) / 2.0

    /** Mic time of the latest analysed audio. */
    fun now() = nowMic

    /** Feeds n mic samples (44.1 kHz) whose first sample was captured at [firstSampleTime]. */
    fun pushMic(x: FloatArray, n: Int, firstSampleTime: Double) {
        synchronized(lock) {
            inputOffset = firstSampleTime - inputSamples / IN_SR
            inputSamples += n
            if (decOut.size < n / 2 + 2) decOut = FloatArray(n / 2 + 2)
            val m = dec.process(x, n, decOut)
            for (i in 0 until m) audio[((audioCount + i) and (RING - 1).toLong()).toInt()] = decOut[i]
            audioCount += m
            micListener?.invoke(decOut, m)
            while (melCount * LogMel.HOP + LogMel.NFFT / 2 <= audioCount) {
                computeFrame(melCount)
                melCount++
            }
            // key detection: every 0.5 s of audio while the guitar is sounding
            if (audioCount >= nextKeyAt) {
                nextKeyAt = audioCount + LogMel.SR / 2
                if (nowMic - lastActive < 0.3) {
                    val start = audioCount - KeyDetector.N
                    for (k in 0 until KeyDetector.N) keyBuf[k] = audio[((start + k) and (RING - 1).toLong()).toInt()]
                    keyDetector.add(keyBuf)
                }
            }
        }
    }

    private fun computeFrame(i: Long) {
        val start = i * LogMel.HOP - LogMel.NFFT / 2
        for (k in 0 until LogMel.NFFT) frame[k] = audio[((start + k) and (RING - 1).toLong()).toInt()]
        val slot = (i % MEL_CAP).toInt()
        logMel.frame(frame, 0, mel, slot * LogMel.NMELS)
        val prev = ((i - 1) % MEL_CAP).toInt()
        var flux = 0.0
        for (b in 0 until LogMel.NMELS) {
            val d = mel[slot * LogMel.NMELS + b] - mel[prev * LogMel.NMELS + b]
            if (d > 0) flux += d
        }
        onset[slot] = (flux / LogMel.NMELS).toFloat()
        // loudness of this hop
        var s = 0.0
        val c = i * LogMel.HOP
        for (k in -LogMel.HOP / 2 until LogMel.HOP / 2) {
            val v = audio[((c + k) and (RING - 1).toLong()).toInt()]; s += v * v
        }
        val rms = sqrt(s / LogMel.HOP)
        frameTick(frameTime(i), rms)
    }

    /** Per-frame (50 Hz) loudness tracking and the listen / play state machine. */
    private fun frameTick(t: Double, rms: Double) {
        nowMic = t
        // noise floor falls quickly but rises only slowly, so constant strumming is not mistaken for noise
        noiseFloor = if (rms < noiseFloor) noiseFloor + (rms - noiseFloor) * 0.05 else noiseFloor + (rms - noiseFloor) * 0.0005
        noiseFloor = noiseFloor.coerceAtLeast(1e-5)
        val active = rms > max(4 * noiseFloor, 0.002)
        if (active) lastActive = t
        energy += (rms - energy) * 0.05
        peakEnergy = max(peakEnergy * 0.9997, energy)
        level = rms
        val sounding = t - lastActive < 0.5

        val c = tracker.clock
        if (!playing) {
            if (sounding) listened += 0.02
            val need = if (firstJoin) listenSeconds else rejoinSeconds
            val ready = c != null && tracker.confidence >= 3 && listened >= need
            if ((ready || forceStart) && c != null) {
                forceStart = false
                join(c, t)
            }
        } else {
            val barSec = if (c != null) c.period * feel.pulsesPerBeat * meter() else 3.0
            if (t - lastActive > max(2 * barSec, 2.5)) stopDrums()
        }
    }

    private fun join(c: Clock, t: Double) {
        val g = grid(c)
        // first bar line at least 0.4 s ahead
        var m = floor(g.mOf(t + 0.4)).toLong() + 1
        while (Math.floorMod(m - g.mOff, g.meter.toLong()) != 0L) m++
        synchronized(played) { played.clear(); lastSerial = c.serial }
        startM = m
        playing = true
        firstJoin = false
    }

    private fun stopDrums() {
        playing = false
        listened = 0.0
    }

    /** Clears the beat clock and the performance. With [audio] also forgets all buffered mic audio (new stream). */
    fun reset(audio: Boolean = false) {
        synchronized(lock) {
            playing = false; listened = 0.0; firstJoin = true; forceStart = false
            tracker.reset()
            if (audio) {
                dec = Decimator(); audioCount = 0; melCount = 2; inputSamples = 0
                keyDetector.reset(); nextKeyAt = KeyDetector.N.toLong()
                this.audio.fill(0f); mel.fill(0f); onset.fill(0f)
                noiseFloor = 0.003; energy = 0.0; peakEnergy = 1e-4; lastActive = -1e9; level = 0.0
            }
        }
    }

    fun meter() = if (meterOverride != 0) meterOverride else tracker.meterAuto

    /** Musical-beat grid derived from the pulse clock and the feel / shift / meter settings. */
    private inner class Grid(val c: Clock, val k: Double, val base: Double, val shift: Double, val meter: Int, val mOff: Long) {
        fun mOf(t: Double) = (c.beatPos(t) - base - shift) / k
        fun time(m: Long, frac: Double) = c.beatTime(k * (m + frac) + base + shift)
    }

    private fun grid(c: Clock): Grid {
        val meter = meter()
        val off = tracker.barOffset(meter).toLong()
        val f = feel
        val base = if (f == Feel.HALF) Math.floorMod(off, 2L).toDouble() else 0.0
        val mOff = when (f) {
            Feel.NORMAL -> off
            Feel.HALF -> (off - base.toLong()) / 2
            Feel.DOUBLE -> 2 * off
        }
        val shift = if (halfBeatShift) f.pulsesPerBeat * 0.5 else 0.0
        return Grid(c, f.pulsesPerBeat, base, shift, meter, mOff)
    }

    /** Drum hits whose (mic-clock) time falls in [t0, t1). Hits up to 30 ms late are still played. */
    fun eventsBetween(t0: Double, t1: Double): List<Event> {
        if (!playing) return emptyList()
        val c = tracker.clock ?: return emptyList()
        val g = grid(c)
        val out = ArrayList<Event>()
        synchronized(played) {
            if (c.serial != lastSerial) {
                // the clock was rebuilt (tempo jump): keep the drummer's place in the arrangement
                val barsIn = barsSinceStart(g, floor(g.mOf(t0)).toLong()).coerceAtLeast(0)
                var m = floor(g.mOf(t0)).toLong()
                while (Math.floorMod(m - g.mOff, g.meter.toLong()) != 0L) m--
                startM = m - barsIn.toLong() * g.meter
                played.clear(); lastSerial = c.serial
            }
            val lo = t0 - 0.03
            val dyn = (0.55 + 0.45 * min(1.0, energy / peakEnergy)).toFloat()
            val mFrom = floor(g.mOf(lo)).toLong() - 1
            val mTo = floor(g.mOf(t1)).toLong() + 1
            for (m in mFrom..mTo) {
                if (m < startM) continue
                val bar = barsSinceStart(g, m)
                val pos = Math.floorMod(m - g.mOff, g.meter.toLong()).toInt()
                for (slot in Arranger.SLOTS) {
                    val t = g.time(m, slot / 12.0)
                    if (t < lo || t >= t1) continue
                    val key = m * 12 + slot
                    if (!played.add(key)) continue
                    hitBuf.clear()
                    arranger.hits(style, complexity, bar, pos, g.meter, slot, swing, accent16, hitBuf)
                    for (h in hitBuf) out += Event(t, h.inst, h.vel * dyn)
                }
            }
            while (played.size > 512) played.remove(played.first())
        }
        return out
    }

    private fun barsSinceStart(g: Grid, m: Long): Int =
        (Math.floorDiv(m - g.mOff, g.meter.toLong()) - Math.floorDiv(startM - g.mOff, g.meter.toLong())).toInt()

    // ---------------- neural inference ----------------

    class Job(val firstFrame: Long, val frames: Int, val spect: FloatArray)
    class Result(val beats: DoubleArray, val downs: DoubleArray, val windowEnd: Double, val ms: Double)

    fun snapshot(maxFrames: Int = WINDOW_FRAMES): Job? = synchronized(lock) {
        val avail = (melCount - 2).toInt().coerceAtMost(min(maxFrames, MEL_CAP - 8))
        if (avail < MIN_FRAMES) return null
        val first = melCount - avail
        val spect = FloatArray(avail * LogMel.NMELS)
        for (f in 0 until avail) {
            val slot = ((first + f) % MEL_CAP).toInt()
            System.arraycopy(mel, slot * LogMel.NMELS, spect, f * LogMel.NMELS, LogMel.NMELS)
        }
        Job(first, avail, spect)
    }

    fun compute(job: Job): Result {
        val t = System.nanoTime()
        val (b, d) = model.predict(job.spect, job.frames)
        val bp = Postprocess.peaks(b, from = 6)
        val dp = Postprocess.snapDownbeats(bp, Postprocess.peaks(d, from = 6))
        // fractional frame -> time (linear in frame index)
        val t0 = frameTime(job.firstFrame)
        val dt = 2.0 * LogMel.HOP / IN_SR
        return Result(
            DoubleArray(bp.size) { t0 + bp[it] * dt },
            DoubleArray(dp.size) { t0 + dp[it] * dt },
            t0 + (job.frames - 1) * dt,
            (System.nanoTime() - t) / 1e6,
        )
    }

    fun apply(r: Result) {
        inferenceMs = r.ms
        tracker.update(r.beats, r.downs, r.windowEnd)
        analyseFeel(r.windowEnd)
    }

    fun runInference(): Boolean {
        val job = snapshot() ?: return false
        apply(compute(job))
        return true
    }

    /** Swing detection and the most-accented off-beat 16th, from the onset envelope over the last bars. */
    private fun analyseFeel(windowEnd: Double) {
        val c = tracker.clock ?: return
        val g = grid(c)
        val sums = DoubleArray(12)
        val accent = DoubleArray(g.meter * 4)
        val accentN = IntArray(g.meter * 4)
        var n = 0
        synchronized(lock) {
            val mFrom = floor(g.mOf(windowEnd - 6.0)).toLong() + 1
            val mTo = floor(g.mOf(windowEnd - 0.1)).toLong() - 1
            for (m in mFrom..mTo) {
                val pos = Math.floorMod(m - g.mOff, g.meter.toLong()).toInt()
                for (s in intArrayOf(3, 4, 6, 8, 9)) {
                    val v = onsetNear(g.time(m, s / 12.0)) ?: continue
                    sums[s] += v
                    if (s % 3 == 0) { accent[pos * 4 + s / 3] += v; accentN[pos * 4 + s / 3]++ }
                }
                n++
            }
        }
        if (n < 4) return
        val e2 = sums[8] / n
        val e1 = sums[6] / n
        val ratio = e2 / max(e1, 1e-6)
        swing = if (swing) ratio > 1.1 else ratio > 1.3
        var best = -1; var bestV = 0.0; var total = 0.0; var cnt = 0
        for (i in accent.indices) {
            if (i % 4 == 0 || accentN[i] == 0) continue
            val v = accent[i] / accentN[i]
            total += v; cnt++
            if (v > bestV) { bestV = v; best = i }
        }
        accent16 = if (cnt > 0 && bestV > 1.2 * total / cnt) best else -1
    }

    private fun onsetNear(t: Double): Double? {
        val f = frameAt(t)
        if (f < melCount - MEL_CAP + 4 || f + 1 >= melCount || f < 3) return null
        var best = 0f
        for (k in f - 1..f + 1) best = max(best, onset[(k % MEL_CAP).toInt()])
        return best.toDouble()
    }

    fun status(): Status {
        val c = tracker.clock
        val meter = meter()
        val bar = if (playing && c != null) {
            val g = grid(c); barsSinceStart(g, floor(g.mOf(nowMic)).toLong())
        } else 0
        return Status(
            playing = playing,
            listened = listened,
            required = if (firstJoin) listenSeconds else rejoinSeconds,
            bpm = if (c != null) 60.0 / (c.period * feel.pulsesPerBeat) else 0.0,
            meter = meter,
            meterIsAuto = meterOverride == 0,
            stage = if (playing && bar >= 0) arranger.stage(bar, complexity) else null,
            bar = bar,
            swing = swing,
            confidence = tracker.confidence,
            level = level,
            active = nowMic - lastActive < 0.5,
            inferenceMs = inferenceMs,
        )
    }

    /** Fractional musical beat at mic time t, and its position in the bar (for the beat lights). */
    fun beatPhase(t: Double): Pair<Double, Int>? {
        val c = tracker.clock ?: return null
        val g = grid(c)
        val m = g.mOf(t)
        val mi = floor(m).toLong()
        return (m - mi) to Math.floorMod(mi - g.mOff, g.meter.toLong()).toInt()
    }
}
