// Удаляет файлы из main по одному через Contents API (нужен sha каждого).
import fs from "node:fs";
const token = fs.readFileSync("/data/user/0/org.opencode.mobile.debug/files/.ghtoken", "utf8").trim();
const api = "https://api.github.com/repos/fakingpescobar-ctrl/opencode-mobile";
const msg = process.argv[2];
const paths = process.argv.slice(3);
if (!msg || !paths.length) { console.error("usage: _del-repo-files.mjs <msg> <path> [...]"); process.exit(2); }
for (const path of paths) {
  const head = await fetch(`${api}/contents/${path}`, {
    headers: { Authorization: `Bearer ${token}`, Accept: "application/vnd.github+json" },
  });
  if (head.status === 404) { console.log(`skip ${path} (нет в репозитории)`); continue; }
  const meta = await head.json();
  const res = await fetch(`${api}/contents/${path}`, {
    method: "DELETE",
    headers: { Authorization: `Bearer ${token}`, Accept: "application/vnd.github+json", "Content-Type": "application/json" },
    body: JSON.stringify({ message: msg, sha: meta.sha }),
  });
  const out = await res.json();
  console.log(`${path}: ${res.status} ${out.commit?.sha ?? out.message}`);
}
