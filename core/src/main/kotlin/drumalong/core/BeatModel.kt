package drumalong.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/** Frame-wise beat and downbeat logits for a (frames x 128) log-mel spectrogram. */
interface BeatModel {
    fun predict(spect: FloatArray, frames: Int): Pair<FloatArray, FloatArray>
}

/** beat_this "small0" exported to ONNX (see tools/export_onnx.py). */
class OnnxBeatModel(modelBytes: ByteArray, threads: Int = 2) : BeatModel, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(threads)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        env.createSession(modelBytes, opts)
    }

    override fun predict(spect: FloatArray, frames: Int): Pair<FloatArray, FloatArray> {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(spect, 0, frames * LogMel.NMELS),
            longArrayOf(1, frames.toLong(), LogMel.NMELS.toLong())).use { input ->
            session.run(mapOf("spect" to input)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val beat = (r[0].value as Array<FloatArray>)[0]
                @Suppress("UNCHECKED_CAST")
                val down = (r[1].value as Array<FloatArray>)[0]
                return beat to down
            }
        }
    }

    override fun close() {
        session.close()
    }
}
