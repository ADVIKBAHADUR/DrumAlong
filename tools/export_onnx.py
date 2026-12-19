"""Export the beat_this "small0" checkpoint to ONNX and write reference data.

Usage: python export_onnx.py <out_dir>
Writes:
  beat_this_small.onnx          model: spect (1, T, 128) -> beat (1, T), downbeat (1, T) logits
  mel_filterbank.bin            float32 (513 x 128) slaney mel filterbank used by the app
  ref_audio.f32 / ref_mel.f32   reference waveform (22050 Hz) and its log-mel spectrogram (T x 128)
  ref_beat.f32 / ref_down.f32   reference model logits for ref_mel
"""
import sys, os
import numpy as np
import torch
import torchaudio
from beat_this.inference import load_model
from beat_this.preprocessing import LogMelSpect

out = sys.argv[1]
os.makedirs(out, exist_ok=True)

model = load_model("small0", "cpu").eval()


class Wrapper(torch.nn.Module):
    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, spect):
        y = self.m(spect)
        return y["beat"], y["downbeat"]


w = Wrapper(model).eval()
dummy = torch.randn(1, 500, 128)
path = os.path.join(out, "beat_this_small.onnx")
torch.onnx.export(
    w, (dummy,), path,
    input_names=["spect"], output_names=["beat", "downbeat"],
    dynamic_axes={"spect": {1: "T"}, "beat": {1: "T"}, "downbeat": {1: "T"}},
    opset_version=17, dynamo=False,
)
print("exported", path, os.path.getsize(path) // 1024, "KiB")

# Mel filterbank exactly as torchaudio builds it for LogMelSpect
lms = LogMelSpect()
fb = lms.spect_class.mel_scale.fb.numpy().astype(np.float32)  # (n_freqs=513, n_mels=128)
print("filterbank", fb.shape)
fb.tofile(os.path.join(out, "mel_filterbank.bin"))

# Reference: synthetic strumming, 85 BPM, 16th notes with accents
sr = 22050
rng = np.random.default_rng(0)
dur = 12.0
x = np.zeros(int(sr * dur), np.float32)
period = 60 / 85
t = 0.3
k = 0
while t < dur - 0.5:
    amp = [1.0, 0.35, 0.6, 0.35][k % 4]
    n = int(t * sr)
    L = int(0.25 * sr)
    tt = np.arange(L) / sr
    note = sum(np.sin(2 * np.pi * f * tt) / (i + 1) for i, f in enumerate([110, 165, 220, 277, 330, 440]))
    note += 0.3 * rng.standard_normal(L)
    note *= np.exp(-tt * 18) * amp
    x[n:n + L] += note[: len(x) - n].astype(np.float32)
    t += period / 4
    k += 1
x /= np.abs(x).max() * 1.2
x.astype(np.float32).tofile(os.path.join(out, "ref_audio.f32"))
with torch.no_grad():
    mel = lms(torch.tensor(x))
    mel.numpy().astype(np.float32).tofile(os.path.join(out, "ref_mel.f32"))
    b, d = w(mel.unsqueeze(0))
    b[0].numpy().astype(np.float32).tofile(os.path.join(out, "ref_beat.f32"))
    d[0].numpy().astype(np.float32).tofile(os.path.join(out, "ref_down.f32"))
print("ref mel", tuple(mel.shape))

import onnxruntime as ort
sess = ort.InferenceSession(path)
ob, od = sess.run(None, {"spect": mel.unsqueeze(0).numpy()})
print("max |onnx - torch| beat:", float(np.abs(ob[0] - b[0].numpy()).max()),
      "downbeat:", float(np.abs(od[0] - d[0].numpy()).max()))
bt = np.nonzero((ob[0] > 0))[0]
print("frames above 0 (first 20):", bt[:20])
