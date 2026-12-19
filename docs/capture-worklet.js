// Collects mic audio in 1024-sample chunks, stamped with the audio-context frame of their first
// sample, so mic time and drum playback time share one clock.
class Capture extends AudioWorkletProcessor {
  constructor() {
    super();
    this.buf = new Float32Array(1024);
    this.n = 0;
    this.start = 0;
  }
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (ch) {
      if (this.n === 0) this.start = currentFrame;
      else if (this.start + this.n !== currentFrame) { // gap: flush what we have and restart
        this.flush();
        this.start = currentFrame;
      }
      this.buf.set(ch, this.n);
      this.n += ch.length;
      if (this.n + 128 > this.buf.length) this.flush();
    }
    return true;
  }
  flush() {
    if (this.n === 0) return;
    const data = this.buf.slice(0, this.n);
    this.port.postMessage({ frame: this.start, data }, [data.buffer]);
    this.n = 0;
  }
}
registerProcessor('capture', Capture);
