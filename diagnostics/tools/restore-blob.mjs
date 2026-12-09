// Достаёт блоб из истории GitHub по sha и пишет файл (для восстановления удалённого).
import fs from "node:fs";
const [sha, out] = process.argv.slice(2);
const token = fs.readFileSync("/data/user/0/org.opencode.mobile.debug/files/.ghtoken", "utf8").trim();
const r = await fetch(`https://api.github.com/repos/fakingpescobar-ctrl/opencode-mobile/git/blobs/${sha}`, {
  headers: { Authorization: `Bearer ${token}`, Accept: "application/vnd.github+json" },
});
if (!r.ok) { console.error(r.status, (await r.text()).slice(0, 200)); process.exit(1); }
const j = await r.json();
const buf = Buffer.from(j.content, j.encoding === "base64" ? "base64" : "utf8");
fs.writeFileSync(out, buf);
console.log(`${out}: ${buf.length} байт (${j.encoding})`);
