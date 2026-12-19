// DrumAlong web app: mic capture, neural beat tracking in a worker, drums scheduled on the
// audio context's clock, per-output latency test, recordings.
import { Engine, FEELS } from './engine.js';
import { makeKit } from './kit.js';

const $ = id => document.getElementById(id);
const store = {
  get(k, d) { try { const v = localStorage.getItem('da:' + k); return v === null ? d : JSON.parse(v); } catch { return d; } },
  set(k, v) { try { localStorage.setItem('da:' + k, JSON.stringify(v)); } catch {} },
};
const log = s => { $('log').textContent = (s + '\n\n' + $('log').textContent).slice(0, 4000); };
window.drumalong = {}; // debug handle

let fb = null, modelBuf = null, worker = null, modelReady = false, nnFrames = 500;
let ctx = null, engine = null, buffers = null, master = null, clickBus = null, workletLoaded = false;
let stream = null, srcNode = null, capNode = null, muteNode = null;
let mode = 'idle', schedTimer = 0, inferTimer = 0, schedH = 0, busy = false, lastInfer = 0, jobId = 0;
const jobs = new Map();
let expectFrame = -1, micTap = null, recorder = null, wakeLock = null, lastOpen = null;
let latency = 0.05;

// ---------------- model loading ----------------

async function fetchWithProgress(url, onProgress, expected = 0) {
  const res = await fetch(url);
  if (!res.ok) throw new Error(url + ': ' + res.status);
  // Content-Length is the compressed size when the server gzips (GitHub Pages does), so it is only
  // a hint: collect chunks of whatever size arrives.
  const total = expected || +res.headers.get('content-length') || 0;
  if (!res.body) return new Uint8Array(await res.arrayBuffer());
  const reader = res.body.getReader(), chunks = [];
  let got = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value); got += value.length;
    if (total) onProgress(Math.min(got, total), total);
  }
  const out = new Uint8Array(got);
  let o = 0;
  for (const c of chunks) { out.set(c, o); o += c.length; }
  return out;
}

async function loadModel() {
  try {
    const fbBytes = await fetchWithProgress('mel_filterbank.bin', () => {});
    fb = new Float32Array(fbBytes.buffer, fbBytes.byteOffset, fbBytes.byteLength / 4);
    modelBuf = await fetchWithProgress('beat_this_small.onnx', (g, t) => {
      $('loadBar').style.width = (100 * g / t).toFixed(0) + '%';
      $('loadText').textContent = `Downloading the beat tracker… ${(g / 1e6).toFixed(1)} / ${(t / 1e6).toFixed(1)} MB`;
    }, 10498987);
    $('loadText').textContent = 'Starting the beat tracker…';
    worker = new Worker('nn-worker.js');
    worker.onmessage = onWorker;
    worker.onerror = e => { $('status').textContent = 'Beat tracker failed to start'; log(String(e.message || e)); };
    worker.postMessage({ type: 'load', model: modelBuf.buffer }, [modelBuf.buffer]);
  } catch (e) {
    $('status').textContent = 'Could not load the beat tracker';
    $('loadText').textContent = String(e && e.message || e);
    log(String(e));
  }
}

function onWorker(e) {
  const m = e.data;
  if (m.type === 'loaded') {
    modelReady = true;
    // a slow phone gets a 6 s window instead of 10 s so updates stay well inside 0.5 s
    nnFrames = m.warmMs > 420 ? 300 : 500;
    $('loading').hidden = true;
    $('status').textContent = 'Ready';
    log(`Beat tracker ready: ${m.warmMs.toFixed(0)} ms per 10 s window (${m.threads} thread${m.threads > 1 ? 's' : ''})` +
      (nnFrames < 500 ? ', using a 6 s window.' : '.'));
    refresh();
  } else if (m.type === 'result') {
    const job = jobs.get(m.id); jobs.delete(m.id); busy = false;
    if (job && engine && job.epoch === epoch) engine.applyLogits(job, m.beat, m.down, m.ms);
  } else if (m.type === 'error') {
    busy = false; log('Beat tracker error: ' + m.message);
  }
}
let epoch = 0;

// ---------------- audio ----------------

async function ensureContext() {
  if (!ctx) {
    ctx = new (window.AudioContext || window.webkitAudioContext)({ latencyHint: 'interactive' });
    master = ctx.createGain(); master.connect(ctx.destination);
    clickBus = ctx.createGain(); clickBus.connect(ctx.destination);
    const kit = makeKit(ctx.sampleRate);
    buffers = {};
    for (const [k, v] of Object.entries(kit)) {
      const b = ctx.createBuffer(1, v.length, ctx.sampleRate); b.copyToChannel(v, 0); buffers[k] = b;
    }
    engine = new Engine(fb, ctx.sampleRate);
    window.drumalong.engine = engine;
  }
  try { if (navigator.audioSession) navigator.audioSession.type = 'play-and-record'; } catch {}
  await ctx.resume();
  if (!workletLoaded) { await ctx.audioWorklet.addModule('capture-worklet.js'); workletLoaded = true; }
}

async function openMic() {
  const id = $('mic').value;
  const audio = {
    echoCancellation: $('aec').checked, noiseSuppression: false, autoGainControl: false, channelCount: 1,
  };
  if (id) audio.deviceId = { exact: id };
  stream = await navigator.mediaDevices.getUserMedia({ audio });
  srcNode = ctx.createMediaStreamSource(stream);
  capNode = new AudioWorkletNode(ctx, 'capture', { numberOfInputs: 1, numberOfOutputs: 1, channelCount: 1, channelCountMode: 'explicit' });
  muteNode = ctx.createGain(); muteNode.gain.value = 0;
  srcNode.connect(capNode); capNode.connect(muteNode); muteNode.connect(ctx.destination);
  expectFrame = -1;
  capNode.port.onmessage = e => onMic(e.data.data, e.data.frame);
  listMics();
  const track = stream.getAudioTracks()[0];
  return track ? track.label : '';
}

function onMic(data, frame) {
  const sr = ctx.sampleRate;
  if (expectFrame >= 0 && frame > expectFrame && frame - expectFrame < sr) {
    // a dropout: fill it with silence so the timeline stays continuous
    const gap = new Float32Array(frame - expectFrame);
    engine.pushMic(gap, expectFrame / sr);
    if (micTap) micTap(gap, expectFrame);
  }
  engine.pushMic(data, frame / sr);
  if (micTap) micTap(data, frame);
  expectFrame = frame + data.length;
}

function closeMic() {
  if (stream) stream.getTracks().forEach(t => t.stop());
  for (const n of [srcNode, capNode, muteNode]) { try { n && n.disconnect(); } catch {} }
  stream = srcNode = capNode = muteNode = null;
}

function play(inst, vel, when, bus = master) {
  const src = ctx.createBufferSource(), g = ctx.createGain();
  src.buffer = buffers[inst]; g.gain.value = vel;
  src.connect(g); g.connect(bus); src.start(when);
  if (inst === 'hat' && lastOpen) { lastOpen.gain.setTargetAtTime(0, when, 0.015); lastOpen = null; }
  if (inst === 'openHat') lastOpen = g;
}

function schedule() {
  if (mode !== 'play') return;
  const now = ctx.currentTime, shift = latency - store.get('offset', 0) / 1000;
  const from = Math.max(schedH, now), to = now + 0.15;
  if (to <= from) return;
  for (const e of engine.eventsBetween(from + shift, to + shift)) {
    play(e.inst, e.vel, Math.max(now, e.time - shift));
    if (recorder) recorder.hits.push({ time: e.time + store.get('offset', 0) / 1000, inst: e.inst, vel: e.vel });
  }
  schedH = to;
}

function infer() {
  if (!modelReady || busy || !engine || mode === 'cal') return;
  if (ctx.currentTime - lastInfer < 0.5) return;
  const job = engine.snapshot(nnFrames);
  if (!job) return;
  lastInfer = ctx.currentTime; busy = true;
  const id = ++jobId; job.epoch = epoch; jobs.set(id, job);
  worker.postMessage({ type: 'run', id, spect: job.spect, frames: job.frames }, [job.spect.buffer]);
}

async function start(m) {
  if (mode !== 'idle') return;
  try {
    await ensureContext();
    applySettings();
    epoch++; busy = false;
    engine.reset(true);
    const label = await openMic();
    mode = m; schedH = 0; lastInfer = 0;
    latency = currentLatency();
    if (m === 'record' || $('save').checked) {
      recorder = { mic: [], hits: [], started: new Date(), mode: m, micLabel: label };
      engine.micListener = d => recorder.mic.push(d);
    }
    schedTimer = setInterval(schedule, 25);
    inferTimer = setInterval(infer, 50);
    try { wakeLock = await navigator.wakeLock?.request('screen'); } catch {}
    log(`Started (${m === 'play' ? 'play along' : 'record only'}) · mic: ${label || 'default'} · ${ctx.sampleRate} Hz · ` +
      `latency ${Math.round(latency * 1000)} ms for "${$('profile').value}"`);
  } catch (e) {
    closeMic(); mode = 'idle';
    $('status').textContent = e.name === 'NotAllowedError' ? 'DrumAlong needs the microphone to hear your guitar.' : 'Could not start audio';
    log(String(e));
  }
  refresh();
}

function stop() {
  if (mode === 'idle' || mode === 'cal') return;
  clearInterval(schedTimer); clearInterval(inferTimer);
  closeMic();
  engine.micListener = null;
  try { wakeLock?.release(); } catch {}
  mode = 'idle';
  if (recorder) saveRecording(recorder);
  recorder = null;
  $('status').textContent = 'Stopped';
  refresh();
}

// ---------------- latency ----------------

function estimatedLatency() {
  return (ctx?.outputLatency || 0) + (ctx?.baseLatency || 0) + 0.03;
}
function currentLatency() {
  const v = store.get('lat:' + $('profile').value, null);
  return v === null ? estimatedLatency() : v;
}

async function calibrate() {
  if (mode !== 'idle') return;
  try {
    await ensureContext();
    epoch++;
    engine.reset(true);
    const aecWas = $('aec').checked; $('aec').checked = false; // measure the raw path
    await openMic();
    $('aec').checked = aecWas;
    mode = 'cal'; refresh();
    $('calOut').textContent = '';
    const sr = ctx.sampleRate, chunks = [];
    micTap = (d, f) => chunks.push({ d: d.slice(), f });
    $('status').textContent = 'Listening to the room…';
    await sleep(800);
    const N = 12, SP = 0.8, base = ctx.currentTime + 0.4, sched = [];
    for (let i = 0; i < N; i++) { sched.push(base + i * SP); play('click', 1, base + i * SP, clickBus); }
    for (let i = 0; i < N; i++) { await sleep(SP * 1000); $('status').textContent = `Click ${i + 1} / ${N} — stay quiet`; }
    await sleep(900);
    micTap = null; closeMic(); mode = 'idle';
    const res = analyseClicks(chunks, sched, sr);
    const prof = $('profile').value;
    $('status').textContent = res.latency !== null ? 'Latency measured' : 'Not enough clicks heard';
    $('calOut').innerHTML = '';
    const p = document.createElement('div');
    p.textContent = res.message + '\nOutput: ' + prof +
      '\nPer click (ms): ' + res.delays.map((d, i) => `${i + 1}:${d === null ? '–' : Math.round(d * 1000)}`).join('  ');
    if (res.latency === null) p.className = 'warn';
    $('calOut').append(p);
    if (res.latency !== null) { store.set('lat:' + prof, res.latency); latency = res.latency; }
    const link = wavLink(`latency_${stamp()}.wav`, sr, [res.recording]);
    link.textContent = 'Download the test recording';
    $('calOut').append(link);
    log(res.message + ` (${prof})`);
  } catch (e) {
    micTap = null; closeMic(); mode = 'idle';
    $('status').textContent = 'Latency test failed'; log(String(e));
  }
  refresh();
}

function analyseClicks(chunks, sched, sr) {
  if (!chunks.length) return { latency: null, delays: [], message: 'No microphone audio arrived.', recording: new Float32Array(0) };
  const f0 = chunks[0].f, end = chunks[chunks.length - 1].f + chunks[chunks.length - 1].d.length;
  const x = new Float32Array(end - f0);
  for (const c of chunks) x.set(c.d, c.f - f0);
  const idx = t => Math.round(t * sr) - f0;
  const pre = Array.from(x.subarray(0, Math.max(1, idx(sched[0] - 0.05)))).map(Math.abs).sort((a, b) => a - b);
  const noise = pre.length ? pre[Math.min(pre.length - 1, Math.floor(pre.length * 0.98))] : 0;
  const delays = [];
  for (const s of sched) {
    const a = Math.max(0, idx(s - 0.02)), b = Math.min(x.length, idx(s + 0.75));
    let peak = 0; for (let i = a; i < b; i++) peak = Math.max(peak, Math.abs(x[i]));
    if (b - a < 10 || peak < noise * 4 || peak < 0.003) { delays.push(null); continue; }
    const thr = Math.max(noise * 4, peak * 0.3);
    let hit = -1; for (let i = a; i < b; i++) if (Math.abs(x[i]) >= thr) { hit = i; break; }
    delays.push(hit < 0 ? null : (hit + f0) / sr - s);
  }
  const found = delays.filter(d => d !== null).sort((a, b) => a - b);
  if (found.length < sched.length / 2) {
    return { latency: null, delays, recording: x,
      message: `Heard only ${found.length}/${sched.length} clicks. Turn the volume up, or move the speaker or earbud closer to the phone's mic.` };
  }
  const med = found[found.length >> 1], q = Math.floor(found.length / 4);
  const spread = found[found.length - 1 - q] - found[q];
  return { latency: med, delays, recording: x,
    message: `Heard ${found.length}/${sched.length} clicks. Round-trip latency ${Math.round(med * 1000)} ms (spread ${Math.round(spread * 1000)} ms).` };
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

// ---------------- recordings ----------------

function stamp(d = new Date()) {
  const p = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}_${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
}

function wav(sr, channels) {
  const n = Math.max(...channels.map(c => c.length)), ch = channels.length;
  const buf = new ArrayBuffer(44 + n * ch * 2), v = new DataView(buf);
  const s = (o, t) => [...t].forEach((c, i) => v.setUint8(o + i, c.charCodeAt(0)));
  s(0, 'RIFF'); v.setUint32(4, 36 + n * ch * 2, true); s(8, 'WAVEfmt '); v.setUint32(16, 16, true);
  v.setUint16(20, 1, true); v.setUint16(22, ch, true); v.setUint32(24, sr, true); v.setUint32(28, sr * ch * 2, true);
  v.setUint16(32, ch * 2, true); v.setUint16(34, 16, true); s(36, 'data'); v.setUint32(40, n * ch * 2, true);
  let o = 44;
  for (let i = 0; i < n; i++) for (const c of channels) {
    const x = Math.max(-1, Math.min(1, c[i] || 0)); v.setInt16(o, x * 32767, true); o += 2;
  }
  return new Blob([buf], { type: 'audio/wav' });
}

function wavLink(name, sr, channels) {
  const blob = wav(sr, channels), a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = name; a.textContent = name;
  a.addEventListener('click', ev => {
    // iPhone: offer the share sheet (save to Files, AirDrop, send) when it can take files
    const file = new File([blob], name, { type: 'audio/wav' });
    if (navigator.canShare && navigator.canShare({ files: [file] })) {
      ev.preventDefault();
      navigator.share({ files: [file], title: name }).catch(() => {});
    }
  });
  return a;
}

function saveRecording(r) {
  const n = r.mic.reduce((a, c) => a + c.length, 0);
  if (n < 22050) { log('Recording too short, nothing kept.'); return; }
  const mic = new Float32Array(n); let o = 0;
  for (const c of r.mic) { mic.set(c, o); o += c.length; }
  const name = `session_${stamp(r.started)}`;
  const div = document.createElement('div');
  const title = document.createElement('div');
  title.style.border = '0'; title.style.padding = '0';
  title.textContent = `${r.mode === 'play' ? 'Play along' : 'Record only'} · ${(n / 22050).toFixed(0)} s · ${r.started.toLocaleTimeString()}`;
  div.append(title, wavLink(name + '_mic.wav', 22050, [mic]));
  if (r.hits.length) {
    const kit = makeKit(22050), drums = new Float32Array(n);
    let csv = `# latency=${Math.round(latency * 1000)}ms offset=${store.get('offset', 0)}ms output=${$('profile').value} mic=${r.micLabel}\nsample_22k,inst,velocity\n`;
    for (const h of r.hits) {
      const at = Math.round(engine.micIndex22k(h.time)), s = kit[h.inst];
      csv += `${at},${h.inst},${h.vel.toFixed(2)}\n`;
      for (let k = 0; k < s.length; k++) if (at + k >= 0 && at + k < n) drums[at + k] += s[k] * h.vel * 0.6;
    }
    div.append(wavLink(name + '_mix.wav', 22050, [mic, drums]));
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob([csv], { type: 'text/csv' })); a.download = name + '_hits.csv'; a.textContent = name + '_hits.csv';
    div.append(a);
  }
  const recs = $('recs');
  if (recs.querySelector('p')) recs.innerHTML = '';
  recs.prepend(div);
  log('Recording kept: ' + name + ' (see Recordings).');
}

// ---------------- settings & UI ----------------

function applySettings() {
  const meter = store.get('meter', 0), feel = store.get('feel', 'normal');
  if (engine) {
    engine.listenSeconds = store.get('listen', 15);
    engine.meterOverride = meter; engine.feel = feel; engine.halfBeatShift = store.get('shift', false);
  }
  if (master) master.gain.value = store.get('volume', 80) / 100;
  $('offset').textContent = `${store.get('offset', 0) > 0 ? '+' : ''}${store.get('offset', 0)} ms`;
  $('meterBtn').textContent = 'Meter: ' + (meter === 3 ? '3/4' : meter === 4 ? '4/4' : 'auto');
  $('feelBtn').textContent = 'Feel: ' + ({ half: 'half-time', normal: 'normal', double: 'double-time' })[feel];
  $('shiftBtn').textContent = 'Shift ½ beat: ' + (store.get('shift', false) ? 'on' : 'off');
  $('listenBtn').textContent = `Listen first: ${store.get('listen', 15)} s`;
  const lat = store.get('lat:' + $('profile').value, null);
  $('latInfo').textContent = lat === null
    ? `Not measured for this output yet (using an estimate${ctx ? ` of ${Math.round(estimatedLatency() * 1000)} ms` : ''}).`
    : `Measured round-trip latency: ${Math.round(lat * 1000)} ms`;
  if (mode === 'play') latency = currentLatency();
}

function refresh() {
  const idle = mode === 'idle';
  $('play').disabled = !modelReady || !(idle || mode === 'play');
  $('play').textContent = mode === 'play' ? 'Stop' : 'Play along';
  $('play').classList.toggle('stop', mode === 'play');
  $('recOnly').disabled = !modelReady || !(idle || mode === 'record');
  $('recOnly').textContent = mode === 'record' ? 'Stop recording' : 'Record only (no drums)';
  $('cal').disabled = !fb || !idle;
  $('startNow').disabled = mode !== 'play';
  $('reset').disabled = !(mode === 'play' || mode === 'record');
  $('mic').disabled = !idle; $('aec').disabled = !idle;
}

function drawLights(meter, pos, phase) {
  const L = $('lights');
  if (L.children.length !== meter) {
    L.innerHTML = Array.from({ length: meter }, (_, i) => `<div class="light${i ? '' : ' one'}"></div>`).join('');
  }
  [...L.children].forEach((el, i) => {
    el.classList.toggle('on', i === pos);
    el.style.opacity = i === pos ? String(1 - 0.6 * phase) : '';
  });
}

function frame() {
  if (engine && ctx && (mode === 'play' || mode === 'record')) {
    const s = engine.status();
    $('status').textContent = mode === 'record' ? 'Recording (no drums)'
      : s.playing ? `Playing · ${s.stage || 'joining'} · bar ${s.bar + 1}`
      : `Listening ${s.listened.toFixed(1)} / ${s.required} s`;
    $('info').textContent = `${s.bpm ? s.bpm.toFixed(1) : '–'} BPM · ${s.meter}/4${s.meterIsAuto ? ' (auto)' : ''} · ` +
      `${s.swing ? 'swing' : 'straight'} · lock ${s.confidence} · NN ${Math.round(s.inferenceMs)} ms`;
    const db = 20 * Math.log10(Math.max(s.level, 1e-5));
    $('meter').firstElementChild.style.width = Math.max(0, Math.min(100, (db + 60) / 60 * 100)) + '%';
    const bp = engine.beatPhase(engine.now());
    drawLights(s.meter, bp ? bp.pos : -1, bp ? bp.phase : 0);
  } else if (mode === 'idle') {
    drawLights(engine ? engine.meter() : 4, -1, 0);
    $('meter').firstElementChild.style.width = '0';
  }
  requestAnimationFrame(frame);
}

async function listMics() {
  try {
    const devs = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === 'audioinput');
    const sel = $('mic'), keep = store.get('mic', '');
    sel.innerHTML = '<option value="">Default microphone</option>' +
      devs.filter(d => d.deviceId && d.deviceId !== 'default').map(d => `<option></option>`).join('');
    devs.filter(d => d.deviceId && d.deviceId !== 'default').forEach((d, i) => {
      const o = sel.options[i + 1]; o.value = d.deviceId; o.textContent = d.label || `Microphone ${i + 1}`;
    });
    sel.value = [...sel.options].some(o => o.value === keep) ? keep : '';
  } catch {}
}

function bind() {
  $('play').onclick = () => (mode === 'play' ? stop() : start('play'));
  $('recOnly').onclick = () => (mode === 'record' ? stop() : start('record'));
  $('cal').onclick = calibrate;
  $('startNow').onclick = () => { if (engine) engine.forceStart = true; };
  $('reset').onclick = () => { if (engine) { engine.reset(false); applySettings(); } };
  $('minus').onclick = () => { store.set('offset', Math.max(-300, store.get('offset', 0) - 10)); applySettings(); };
  $('plus').onclick = () => { store.set('offset', Math.min(300, store.get('offset', 0) + 10)); applySettings(); };
  $('meterBtn').onclick = () => { store.set('meter', ({ 0: 4, 4: 3, 3: 0 })[store.get('meter', 0)]); applySettings(); };
  $('feelBtn').onclick = () => { store.set('feel', ({ normal: 'half', half: 'double', double: 'normal' })[store.get('feel', 'normal')]); applySettings(); };
  $('shiftBtn').onclick = () => { store.set('shift', !store.get('shift', false)); applySettings(); };
  $('listenBtn').onclick = () => { store.set('listen', ({ 15: 20, 20: 5, 5: 10, 10: 15 })[store.get('listen', 15)] || 15); applySettings(); };
  $('volume').value = store.get('volume', 80);
  $('volume').oninput = e => { store.set('volume', +e.target.value); applySettings(); };
  $('save').checked = store.get('save', true);
  $('save').onchange = e => store.set('save', e.target.checked);
  $('profile').value = store.get('profile', 'Phone speaker');
  $('profile').onchange = e => { store.set('profile', e.target.value); applySettings(); };
  $('aec').checked = store.get('aec', false);
  $('aec').onchange = e => store.set('aec', e.target.checked);
  $('mic').onchange = e => store.set('mic', e.target.value);
  document.addEventListener('visibilitychange', () => { if (document.hidden && (mode === 'play' || mode === 'record')) stop(); });
}

if (!window.isSecureContext || !navigator.mediaDevices) {
  $('status').textContent = 'Open this page over https to use the microphone.';
}
if (/Android/i.test(navigator.userAgent)) $('androidNote').hidden = false;
bind();
applySettings();
refresh();
listMics();
requestAnimationFrame(frame);
loadModel();
