import fs from "node:fs";
const tok = fs.readFileSync("_bridge.tok", "utf8").trim();
const text = [
  "Готово. Что сделал:",
  "1. Починил `AudioTrackPlayer`: отставание считается как `playUntil.get() - playedFrames(t)`.",
  "2. `SpeechFilter` больше не режет фразы с числами: `rtf 0.36`, `188 790 211 байт`, `44 100 герц`.",
  "3. Добавил тесты в `RuNumbersTest`, прогон на 1090 тестов.",
  "",
  "```kotlin",
  "val backlog = playUntil.get() - playedFrames(t)",
  "```",
  "",
  "| статус | значение |",
  "| --- | --- |",
  "| ok | 1 |",
  "",
  "Проверил на телефоне: 1090 тестов, одно падение было моё, поправил. Дальше STT.",
].join("\n");
const r = await fetch("http://127.0.0.1:4202/v1/ui/tts/test", {
  method: "POST",
  headers: { Authorization: `Bearer ${tok}`, "Content-Type": "application/json" },
  body: JSON.stringify({ text }),
});
const j = await r.json();
if (!j.ok) { console.log("ERR " + JSON.stringify(j)); process.exit(1); }
fs.writeFileSync("_accept_synth.txt", j.synth_text, "utf8");
fs.writeFileSync("_accept_orig.txt", text, "utf8");
console.log("sec=" + j.duration_sec.toFixed(1), "samples=" + j.samples);
console.log("SYNTH: " + j.synth_text);
