package drumalong.core

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TablaTest {
    @Test
    fun tihaiLandsOnSam() {
        for (n in listOf(16, 12, 9)) {
            val (l, g, s) = Tabla.tihaiPlan(n)
            assertEquals(n, s + 3 * l + 2 * g - 1, "grid $n")
            val bols = (0 until n).map { Tabla.tihaiBol(it, n) }
            println("tihai on $n steps: " + bols.joinToString(" ") { it.ifEmpty { "-" } } + " | Sam")
            // the bar holds two complete units ending in Dha and the start of the third
            assertEquals(2, bols.drop(s).count { it == "Dha" })
        }
    }

    @Test
    fun simpleNeverGetsBusy() {
        val a = Arranger()
        for (bar in 0 until 40) assertTrue(a.stage(bar, Complexity.SIMPLE) != Stage.FULL)
    }

    @Test
    fun tablaIsTuned() {
        val sr = 44100
        val bank = TestUtil.tablaBank
        val kit = DrumKit(sr, bank)
        kit.retune(KeyDetector.saHz(2)) // D
        val sa = bank.renderedSa
        assertEquals(0.0, (ln(sa / KeyDetector.saHz(2)) / ln(2.0)).let { it - Math.round(it) }, 1e-9) // an octave of D
        val x = kit[Inst.TUN]
        // strongest bin of a 1 s FFT should be the dayan's Sa
        val n = 32768
        val fft = FFT(n)
        val re = DoubleArray(n) { if (it < x.size) x[it].toDouble() else 0.0 }
        val im = DoubleArray(n)
        fft.transform(re, im)
        val k = (1 until n / 2).maxByOrNull { re[it] * re[it] + im[it] * im[it] }!!
        val f = k.toDouble() * sr / n
        println("Tun peak %.1f Hz (Sa used = %.1f Hz)".format(f, sa))
        assertTrue(kotlin.math.abs(ln(f / sa)) < 0.03) // within half a semitone
    }

    @Test
    fun keyFromChords() {
        // G - C - G - D, two seconds each, as tones with harmonics: G major
        val sr = 22050
        val chords = listOf(listOf(98.0, 123.47, 146.83, 196.0, 246.94), listOf(130.81, 164.81, 196.0, 261.63, 329.63),
            listOf(98.0, 123.47, 146.83, 196.0, 246.94), listOf(146.83, 220.0, 293.66, 369.99))
        val det = KeyDetector(sr)
        val buf = FloatArray(KeyDetector.N)
        var t0 = 0
        repeat(3) {
            for (c in chords) repeat(4) {
                for (i in buf.indices) {
                    val t = (t0 + i).toDouble() / sr
                    var v = 0.0
                    for (f in c) for (h in 1..4) v += sin(2 * PI * f * h * t) / (h * h)
                    buf[i] = (v * 0.05).toFloat()
                }
                t0 += sr / 2
                det.add(buf)
            }
        }
        println("detected key: ${det.key?.name} (confidence %.2f)".format(det.key?.confidence ?: 0.0))
        assertEquals(7, det.key?.tonic)
    }
}
