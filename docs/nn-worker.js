// Runs the beat_this small model (ONNX Runtime Web, WebAssembly) off the main thread.
const ORT = 'https://cdn.jsdelivr.net/npm/onnxruntime-web@1.20.1/dist/';
importScripts(ORT + 'ort.wasm.min.js');
ort.env.wasm.wasmPaths = ORT;
ort.env.wasm.numThreads = self.crossOriginIsolated ? Math.min(4, navigator.hardwareConcurrency || 2) : 1;

let session = null;

onmessage = async (e) => {
  const m = e.data;
  try {
    if (m.type === 'load') {
      session = await ort.InferenceSession.create(m.model, { executionProviders: ['wasm'], graphOptimizationLevel: 'all' });
      // warm-up run on a full 10 s window, timed
      const t = performance.now();
      await session.run({ spect: new ort.Tensor('float32', new Float32Array(500 * 128), [1, 500, 128]) });
      postMessage({ type: 'loaded', warmMs: performance.now() - t, threads: ort.env.wasm.numThreads });
    } else if (m.type === 'run') {
      const t = performance.now();
      const out = await session.run({ spect: new ort.Tensor('float32', m.spect, [1, m.frames, 128]) });
      const beat = Float32Array.from(out.beat.data), down = Float32Array.from(out.downbeat.data);
      postMessage({ type: 'result', id: m.id, beat, down, ms: performance.now() - t }, [beat.buffer, down.buffer]);
    }
  } catch (err) {
    postMessage({ type: 'error', id: m.id, message: String(err && err.message || err) });
  }
};
