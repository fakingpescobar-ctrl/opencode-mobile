// Convert PCM16 WAV (any rate/channels) to 16 kHz mono PCM16 WAV for the app's STT bench.
import fs from "node:fs";

const [inp, out] = process.argv.slice(2);
if (!inp || !out) {
  console.error("usage: _wav16k.mjs <in.wav> <out.wav>");
  process.exit(2);
}

const b = fs.readFileSync(inp);
if (b.toString("ascii", 0, 4) !== "RIFF" || b.toString("ascii", 8, 12) !== "WAVE") {
  console.error("not a RIFF/WAVE file");
  process.exit(1);
}

let off = 12;
let fmt = null;
let data = null;
while (off + 8 <= b.length) {
  const id = b.toString("ascii", off, off + 4);
  const size = b.readUInt32LE(off + 4);
  const body = off + 8;
  if (id === "fmt ") {
    fmt = {
      format: b.readUInt16LE(body),
      channels: b.readUInt16LE(body + 2),
      rate: b.readUInt32LE(body + 4),
      bits: b.readUInt16LE(body + 14),
    };
  } else if (id === "data") {
    data = { at: body, len: Math.min(size, b.length - body) };
  }
  off = body + size + (size % 2);
}
if (!fmt || !data) {
  console.error("missing fmt/data chunk");
  process.exit(1);
}
if (fmt.format !== 1 || fmt.bits !== 16) {
  console.error(`unsupported fmt=${fmt.format} bits=${fmt.bits}`);
  process.exit(1);
}

const frames = Math.floor(data.len / (2 * fmt.channels));
const mono = new Float32Array(frames);
for (let i = 0; i < frames; i++) {
  let sum = 0;
  for (let c = 0; c < fmt.channels; c++) {
    sum += b.readInt16LE(data.at + (i * fmt.channels + c) * 2) / 32768;
  }
  mono[i] = sum / fmt.channels;
}

const targetRate = 16000;
const ratio = targetRate / fmt.rate;
if (fmt.rate > targetRate) {
  console.warn(
    "warning: линейная интерполяция без ФНЧ — верхние частоты выше 8 кГц завернутся. " +
      "Годится для ужатия перед коммитом, не для эталонной приёмки (её ресемплит run-stt.sh через soxr).",
  );
}
const outLen = Math.max(1, Math.floor(frames * ratio));
const pcm = Buffer.alloc(outLen * 2);
for (let i = 0; i < outLen; i++) {
  const pos = i / ratio;
  const i0 = Math.floor(pos);
  const frac = pos - i0;
  const a = mono[Math.min(i0, frames - 1)];
  const bb = mono[Math.min(i0 + 1, frames - 1)];
  const v = Math.max(-1, Math.min(1, a * (1 - frac) + bb * frac));
  pcm.writeInt16LE(Math.round(v * 32767), i * 2);
}

const header = Buffer.alloc(44);
header.write("RIFF", 0, "ascii");
header.writeUInt32LE(36 + pcm.length, 4);
header.write("WAVE", 8, "ascii");
header.write("fmt ", 12, "ascii");
header.writeUInt32LE(16, 16);
header.writeUInt16LE(1, 20);
header.writeUInt16LE(1, 22);
header.writeUInt32LE(targetRate, 24);
header.writeUInt32LE(targetRate * 2, 28);
header.writeUInt16LE(2, 32);
header.writeUInt16LE(16, 34);
header.write("data", 36, "ascii");
header.writeUInt32LE(pcm.length, 40);

fs.writeFileSync(out, Buffer.concat([header, pcm]));
console.log(JSON.stringify({ in: inp, out, inRate: fmt.rate, inChannels: fmt.channels, frames, outLen, seconds: outLen / targetRate }));
