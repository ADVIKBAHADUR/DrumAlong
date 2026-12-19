// Node check of docs/engine.js: mel vs torchaudio reference, then the live simulation on the
// synthetic guitar tracks the Kotlin tests rendered (core/build/sim/*.wav, left channel).
// usage: NODE_PATH=<dir with onnxruntime-node> node web-test/sim.mjs
import { createRequire } from 'module';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { Engine, LogMel } from '../docs/engine.js';

const require = createRequire(process.env.NODE_PATH + '/');
const ort = require('onnxruntime-node');
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const f32 = p => { const b = fs.readFileSync(p); return new Float32Array(b.buffer, b.byteOffset, b.length / 4); };
const fb = f32(path.join(root, 'docs/mel_filterbank.bin'));

// 1. mel reference
{
  const x = f32(path.join(root, 'core/src/test/resources/ref_audio.f32'));
  const ref = f32(path.join(root, 'core/src/test/resources/ref_mel.f32'));
  const { mel } = new LogMel(fb).full(x);
  let e = 0; for (let i = 0; i < ref.length; i++) e = Math.max(e, Math.abs(mel[i] - ref[i]));
  console.log('max |mel js - torch| =', e.toExponential(2));
}

const session = await ort.InferenceSession.create(path.join(root, 'docs/beat_this_small.onnx'));
async function predict(spect, frames) {
  const out = await session.run({ spect: new ort.Tensor('float32', spect, [1, frames, 128]) });
  return [out.beat.data, out.downbeat.data];
}

function readWavLeft(p) {
  const b = fs.readFileSync(p), ch = b.readUInt16LE(22), sr = b.readUInt32LE(24);
  let o = 12; while (b.toString('ascii', o, o + 4) !== 'data') o += 8 + b.readUInt32LE(o + 4);
  const n = b.readUInt32LE(o + 4) / 2 / ch, x = new Float32Array(n);
  for (let i = 0; i < n; i++) x[i] = b.readInt16LE(o + 8 + i * ch * 2) / 32768;
  return { x, sr };
}

function truth(seconds, bpm0, bpm1) {
  const beats = []; let t = 0.5;
  while (t < seconds - 1) { beats.push(t); t += 60 / (bpm0 + (bpm1 - bpm0) * t / seconds); }
  return beats;
}

async function sim(name, beats, bpm, inRate) {
  let { x, sr } = readWavLeft(path.join(root, `core/build/sim/${name}.wav`));
  if (inRate !== sr) { // simulate a 48 kHz phone: linear upsample (fine for a test)
    const y = new Float32Array(Math.floor(x.length * inRate / sr));
    for (let i = 0; i < y.length; i++) { const p = i * sr / inRate, k = Math.floor(p), f = p - k; y[i] = x[k] * (1 - f) + (x[k + 1] || 0) * f; }
    x = y; sr = inRate;
  }
  const eng = new Engine(fb, sr);
  const chunk = 1024, pending = [], events = [];
  let nextInfer = 0.5, horizon = 0, joined = -1;
  for (let pos = 0; pos + chunk <= x.length; pos += chunk) {
    eng.pushMic(x.subarray(pos, pos + chunk), pos / sr);
    const now = (pos + chunk) / sr;
    if (now >= nextInfer) {
      nextInfer += 0.5;
      const job = eng.snapshot();
      if (job) { const [b, d] = await predict(job.spect, job.frames); pending.push({ at: now + 0.35, job, b, d }); }
    }
    while (pending.length && pending[0].at <= now) { const p = pending.shift(); eng.applyLogits(p.job, p.b, p.d); }
    events.push(...eng.eventsBetween(horizon, now + 0.2)); horizon = now + 0.2;
    if (joined < 0 && eng.playing) joined = now;
  }
  const period = 60 / bpm, errs = [];
  let snares = 0, two4 = 0;
  for (const e of events) {
    if (e.inst !== 'snare' && e.inst !== 'stick') continue;
    let bi = 0, best = Infinity;
    beats.forEach((b, i) => { if (Math.abs(e.time - b) < Math.abs(best)) { best = e.time - b; bi = i; } });
    if (Math.abs(best) > period) continue;
    errs.push(best);
    if (e.inst === 'snare') { snares++; if (bi % 2 === 1) two4++; }
  }
  const within = errs.filter(e => Math.abs(e) <= 0.06).length / errs.length;
  const mean = errs.reduce((a, b) => a + b, 0) / errs.length;
  const std = Math.sqrt(errs.reduce((a, b) => a + (b - mean) ** 2, 0) / errs.length);
  console.log(`${name.padEnd(20)} @${sr}Hz within60=${(within * 100).toFixed(0)}% mean=${(mean * 1000).toFixed(0)}ms std=${(std * 1000).toFixed(0)}ms snare-2&4=${(100 * two4 / snares).toFixed(0)}% bpm=${eng.status().bpm.toFixed(1)} joined=${joined.toFixed(1)}s`);
}

await sim('strum16_84bpm', truth(80, 84, 86), 85, 44100);
await sim('strum16_84bpm', truth(80, 84, 86), 85, 48000);
await sim('eighths_100bpm_gap', truth(90, 100, 100), 100, 48000);
