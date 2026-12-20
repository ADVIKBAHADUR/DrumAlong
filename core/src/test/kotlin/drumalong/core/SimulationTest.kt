package drumalong.core

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Plays a synthetic strummed guitar through the live engine exactly as the app does (10 ms mic
 * chunks, neural update every 0.5 s whose result lands 0.35 s later, drums requested 0.2 s ahead
 * of the newest mic audio, like a 200 ms round trip) and grades the drums against the true beats.
 */
class SimulationTest {
    private val sr = 44100

    class Guitar(val audio: FloatArray, val beats: DoubleArray)

    /** Karplus-Strong strums. pattern: per 16th, 0 = rest, else strum strength; up-strums on odd 8ths. */
    private fun guitar(
        seconds: Double, bpm0: Double, bpm1: Double, pattern: DoubleArray, swing: Boolean,
        jitter: Double, gap: ClosedFloatingPointRange<Double>? = null, seed: Int = 1,
    ): Guitar {
        val rnd = Random(seed)
        val out = FloatArray((seconds * sr).toInt())
        val chords = listOf(
            doubleArrayOf(82.4, 123.5, 164.8, 207.7, 246.9, 329.6), // E
            doubleArrayOf(110.0, 164.8, 220.0, 277.2, 329.6),      // A
            doubleArrayOf(146.8, 220.0, 293.7, 370.0),             // D
            doubleArrayOf(98.0, 123.5, 146.8, 196.0, 293.7, 392.0), // G
        )
        val beats = ArrayList<Double>()
        var t = 0.5
        var beat = 0
        while (t < seconds - 1) {
            val bpm = bpm0 + (bpm1 - bpm0) * t / seconds
            val p = 60.0 / bpm
            beats += t // the beat grid continues through a pause
            val chord = chords[(beat / 4) % chords.size]
            for (q in pattern.indices) {
                val amp = pattern[q]
                if (amp == 0.0) continue
                val frac = if (swing) doubleArrayOf(0.0, 1.0 / 3, 2.0 / 3)[q % 3] else q / pattern.size.toDouble()
                val st = t + frac * p + rnd.nextDouble(-1.0, 1.0) * jitter * sqrt(3.0)
                if (gap != null && st in gap) continue
                val up = q % 2 == 1
                strum(out, st, chord, amp * (0.85 + 0.3 * rnd.nextDouble()), up, rnd)
            }
            t += p
            beat++
        }
        val m = out.maxOf { abs(it) }
        for (i in out.indices) out[i] = out[i] / m * 0.5f
        return Guitar(out, beats.toDoubleArray())
    }

    private fun strum(out: FloatArray, t: Double, chord: DoubleArray, amp: Double, up: Boolean, rnd: Random) {
        val order = if (up) chord.reversed() else chord.toList()
        for ((i, f) in order.withIndex()) {
            val start = ((t + i * 0.007) * sr).toInt()
            val period = (sr / f).toInt()
            val line = DoubleArray(period) { rnd.nextDouble(-1.0, 1.0) }
            val len = (sr * 0.6).toInt()
            var idx = 0
            for (k in 0 until len) {
                val o = start + k
                if (o >= out.size) break
                val v = line[idx]
                val nx = (idx + 1) % period
                line[idx] = 0.996 * 0.5 * (line[idx] + line[nx])
                idx = nx
                if (o >= 0) out[o] += (v * amp * exp(-k / (sr * 0.25)) * (if (up) 0.7 else 1.0)).toFloat()
            }
        }
    }

    data class Report(val name: String, val within60: Double, val mean: Double, val std: Double, val onTwoFour: Double,
                      val bpmEnd: Double, val joinedAt: Double, val stoppedInGap: Boolean, val rejoinedAt: Double)

    private fun run(name: String, g: Guitar, gap: ClosedFloatingPointRange<Double>? = null, bpmTrue: Double,
                    style: Style = Style.KIT, complexity: Complexity = Complexity.SIMPLE): Report {
        val engine = DrumAlongEngine(TestUtil.model, TestUtil.filterbank())
        engine.style = style
        engine.complexity = complexity
        val chunk = 441
        val buf = FloatArray(chunk)
        var nextInfer = 0.5
        val pending = ArrayDeque<Pair<Double, DrumAlongEngine.Result>>()
        var horizon = 0.0
        val events = ArrayList<Event>()
        var joinedAt = -1.0; var stoppedInGap = false; var rejoinedAt = -1.0
        var wasPlaying = false
        var pos = 0
        while (pos + chunk <= g.audio.size) {
            System.arraycopy(g.audio, pos, buf, 0, chunk)
            engine.pushMic(buf, chunk, pos / sr.toDouble())
            pos += chunk
            val now = pos / sr.toDouble()
            if (now >= nextInfer) {
                nextInfer += 0.5
                engine.snapshot()?.let { pending.addLast(now + 0.35 to engine.compute(it)) }
            }
            while (pending.isNotEmpty() && pending.first().first <= now) engine.apply(pending.removeFirst().second)
            val ahead = now + 0.2
            events += engine.eventsBetween(horizon, ahead)
            horizon = ahead
            val playing = engine.status().playing
            if (playing && !wasPlaying) { if (joinedAt < 0) joinedAt = now else if (rejoinedAt < 0 && stoppedInGap) rejoinedAt = now }
            if (!playing && wasPlaying && gap != null && now in gap.start..gap.endInclusive + 1) stoppedInGap = true
            wasPlaying = playing
        }
        // grade snare + stick hits (they only ever fall on beats)
        val period = 60.0 / bpmTrue
        val errs = ArrayList<Double>()
        val csv = StringBuilder("time,inst,err_ms,beat_index\n")
        var two4 = 0; var snares = 0
        for (e in events) {
            if (e.inst != Inst.SNARE && e.inst != Inst.STICK) continue
            var bi = 0; var best = Double.MAX_VALUE
            for ((i, b) in g.beats.withIndex()) { val d = e.time - b; if (abs(d) < abs(best)) { best = d; bi = i } }
            if (abs(best) > period) continue // beyond the last beat / in the gap
            errs += best
            csv.append(String.format("%.3f,%s,%.1f,%d\n", e.time, e.inst, best * 1000, bi))
            if (e.inst == Inst.SNARE) { snares++; if (bi % 2 == 1) two4++ }
        }
        val within = errs.count { abs(it) <= 0.06 }.toDouble() / errs.size.coerceAtLeast(1)
        val mean = errs.average()
        val std = sqrt(errs.sumOf { (it - mean) * (it - mean) } / errs.size.coerceAtLeast(1))
        // render for listening
        val kit = DrumKit(sr, TestUtil.tablaBank)
        engine.keyDetector.key?.let { kit.retune(KeyDetector.saHz(it.tonic)); println("$name: key ${it.name}") }
        val drums = FloatArray(g.audio.size)
        for (e in events) {
            val s = kit.pick(e.inst); val o = (e.time * sr).toInt()
            for (k in s.indices) { if (o + k in drums.indices) drums[o + k] += s[k] * e.vel * 0.5f }
        }
        TestUtil.writeWav(File(System.getProperty("simOut"), "$name.wav"), sr, listOf(g.audio, drums))
        File(System.getProperty("simOut"), "$name.csv").writeText(csv.toString())
        val st = engine.status()
        val r = Report(name, within, mean, std, two4.toDouble() / snares.coerceAtLeast(1), st.bpm, joinedAt, stoppedInGap, rejoinedAt)
        println(String.format("%-22s within60=%.0f%% mean=%+.0fms std=%.0fms snare-on-2&4=%.0f%% bpm=%.1f (true %.1f) joined=%.1fs stopInGap=%s rejoined=%.1fs hits=%d",
            name, within * 100, mean * 1000, std * 1000, r.onTwoFour * 100, st.bpm, bpmTrue, joinedAt, stoppedInGap, rejoinedAt, errs.size))
        return r
    }

    @Test
    fun sixteenthStrumming84() {
        val p16 = doubleArrayOf(1.0, 0.35, 0.6, 0.4)
        val g = guitar(80.0, 84.0, 86.0, p16, swing = false, jitter = 0.008)
        val r = run("strum16_84bpm", g, bpmTrue = 85.0)
        assertTrue(r.joinedAt in 14.0..25.0, "should join after the 15 s listen")
        assertTrue(r.within60 > 0.8, "timing")
    }

    @Test
    fun demos() {
        val p16 = doubleArrayOf(1.0, 0.35, 0.6, 0.4)
        val g = guitar(75.0, 84.0, 85.0, p16, swing = false, jitter = 0.008, seed = 5)
        run("demo_tabla_fills", g, bpmTrue = 84.5, style = Style.TABLA, complexity = Complexity.FILLS)
        run("demo_tabla_busy", g, bpmTrue = 84.5, style = Style.TABLA, complexity = Complexity.BUSY)
        run("demo_drums_simple", g, bpmTrue = 84.5, style = Style.KIT, complexity = Complexity.SIMPLE)
        run("demo_drums_fills", g, bpmTrue = 84.5, style = Style.KIT, complexity = Complexity.FILLS)
    }

    @Test
    fun eighthsWithGap() {
        val p = doubleArrayOf(1.0, 0.0, 0.6, 0.0)
        val gap = 50.0..58.0
        val g = guitar(90.0, 100.0, 100.0, p, swing = false, jitter = 0.010, gap = gap, seed = 2)
        val r = run("eighths_100bpm_gap", g, gap, bpmTrue = 100.0)
        assertTrue(r.stoppedInGap, "drums should stop when the guitar stops")
        assertTrue(r.rejoinedAt > 58.0, "drums should rejoin after the pause")
        assertTrue(r.within60 > 0.75)
    }

    @Test
    fun shuffle112() {
        // informational: synthetic shuffles are a weak stand-in for a real one
        val p = doubleArrayOf(1.0, 0.0, 0.45) // swung 8ths (triplet grid)
        val g = guitar(70.0, 112.0, 112.0, p, swing = true, jitter = 0.008, seed = 3)
        run("shuffle_112bpm", g, bpmTrue = 112.0)
    }
}
