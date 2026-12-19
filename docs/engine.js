// DrumAlong live engine (browser + Node). Port of the Android app's core module.
// Mic audio in, beat clock from the beat_this neural net, drum hits out.

export const SR = 22050, NFFT = 1024, HOP = 441, NMELS = 128, NFREQ = 513;
const floorMod = (a, m) => ((a % m) + m) % m;
const floorDiv = (a, m) => Math.floor(a / m);

// ---------------- DSP ----------------

class FFT {
  constructor(n) {
    this.n = n;
    const lv = Math.log2(n);
    this.cos = new Float64Array(n / 2).map((_, i) => Math.cos(2 * Math.PI * i / n));
    this.sin = new Float64Array(n / 2).map((_, i) => Math.sin(2 * Math.PI * i / n));
    this.rev = new Uint32Array(n);
    for (let i = 0; i < n; i++) {
      let r = 0;
      for (let b = 0; b < lv; b++) r |= ((i >> b) & 1) << (lv - 1 - b);
      this.rev[i] = r;
    }
  }
  transform(re, im) {
    const { n, rev, cos, sin } = this;
    for (let i = 0; i < n; i++) {
      const j = rev[i];
      if (j > i) { let t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
    }
    for (let size = 2; size <= n; size *= 2) {
      const half = size / 2, step = n / size;
      for (let i = 0; i < n; i += size) {
        for (let j = i, k = 0; j < i + half; j++, k += step) {
          const l = j + half;
          const tre = re[l] * cos[k] + im[l] * sin[k];
          const tim = -re[l] * sin[k] + im[l] * cos[k];
          re[l] = re[j] - tre; im[l] = im[j] - tim;
          re[j] += tre; im[j] += tim;
        }
      }
    }
  }
}

/** Log-mel spectrogram identical to beat_this' LogMelSpect (torchaudio): 22.05 kHz, 1024/441, 128 slaney bands. */
export class LogMel {
  constructor(filterbank) {
    this.fb = filterbank; // (513 x 128) row-major
    this.win = new Float64Array(NFFT).map((_, i) => 0.5 - 0.5 * Math.cos(2 * Math.PI * i / NFFT));
    this.norm = 1 / Math.sqrt(NFFT); // torch.stft(normalized=True)
    this.fft = new FFT(NFFT);
    this.re = new Float64Array(NFFT); this.im = new Float64Array(NFFT); this.mag = new Float64Array(NFREQ);
    this.acc = new Float64Array(NMELS);
  }
  frame(src, start, dst, off) {
    const { re, im, win, mag, acc, fb } = this;
    for (let i = 0; i < NFFT; i++) { re[i] = src[start + i] * win[i]; im[i] = 0; }
    this.fft.transform(re, im);
    for (let k = 0; k < NFREQ; k++) mag[k] = Math.sqrt(re[k] * re[k] + im[k] * im[k]) * this.norm;
    acc.fill(0);
    for (let k = 0; k < NFREQ; k++) {
      const a = mag[k]; if (a === 0) continue;
      const row = k * NMELS;
      for (let m = 0; m < NMELS; m++) { const w = fb[row + m]; if (w !== 0) acc[m] += a * w; }
    }
    for (let m = 0; m < NMELS; m++) dst[off + m] = Math.log1p(1000 * acc[m]);
  }
  /** Whole signal with torchaudio's centre/reflect padding (tests). */
  full(x) {
    const pad = NFFT / 2, p = new Float32Array(x.length + 2 * pad);
    for (let i = 0; i < p.length; i++) {
      let j = i - pad; if (j < 0) j = -j; if (j >= x.length) j = 2 * (x.length - 1) - j; p[i] = x[j];
    }
    const frames = 1 + Math.floor(x.length / HOP), out = new Float32Array(frames * NMELS);
    for (let f = 0; f < frames; f++) this.frame(p, f * HOP, out, f * NMELS);
    return { mel: out, frames };
  }
}

/**
 * Streaming windowed-sinc resampler from any input rate to 22050 Hz. Output sample j sits exactly at
 * input position j * step (symmetric kernel, no delay).
 */
export class Resampler {
  constructor(inRate, half = 16, res = 512) {
    this.inRate = inRate; this.step = inRate / SR; this.half = half; this.res = res;
    const fc = 0.5 * Math.min(1, SR / inRate) * 0.95; // cycles per input sample
    const n = half * res;
    this.table = new Float32Array(n + 2);
    for (let i = 0; i <= n + 1; i++) {
      const x = i / res;
      const sinc = x === 0 ? 2 * fc : Math.sin(2 * Math.PI * fc * x) / (Math.PI * x);
      const w = x >= half ? 0 : 0.42 + 0.5 * Math.cos(Math.PI * x / half) + 0.08 * Math.cos(2 * Math.PI * x / half);
      this.table[i] = sinc * w;
    }
    this.buf = new Float32Array(1 << 16); this.mask = this.buf.length - 1;
    this.count = 0; // input samples received
    this.next = 0;  // next output index
  }
  kernel(x) {
    x = Math.abs(x) * this.res;
    const i = x | 0; if (i >= this.half * this.res) return 0;
    const f = x - i; return this.table[i] * (1 - f) + this.table[i + 1] * f;
  }
  /** Pushes input samples and returns the new 22.05 kHz samples. */
  process(x) {
    for (let i = 0; i < x.length; i++) this.buf[(this.count + i) & this.mask] = x[i];
    this.count += x.length;
    const out = [];
    for (;;) {
      const pos = this.next * this.step, c = Math.floor(pos);
      if (c + this.half >= this.count) break;
      let s = 0;
      for (let k = c - this.half + 1; k <= c + this.half; k++) {
        if (k >= 0) s += this.buf[k & this.mask] * this.kernel(pos - k);
      }
      out.push(s); this.next++;
    }
    return Float32Array.from(out);
  }
}

/** beat_this minimal postprocessing: peaks within +/-70 ms with logit > 0, adjacent peaks merged. */
export function peaks(logits, from = 0) {
  const raw = [];
  for (let t = from; t < logits.length; t++) {
    const v = logits[t]; if (v <= 0) continue;
    let isMax = true;
    for (let k = Math.max(0, t - 3); k <= Math.min(logits.length - 1, t + 3); k++) if (logits[k] > v) { isMax = false; break; }
    if (isMax) raw.push(t);
  }
  const out = [];
  for (let i = 0; i < raw.length;) {
    let p = raw[i], c = 1, last = raw[i], j = i + 1;
    while (j < raw.length && raw[j] - last <= 1) { c++; p += (raw[j] - p) / c; last = raw[j]; j++; }
    out.push(p); i = j;
  }
  return out;
}

export function snapDownbeats(beats, downs) {
  if (!beats.length) return [];
  const s = new Set(downs.map(d => beats.reduce((a, b) => Math.abs(b - d) < Math.abs(a - d) ? b : a)));
  return [...s].sort((a, b) => a - b);
}

// ---------------- beat clock ----------------

export class Clock {
  constructor(tA, nA, period, serial) { Object.assign(this, { tA, nA, period, serial }); }
  beatTime(n) { return this.tA + (n - this.nA) * this.period; }
  beatPos(t) { return this.nA + (t - this.tA) / this.period; }
}

/**
 * Direct steering: each update fits a line through the recent neural beats and sets the clock from
 * it. Phase jumps over 0.3 beat need 2 agreeing updates; tempo-level changes over 20 % need 2
 * (4 once locked). Downbeats vote for beat "1"; downbeat spacing votes for 3/4 vs 4/4.
 */
export class Tracker {
  constructor() { this.reset(); }
  reset() {
    this.clock = null; this.confidence = 0; this.meterAuto = 4;
    this.votes = { 3: [0, 0, 0], 4: [0, 0, 0, 0] }; this.m3 = 0; this.m4 = 0;
    this.pendErr = 0; this.pendN = 0; this.pendTempo = NaN; this.pendTempoN = 0; this.misses = 0;
    this.serial = this.serial || 0;
  }
  barOffset(meter) { const v = this.votes[meter]; let b = 0; for (let i = 1; i < v.length; i++) if (v[i] > v[b]) b = i; return b; }

  update(beatsIn, downs, windowEnd) {
    const lo = windowEnd - 8, hi = windowEnd - 0.08;
    const beats = beatsIn.filter(b => b >= lo && b <= hi);
    if (beats.length < 4) { if (++this.misses > 4) this.confidence = 0; return; }
    this.misses = 0;
    const rec = beats.slice(-9), ibis = [];
    for (let i = 1; i < rec.length; i++) ibis.push(rec[i] - rec[i - 1]);
    ibis.sort((a, b) => a - b);
    const p0 = ibis[ibis.length >> 1];
    if (p0 < 0.25 || p0 > 1.6) return;
    const tLast = beats[beats.length - 1];
    let sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
    const used = new Set();
    for (let i = beats.length - 1; i >= 0; i--) {
      const b = beats[i], k = Math.round((b - tLast) / p0), r = b - (tLast + k * p0);
      if (Math.abs(r) > 0.25 * p0 || used.has(k)) continue;
      used.add(k);
      const w = Math.exp(k / 8);
      sw += w; sx += w * k; sy += w * b; sxx += w * k * k; sxy += w * k * b;
    }
    if (used.size < 4) return;
    const det = sw * sxx - sx * sx;
    let slope = det > 1e-9 ? (sw * sxy - sx * sy) / det : p0;
    if (slope / p0 < 0.85 || slope / p0 > 1.15) slope = p0;
    this.apply((sy - slope * sx) / sw, slope);
    this.updateDownbeats(downs, lo, hi);
  }

  apply(t0, p) {
    const c = this.clock;
    if (!c) { this.clock = new Clock(t0, 0, p, ++this.serial); this.confidence = 1; return; }
    if (Math.abs(p / c.period - 1) > 0.2) {
      if (!isNaN(this.pendTempo) && Math.abs(p / this.pendTempo - 1) < 0.1) this.pendTempoN++;
      else { this.pendTempo = p; this.pendTempoN = 1; }
      if (this.pendTempoN >= (this.confidence >= 8 ? 4 : 2)) {
        this.clock = new Clock(t0, 0, p, ++this.serial); this.confidence = 1; this.pendTempo = NaN;
        this.votes = { 3: [0, 0, 0], 4: [0, 0, 0, 0] };
      }
      return;
    }
    this.pendTempo = NaN;
    const nf = c.beatPos(t0), n = Math.round(nf), err = nf - n, np = 0.4 * c.period + 0.6 * p;
    if (Math.abs(err) < 0.3) { this.pendN = 0; this.clock = new Clock(t0, n, np, c.serial); this.confidence++; }
    else {
      if (this.pendN > 0 && Math.abs(err - this.pendErr) < 0.15) this.pendN++; else { this.pendErr = err; this.pendN = 1; }
      if (this.pendN >= 2) { this.clock = new Clock(t0, n, np, c.serial); this.confidence = 1; this.pendN = 0; }
    }
  }

  updateDownbeats(downs, lo, hi) {
    const c = this.clock; if (!c) return;
    for (const v of Object.values(this.votes)) for (let i = 0; i < v.length; i++) v[i] *= 0.85;
    this.m3 *= 0.9; this.m4 *= 0.9;
    let prev = null;
    for (const d of downs) {
      if (d < lo || d > hi) continue;
      const pf = c.beatPos(d), n = Math.round(pf);
      if (Math.abs(pf - n) > 0.25) continue;
      for (const m of [3, 4]) this.votes[m][floorMod(n, m)] += 1;
      if (prev !== null) { if (n - prev === 3) this.m3++; else if (n - prev === 4) this.m4++; }
      prev = n;
    }
    this.meterAuto = this.meterAuto === 4 ? (this.m3 > 1.5 * this.m4 + 1 ? 3 : 4) : (this.m4 > 1.5 * this.m3 + 1 ? 4 : 3);
  }
}

// ---------------- the drummer ----------------

export const STAGES = ['sticks', 'kick', 'backbeat', 'full'];
export const SLOTS = [0, 3, 4, 6, 8, 9]; // twelfths of a beat: 0,3,6,9 = 16ths; 4,8 = triplets
const FILL8 = ['snare', 'snare', 'tomHi', 'tomHi', 'tomMid', 'tomMid', 'tomLo', 'tomLo'];
const FILL6 = ['snare', 'tomHi', 'tomHi', 'tomMid', 'tomLo', 'tomLo'];

export function stageOf(bar) { return bar < 2 ? 0 : bar < 4 ? 1 : bar < 8 ? 2 : 3; }
const snareBeat = (pos, m) => m === 3 ? pos >= 1 : pos === 1 || pos === 3;
const kickBeat = (pos, m) => pos === 0 || (m === 4 && pos === 2);

/** Build-up: sticks 2 bars, + kick 2 bars, backbeat 4 bars, then the full groove. */
export function hits(bar, pos, meter, slot, swing, accent16) {
  const out = [], eighth = swing ? 8 : 6, H = (inst, vel) => out.push({ inst, vel });
  switch (stageOf(bar)) {
    case 0: if (slot === 0) H('stick', pos === 0 ? 1 : 0.7); break;
    case 1: if (slot === 0) { H('stick', pos === 0 ? 0.9 : 0.6); if (kickBeat(pos, meter)) H('kick', 0.9); } break;
    case 2:
      if (slot === 0) {
        if (kickBeat(pos, meter)) H('kick', 0.95);
        if (snareBeat(pos, meter)) H('snare', 0.85);
        H('hat', pos === 0 ? 0.9 : 0.75);
      } else if (slot === eighth) H('hat', 0.5);
      break;
    default: {
      const pb = floorMod(bar - 8, 8);
      if (pb === 7 && pos >= meter - 2) { // tom fill
        const grid = swing ? [0, 4, 8] : [0, 3, 6, 9], i = grid.indexOf(slot);
        if (i >= 0) {
          const seq = swing ? FILL6 : FILL8, idx = (pos - (meter - 2)) * grid.length + i;
          H(seq[idx], 0.6 + 0.35 * idx / (seq.length - 1));
          if (idx === 0) H('kick', 0.8);
        }
        break;
      }
      if (slot === 0 && kickBeat(pos, meter)) H('kick', 1);
      if (!swing && accent16 >= 0 && slot % 3 === 0 && slot !== 0 && pos * 4 + slot / 3 === accent16) H('kick', 0.75);
      if (slot === 0 && snareBeat(pos, meter)) H('snare', 0.95);
      if (!swing && slot === 9 && pos + 1 < meter && snareBeat(pos + 1, meter)) H('ghost', 1);
      if (pb === 0 && pos === 0 && slot === 0) { H('crash', 1); break; }
      if (pb === 3 && pos === meter - 1 && slot === eighth) { H('openHat', 0.8); break; }
      const six = pb >= 4;
      if (slot === 0) H('hat', pos === 0 ? 0.95 : 0.8);
      else if (slot === eighth) H('hat', 0.6);
      else if (six && !swing && (slot === 3 || slot === 9)) H('hat', 0.38);
      else if (six && swing && slot === 4) H('hat', 0.38);
    }
  }
  return out;
}

// ---------------- engine ----------------

export const FEELS = { half: 2, normal: 1, double: 0.5 };
const RING = 1 << 15, MEL_CAP = 1024;
export const WINDOW_FRAMES = 500, MIN_FRAMES = 150;

/**
 * Feed mic audio with pushMic(samples, timeOfFirstSample); every ~0.5 s take snapshot(), run the
 * model on job.spect and pass the logits to applyLogits(); ask eventsBetween(t0, t1) for the drum
 * hits to be heard in [t0, t1) (mic clock, seconds).
 */
export class Engine {
  constructor(filterbank, inRate) {
    this.inRate = inRate;
    this.logMel = new LogMel(filterbank);
    this.tracker = new Tracker();
    this.listenSeconds = 15; this.rejoinSeconds = 5; this.meterOverride = 0;
    this.feel = 'normal'; this.halfBeatShift = false; this.forceStart = false;
    this.micListener = null;
    this.resetAudio();
    this.reset();
  }

  resetAudio() {
    this.rs = new Resampler(this.inRate);
    this.audio = new Float32Array(RING); this.audioCount = 0;
    this.mel = new Float32Array(MEL_CAP * NMELS); this.onset = new Float32Array(MEL_CAP);
    this.melCount = 2; this.inputSamples = 0; this.inputOffset = 0;
    this.frameBuf = new Float32Array(NFFT);
    this.noiseFloor = 0.003; this.energy = 0; this.peakEnergy = 1e-4; this.level = 0;
    this.lastActive = -1e9; this.nowMic = 0;
  }

  reset(audio = false) {
    if (audio) this.resetAudio();
    this.playing = false; this.listened = 0; this.firstJoin = true; this.forceStart = false;
    this.startM = 0; this.swing = false; this.accent16 = -1; this.inferenceMs = 0;
    this.lastSerial = -1; this.played = new Set(); this.playedQ = [];
    this.tracker.reset();
  }

  get step() { return this.rs.step; }
  frameTime(i) { return this.inputOffset + (i * HOP * this.step) / this.inRate; }
  frameAt(t) { return Math.round((t - this.inputOffset) * this.inRate / this.step / HOP); }
  micIndex22k(t) { return (t - this.inputOffset) * this.inRate / this.step; }
  now() { return this.nowMic; }
  meter() { return this.meterOverride || this.tracker.meterAuto; }

  pushMic(x, firstSampleTime) {
    this.inputOffset = firstSampleTime - this.inputSamples / this.inRate;
    this.inputSamples += x.length;
    const d = this.rs.process(x);
    for (let i = 0; i < d.length; i++) this.audio[(this.audioCount + i) & (RING - 1)] = d[i];
    this.audioCount += d.length;
    if (this.micListener) this.micListener(d);
    while (this.melCount * HOP + NFFT / 2 <= this.audioCount) { this.computeFrame(this.melCount); this.melCount++; }
  }

  computeFrame(i) {
    const start = i * HOP - NFFT / 2, A = this.audio, M = RING - 1;
    for (let k = 0; k < NFFT; k++) this.frameBuf[k] = A[(start + k) & M];
    const slot = i % MEL_CAP, prev = (i - 1) % MEL_CAP;
    this.logMel.frame(this.frameBuf, 0, this.mel, slot * NMELS);
    let flux = 0;
    for (let b = 0; b < NMELS; b++) { const v = this.mel[slot * NMELS + b] - this.mel[prev * NMELS + b]; if (v > 0) flux += v; }
    this.onset[slot] = flux / NMELS;
    let s = 0; const c = i * HOP;
    for (let k = -220; k < 220; k++) { const v = A[(c + k) & M]; s += v * v; }
    this.tick(this.frameTime(i), Math.sqrt(s / 440));
  }

  tick(t, rms) {
    this.nowMic = t;
    this.noiseFloor += (rms - this.noiseFloor) * (rms < this.noiseFloor ? 0.05 : 0.0005);
    this.noiseFloor = Math.max(this.noiseFloor, 1e-5);
    if (rms > Math.max(4 * this.noiseFloor, 0.002)) this.lastActive = t;
    this.energy += (rms - this.energy) * 0.05;
    this.peakEnergy = Math.max(this.peakEnergy * 0.9997, this.energy);
    this.level = rms;
    const sounding = t - this.lastActive < 0.5, c = this.tracker.clock;
    if (!this.playing) {
      if (sounding) this.listened += 0.02;
      const need = this.firstJoin ? this.listenSeconds : this.rejoinSeconds;
      const ready = c && this.tracker.confidence >= 3 && this.listened >= need;
      if ((ready || this.forceStart) && c) { this.forceStart = false; this.join(c, t); }
    } else {
      const barSec = c ? c.period * FEELS[this.feel] * this.meter() : 3;
      if (t - this.lastActive > Math.max(2 * barSec, 2.5)) { this.playing = false; this.listened = 0; }
    }
  }

  grid(c) {
    const meter = this.meter(), off = this.tracker.barOffset(meter), k = FEELS[this.feel];
    const base = this.feel === 'half' ? floorMod(off, 2) : 0;
    const mOff = this.feel === 'normal' ? off : this.feel === 'half' ? (off - base) / 2 : 2 * off;
    const shift = this.halfBeatShift ? k * 0.5 : 0;
    return {
      meter, mOff,
      mOf: t => (c.beatPos(t) - base - shift) / k,
      time: (m, f) => c.beatTime(k * (m + f) + base + shift),
    };
  }

  join(c, t) {
    const g = this.grid(c);
    let m = Math.floor(g.mOf(t + 0.4)) + 1;
    while (floorMod(m - g.mOff, g.meter) !== 0) m++;
    this.played.clear(); this.playedQ = []; this.lastSerial = c.serial;
    this.startM = m; this.playing = true; this.firstJoin = false;
  }

  barsSince(g, m) { return floorDiv(m - g.mOff, g.meter) - floorDiv(this.startM - g.mOff, g.meter); }

  eventsBetween(t0, t1) {
    const c = this.tracker.clock;
    if (!this.playing || !c) return [];
    const g = this.grid(c), out = [];
    if (c.serial !== this.lastSerial) { // clock rebuilt: keep our place in the arrangement
      const m0 = Math.floor(g.mOf(t0)), bars = Math.max(0, this.barsSince(g, m0));
      let m = m0; while (floorMod(m - g.mOff, g.meter) !== 0) m--;
      this.startM = m - bars * g.meter; this.played.clear(); this.playedQ = []; this.lastSerial = c.serial;
    }
    const lo = t0 - 0.03, dyn = 0.55 + 0.45 * Math.min(1, this.energy / this.peakEnergy);
    for (let m = Math.floor(g.mOf(lo)) - 1; m <= Math.floor(g.mOf(t1)) + 1; m++) {
      if (m < this.startM) continue;
      const bar = this.barsSince(g, m), pos = floorMod(m - g.mOff, g.meter);
      for (const slot of SLOTS) {
        const t = g.time(m, slot / 12);
        if (t < lo || t >= t1) continue;
        const key = m * 12 + slot;
        if (this.played.has(key)) continue;
        this.played.add(key); this.playedQ.push(key);
        for (const h of hits(bar, pos, g.meter, slot, this.swing, this.accent16)) out.push({ time: t, inst: h.inst, vel: h.vel * dyn });
      }
    }
    while (this.playedQ.length > 512) this.played.delete(this.playedQ.shift());
    return out;
  }

  // ---- neural inference ----
  snapshot(maxFrames = WINDOW_FRAMES) {
    const avail = Math.min(this.melCount - 2, maxFrames, MEL_CAP - 8);
    if (avail < MIN_FRAMES) return null;
    const first = this.melCount - avail, spect = new Float32Array(avail * NMELS);
    for (let f = 0; f < avail; f++) {
      const s = (first + f) % MEL_CAP;
      spect.set(this.mel.subarray(s * NMELS, s * NMELS + NMELS), f * NMELS);
    }
    return { first, frames: avail, spect };
  }

  applyLogits(job, beat, down, ms = 0) {
    this.inferenceMs = ms;
    const bp = peaks(beat, 6), dp = snapDownbeats(bp, peaks(down, 6));
    const t0 = this.frameTime(job.first), dt = HOP * this.step / this.inRate;
    const end = t0 + (job.frames - 1) * dt;
    this.tracker.update(bp.map(f => t0 + f * dt), dp.map(f => t0 + f * dt), end);
    this.analyseFeel(end);
  }

  analyseFeel(end) {
    const c = this.tracker.clock; if (!c) return;
    const g = this.grid(c), sums = new Float64Array(12);
    const acc = new Float64Array(g.meter * 4), accN = new Int32Array(g.meter * 4);
    let n = 0;
    for (let m = Math.floor(g.mOf(end - 6)) + 1; m <= Math.floor(g.mOf(end - 0.1)) - 1; m++) {
      const pos = floorMod(m - g.mOff, g.meter);
      for (const s of [3, 4, 6, 8, 9]) {
        const v = this.onsetNear(g.time(m, s / 12)); if (v === null) continue;
        sums[s] += v;
        if (s % 3 === 0) { acc[pos * 4 + s / 3] += v; accN[pos * 4 + s / 3]++; }
      }
      n++;
    }
    if (n < 4) return;
    const ratio = (sums[8] / n) / Math.max(sums[6] / n, 1e-6);
    this.swing = this.swing ? ratio > 1.1 : ratio > 1.3;
    let best = -1, bestV = 0, tot = 0, cnt = 0;
    for (let i = 0; i < acc.length; i++) {
      if (i % 4 === 0 || !accN[i]) continue;
      const v = acc[i] / accN[i]; tot += v; cnt++;
      if (v > bestV) { bestV = v; best = i; }
    }
    this.accent16 = cnt && bestV > 1.2 * tot / cnt ? best : -1;
  }

  onsetNear(t) {
    const f = this.frameAt(t);
    if (f < this.melCount - MEL_CAP + 4 || f + 1 >= this.melCount || f < 3) return null;
    return Math.max(this.onset[(f - 1) % MEL_CAP], this.onset[f % MEL_CAP], this.onset[(f + 1) % MEL_CAP]);
  }

  status() {
    const c = this.tracker.clock, meter = this.meter();
    let bar = 0;
    if (this.playing && c) { const g = this.grid(c); bar = this.barsSince(g, Math.floor(g.mOf(this.nowMic))); }
    return {
      playing: this.playing, listened: this.listened,
      required: this.firstJoin ? this.listenSeconds : this.rejoinSeconds,
      bpm: c ? 60 / (c.period * FEELS[this.feel]) : 0, meter, meterIsAuto: !this.meterOverride,
      stage: this.playing && bar >= 0 ? STAGES[stageOf(bar)] : null, bar, swing: this.swing,
      confidence: this.tracker.confidence, level: this.level, active: this.nowMic - this.lastActive < 0.5,
      inferenceMs: this.inferenceMs,
    };
  }

  beatPhase(t) {
    const c = this.tracker.clock; if (!c) return null;
    const g = this.grid(c), m = g.mOf(t), mi = Math.floor(m);
    return { phase: m - mi, pos: floorMod(mi - g.mOff, g.meter) };
  }
}
