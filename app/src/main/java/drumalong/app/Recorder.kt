package drumalong.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import drumalong.core.DrumKit
import drumalong.core.TablaBank
import drumalong.core.Event
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves WAV / CSV files to Music/DrumAlong (visible in any file manager and shareable). */
object Storage {
    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun save(ctx: Context, name: String, mime: String, bytes: ByteArray): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/DrumAlong")
            }
            val collection = if (mime.startsWith("audio")) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Files.getContentUri("external")
            val uri = ctx.contentResolver.insert(collection, values) ?: error("could not create $name")
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            return "Music/DrumAlong/$name"
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "DrumAlong")
        dir.mkdirs()
        File(dir, name).writeBytes(bytes)
        return "Music/DrumAlong/$name"
    }

    fun wav(sr: Int, channels: List<FloatArray>): ByteArray {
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
        return bb.array()
    }
}

/** Growable float buffer for audio captured on the mic thread. */
class FloatTape(private val maxSamples: Int) {
    private val chunks = ArrayList<FloatArray>()
    private var cur = FloatArray(1 shl 16)
    private var pos = 0
    var size = 0
        private set

    @Synchronized fun add(x: FloatArray, n: Int) {
        for (i in 0 until n) {
            if (size >= maxSamples) return
            if (pos == cur.size) { chunks += cur; cur = FloatArray(1 shl 16); pos = 0 }
            cur[pos++] = x[i]; size++
        }
    }

    @Synchronized fun toArray(): FloatArray {
        val out = FloatArray(size)
        var o = 0
        for (c in chunks) { System.arraycopy(c, 0, out, o, c.size); o += c.size }
        System.arraycopy(cur, 0, out, o, pos)
        return out
    }
}

/**
 * Records a playing session: the mic (22.05 kHz, as the beat tracker hears it) and every drum hit.
 * On save writes <stamp>_mic.wav, <stamp>_mix.wav (left mic, right drums placed where they were
 * heard) and <stamp>_hits.csv.
 */
class SessionRecorder(private val micIndexAt: (Double) -> Double) {
    private val mic = FloatTape(22050 * 60 * 20)
    private val hits = ArrayList<Event>()

    fun onMic(x: FloatArray, n: Int) = mic.add(x, n)
    @Synchronized fun onHit(e: Event) { hits += e }

    fun save(ctx: Context, info: String, saHz: Double, bank: TablaBank?): List<String> {
        val stamp = "session_" + Storage.stamp()
        val m = mic.toArray()
        if (m.size < 22050) return emptyList()
        val kit = DrumKit(22050, bank).also { it.retune(saHz) }
        val drums = FloatArray(m.size)
        val csv = StringBuilder("# $info\nsample_22k,inst,velocity\n")
        val hs = synchronized(this) { hits.toList() }
        for (h in hs) {
            val o = micIndexAt(h.time).toInt()
            csv.append("$o,${h.inst},${"%.2f".format(Locale.US, h.vel)}\n")
            val s = kit.pick(h.inst)
            for (k in s.indices) if (o + k in drums.indices) drums[o + k] += s[k] * h.vel * 0.6f
        }
        return listOf(
            Storage.save(ctx, "${stamp}_mic.wav", "audio/wav", Storage.wav(22050, listOf(m))),
            Storage.save(ctx, "${stamp}_mix.wav", "audio/wav", Storage.wav(22050, listOf(m, drums))),
            Storage.save(ctx, "${stamp}_hits.csv", "text/csv", csv.toString().toByteArray()),
        )
    }
}
