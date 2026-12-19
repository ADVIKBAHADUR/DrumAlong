// Synthesised drum kit (drum-machine style), rendered once at the audio context's sample rate.

function rng(seed) { let s = seed >>> 0; return () => ((s = (s * 1664525 + 1013904223) >>> 0) / 4294967296); }

export function makeKit(sr) {
  const rnd = rng(7);
  const buf = sec => new Float32Array(Math.floor(sec * sr));
  const noise = n => new Float32Array(n).map(() => rnd() * 2 - 1);
  const highpass = (x, fc) => {
    const rc = 1 / (2 * Math.PI * fc), dt = 1 / sr, a = rc / (rc + dt), y = new Float32Array(x.length);
    let py = 0, px = 0;
    for (let i = 0; i < x.length; i++) { py = a * (py + x[i] - px); px = x[i]; y[i] = py; }
    return y;
  };
  const lowpass = (x, fc) => {
    const dt = 1 / sr, rc = 1 / (2 * Math.PI * fc), a = dt / (rc + dt), y = new Float32Array(x.length);
    let p = 0;
    for (let i = 0; i < x.length; i++) { p += a * (x[i] - p); y[i] = p; }
    return y;
  };
  const normalize = (x, peak) => {
    let m = 1e-9; for (const v of x) m = Math.max(m, Math.abs(v));
    for (let i = 0; i < x.length; i++) x[i] = x[i] / m * peak;
    return x;
  };
  const sweep = (f0, f1, st, decay, len) => {
    const x = buf(len); let ph = 0;
    for (let i = 0; i < x.length; i++) {
      const t = i / sr, f = f1 + (f0 - f1) * Math.exp(-t / st);
      ph += 2 * Math.PI * f / sr; x[i] = Math.sin(ph) * Math.exp(-t / decay);
    }
    return x;
  };
  const env = (x, decay, attack = 0.0005) => {
    for (let i = 0; i < x.length; i++) { const t = i / sr; x[i] *= (t < attack ? t / attack : 1) * Math.exp(-t / decay); }
    return x;
  };
  const metal = len => {
    const fr = [205.3, 304.4, 369.6, 522.7, 540.0, 800.0].map(f => f * 1.6), x = buf(len);
    for (let i = 0; i < x.length; i++) {
      const t = i / sr; let s = 0;
      for (const f of fr) s += Math.sin(2 * Math.PI * f * t) >= 0 ? 1 : -1;
      x[i] = s / 6 + 0.6 * (rnd() * 2 - 1);
    }
    return highpass(highpass(x, 6000), 6000);
  };
  const mix = (a, b, gb) => {
    const y = new Float32Array(Math.max(a.length, b.length));
    a.forEach((v, i) => (y[i] += v)); b.forEach((v, i) => (y[i] += v * gb));
    return y;
  };

  const click = env(highpass(noise(Math.floor(0.004 * sr)), 2000), 0.002);
  const snare = normalize(mix(sweep(260, 185, 0.02, 0.09, 0.3), env(lowpass(highpass(noise(Math.floor(0.3 * sr)), 1500), 9000), 0.12), 1.4), 0.8);
  const cal = buf(0.02);
  for (let i = 0; i < cal.length; i++) cal[i] = Math.sin(2 * Math.PI * 2000 * i / sr) * Math.exp(-i / sr / 0.004);
  return {
    kick: normalize(mix(sweep(160, 48, 0.03, 0.28, 0.5), click, 0.25), 0.95),
    snare,
    ghost: snare.map(v => v * 0.22),
    hat: normalize(env(metal(0.12), 0.03), 0.38),
    openHat: normalize(env(metal(0.6), 0.22), 0.38),
    crash: normalize(env(mix(metal(2.0), highpass(noise(2 * sr), 3000), 0.8), 0.8), 0.55),
    tomHi: normalize(sweep(260, 200, 0.05, 0.25, 0.5), 0.7),
    tomMid: normalize(sweep(200, 150, 0.05, 0.28, 0.55), 0.7),
    tomLo: normalize(sweep(150, 105, 0.05, 0.32, 0.6), 0.75),
    stick: normalize(env(mix(highpass(noise(Math.floor(0.04 * sr)), 2500), sweep(1800, 1600, 0.01, 0.008, 0.04), 2), 0.012), 0.5),
    click: normalize(cal, 0.9),
  };
}
