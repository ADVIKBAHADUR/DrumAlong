package drumalong.app

import kotlin.math.abs

/**
 * Round-trip latency test, like the laptop's calibrate.py: play 12 clicks through whatever output is
 * active (speaker, wired or Bluetooth), hear them through the phone mic, and measure how much later
 * they arrive than the audio timestamps predict. The result is what [LiveAudio.latency] must add.
 */
class Calibrator(private val audio: LiveAudio) {
    companion object {
        const val CLICKS = 12
        const val SPACING = 0.8 // s, leaves room for Bluetooth delays up to ~0.7 s
    }

    class Result(
        val latency: Double?, val delays: List<Double?>, val spread: Double,
        val recording: FloatArray, val message: String,
    )

    private val tape = FloatTape(LiveAudio.SR * 20)
    @Volatile private var tapeStart = Double.NaN

    /** Blocks for about 11 s. Call from a background thread. */
    fun run(progress: (String) -> Unit): Result {
        val wasDrums = audio.drumsEnabled
        audio.drumsEnabled = false
        audio.micTap = { x, n, t -> if (tapeStart.isNaN()) tapeStart = t; tape.add(x, n) }
        try {
            progress("Listening to the room…")
            Thread.sleep(800)
            val base = LiveAudio.now() + 0.4
            val sched = List(CLICKS) { base + it * SPACING }
            sched.forEach { audio.scheduleClick(it) }
            for (i in 0 until CLICKS) {
                Thread.sleep((SPACING * 1000).toLong())
                progress("Click ${i + 1} / $CLICKS — stay quiet")
            }
            Thread.sleep(900)
            return analyse(sched)
        } finally {
            audio.micTap = null
            audio.drumsEnabled = wasDrums
        }
    }

    private fun analyse(sched: List<Double>): Result {
        val x = tape.toArray()
        val sr = LiveAudio.SR.toDouble()
        val t0 = tapeStart
        fun idx(t: Double) = ((t - t0) * sr).toInt()
        // background level from before the first click
        val pre = x.copyOfRange(0, idx(sched[0] - 0.05).coerceIn(1, x.size)).map { abs(it) }.sorted()
        val noise = if (pre.isEmpty()) 0.0 else pre[(pre.size * 0.98).toInt().coerceAtMost(pre.size - 1)].toDouble()
        val delays = ArrayList<Double?>()
        for (s in sched) {
            val a = idx(s - 0.02).coerceIn(0, x.size)
            val b = idx(s + SPACING - 0.05).coerceIn(0, x.size)
            if (b - a < 10) { delays += null; continue }
            var peak = 0f
            for (i in a until b) peak = maxOf(peak, abs(x[i]))
            val thr = maxOf(noise * 4, peak * 0.3)
            if (peak < noise * 4 || peak < 0.003) { delays += null; continue }
            var hit = -1
            for (i in a until b) if (abs(x[i]) >= thr) { hit = i; break }
            delays += if (hit < 0) null else (hit / sr + t0) - s
        }
        val found = delays.filterNotNull().sorted()
        if (found.size < CLICKS / 2) {
            return Result(null, delays, 0.0, x,
                "Heard only ${found.size}/$CLICKS clicks. Turn the volume up, or hold the earbud/speaker near the phone's microphone.")
        }
        val med = found[found.size / 2]
        val core = found.subList(found.size / 4, found.size - found.size / 4)
        val spread = core.last() - core.first()
        return Result(med, delays, spread, x,
            "Heard ${found.size}/$CLICKS clicks. Round-trip latency ${(med * 1000).toInt()} ms (spread ${(spread * 1000).toInt()} ms).")
    }
}
