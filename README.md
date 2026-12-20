# DrumAlong

The web app (`docs/`, for iPhone and any browser) and the Android app (`app/` + `core/`,
prebuilt as `DrumAlong.apk`).

## Web app (iPhone, Android, laptop)

Served by GitHub Pages from `docs/`. Open it in Safari or Chrome, allow the microphone, and use
Share > Add to Home Screen to get an app icon. It is the same engine ported to JavaScript
(`docs/engine.js`); the model runs with ONNX Runtime Web in a worker. Mic and drums share the audio
context's clock, and drums are scheduled sample-accurately ahead of time. The latency test stores
one value per output (phone speaker, Bluetooth speaker, ...).

Tests: `node web-test/sim.mjs` (needs onnxruntime-node via NODE_PATH) compares the JS engine with
the torchaudio reference and replays the synthetic guitar tracks; `web-test/e2e.cjs` drives the real
page in headless Chromium with a fake microphone.

## Android app

A drummer that listens to your guitar through the phone mic and plays along. It's a phone version of the
laptop DrumAlong prototype (live.py + beat_this), rebuilt from the session transcript.

## How it works

1. **Listen.** Mic audio (44.1 kHz, unprocessed source where the phone supports it) is decimated to 22.05 kHz,
   turned into a 128-band log-mel spectrogram (50 frames/s, identical to beat_this' front end), and every
   0.5 s the last 10 s go through **beat_this small** (ONNX Runtime). The model returns beat and downbeat
   activations, which go through beat_this' minimal peak picking.
2. **Beat clock (direct steering).** A weighted line fit through the recent beats sets the clock's phase and
   tempo directly. Phase jumps larger than 0.3 beat need 2 agreeing updates. Tempo-level changes need 2,
   or 4 once the clock is locked. Downbeats vote for beat "1", and downbeat spacing votes for 3/4 vs 4/4.
3. **Drummer.** After 15 s of playing (5 s when rejoining after a pause) it joins on the next bar line:
   sticks (2 bars), + kick (2 bars), backbeat with hats (4 bars), then the full groove (crash per 8-bar
   phrase, 8ths moving to 16ths, open hat, ghost notes, accent-matching kick, tom fill each phrase, swung
   hats in a shuffle). Velocity follows how hard you play. About 2 bars of silence stops it.
4. **Latency.** Mic and speaker are both mapped to the system clock with Android audio timestamps. The
   "Measure latency" test (12 clicks) measures what's left over, per output device (phone speaker, wired,
   each Bluetooth device). Drums are scheduled ahead on the predicted beats, so latency never makes
   them late.

## Layout

- `core/`: platform-independent Kotlin (DSP, model wrapper, tracker, arranger, engine) and JVM tests
- `app/`: Android app (audio I/O, calibration, recording, UI)
- `tools/export_onnx.py`: exports `small0` to ONNX and writes the reference data the tests check against
- `keystore/`: fixed debug signing key, so rebuilt APKs install over older ones

## Build

```
ANDROID_HOME=/path/to/sdk gradle :core:test :app:assembleDebug
```

## Checked so far (JVM, no phone)

- Kotlin log-mel matches torchaudio to 8e-6, and the ONNX model matches PyTorch to 3e-5.
- Simulated live runs with synthetic strumming (10 ms mic chunks, NN results applied 0.35 s late, drums
  requested 0.2 s ahead):
  - 16ths at 84→86 BPM: 98% of hits within 60 ms, snare on 2 and 4 95% of the time.
  - 8ths at 100 BPM with a pause: 99%. Stops in the pause and rejoins 5 s after.
  - A synthetic shuffle is unreliable: the model flips between tempo readings.

Recordings are saved to `Music/DrumAlong`.

## Credits

The tabla strokes are recordings from [Naad](https://github.com/oormicreations/naad) by Oormi Creations,
used under the MIT License (`third_party/naad-LICENSE.txt`). `tools/prep_tabla.py` trims them and records
each take's tuning; the app pitch-shifts the nearest takes to the key of the song.
