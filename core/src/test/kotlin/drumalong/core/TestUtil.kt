package drumalong.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object TestUtil {
    val assets = File(System.getProperty("assets"))
    fun floats(bytes: ByteArray): FloatArray {
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }
    fun resource(name: String) = floats(TestUtil::class.java.getResourceAsStream("/$name")!!.readBytes())
    fun filterbank() = floats(File(assets, "mel_filterbank.bin").readBytes())
    val tablaBank by lazy { TablaBank.load { File(File(assets, "tabla"), it).inputStream() } }
    val model by lazy { OnnxBeatModel(File(assets, "beat_this_small.onnx").readBytes()) }

    fun writeWav(f: File, sr: Int, channels: List<FloatArray>) {
        f.parentFile.mkdirs()
        val n = channels.maxOf { it.size }
        val ch = channels.size
        val bb = ByteBuffer.allocate(44 + n * ch * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + n * ch * 2).put("WAVEfmt ".toByteArray())
        bb.putInt(16).putShort(1).putShort(ch.toShort()).putInt(sr).putInt(sr * ch * 2)
        bb.putShort((ch * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(n * ch * 2)
        for (i in 0 until n) for (c in channels) {
            val v = if (i < c.size) c[i] else 0f
            bb.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        }
        f.writeBytes(bb.array())
    }
}
