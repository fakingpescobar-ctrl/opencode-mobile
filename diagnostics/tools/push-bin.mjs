// Push binary files to main via GitHub API (base64 blobs), one commit.
// usage: bun _push-bin.mjs "<msg>" <local> <repo/path> [...]
import fs from "node:fs";
const [msg, ...pairs] = process.argv.slice(2);
if (!msg || pairs.length < 2 || pairs.length % 2) {
  console.error("usage: _push-bin.mjs <msg> <local> <repo/path> [...]");
  process.exit(2);
}
const token = fs.readFileSync("/data/user/0/org.opencode.mobile.debug/files/.ghtoken", "utf8").trim();
const api = "https://api.github.com/repos/fakingpescobar-ctrl/opencode-mobile";
const gh = async (path, init = {}) => {
  const r = await fetch(api + path, {
    ...init,
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      ...(init.headers || {}),
    },
  });
  const t = await r.text();
  if (!r.ok) throw new Error(`${path} -> ${r.status} ${t.slice(0, 300)}`);
  return t ? JSON.parse(t) : {};
};
const ref = await gh("/git/ref/heads/main");
const base = ref.object.sha;
const commit = await gh(`/git/commits/${base}`);
const tree = [];
for (let i = 0; i < pairs.length; i += 2) {
  const [local, repoPath] = [pairs[i], pairs[i + 1]];
  const blob = await gh("/git/blobs", {
    method: "POST",
    body: JSON.stringify({ encoding: "base64", content: fs.readFileSync(local).toString("base64") }),
  });
  console.log(`blob ${repoPath} ${blob.sha}`);
  tree.push({ path: repoPath, mode: "100644", type: "blob", sha: blob.sha });
}
const newTree = await gh("/git/trees", {
  method: "POST",
  body: JSON.stringify({ base_tree: commit.tree.sha, tree }),
});
const newCommit = await gh("/git/commits", {
  method: "POST",
  body: JSON.stringify({ message: msg, tree: newTree.sha, parents: [base] }),
});
console.log(`commit=${newCommit.sha}`);
await gh("/git/refs/heads/main", { method: "PATCH", body: JSON.stringify({ sha: newCommit.sha, force: false }) });
console.log("pushed");
