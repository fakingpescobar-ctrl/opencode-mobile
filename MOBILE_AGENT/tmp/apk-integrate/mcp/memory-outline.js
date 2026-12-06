// Детерминированный outline памяти (L0/L1/L2) — идея из OpenViking, но без VLM/эмбеддингов.
// L0: 1 строка на источник (что это и о чём) — для быстрого скана.
// L1: структура источника (заголовки/якоря/связанные сущности) — перед чтением.
// L2: полный контент — это уже memory_recall_doc/memory_pack (не дублируем).
// Вывод стабилен при том же индексе: только SQL + сортировка, без сети/LLM.

import { buildMemoryMap } from "./memory-map.js";
import { indexSha } from "./memory-core.js";

function nowTs() { return Date.now(); }

function norm(s) { return String(s || "").trim(); }

function pickSources(mapSources, opts) {
  const pathQ = norm(opts.path).toLowerCase();
  const projectQ = norm(opts.project).toLowerCase();
  const entityQ = norm(opts.entity).toLowerCase();
  let out = mapSources.slice();
  if (pathQ) out = out.filter((s) => s.path.toLowerCase().includes(pathQ) || pathQ.includes(s.path.toLowerCase()));
  if (projectQ) out = out.filter((s) => s.path.toLowerCase().includes(projectQ) || (s.keys || []).some((k) => k.includes(projectQ)));
  if (entityQ) out = out.filter((s) => s.path.toLowerCase().includes(entityQ) || (s.keys || []).some((k) => String(k).toLowerCase().includes(entityQ)));
  return out;
}

function sourceHeadings(DB, sourcePath, limit) {
  try {
    // ord хранит порядок обхода; берём уникальные заголовки в порядке появления.
    const rows = DB.prepare(
      "SELECT heading, MIN(ord) ord FROM doc_chunks WHERE source=? GROUP BY heading ORDER BY ord ASC LIMIT ?"
    ).all(sourcePath, limit);
    return rows.map((r) => norm(r.heading)).filter(Boolean);
  } catch { return []; }
}

function sourceAnchors(DB, sourcePath, limit) {
  try {
    const rows = DB.prepare(
      "SELECT anchors FROM doc_chunks WHERE source=? ORDER BY ord ASC LIMIT 40"
    ).all(sourcePath);
    const seen = new Set(); const out = [];
    for (const r of rows) {
      for (const t of norm(r.anchors).split(/\s+/)) {
        if (!t || t.length < 3 || seen.has(t)) continue;
        seen.add(t); out.push(t);
        if (out.length >= limit) return out;
      }
    }
    return out;
  } catch { return []; }
}

function relatedEntities(DB, sourcePath, limit) {
  try {
    // сущности, упомянутые в чанках этого источника (рёбра mentions_entity: chunk -> ent:*)
    const rows = DB.prepare(
      `SELECT DISTINCT e.id, e.kind, e.name
       FROM graph g
       JOIN entity e ON e.id = g.target
       WHERE g.source IN (SELECT id FROM doc_chunks WHERE source=?)
         AND g.target LIKE 'ent:%'
       ORDER BY e.kind, e.name LIMIT ?`
    ).all(sourcePath, limit);
    return rows.map((r) => ({ id: r.id, kind: r.kind, name: r.name }));
  } catch { return []; }
}

function relatedMemoryCount(DB, sourcePath) {
  try {
    const row = DB.prepare(
      `SELECT COUNT(*) n FROM graph WHERE target=? AND source IN (SELECT id FROM memories WHERE superseded_by='')`
    ).get(sourcePath);
    return Number((row && row.n) || 0);
  } catch { return 0; }
}

function clip(text, maxChars) {
  const s = norm(text);
  if (s.length <= maxChars) return s;
  return s.slice(0, Math.max(0, maxChars - 1)).trimEnd() + "…";
}

export function memoryOutline(DB, opts = {}) {
  const rawDepth = norm(opts.depth || "L1").toUpperCase();
  const depth = rawDepth === "L0" ? "L0" : "L1"; // L2 = full content via memory_recall_doc/memory_pack
  const limit = Math.max(1, Math.min(100, Number(opts.limit) || 20));
  const headingLimit = Math.max(3, Math.min(30, Number(opts.headings) || 10));
  const keyLimit = Math.max(3, Math.min(20, Number(opts.keys) || 8));
  const budget = Math.max(200, Math.min(8000, Number(opts.budgetTokens) || 2000));
  const map = buildMemoryMap(DB, { keys: keyLimit, minCount: opts.minCount, top: opts.top });
  // index_sha — подпись самого индекса (sha доков из doc_sources), та же, что
  // отдаёт memory_index_stats. sha карты (memory_map) — другая величина: FNV по
  // ключам источников. Раньше outline возвращал sha карты под именем index_sha,
  // и на одном экране (и в ответе агенту) рядом стояли два разных «index_sha».
  const sha = indexSha(DB);
  const matched = pickSources(map.sources, opts).slice(0, limit);
  const note = rawDepth === "L2" ? "L2 запрошен: используй memory_recall_doc/memory_pack для полного контента; здесь показан L1-обзор." : null;

  const items = matched.map((s) => {
    const base = {
      uri: `mem://resource/${s.path}`,
      path: s.path,
      kind: s.kind,
      chunks: Number(s.chunks || 0),
      keys: (s.keys || []).slice(0, keyLimit),
    };
    base.l0 = `[${s.kind}] ${s.path} (${s.chunks} chunks) | ${base.keys.slice(0, 5).join(" ")}`;
    if (depth === "L0") return base;
    const headings = sourceHeadings(DB, s.path, headingLimit);
    const anchors = sourceAnchors(DB, s.path, keyLimit);
    const entities = relatedEntities(DB, s.path, 8);
    const memory_links = relatedMemoryCount(DB, s.path);
    return { ...base, headings, anchors, entities, memory_links,
      l1: `${base.l0}\n  headings: ${headings.slice(0, 6).join(" · ") || "-"}\n  entities: ${entities.map((e)=>e.name).slice(0,6).join(", ") || "-"}` };
  });

  // deterministic text pack within budget
  const lines = [
    `OUTLINE ${depth}: ${items.length}/${map.totalSources} sources, ${map.totalChunks} chunks, index_sha=${sha}, map_sha=${map.sha}`,
  ];
  if (norm(opts.project)) lines.push(`project: ${norm(opts.project)}`);
  if (norm(opts.entity)) lines.push(`entity: ${norm(opts.entity)}`);
  if (norm(opts.path)) lines.push(`path: ${norm(opts.path)}`);
  let used = lines.join("\n").length;
  for (const it of items) {
    const block = depth === "L0" ? `- ${it.l0}` : `- ${it.l1}`;
    if (used + block.length + 2 > budget * 4) { lines.push("- … (budget reached)"); break; }
    lines.push(block);
    used += block.length + 2;
  }
  return {
    ok: true,
    depth,
    note,
    scope: { project: norm(opts.project) || null, entity: norm(opts.entity) || null, path: norm(opts.path) || null },
    totalSources: map.totalSources,
    totalChunks: map.totalChunks,
    matched: items.length,
    index_sha: sha,
    map_sha: map.sha,
    items,
    text: lines.join("\n"),
    ts: nowTs(),
  };
}
