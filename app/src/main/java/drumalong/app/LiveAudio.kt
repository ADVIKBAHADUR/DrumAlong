package drumalong.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import drumalong.core.DrumAlongEngine
import drumalong.core.DrumKit
import drumalong.core.Event
import drumalong.core.Inst
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Mic in, drums out. Both streams are mapped onto the system monotonic clock using Android's audio
 * timestamps, so "mic time" and "speaker time" share one timeline. The drums for each output block
 * are asked for by the time they will be heard: presentation time + [latency] (the round trip the
 * calibration measured on top of what the timestamps already account for) and the user offset.
 */
class LiveAudio(context: Context, private val engine: DrumAlongEngine, val kit: DrumKit) {
    companion object {
        const val SR = 44100
        private const val BLOCK = 192
        fun now() = System.nanoTime() / 1e9
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile var latency = 0.0
    @Volatile var userOffset = 0.0
    @Volatile var volume = 0.8f
    @Volatile var drumsEnabled = true
    @Volatile var inferenceEnabled = true
    /** Experimental: voice-communication mic with Android's echo canceller, to remove drums heard from a speaker. */
    @Volatile var echoCancel = false
    /** Room reverb on the drums/tabla (0 = dry). */
    @Volatile var reverbMix = 0.08f
    private var aec: android.media.audiofx.AcousticEchoCanceler? = null

    /** Raw 44.1 kHz mic audio with the capture time of its first sample (used by calibration). */
    @Volatile var micTap: ((FloatArray, Int, Double) -> Unit)? = null
    /** Every drum hit, with the mic-clock time it should be heard at (used for session recording). */
    @Volatile var hitLog: ((Event) -> Unit)? = null

    @Volatile var running = false
        private set
    @Volatile var micSource = ""
        private set
    @Volatile var timestampsOk = false
        private set
    @Volatile var outputLatencyMs = 0.0
        private set

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private val threads = ArrayList<Thread>()
    private val clicks = ConcurrentLinkedQueue<Double>()

    /** Name of the device the drums are playing through, e.g. "Bluetooth: WH-1000XM4". */
    fun outputRoute(): String {
        // while idle, guess the route Android would pick: Bluetooth, then USB, then wired, else speaker
        val d = track?.routedDevice ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).let { ds ->
            ds.firstOrNull { it.type in BT_TYPES && it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: ds.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
                ?: ds.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
        } ?: return "Phone speaker"
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            in BT_TYPES -> "Bluetooth"
            else -> "Output ${d.type}"
        }
        return if (kind == "Phone speaker" || kind == "Earpiece") kind else "$kind: ${d.productName}"
    }

    private val BT_TYPES = listOfNotNull(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        if (android.os.Build.VERSION.SDK_INT >= 31) AudioDeviceInfo.TYPE_BLE_HEADSET else null)

    /** Plays the calibration click so that it leaves the speaker at system time [presentation]. */
    fun scheduleClick(presentation: Double) { clicks.add(presentation) }

    fun start() {
        if (running) return
        running = true
        val rec = openRecord()
        val trk = openTrack()
        record = rec; track = trk
        rec.startRecording()
        trk.play()
        threads += Thread({ inputLoop(rec) }, "mic").apply { start() }
        threads += Thread({ outputLoop(trk) }, "drums").apply { start() }
        threads += Thread({ inferenceLoop() }, "beat-nn").apply { start() }
    }

    fun stop() {
        if (!running) return
        running = false
        threads.forEach { it.join(1500) }
        threads.clear()
        aec?.release(); aec = null
        record?.run { try { stop() } catch (_: Exception) {}; release() }
        track?.run { try { stop() } catch (_: Exception) {}; release() }
        record = null; track = null
    }

    // ---------------- input ----------------

    private fun openRecord(): AudioRecord {
        // UNPROCESSED skips noise suppression / AGC, which can mute a guitar between strums.
        val unprocessed = audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = when {
            echoCancel -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            unprocessed -> MediaRecorder.AudioSource.UNPROCESSED
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        micSource = when {
            echoCancel -> "echo-cancel"
            unprocessed -> "unprocessed"
            else -> "voice-recognition"
        }
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        @Suppress("MissingPermission")
        val rec = AudioRecord.Builder().setAudioSource(source).setAudioFormat(fmt)
            .setBufferSizeInBytes(max(min * 2, SR / 10 * 4)).build()
        if (echoCancel) {
            val ok = android.media.audiofx.AcousticEchoCanceler.isAvailable()
            aec = if (ok) android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            micSource = if (aec?.enabled == true) "echo-cancel (AEC on)" else "echo-cancel (AEC unavailable)"
        }
        return rec
    }

    private fun inputLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val n = 441
        val buf = FloatArray(n)
        val ts = AudioTimestamp()
        var read = 0L
        var offset = Double.NaN
        var fallbackMin = Double.MAX_VALUE
        while (running) {
            val got = rec.read(buf, 0, n, AudioRecord.READ_BLOCKING)
            if (got <= 0) continue
            val est = if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                timestampsOk = true
                ts.nanoTime / 1e9 - ts.framePosition.toDouble() / SR
            } else {
                // the newest sample was captured no later than now: keep the tightest bound seen
                fallbackMin = min(fallbackMin + 2e-6, now() - (read + got).toDouble() / SR)
                fallbackMin
            }
            offset = if (offset.isNaN()) est else offset + 0.02 * (est - offset)
            val t = offset + read.toDouble() / SR
            engine.pushMic(buf, got, t)
            micTap?.invoke(buf, got, t)
            read += got
        }
    }

    private fun inferenceLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        while (running) {
            val t0 = now()
            if (inferenceEnabled) try { engine.runInference() } catch (e: Exception) { e.printStackTrace() }
            val left = 0.5 - (now() - t0)
            if (left > 0) Thread.sleep((left * 1000).toLong())
        }
    }

    // ---------------- output ----------------

    private fun openTrack(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(max(min, BLOCK * 4 * 4))
            .build()
    }

    private val reverb = Reverb(SR)

    private class Voice(val data: FloatArray, val inst: Inst, val gain: Float, var pos: Int, var delay: Int, var fade: Float = 1f)

    private fun outputLoop(trk: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val out = FloatArray(BLOCK)
        val voices = ArrayList<Voice>()
        val ats = AudioTimestamp()
        var written = 0L
        var offset = Double.NaN
        var blocks = 0
        while (running) {
            if (blocks++ % 16 == 0 || offset.isNaN()) {
                val est = if (trk.getTimestamp(ats)) ats.nanoTime / 1e9 - ats.framePosition.toDouble() / SR
                else now() - trk.playbackHeadPosition.toDouble() / SR
                offset = if (offset.isNaN()) est else offset + 0.1 * (est - offset)
                outputLatencyMs = ((written.toDouble() / SR + offset) - now()) * 1000
            }
            val p0 = written.toDouble() / SR + offset
            val p1 = p0 + BLOCK.toDouble() / SR

            if (drumsEnabled) {
                // drums that should be heard during this block (mic clock = speaker time + round trip)
                val shift = latency - userOffset
                for (e in engine.eventsBetween(p0 + shift, p1 + shift)) {
                    val at = ((e.time - shift - p0) * SR).roundToInt().coerceIn(0, BLOCK - 1)
                    if (e.inst == Inst.HAT) voices.forEach { if (it.inst == Inst.OPEN_HAT) it.fade = 0.999f }
                    // a damped tabla stroke (Te, Re, a bayan stroke) stops that drum's ringing
                    if (e.inst.damps) voices.forEach {
                        if ((e.inst.isDayan && it.inst.isDayan) || (e.inst.isBayan && it.inst.isBayan)) it.fade = 0.999f
                    }
                    voices += Voice(kit.pick(e.inst), e.inst, e.vel, 0, at)
                    hitLog?.invoke(Event(e.time + userOffset, e.inst, e.vel))
                }
            }
            while (true) {
                val c = clicks.peek() ?: break
                if (c >= p1) break
                clicks.poll()
                voices += Voice(kit[Inst.CLICK], Inst.CLICK, 1f, 0, ((c - p0) * SR).roundToInt().coerceIn(0, BLOCK - 1))
            }

            out.fill(0f)
            val it = voices.iterator()
            while (it.hasNext()) {
                val v = it.next()
                val g = if (v.inst == Inst.CLICK) 1f else v.gain * volume
                var i = v.delay
                while (i < BLOCK && v.pos < v.data.size) {
                    out[i] += v.data[v.pos] * g * (if (v.fade < 1f) { v.fade *= 0.9985f; v.fade } else 1f)
                    v.pos++; i++
                }
                v.delay = 0
                if (v.pos >= v.data.size || v.fade < 0.001f) it.remove()
            }
            reverb.process(out, BLOCK, reverbMix)
            for (i in 0 until BLOCK) out[i] = tanh(out[i])
            val w = trk.write(out, 0, BLOCK, AudioTrack.WRITE_BLOCKING)
            if (w > 0) written += w
        }
    }
}

/** Small Schroeder room reverb: four damped comb filters into two all-passes. */
class Reverb(sr: Int) {
    private val combs = intArrayOf(1116, 1188, 1277, 1356).map { FloatArray(it * sr / 44100) }
    private val combPos = IntArray(4)
    private val combLp = FloatArray(4)
    private val aps = intArrayOf(556, 441).map { FloatArray(it * sr / 44100) }
    private val apPos = IntArray(2)

    fun process(x: FloatArray, n: Int, mix: Float) {
        if (mix <= 0f) return
        for (i in 0 until n) {
            val input = x[i] * 0.25f
            var acc = 0f
            for (c in 0 until 4) {
                val b = combs[c]; val p = combPos[c]
                val y = b[p]
                combLp[c] = y * 0.7f + combLp[c] * 0.3f
                b[p] = input + combLp[c] * 0.8f
                combPos[c] = if (p + 1 == b.size) 0 else p + 1
                acc += y
            }
            for (a in 0 until 2) {
                val b = aps[a]; val p = apPos[a]
                val bv = b[p]
                val y = -acc + bv
                b[p] = acc + bv * 0.5f
                apPos[a] = if (p + 1 == b.size) 0 else p + 1
                acc = y
            }
            x[i] += acc * mix
        }
    }
}
