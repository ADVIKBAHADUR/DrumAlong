package drumalong.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import drumalong.core.DrumAlongEngine
import drumalong.core.DrumKit
import drumalong.core.TablaBank
import drumalong.core.Complexity
import drumalong.core.Feel
import drumalong.core.KeyDetector
import drumalong.core.Style
import drumalong.core.OnnxBeatModel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private enum class Mode { IDLE, PLAY, RECORD, CALIBRATE }

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("drumalong", Context.MODE_PRIVATE) }

    private var engine: DrumAlongEngine? = null
    private var audio: LiveAudio? = null
    private var recorder: SessionRecorder? = null
    private var mode = Mode.IDLE
    private var pendingAction: (() -> Unit)? = null
    private var pendingStart: Runnable? = null
    private var startAtMs = 0L
    private lateinit var delayBtn: Button

    // views
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var lights: BeatLights
    private lateinit var level: ProgressBar
    private lateinit var playBtn: Button
    private lateinit var recordBtn: Button
    private lateinit var calBtn: Button
    private lateinit var startNowBtn: Button
    private lateinit var resetBtn: Button
    private lateinit var offsetLabel: TextView
    private lateinit var meterBtn: Button
    private lateinit var feelBtn: Button
    private lateinit var shiftBtn: Button
    private lateinit var listenBtn: Button
    private lateinit var styleBtn: Button
    private lateinit var complexBtn: Button
    private lateinit var keyBtn: Button
    private var tunedTonic = -1
    private var tablaBank: TablaBank? = null
    private var retuning = false
    private lateinit var micBtn: Button
    private lateinit var saveBox: CheckBox
    private lateinit var latencyLabel: TextView
    private lateinit var calOut: TextView
    private lateinit var log: TextView

    private val amber = Color.parseColor("#FFB547")
    private val fg = Color.parseColor("#F4E9D8")
    private val dim = Color.parseColor("#9AA0AA")
    private val card = Color.parseColor("#22252C")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        buildUi()
        status.text = "Loading the beat tracker…"
        thread(name = "load") {
            try {
                val model = OnnxBeatModel(assets.open("beat_this_small.onnx").readBytes(), threads = 2)
                val fbBytes = assets.open("mel_filterbank.bin").readBytes()
                val fb = FloatArray(fbBytes.size / 4).also {
                    ByteBuffer.wrap(fbBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
                }
                val e = DrumAlongEngine(model, fb)
                // warm up the model so the first live update is not slow
                val t = System.nanoTime()
                model.predict(FloatArray(500 * 128), 500)
                val warm = (System.nanoTime() - t) / 1e6
                val bank = try { TablaBank.load { assets.open("tabla/$it") } } catch (t: Throwable) { null }
                tablaBank = bank
                val a = LiveAudio(this, e, DrumKit(LiveAudio.SR, bank))
                ui.post {
                    engine = e; audio = a
                    applySettings()
                    status.text = "Ready"
                    addLog("Beat tracker loaded (10 s window: ${warm.roundToInt()} ms on this phone).")
                }
            } catch (t: Throwable) {
                ui.post { status.text = "Could not load the model: ${t.message}" }
            }
        }
        ui.post(tick)
    }

    // Leaving the app (for chords or lyrics) keeps playing: AudioService holds the mic in the background.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == AudioService.ACTION_STOP && (mode == Mode.PLAY || mode == Mode.RECORD)) stopRun()
    }

    override fun onDestroy() {
        if (mode == Mode.PLAY || mode == Mode.RECORD) stopRun()
        super.onDestroy()
    }

    // ---------------- actions ----------------

    private fun withMic(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
        else {
            pendingAction = action
            val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            else arrayOf(Manifest.permission.RECORD_AUDIO)
            requestPermissions(perms, 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != 1) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) pendingAction?.invoke()
        else status.text = "DrumAlong needs the microphone to hear your guitar."
        pendingAction = null
    }

    private fun startRun(m: Mode) = withMic {
        if (engine == null || audio == null) return@withMic
        mode = m
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotif", false) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("askedNotif", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2) // for the Stop button in the notification
        }
        try {
            AudioService.start(this, if (m == Mode.PLAY) "Playing along" else "Recording")
        } catch (t: Throwable) {
            addLog("Could not keep running in the background: ${t.message}")
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val delay = prefs.getInt("startDelay", 2)
        if (delay > 0) {
            // time to put the phone down and pick up the guitar
            startAtMs = SystemClock.uptimeMillis() + delay * 1000L
            val r = Runnable { pendingStart = null; beginRun(m) }
            pendingStart = r
            ui.postDelayed(r, delay * 1000L)
            refreshButtons()
        } else beginRun(m)
    }

    private fun beginRun(m: Mode) {
        val e = engine ?: return
        val a = audio ?: return
        e.reset(audio = true)
        applySettings()
        a.drumsEnabled = m == Mode.PLAY
        a.inferenceEnabled = true
        val save = m == Mode.RECORD || saveBox.isChecked
        recorder = if (save) SessionRecorder(e::micIndex22k).also { r ->
            e.micListener = r::onMic
            a.hitLog = r::onHit
        } else null
        a.start()
        ui.postDelayed({ applyRouteLatency(announce = true) }, 400)
        refreshButtons()
    }

    private fun stopRun() {
        AudioService.stop(this)
        pendingStart?.let { ui.removeCallbacks(it); pendingStart = null }
        val a = audio ?: return
        a.stop()
        engine?.micListener = null
        a.hitLog = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val r = recorder
        recorder = null
        val wasMode = mode
        mode = Mode.IDLE
        refreshButtons()
        if (r != null) {
            val desc = "mode=$wasMode route=${routeKey(a)} latency=${(a.latency * 1000).roundToInt()}ms offset=${(a.userOffset * 1000).roundToInt()}ms mic=${a.micSource}"
            thread(name = "save") {
                val files = try { r.save(this, desc, a.kit.saHz, tablaBank) } catch (t: Throwable) { listOf("save failed: ${t.message}") }
                ui.post { addLog(if (files.isEmpty()) "Recording too short, nothing saved." else "Saved:\n  " + files.joinToString("\n  ")) }
            }
        }
    }

    private fun calibrate() = withMic {
        val a = audio ?: return@withMic
        val e = engine ?: return@withMic
        e.reset(audio = true)
        a.echoCancel = false
        a.drumsEnabled = false
        a.inferenceEnabled = false
        a.start()
        mode = Mode.CALIBRATE
        refreshButtons()
        calOut.text = ""
        thread(name = "calibrate") {
            Thread.sleep(300)
            val route = routeKey(a)
            val reported = a.outputLatencyMs
            val res = try { Calibrator(a).run { msg -> ui.post { status.text = msg } } } catch (t: Throwable) { null }
            a.stop()
            a.inferenceEnabled = true
            a.echoCancel = prefs.getBoolean("aec", false)
            val saved = res?.let {
                try { Storage.save(this, "latency_${Storage.stamp()}.wav", "audio/wav", Storage.wav(LiveAudio.SR, listOf(it.recording))) }
                catch (_: Throwable) { null }
            }
            ui.post {
                mode = Mode.IDLE
                refreshButtons()
                if (res == null) { status.text = "Calibration failed"; return@post }
                status.text = if (res.latency != null) "Latency measured" else "Calibration: not enough clicks heard"
                val per = res.delays.mapIndexed { i, d -> "${i + 1}:" + (d?.let { "${(it * 1000).roundToInt()}" } ?: "–") }
                calOut.text = buildString {
                    append(res.message).append("\n")
                    append("Output: ").append(route).append("\n")
                    append("Android-reported output delay: ${reported.roundToInt()} ms (already compensated)\n")
                    res.latency?.let { append("Total: drums reach the mic ≈ ${(reported + it * 1000).roundToInt()} ms after they are played\n") }
                    append("Extra delay per click (ms): ").append(per.joinToString("  ")).append("\n")
                    if (saved != null) append("Recording: ").append(saved)
                }
                res.latency?.let {
                    prefs.edit().putFloat("lat:$route", it.toFloat()).apply()
                    a.latency = it
                    updateLatencyLabel()
                }
            }
        }
    }

    // ---------------- latency per output device ----------------

    private fun routeKey(a: LiveAudio): String = a.outputRoute()

    private fun applyRouteLatency(announce: Boolean) {
        val a = audio ?: return
        val route = routeKey(a)
        val stored = prefs.getFloat("lat:$route", Float.NaN)
        a.latency = if (stored.isNaN()) 0.0 else stored.toDouble()
        updateLatencyLabel()
        if (announce && stored.isNaN() && mode == Mode.PLAY) {
            addLog("No latency measured for \"$route\" yet. Run Measure latency with this output for tight timing.")
        }
    }

    private fun updateLatencyLabel() {
        val a = audio ?: return
        val route = routeKey(a)
        val stored = prefs.getFloat("lat:$route", Float.NaN)
        latencyLabel.text = "Output: $route\nExtra round-trip latency: " +
            (if (stored.isNaN()) "not measured (using 0 ms)" else "${(stored * 1000).roundToInt()} ms") +
            "\nAndroid-reported output delay: ${a.outputLatencyMs.roundToInt()} ms · mic: ${a.micSource.ifEmpty { "–" }}"
    }

    // ---------------- settings ----------------

    private fun applySettings() {
        val e = engine ?: return
        val a = audio ?: return
        e.listenSeconds = prefs.getInt("listen", 15).toDouble()
        e.meterOverride = prefs.getInt("meter", 0)
        e.feel = Feel.valueOf(prefs.getString("feel", Feel.NORMAL.name)!!)
        e.halfBeatShift = prefs.getBoolean("shift", false)
        a.userOffset = prefs.getInt("offset", 0) / 1000.0
        a.volume = prefs.getFloat("volume", 0.8f)
        a.echoCancel = prefs.getBoolean("aec", false)
        micBtn.text = "Mic: " + if (a.echoCancel) "echo-cancel (experimental)" else "raw"
        offsetLabel.text = "Timing ${"%+d".format(prefs.getInt("offset", 0))} ms"
        meterBtn.text = "Meter: " + when (e.meterOverride) { 3 -> "3/4"; 4 -> "4/4"; else -> "auto" }
        feelBtn.text = "Feel: " + e.feel.label
        shiftBtn.text = "Shift ½ beat: " + if (e.halfBeatShift) "on" else "off"
        listenBtn.text = "Listen first: ${e.listenSeconds.toInt()} s"
        delayBtn.text = "Start delay: ${prefs.getInt("startDelay", 2)} s"
        e.style = Style.valueOf(prefs.getString("style", Style.KIT.name)!!)
        e.complexity = Complexity.valueOf(prefs.getString("complexity", Complexity.SIMPLE.name)!!)
        a.reverbMix = if (e.style == Style.TABLA) 0.10f else 0.08f
        styleBtn.text = "Instrument: " + if (e.style == Style.TABLA) "tabla" else "drums"
        complexBtn.text = "Complexity: " + e.complexity.label
        keyBtn.visibility = if (e.style == Style.TABLA) View.VISIBLE else View.GONE
        updateKeyButton()
        retuneTabla()
        updateLatencyLabel()
    }

    /** The tabla's key: a fixed note, or the key heard in the guitar (fixed once the tabla joins in). */
    private fun wantedTonic(): Int? {
        val manual = prefs.getInt("tablaKey", -1)
        if (manual >= 0) return manual
        return engine?.keyDetector?.key?.tonic
    }

    private fun updateKeyButton() {
        val manual = prefs.getInt("tablaKey", -1)
        val heard = engine?.keyDetector?.key
        keyBtn.text = if (manual >= 0) "Tabla key: ${KeyDetector.NAMES[manual]}"
        else "Tabla key: auto" + (heard?.let { " (${it.name})" } ?: if (tunedTonic >= 0) " (${KeyDetector.NAMES[tunedTonic]})" else "")
    }

    private fun retuneTabla() {
        val a = audio ?: return
        val e = engine ?: return
        if (e.style != Style.TABLA || retuning) return
        val t = wantedTonic() ?: return
        // in auto mode keep the tuning steady once the tabla is playing
        if (t == tunedTonic || (prefs.getInt("tablaKey", -1) < 0 && e.status().playing && tunedTonic >= 0)) return
        retuning = true
        thread(name = "retune") {
            a.kit.retune(KeyDetector.saHz(t))
            ui.post { tunedTonic = t; retuning = false; updateKeyButton() }
        }
    }

    private fun refreshButtons() {
        val idle = mode == Mode.IDLE
        playBtn.text = if (mode == Mode.PLAY) "Stop" else "Play along"
        recordBtn.text = if (mode == Mode.RECORD) "Stop recording" else "Record only (no drums)"
        playBtn.isEnabled = idle || mode == Mode.PLAY
        recordBtn.isEnabled = idle || mode == Mode.RECORD
        calBtn.isEnabled = idle
        startNowBtn.isEnabled = mode == Mode.PLAY
        resetBtn.isEnabled = mode == Mode.PLAY || mode == Mode.RECORD
    }

    // ---------------- periodic UI refresh ----------------

    private val tick = object : Runnable {
        override fun run() {
            val e = engine; val a = audio
            if (pendingStart != null) {
                val left = ((startAtMs - SystemClock.uptimeMillis() + 999) / 1000).coerceAtLeast(1)
                status.text = "Get ready… starting in $left"
            } else if (e != null && a != null && a.running && mode != Mode.CALIBRATE) {
                val s = e.status()
                status.text = when {
                    mode == Mode.RECORD -> "RECORDING (no drums)"
                    s.playing -> "PLAYING · ${s.stage?.let { if (e.style == Style.TABLA) it.tablaLabel else it.label } ?: "joining"} · bar ${s.bar + 1}"
                    else -> "LISTENING %.1f / %.0f s".format(s.listened, s.required)
                }
                info.text = buildString {
                    append(if (s.bpm > 0) "%.1f BPM".format(s.bpm) else "– BPM")
                    append(" · ${s.meter}/4${if (s.meterIsAuto) " (auto)" else ""}")
                    append(if (s.swing) " · swing" else " · straight")
                    append(" · lock ${s.confidence}")
                    append(" · NN ${s.inferenceMs.roundToInt()} ms")
                    e.keyDetector.key?.let { append(" · key ${it.name}") }
                }
                if (e.style == Style.TABLA) { retuneTabla(); updateKeyButton() }
                val db = 20 * log10(s.level.coerceAtLeast(1e-5))
                level.progress = ((db + 60) / 60 * 100).roundToInt().coerceIn(0, 100)
                val phase = e.beatPhase(e.now())
                lights.set(s.meter, phase?.second ?: -1, phase?.first ?: 0.0, s.active)
                updateLatencyLabel()
            } else if (mode == Mode.IDLE) {
                lights.set(engine?.meter() ?: 4, -1, 0.0, false)
                level.progress = 0
            }
            ui.postDelayed(this, 40)
        }
    }

    private fun addLog(s: String) {
        log.text = (s + "\n\n" + log.text).take(4000)
    }

    // ---------------- layout ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun text(size: Float, color: Int = fg, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = if (primary) 18f else 14f
        setTextColor(if (primary) Color.parseColor("#15171C") else fg)
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(if (primary) amber else card) }
        setPadding(dp(12), dp(if (primary) 16 else 10), dp(12), dp(if (primary) 16 else 10))
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((i, v) in views.withIndex()) {
            addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) })
        }
    }

    private fun section(title: String) = text(13f, dim, bold = true).apply {
        this.text = title.uppercase(); setPadding(0, dp(20), 0, dp(6))
    }

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        fun add(v: View, top: Int = 8) = col.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })

        add(text(26f, amber, bold = true).apply { text = "DrumAlong" }, 0)
        add(text(13f, dim).apply { text = "A drummer that listens to your guitar" }, 2)
        status = text(20f, fg, bold = true); add(status, 18)
        info = text(14f, dim); add(info, 4)
        lights = BeatLights(this); add(lights.apply { minimumHeight = dp(40) }, 12)
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        add(level, 8)

        playBtn = button("Play along", primary = true) { if (mode == Mode.PLAY) stopRun() else startRun(Mode.PLAY) }
        add(playBtn, 16)
        startNowBtn = button("Start drums now") { engine?.forceStart = true }
        resetBtn = button("Reset") { engine?.reset() }
        add(row(startNowBtn, resetBtn))
        saveBox = CheckBox(this).apply {
            text = "Save session recordings (mic + drums)"; setTextColor(fg)
            isChecked = prefs.getBoolean("save", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("save", c).apply() }
        }
        add(saveBox)

        add(section("Timing"))
        val minus = button("−10 ms") { bumpOffset(-10) }
        val plus = button("+10 ms") { bumpOffset(10) }
        offsetLabel = text(15f, fg).apply { gravity = Gravity.CENTER }
        add(row(minus, offsetLabel, plus))
        add(text(12f, dim).apply { text = "+ moves the drums later, − earlier." }, 4)

        add(section("Groove"))
        meterBtn = button("Meter") {
            val next = when (prefs.getInt("meter", 0)) { 0 -> 4; 4 -> 3; else -> 0 }
            prefs.edit().putInt("meter", next).apply(); applySettings()
        }
        feelBtn = button("Feel") {
            val next = when (Feel.valueOf(prefs.getString("feel", Feel.NORMAL.name)!!)) {
                Feel.NORMAL -> Feel.HALF; Feel.HALF -> Feel.DOUBLE; Feel.DOUBLE -> Feel.NORMAL
            }
            prefs.edit().putString("feel", next.name).apply(); applySettings()
        }
        add(row(meterBtn, feelBtn))
        shiftBtn = button("Shift") {
            prefs.edit().putBoolean("shift", !prefs.getBoolean("shift", false)).apply(); applySettings()
        }
        listenBtn = button("Listen") {
            val next = when (prefs.getInt("listen", 15)) { 15 -> 20; 20 -> 5; 5 -> 10; else -> 15 }
            prefs.edit().putInt("listen", next).apply(); applySettings()
        }
        add(row(shiftBtn, listenBtn))
        styleBtn = button("Instrument") {
            val next = if (prefs.getString("style", Style.KIT.name) == Style.TABLA.name) Style.KIT else Style.TABLA
            prefs.edit().putString("style", next.name).apply(); applySettings()
        }
        complexBtn = button("Complexity") {
            val next = when (Complexity.valueOf(prefs.getString("complexity", Complexity.SIMPLE.name)!!)) {
                Complexity.SIMPLE -> Complexity.FILLS; Complexity.FILLS -> Complexity.BUSY; Complexity.BUSY -> Complexity.SIMPLE
            }
            prefs.edit().putString("complexity", next.name).apply(); applySettings()
        }
        add(row(styleBtn, complexBtn))
        keyBtn = button("Tabla key") {
            // auto, C, C#, ... B, auto
            val next = prefs.getInt("tablaKey", -1) + 1
            prefs.edit().putInt("tablaKey", if (next > 11) -1 else next).apply(); applySettings()
        }
        delayBtn = button("Start delay") {
            val next = when (prefs.getInt("startDelay", 2)) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
            prefs.edit().putInt("startDelay", next).apply(); applySettings()
        }
        add(row(delayBtn, keyBtn))
        add(text(12f, dim).apply {
            text = "Complexity: simple keeps the plain beat; with fills adds a crash (tabla: sam) and a fill (tabla: tihai) " +
                "every 8 bars; busy adds 16ths, ghost notes and extra kicks. Tabla key auto-tunes to the key it hears."
        }, 4)
        add(text(13f, dim).apply { text = "Drum volume" }, 12)
        add(SeekBar(this).apply {
            max = 100; progress = (prefs.getFloat("volume", 0.8f) * 100).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    prefs.edit().putFloat("volume", p / 100f).apply(); audio?.volume = p / 100f
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        add(section("Test & measure"))
        recordBtn = button("Record only (no drums)") { if (mode == Mode.RECORD) stopRun() else startRun(Mode.RECORD) }
        add(recordBtn)
        calBtn = button("Measure latency (12 clicks)") { calibrate() }
        add(calBtn)
        add(text(12f, dim).apply {
            text = "Measure once per output, with the phone and speaker where they'll be when you play. " +
                "Headphones: hold an earbud against the phone's microphone. Each output keeps its own value."
        }, 4)
        micBtn = button("Mic") {
            if (mode != Mode.IDLE) return@button
            prefs.edit().putBoolean("aec", !prefs.getBoolean("aec", false)).apply(); applySettings()
        }
        add(micBtn, 10)
        add(text(12f, dim).apply {
            text = "Echo-cancel asks Android to remove the drums the mic hears from a speaker. It may also " +
                "dull the guitar; record a session with each setting to compare. Measure latency with raw mic."
        }, 4)
        latencyLabel = text(13f, fg); add(latencyLabel, 10)
        calOut = text(13f, amber); add(calOut, 8)

        add(section("Log"))
        log = text(12f, dim); add(log, 0)
        add(text(12f, dim).apply {
            text = "With a speaker the mic also hears the drums: keep the drums quieter than the guitar and the " +
                "speaker a few metres from the phone. The drums may not stop by themselves when you stop — tap Stop " +
                "or Reset. Recordings go to Music/DrumAlong."
        }, 16)

        setContentView(ScrollView(this).apply { addView(col) })
        refreshButtons()
    }

    private fun bumpOffset(d: Int) {
        val v = (prefs.getInt("offset", 0) + d).coerceIn(-300, 300)
        prefs.edit().putInt("offset", v).apply(); applySettings()
    }
}

/** One light per beat of the bar; beat 1 is amber, and the current beat glows then fades. */
class BeatLights(ctx: Context) : View(ctx) {
    private var meter = 4
    private var beat = -1
    private var phase = 0.0
    private var active = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(meter: Int, beat: Int, phase: Double, active: Boolean) {
        this.meter = meter; this.beat = beat; this.phase = phase; this.active = active
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val r = height * 0.32f
        val gap = width / (meter + 1f)
        for (i in 0 until meter) {
            val on = i == beat
            val base = if (i == 0) Color.parseColor("#FFB547") else Color.parseColor("#F4E9D8")
            val alpha = if (on) (255 * (1.0 - 0.7 * phase)).toInt() else 45
            paint.color = base; paint.alpha = alpha
            c.drawCircle(gap * (i + 1), height / 2f, r, paint)
        }
    }
}
