package drumalong.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** Checks the Kotlin front end and the ONNX model against reference data written by tools/export_onnx.py. */
class ReferenceTest {
    @Test
    fun melMatchesTorchaudio() {
        val x = TestUtil.resource("ref_audio.f32")
        val ref = TestUtil.resource("ref_mel.f32")
        val (mel, frames) = LogMel(TestUtil.filterbank()).full(x)
        println("frames kotlin=$frames torch=${ref.size / 128}")
        assertTrue(frames * 128 == ref.size)
        var maxErr = 0f
        for (i in ref.indices) maxErr = maxOf(maxErr, abs(mel[i] - ref[i]))
        println("max |mel kotlin - torch| = $maxErr")
        assertTrue(maxErr < 1e-3)
    }

    @Test
    fun onnxMatchesTorch() {
        val ref = TestUtil.resource("ref_mel.f32")
        val beat = TestUtil.resource("ref_beat.f32")
        val (b, _) = TestUtil.model.predict(ref, ref.size / 128)
        var maxErr = 0f
        for (i in beat.indices) maxErr = maxOf(maxErr, abs(b[i] - beat[i]))
        println("max |beat logits jvm-onnx - torch| = $maxErr")
        assertTrue(maxErr < 1e-3)
    }

    @Test
    fun streamingMelMatchesOffline() {
        // the engine's 44.1k -> 22.05k decimation + streaming frames should give nearly the same mel as offline
        val x = TestUtil.resource("ref_audio.f32")
        val up = FloatArray(x.size * 2) { i -> val j = i / 2; if (i % 2 == 0) x[j] else (x[j] + x[minOf(j + 1, x.size - 1)]) / 2 }
        val dec = Decimator()
        val out = FloatArray(up.size / 2 + 2)
        val n = dec.process(up, up.size, out)
        val d = out.copyOfRange(Decimator.DELAY / 2, n) // align (delay 31 input samples ~ 15.5 out samples)
        val (m1, f1) = LogMel(TestUtil.filterbank()).full(x)
        val (m2, f2) = LogMel(TestUtil.filterbank()).full(d)
        var err = 0.0; var cnt = 0
        for (f in 5 until minOf(f1, f2) - 5) for (b in 0 until 100) { err += abs(m1[f * 128 + b] - m2[f * 128 + b]); cnt++ }
        println("mean |mel| difference after resampling (bands < 100): ${err / cnt}")
        assertTrue(err / cnt < 0.1)
    }
}
