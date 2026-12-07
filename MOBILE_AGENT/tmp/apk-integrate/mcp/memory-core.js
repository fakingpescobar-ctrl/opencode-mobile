// Ядро памяти мобайл-агента: гибридный поиск + упаковка контекста + аудит.
// Встраивается в memory.js (один MCP-процесс, маршрут /mcp).
// Зависимости только локальные: bun:sqlite, ./memory-index.mjs, ./memory-lemma.js,
// ./provenance.js (уже лежит в assets/mcp).

import { analyze } from "./memory-lemma.js";
import {
  ANCHOR_FTS_V4, AUTHORITY, DOC_SCHEMA, rawIdentifiers, sha256,
  extractEntities, linkEntities,
} from "./memory-index.mjs";

export const CORE_SCHEMA = DOC_SCHEMA + `
CREATE TABLE IF NOT EXISTS memory_audit (
  id TEXT PRIMARY KEY, op TEXT NOT NULL, target_id TEXT NOT NULL,
  sha_before TEXT NOT NULL DEFAULT '', sha_after TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT '', at INTEGER NOT NULL, approved_by TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS memory_snapshot (
  audit_id TEXT PRIMARY KEY, payload TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS bench_result (
  id INTEGER PRIMARY KEY AUTOINCREMENT, suite TEXT NOT NULL,
  recall5 REAL NOT NULL, mrr REAL NOT NULL, ndcg REAL NOT NULL,
  index_sha TEXT NOT NULL, at INTEGER NOT NULL
);
-- v4: полезность чанка (non-parametric utility, analogue MemRL/MEMOIR).
-- Q обновляется из внешнего reward, веса модели не трогаются.
CREATE TABLE IF NOT EXISTS memory_utility (
  chunk_id TEXT PRIMARY KEY, q REAL NOT NULL DEFAULT 0.5,
  uses INTEGER NOT NULL DEFAULT 0, successes INTEGER NOT NULL DEFAULT 0,
  failures INTEGER NOT NULL DEFAULT 0, last_used INTEGER NOT NULL DEFAULT 0
);
-- v4: credit/blame. Что именно попало в контекст и помогло ли исходу.
CREATE TABLE IF NOT EXISTS memory_outcome (
  id TEXT PRIMARY KEY, query_sha TEXT NOT NULL, chunk_ids TEXT NOT NULL,
  outcome TEXT NOT NULL, reward REAL NOT NULL DEFAULT 0,
  at INTEGER NOT NULL, note TEXT NOT NULL DEFAULT ''
);
-- v5: receipt выданного пак. learnOutcome сверяет chunk_ids с реально выданными:
-- галлюцинированная моделью цитата не должна поднимать вес чужого чанка.
CREATE TABLE IF NOT EXISTS memory_pack_receipt (
  pack_id TEXT PRIMARY KEY, query_sha TEXT NOT NULL,
  ids TEXT NOT NULL, at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_pack_receipt_query ON memory_pack_receipt(query_sha, at);
-- v4: консолидированные наблюдения (Hindsight-like beliefs с proof count).
CREATE TABLE IF NOT EXISTS memory_observation (
  id TEXT PRIMARY KEY, topic_key TEXT NOT NULL, content TEXT NOT NULL,
  sha TEXT NOT NULL, proof_count INTEGER NOT NULL DEFAULT 0,
  source_ids TEXT NOT NULL DEFAULT '[]', confidence REAL NOT NULL DEFAULT 0.5,
  valid_from INTEGER NOT NULL, invalid_at INTEGER,
  provenance TEXT NOT NULL DEFAULT 'own-runtime', created INTEGER NOT NULL,
  audit_id TEXT NOT NULL DEFAULT ''
);
-- v4: epoch для read-boundary validation. Любая запись инкрементирует счётчик.
CREATE TABLE IF NOT EXISTS memory_epoch (
  id INTEGER PRIMARY KEY CHECK (id = 1), value INTEGER NOT NULL
);
INSERT OR IGNORE INTO memory_epoch(id, value) VALUES (1, 0);
CREATE TABLE IF NOT EXISTS memory_staged (
  id TEXT PRIMARY KEY, content TEXT NOT NULL, sha TEXT NOT NULL,
  provenance TEXT NOT NULL DEFAULT 'unknown', at INTEGER NOT NULL
);
-- Разговорный слой памяти. В живом memory.js таблица создаётся раньше и
-- полнее; здесь — ровно те колонки, которые нужны approve(doc), чтобы ядро
-- не зависело от загрузки серверного модуля (и unit-тесты видели ту же схему).
CREATE TABLE IF NOT EXISTS memories (
  id TEXT PRIMARY KEY, content TEXT NOT NULL,
  type TEXT DEFAULT 'conversation', tags TEXT DEFAULT '',
  project TEXT DEFAULT '', created INTEGER,
  provenance TEXT DEFAULT 'unknown', modality TEXT DEFAULT 'observed',
  doubt TEXT DEFAULT '', topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '',
  tier TEXT DEFAULT 'working', layer TEXT DEFAULT '',
  superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_mem_prov ON memories(provenance);
-- Граф из живого memory.js (та же схема, CREATE IF NOT EXISTS — без конфликта).
CREATE TABLE IF NOT EXISTS graph (
  source TEXT, target TEXT, relation TEXT DEFAULT 'related',
  created INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(source, target, relation)
);
CREATE INDEX IF NOT EXISTS idx_graph_src ON graph(source);
CREATE INDEX IF NOT EXISTS idx_graph_tgt ON graph(target);
-- Волна 1: временны́е факты с окном действия и типизированными связями.
CREATE TABLE IF NOT EXISTS memory_fact (
  id TEXT PRIMARY KEY, topic_key TEXT NOT NULL, content TEXT NOT NULL,
  sha TEXT NOT NULL, provenance TEXT NOT NULL DEFAULT 'unknown',
  valid_from INTEGER NOT NULL, invalid_at INTEGER,
  confidence REAL NOT NULL DEFAULT 0.5, reason TEXT NOT NULL DEFAULT '',
  created INTEGER NOT NULL, approved_by TEXT NOT NULL DEFAULT '', audit_id TEXT
);
CREATE INDEX IF NOT EXISTS idx_fact_topic ON memory_fact(topic_key, invalid_at);
CREATE TABLE IF NOT EXISTS memory_fact_link (
  fact_id TEXT NOT NULL, target TEXT NOT NULL, relation TEXT NOT NULL,
  evidence TEXT NOT NULL DEFAULT '', at INTEGER NOT NULL,
  PRIMARY KEY(fact_id, target, relation)
);
CREATE INDEX IF NOT EXISTS idx_fact_link_fact ON memory_fact_link(fact_id);
-- Волна 2: детерминированные предложения ночного прохода. Ничего не удаляет:
-- проход только пишет кандидатов, решение принимает оператор через approve.
CREATE TABLE IF NOT EXISTS memory_proposal (
  id TEXT PRIMARY KEY, kind TEXT NOT NULL, topic_key TEXT NOT NULL,
  content TEXT NOT NULL, sha TEXT NOT NULL, proof TEXT NOT NULL,
  source TEXT NOT NULL DEFAULT '', target TEXT NOT NULL DEFAULT '',
  evidence TEXT NOT NULL DEFAULT '', contribution REAL NOT NULL DEFAULT 0,
  valid_from INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'open',
  created INTEGER NOT NULL, seen_at INTEGER NOT NULL,
  audit_id TEXT NOT NULL DEFAULT '', decided_by TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_proposal_topic ON memory_proposal(topic_key, kind);
CREATE INDEX IF NOT EXISTS idx_proposal_status ON memory_proposal(status);
-- v6: авто-политика памяти. Один проход = одна строка отчёта: что применилось,
-- прошёл ли гейт и почему откатились. Не удаляет ни строки памяти.
CREATE TABLE IF NOT EXISTS memory_policy_run (
  id TEXT PRIMARY KEY, at INTEGER NOT NULL, status TEXT NOT NULL,
  archived INTEGER NOT NULL DEFAULT 0, downgraded INTEGER NOT NULL DEFAULT 0,
  promoted INTEGER NOT NULL DEFAULT 0, merged INTEGER NOT NULL DEFAULT 0,
  superseded INTEGER NOT NULL DEFAULT 0, guard INTEGER NOT NULL DEFAULT 0,
  gate TEXT NOT NULL DEFAULT '', report TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT '', details TEXT NOT NULL DEFAULT '[]'
);
CREATE INDEX IF NOT EXISTS idx_policy_run_at ON memory_policy_run(at);
`;

// Старые базы не знают про новые колонки. Добавляем их точечно, без миграции
// всей таблицы: ALTER дешёвый, а схема обязана подниматься на живой БД apk-52.
const STAGED_COLS = [
  ["kind", "TEXT NOT NULL DEFAULT 'doc'"],
  ["topic_key", "TEXT NOT NULL DEFAULT ''"],
  ["valid_from", "INTEGER"],
  ["confidence", "REAL NOT NULL DEFAULT 0.5"],
  ["reason", "TEXT NOT NULL DEFAULT ''"],
  ["links", "TEXT NOT NULL DEFAULT '[]'"],
  ["agent_id", "TEXT NOT NULL DEFAULT ''"],
  // Слой проекта и теги нужны, чтобы approve материализовал doc-запись в
  // memories без потери адреса: иначе запись падала в бесхозный project, а
  // memory_commit_session терял то, ради чего его звали.
  ["project", "TEXT NOT NULL DEFAULT ''"],
  ["tags", "TEXT NOT NULL DEFAULT ''"],
];
// Колонки memories, которые живой memory.js добавляет миграцией. Ядро тоже
// знает их: approve(doc) пишет сюда, а не только в audit.
const MEMORY_COLS = [
  ["provenance", "TEXT DEFAULT 'unknown'"],
  ["modality", "TEXT DEFAULT 'observed'"],
  ["superseded_by", "TEXT DEFAULT ''"],
  ["superseded_at", "INTEGER DEFAULT 0"],
  ["doubt", "TEXT DEFAULT ''"],
  ["topic_key", "TEXT DEFAULT ''"],
  ["slot_value", "TEXT DEFAULT ''"],
  ["tier", "TEXT DEFAULT 'working'"],
  ["layer", "TEXT DEFAULT ''"],
];
// v4-колонки для живых БД apk-59: добавляем точечно, старые строки получают
// безопасные значения по умолчанию. Никакой пересборки таблиц.
const FACT_COLS = [
  ["recorded_at", "INTEGER"],
  ["superseded_by", "TEXT NOT NULL DEFAULT ''"],
  ["agent_id", "TEXT NOT NULL DEFAULT ''"],
  ["epoch", "INTEGER NOT NULL DEFAULT 0"],
  ["protected", "INTEGER NOT NULL DEFAULT 0"],
];
const AUDIT_COLS = [
  ["chain_hash", "TEXT NOT NULL DEFAULT ''"],
  ["seq", "INTEGER NOT NULL DEFAULT 0"],
];
const schemaReady = new WeakSet();

function ensureCols(DB, table, cols) {
  try {
    const info = DB.prepare("PRAGMA table_info(" + table + ")").all();
    const have = new Set(info.map((r) => r.name));
    for (const [name, ddl] of cols) {
      if (!have.has(name)) DB.exec("ALTER TABLE " + table + " ADD COLUMN " + name + " " + ddl);
    }
  } catch { /* таблица ещё не создана — CORE_SCHEMA создаст её ниже */ }
}

export function ensureCoreSchema(DB) {
  if (schemaReady.has(DB)) return;
  DB.exec(CORE_SCHEMA);
  ensureCols(DB, "memory_staged", STAGED_COLS);
  ensureCols(DB, "memories", MEMORY_COLS);
  ensureCols(DB, "memory_fact", FACT_COLS);
  ensureCols(DB, "memory_audit", AUDIT_COLS);
  ensureCols(DB, "memory_proposal", [["agent_id", "TEXT NOT NULL DEFAULT ''"]]);
  ensureCols(DB, "graph", [["evidence", "TEXT NOT NULL DEFAULT ''"], ["created", "INTEGER NOT NULL DEFAULT 0"]]);
  schemaReady.add(DB);
}

// ---- Автоматические рёбра графа -------------------------------------------
// Граф растёт из записи, а не из ручного graph_connect. Раньше code писал
// запись и термины, а таблица graph оставалась пустой: 4 записи, 0 рёбер, и
// memory_graph/memory_thread показывали пустоту на чистой установке. Здесь
// связь — побочный продукт записи, новый пользователь ничего не настраивает.
//
// Три детерминированных источника (без сети и без LLM):
//   1) упоминания файлов в тексте  → __file:<path> / mentions_file;
//   2) теги                         → __tag:<tag> / tagged (до 4);
//   3) похожие по леммам записи     → mem:<id> / similar (до 3).
// Файлы группируют уроки по документам, теги — по темам, similar связывает
// пересказы одной мысли. Ручные рёбра (relation извне) не трогаются: пересчёт
// снимает только те, что поставлены здесь.
const FILE_MENTION_RE = /(?:[A-Za-zА-Яа-яЁё0-9_.-]+\/)*[A-Za-zА-Яа-яЁё0-9_-]+\.md/g;
export const AUTO_LINK = { maxFiles: 8, maxTags: 4, maxSimilar: 3, minCos: 0.18, candidates: 300, maxEntities: 12 };

function lemmaTf(text) {
  const lemmas = analyze(String(text || "")).lemmas;
  if (!lemmas.length) return null;
  const freq = {};
  for (const l of lemmas) freq[l] = (freq[l] || 0) + 1;
  const v = {};
  for (const k in freq) v[k] = freq[k] / lemmas.length;
  return v;
}

function cosineOf(a, b) {
  let dot = 0, na = 0, nb = 0;
  for (const k in a) { dot += (a[k] || 0) * (b[k] || 0); na += a[k] * a[k]; }
  for (const k in b) nb += b[k] * b[k];
  if (!na || !nb) return 0;
  return dot / (Math.sqrt(na) * Math.sqrt(nb));
}

// Связывает запись с файлами, тегами и похожими записями. Возвращает список
// целей, чтобы вызывающий видел, что реально появилось в графе.
export function autoLinkMemory(DB, row, opts = {}) {
  const cfg = { ...AUTO_LINK, ...(opts || {}) };
  const id = String((row && row.id) || "");
  if (!id) return [];
  const content = String((row && row.content) || "");
  const tags = Array.isArray(row.tags) ? row.tags.join(",") : String((row && row.tags) || "");
  DB.prepare("DELETE FROM graph WHERE source=? AND relation IN ('mentions_file','tagged','similar','mentions_entity')").run(id);
  const linked = [];
  const seen = new Set();
  const ins = DB.prepare("INSERT OR IGNORE INTO graph(source,target,relation,created) VALUES(?,?,?,?)");
  const at = Date.now();
  // 1) файлы
  for (const m of content.matchAll(FILE_MENTION_RE)) {
    const path = m[0].replace(/^\.\//, "");
    if (!path || path.length > 200 || seen.has(path)) continue;
    const target = "__file:" + path;
    if (seen.has(target)) continue;
    seen.add(target);
    ins.run(id, target, "mentions_file", at);
    linked.push(path);
    if (linked.length >= cfg.maxFiles) break;
  }
  // 2) теги — ось, а не запасной вариант: запись может быть и в файле, и в теме
  const tagList = tags.split(",").map((t) => t.trim()).filter(Boolean);
  for (const tag of tagList.slice(0, cfg.maxTags)) {
    const target = "__tag:" + tag.toLowerCase();
    if (seen.has(target)) continue;
    seen.add(target);
    ins.run(id, target, "tagged", at);
    linked.push(target);
  }
  // 3) похожие записи по леммам: «файла/файл» — одна тема, одного общего слова
  // мало, чтобы прицепиться к чужому уроку.
  const q = lemmaTf(content);
  const qTerms = q ? Object.keys(q) : [];
  if (qTerms.length >= 2) {
    let rows = [];
    try {
      rows = DB.prepare(
        "SELECT id, content FROM memories WHERE id<>? AND superseded_by='' ORDER BY created DESC LIMIT ?",
      ).all(id, cfg.candidates);
    } catch {
      try {
        rows = DB.prepare(
          "SELECT id, content FROM memories WHERE id<>? ORDER BY created DESC LIMIT ?",
        ).all(id, cfg.candidates);
      } catch { rows = []; }
    }
    const scored = [];
    for (const r of rows) {
      const v = lemmaTf(r.content || "");
      if (!v) continue;
      let shared = 0;
      for (const t of qTerms) if (v[t]) shared++;
      if (shared < 2) continue;
      const c = cosineOf(q, v);
      if (c >= cfg.minCos) scored.push({ id: r.id, c });
    }
    scored.sort((a, b) => b.c - a.c || (a.id < b.id ? -1 : 1));
    for (const s of scored.slice(0, cfg.maxSimilar)) {
      ins.run(id, s.id, "similar", at);
      linked.push(s.id);
    }
  }
  // 4) понятия: модель, железо, дата, идентификатор, технология. Без этого
  // слоя три хранилища остаются раздельными: запись про Haru-4B не находилась
  // обходом от чанка документа, где упомянута та же модель.
  linked.push(...linkEntities(DB, id, content + " " + tags, { at, limit: cfg.maxEntities }));
  return linked;
}

// ---- B: слоты и противоречия в разговорном слое -----------------------------
// Проблема: «в ноябре выбрали Qwen3-0.6B» и «в декабре выбрали Haru-4B» лежали
// двумя соседними записями, и никто не замечал, что они спорят. Здесь не
// переписываем память и не вытесняем автоматически: находим конфликт и кладём
// предложение. Решение (supersede) остаётся за оператором через acceptProposal.
const SPECIFIC_KINDS = new Set(["model", "hardware", "identifier"]);
// Кириллица не имеет ASCII-границ слова, поэтому \b тут бесполезен: «не»
// внутри «нет» или после пробела одинаково не ловился бы. Границы — любые
// не-буквы с обеих сторон.
const NEG_RE = /(?:^|[^\p{L}])(?:не|нет|без|нельзя|запрещ\p{L}*|отключ\p{L}*)(?=[^\p{L}]|$)/iu;

function numberTokens(text) {
  return new Set([...String(text || "").matchAll(/\b\d+(?:[.,]\d+)?\b/g)].map((m) => m[0]));
}

function setsDiffer(a, b) {
  if (!a.size || !b.size) return false;
  if (a.size !== b.size) return true;
  for (const x of a) if (!b.has(x)) return true;
  return false;
}

// Противоречие — это спор о ТОМ ЖЕ, а не любые две записи об одном понятии.
// Общее специфичное понятие (модель) + другие числа ловит и серию замеров
// «Qwen3-TTS в трёх конфигурациях»: числа разные, тема одна. Поэтому без
// явного слота требуем ещё и лексического пересечения текстов: у настоящего
// конфликта («лимит 60» vs «лимит 85») слова почти те же, у соседних фактов —
// нет. На живой базе 18 ложных пар дали Jaccard ≤0.16, настоящие — ~0.5+.
const CONTRADICTION_MIN_SIM = 0.35;
function wordSet(text) {
  return new Set(String(text || "").toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .split(" ")
    .filter((t) => t.length >= 3 && !/^\d+$/u.test(t)));
}
function wordJaccard(a, b) {
  const A = wordSet(a);
  const B = wordSet(b);
  if (!A.size || !B.size) return 0;
  let inter = 0;
  for (const t of A) if (B.has(t)) inter++;
  return inter / (A.size + B.size - inter);
}

function rowLayer(row) {
  const explicit = normalizeLayer(row && row.layer);
  if (explicit) return explicit;
  if (!row || (!row.type && !row.tags)) return "";
  return memoryLayer(row);
}

// Возвращает id предложений, а не меняет записи. topic_key — явный слот;
// без него работает консервативный сигнал: общее специфичное понятие
// (модель/железо/идентификатор) + изменившееся число, модель или отрицание.
export function detectMemoryContradictions(DB, row, opts = {}) {
  ensureCoreSchema(DB);
  const id = String((row && row.id) || "");
  const content = String((row && row.content) || "").trim();
  if (!id || !content) return [];
  const at = Number(opts.at) || Date.now();
  const max = Math.max(1, Math.min(Number(opts.max) || 3, 8));
  let rows;
  try {
    rows = DB.prepare(`SELECT id, content, topic_key, slot_value, created, type, tags
      FROM memories WHERE id<>? AND (superseded_by IS NULL OR superseded_by='')
      ORDER BY created DESC LIMIT 400`).all(id);
  } catch { return []; } // старая БД без колонок слота — детектор молчит
  const qTopic = String((row && row.topic_key) || "").trim();
  const qSlot = String((row && row.slot_value) || "").trim();
  const qSha = sha256(content);
  const qEnts = extractEntities(content, { limit: 24 });
  const qEntIds = new Set(qEnts.map((e) => e.id));
  const qNums = numberTokens(content);
  const qModels = new Set(qEnts.filter((e) => e.kind === "model").map((e) => e.id));
  const qNeg = NEG_RE.test(content);
  // Событие — снимок «что произошло тогда», а не версия истины: два отчёта о
  // разных сборках не спорят. Слой судим только когда он известен: у
  // минимальной записи (id+content) type/tags пусты, и memoryLayer вернул бы
  // episodic по умолчанию — молчать из-за этого нельзя.
  const qLayer = rowLayer(row);
  const qCreated = Number(row && row.created) || at;
  const found = [];
  for (const r of rows) {
    if (found.length >= max) break;
    // Старую версию не предлагаем против новой: иначе каждый проход плодит
    // зеркальную пару A→B и B→A.
    if (Number(r.created) > qCreated) continue;
    const oldText = String(r.content || "");
    const oldSlot = String(r.slot_value || "").trim();
    let reason = "";
    if (qTopic) {
      if (String(r.topic_key || "").trim() !== qTopic) continue;
      if (qSlot && oldSlot && qSlot.toLowerCase() === oldSlot.toLowerCase()) continue;
      if (!qSlot && !oldSlot && nearDuplicateKey(oldText) === nearDuplicateKey(content)) continue;
      reason = qSlot && oldSlot
        ? `slot ${qSlot} -> ${oldSlot}`
        : "same topic_key, different content";
    } else {
      const oldEnts = extractEntities(oldText, { limit: 24 });
      const shared = oldEnts.filter((e) => SPECIFIC_KINDS.has(e.kind) && qEntIds.has(e.id));
      if (!shared.length) continue;
      // Та же тема? Без явного слота одно общее понятие ещё не спор:
      // два замера одной модели с разными числами — соседние факты, не версии.
      if (wordJaccard(oldText, content) < CONTRADICTION_MIN_SIM) continue;
      // Эпизодические отчёты описывают ход событий, а не конкурирующие истины.
      if (qLayer === "episodic" || rowLayer(r) === "episodic") continue;
      const oldNums = numberTokens(oldText);
      const oldModels = new Set(oldEnts.filter((e) => e.kind === "model").map((e) => e.id));
      const numsChanged = setsDiffer(oldNums, qNums);
      const modelsChanged = setsDiffer(oldModels, qModels);
      const negFlipped = NEG_RE.test(oldText) !== qNeg;
      if (!numsChanged && !modelsChanged && !negFlipped) continue;
      reason = [
        "shared " + shared.map((e) => e.id).join(","),
        numsChanged ? `numbers ${[...oldNums].join("|")} -> ${[...qNums].join("|")}` : "",
        modelsChanged ? `models ${[...oldModels].join("|")} -> ${[...qModels].join("|")}` : "",
        negFlipped ? "negation flipped" : "",
      ].filter(Boolean).join("; ");
    }
    const proof = sha256(`${sha256(oldText)}|${qSha}|${reason}`).slice(0, 24);
    const pid = proposalId("contradiction", qTopic, id, r.id, proof);
    const evidence = `${reason}; old=${r.id}@${r.created || 0}; new=${id}@${at}`;
    try {
      DB.prepare(`INSERT INTO memory_proposal
        (id, kind, topic_key, content, sha, proof, source, target, evidence,
         contribution, valid_from, status, created, seen_at)
        VALUES (?, 'contradiction', ?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)
        ON CONFLICT(id) DO UPDATE SET
          proof=excluded.proof, evidence=excluded.evidence,
          contribution=excluded.contribution, seen_at=excluded.seen_at,
          status=CASE WHEN status IN ('accepted','rejected','rolled_back')
            THEN status ELSE 'open' END`)
        .run(pid, qTopic, content.slice(0, 2000), qSha, proof, id, r.id, evidence,
          0.5, Number(r.created) || at, at, at);
    } catch { continue; }
    found.push(pid);
  }
  return found;
}

function proposalIsMemory(DB, p) {
  if (/^mem:/.test(String(p.source || "")) || /^mem:/.test(String(p.target || ""))) return true;
  // Импортированные записи и тесты могут не нести префикс mem:. Тогда смотрим
  // на сами строки: если обе версии живут в memories — это разговорный слой.
  if (String(p.kind || "") !== "contradiction") return false;
  try {
    return !!(DB.prepare("SELECT 1 FROM memories WHERE id=?").get(p.source)
      && DB.prepare("SELECT 1 FROM memories WHERE id=?").get(p.target));
  } catch { return false; }
}


function parseLinks(raw) {
  try {
    const v = JSON.parse(String(raw || "[]"));
    return Array.isArray(v) ? v : [];
  } catch { return []; }
}

// Веса гибридной формулы (подогнаны под наше железо: 8 ядер, 15 ГБ, FTS5).
// v3: усилили релевантность (text+anchor 0.78), снизили authority до 0.05 —
// authority не должен перебивать явный смысл вопроса (было: rule везде выше advice).
const W = { bm25text: 0.45, bm25anchor: 0.33, graph: 0.10, authority: 0.05, recency: 0.07 };
const HALF_LIFE_MS = 30 * 24 * 60 * 60 * 1000;

// Дефолт — legacy. Волна 2 вкатывает в него детерминированные выигрыши FTS5
// (tokenchars-якоря, бюджет 4, evidence 0.02) без смены имени и без LLM.
// v4/rrf остаются явными режимами сравнения; wave2 — те же веса + UCB.
export const MODES = ["legacy", "v4", "rrf", "wave2", "l0", "wave4"];
export const DEFAULT_MODE = "legacy";
const UTILITY_LAMBDA = 0.08;  // доля Q в формуле (1−λ)·sim + λ·Q
const UTILITY_ALPHA = 0.20;   // скорость обновления Q из reward (Monte-Carlo)
const EVIDENCE_BONUS = 0.03;  // дешёвый бонус за соседей из того же источника
const OBSERVATION_BONUS = 0.05;
// Волна 2: прогон на 113 gold / 30 held-out дал выигрыш по top1 held-out
// 0.800→0.900 и recall@5 held-out 0.967→1.000 (якорный бюджет 4). Улучшения
// детерминированного FTS5 вкатываются в legacy-путь: DEFAULT_MODE не меняется,
// LLM в hot path не появляется. режим wave2 — явный псевдоним с теми же весами.
const WAVE2_EVIDENCE = 0.02;
const WAVE2_UCB = 0.02;
const WAVE2_ANCHOR_PER_SOURCE = 4;
// Волна 3: entity-алиасы, слой L0. Явный opt-in mode:"l0", дефолт не меняется.
// Замер на 20 парафразах gold-hard: recall@5 0.900→1.000 (h04/h14 закрыты),
// на 113 gold без просадки. Ни LLM, ни эмбеддингов, ни новых таблиц.
const L0_ENTITY_BONUS = 0.15;
// Волна 4: диверсификация головы выдачи. На h06 четыре из пяти верхних чанков
// приходили из СОСТОЯНИЕ.md, а канонное правило из АРХИТЕКТУРА_ПАМЯТИ.md
// оставалось на ранге 7. Один слот на источник в топ-5 — детерминированно,
// без LLM и без изменения весов; режим отдельный, l0/legacy не трогаем.
const WAVE4_TOP5_PER_SOURCE = 1;
const RRF_K = 60;

function clamp(x, lo = 0, hi = 1) { return Math.max(lo, Math.min(hi, x)); }

// --- v4: epoch, utility, hash-chain -----------------------------------------
export function readEpoch(DB) {
  try { return Number(DB.prepare("SELECT value FROM memory_epoch WHERE id=1").get()?.value || 0); }
  catch { return 0; }
}
export function bumpEpoch(DB) {
  try { DB.prepare("UPDATE memory_epoch SET value=value+1 WHERE id=1").run(); } catch { /* нет таблицы */ }
}
function withEpoch(DB, fn) {
  const e0 = readEpoch(DB);
  let out = fn();
  // Read Boundaries: если между чтениями пришла запись — перечитаем один раз.
  // Второй проход детерминирован и ограничен, чтобы не уйти в бесконечный цикл.
  if (readEpoch(DB) !== e0) out = fn();
  return out;
}
function utilityMap(DB) {
  const out = new Map();
  try {
    // Холодный старт не должен двигать эталон: в карту попадают только чанки
    // с реальным исходом (uses > 0). Остальные сохраняют legacy-скор.
    for (const r of DB.prepare("SELECT chunk_id, q FROM memory_utility WHERE uses > 0").all()) out.set(r.chunk_id, r.q);
  } catch { /* таблица есть, но БД старая — нормально */ }
  return out;
}
// UCB-бонус: нужны не только Q, но и счётчики uses. Холодный старт (uses=0)
// получает одинаковую надбавку и порядок чанков не меняет.
function utilityStatsMap(DB) {
  const out = new Map();
  try {
    for (const r of DB.prepare("SELECT chunk_id, q, uses FROM memory_utility WHERE uses > 0").all()) {
      out.set(r.chunk_id, { q: Number(r.q), uses: Number(r.uses) });
    }
  } catch { /* старая БД */ }
  return out;
}
function observationMap(DB, anchors) {
  const out = new Map();
  if (!anchors.length) return out;
  try {
    const rows = DB.prepare(
      "SELECT topic_key, content, proof_count, confidence FROM memory_observation WHERE invalid_at IS NULL",
    ).all();
    for (const r of rows) {
      const hay = String(r.topic_key + " " + r.content).toLowerCase();
      if (anchors.some((a) => hay.includes(String(a).toLowerCase()))) {
        out.set(r.topic_key, clamp(Number(r.confidence || 0.5)) * Math.min(1, Number(r.proof_count || 0) / 3));
      }
    }
  } catch { /* нет таблицы */ }
  return out;
}
function rrfRank(list) {
  const out = new Map();
  list.forEach((h, i) => out.set(h.chunk_id, 1 / (RRF_K + i + 1)));
  return out;
}
function auditHash(DB, payload) {
  const last = DB.prepare("SELECT chain_hash FROM memory_audit ORDER BY seq DESC, at DESC LIMIT 1").get();
  const prev = String(last?.chain_hash || "");
  return sha256(prev + "|" + payload).slice(0, 32);
}
function writeAudit(DB, auditId, op, targetId, shaAfter, reason, at, approvedBy) {
  const seq = Number(DB.prepare("SELECT COALESCE(MAX(seq),0)+1 n FROM memory_audit").get().n);
  const hash = auditHash(DB, [auditId, op, targetId, shaAfter, reason, at, approvedBy].join("|"));
  DB.prepare(`INSERT INTO memory_audit(id, op, target_id, sha_before, sha_after, reason, at, approved_by, chain_hash, seq)
    VALUES (?, ?, ?, '', ?, ?, ?, ?, ?, ?)`)
    .run(auditId, op, targetId, shaAfter, reason, at, approvedBy, hash, seq);
  return hash;
}

// Проверка append-only цепочки. Старые записи до v4 имеют seq=0 и не
// участвуют — новая цепочка начинается с первой записи с seq>0.
export function verifyAuditChain(DB) {
  const rows = DB.prepare(`SELECT id, op, target_id, sha_after, reason, at, approved_by,
    chain_hash, seq FROM memory_audit WHERE seq > 0 ORDER BY seq, id`).all();
  let prev = "";
  let broken = 0;
  rows.forEach((r, i) => {
    const payload = [r.id, r.op, r.target_id, r.sha_after, r.reason, r.at, r.approved_by].join("|");
    const expected = sha256(prev + "|" + payload).slice(0, 32);
    if (r.chain_hash !== expected || r.seq !== i + 1) broken++;
    prev = r.chain_hash;
  });
  return { ok: broken === 0, checked: rows.length, broken };
}

function normalizeBm25(raw) {
  // FTS5 bm25: чем отрицательнее, тем лучше совпадение. -0.00 = шум (якорь везде).
  if (!Number.isFinite(raw)) return 0;
  return clamp(Math.max(0, -raw) / (10 + Math.max(0, -raw)));
}

function recencyOf(created, now) {
  if (!created) return 0.5;
  const age = Math.max(0, now - created);
  return 0.5 + 0.5 * Math.exp(-age / HALF_LIFE_MS);
}

function trustMultiplier(provenance, source, anchors = []) {
  const p = String(provenance || source || "").toLowerCase();
  if (["operator", "user", "own-log", "own-test", "own-runtime", "phone-agent"].includes(p)) return 1.0;
  if (["moltbook", "external-agent", "guide", "web", "external"].includes(p)) return 0.85;
  // v5: путь к внешнему совету понижаем ДО ветки .md. Иначе docs/MOLTBOOK_ADVICE.md
  // и MOLTBOOK_REPORT.md получали trust 1.0 как AGENTS.md — совет со стороны
  // ранжировался наравне с нашими правилами. Если вопрос ЯВНО про advice, штраф
  // снимается: пользователь сам попросил внешний совет, прятать его не нужно.
  if (/moltbook|advice/i.test(String(source || ""))) {
    return Array.isArray(anchors) && anchors.includes("advice") ? 1.0 : 0.85;
  }
  // Наша собственная память — исходники в MOBILE_AGENT/. Их автор — агент/оператор,
  // а не «неизвестный внешний источник». Иначе все rule/state занижались в 0.7.
  if (/\.md$/i.test(String(source || "")) || /\.(md|jsonl)$/i.test(String(source || ""))) return 1.0;
  return 0.7;
}

// v5: только эти источники агент мог получить сам или от человека. Всё остальное
// (включая unknown) — предложение, которое обязан пропустить человек. Используется
// и в approve как гейт, и при переносе provenance из факта в предложение.
const OWN_PROVENANCE = new Set([
  "operator", "user", "own-log", "own-test", "own-runtime", "phone-agent",
]);
function isOwnProvenance(value) {
  return OWN_PROVENANCE.has(String(value || "").trim().toLowerCase());
}

// ---- C: важность и жизненный цикл ------------------------------------------
// tier — это намерение, а не украшение: core (архитектура, решения) не должен
// тонуть под случайным чатом; ephemeral — расходник; archived — выведен из
// активной выдачи, но строка цела. Производная важность считается из tier,
// доверия, свежести и связности в графе, а не из одной даты.
export const TIERS = ["core", "working", "ephemeral", "archived"];
export function normalizeTier(value) {
  const t = String(value || "").trim().toLowerCase();
  return TIERS.includes(t) ? t : "working";
}

// ---- C2: три слоя памяти ---------------------------------------------------
// semantic — что знаем (решения, архитектура, факты, ограничения);
// episodic — что происходило (события, разговоры, наблюдения);
// procedural — как делать (уроки, инструкции, запуск, сборка).
// Слой можно задать явно (layer), иначе он выводится из type/tags. Это не
// ярлык ради статистики: memory_state отдаёт его рядом с каждой записью.
export const LAYERS = ["semantic", "episodic", "procedural"];
export function normalizeLayer(value) {
  const v = String(value || "").trim().toLowerCase();
  return LAYERS.includes(v) ? v : "";
}
const PROCEDURAL_RE = /(?:lesson|procedure|procedur|howto|how-to|runbook|recipe|playbook|skill|урок|инструкц|команд|сборк)/i;
const SEMANTIC_RE = /(?:decision|architecture|fact|knowledge|rule|constraint|config|policy|решен|архитектур|факт|правил|ограничен)/i;
export function memoryLayer(row) {
  const explicit = normalizeLayer(row && row.layer);
  if (explicit) return explicit;
  const hay = [row && row.type, row && row.tags].filter(Boolean).join(" ");
  if (PROCEDURAL_RE.test(hay)) return "procedural";
  if (SEMANTIC_RE.test(hay)) return "semantic";
  return "episodic";
}

// Единая адресация (соглашение mem://): один язык для scope/UI/графа.
// Не меняет id в БД — только выводит стабильный URI поверх существующих полей.
export function memoryUri(kind, rowOrValue = {}) {
  const v = (rowOrValue && typeof rowOrValue === "object") ? rowOrValue : { id: rowOrValue };
  const enc = (s) => encodeURIComponent(String(s || "").trim());
  if (kind === "resource") {
    const p = String((typeof rowOrValue === "string" ? rowOrValue : (v.path || v.source || v.id)) || "").trim().replace(/^\/+/, "");
    return p ? `mem://resource/${p.split("/").map((x) => encodeURIComponent(x)).join("/")}` : "mem://resource/";
  }
  if (kind === "memory") {
    const layer = normalizeLayer(v.layer) || memoryLayer(v);
    const project = String(v.project || "_").trim() || "_";
    const id = String(v.id || "").trim();
    return `mem://memory/${layer}/${enc(project)}/${enc(id)}`;
  }
  if (kind === "entity") {
    const raw = String(v.id || "");
    const m = raw.match(/^ent:([^:]+):(.+)$/);
    const ek = String(v.kind || v.entity_kind || (m ? m[1] : "entity")).trim() || "entity";
    const name = String(v.name || v.entity_name || (m ? m[2] : raw)).trim();
    return `mem://entity/${enc(ek)}/${enc(name)}`;
  }
  if (kind === "skill") {
    const name = String(v.name || v.id || (typeof rowOrValue === "string" ? rowOrValue : "")).trim();
    return `mem://skill/${enc(name)}`;
  }
  return "";
}

export function memoryImportance(DB, row, opts = {}) {
  const now = Number.isFinite(opts.now) ? Number(opts.now) : Date.now();
  const tier = normalizeTier(row && row.tier);
  const tierBase = { core: 1, working: 0.7, ephemeral: 0.45, archived: 0.2 }[tier];
  const trust = trustMultiplier(row && row.provenance, "");
  const recency = recencyOf(Number(row && row.created) || 0, now);
  let degree = 0;
  try {
    degree = DB.prepare("SELECT count(*) n FROM graph WHERE source=? OR target=?")
      .get(String(row.id), String(row.id)).n;
  } catch { /* граф ещё не поднят — связность просто нулевая */ }
  const centrality = Math.min(1, degree / 8);
  const importance = Math.round(
    (tierBase * 0.4 + trust * 0.2 + recency * 0.2 + centrality * 0.2) * 1000,
  ) / 1000;
  return {
    id: String(row.id), tier, importance, degree,
    parts: { tier: tierBase, trust, recency: Math.round(recency * 1000) / 1000, centrality },
  };
}

export function memoryTierStats(DB) {
  const by = { core: 0, working: 0, ephemeral: 0, archived: 0, unknown: 0 };
  try {
    for (const r of DB.prepare(
      "SELECT tier, count(*) n FROM memories WHERE superseded_by='' GROUP BY tier",
    ).all()) {
      const t = normalizeTier(r.tier);
      by[t] = (by[t] || 0) + r.n;
    }
  } catch { /* база без memories (чистое ядро) — нули честнее выдумки */ }
  return by;
}

export function memoryLayerStats(DB) {
  const by = { semantic: 0, episodic: 0, procedural: 0 };
  try {
    let rows;
    try {
      rows = DB.prepare("SELECT type, tags, layer FROM memories WHERE superseded_by=''").all();
    } catch {
      rows = DB.prepare("SELECT type, tags FROM memories WHERE superseded_by=''").all();
    }
    for (const r of rows) by[memoryLayer(r)]++;
  } catch { /* база без memories — нули честнее выдумки */ }
  return by;
}

// ---- D: восстановление состояния задачи ------------------------------------
// Не поиск по ключевым словам, а сборка из связей: понятие запроса -> рёбра
// graph -> записи и факты. Поэтому состояние находится, даже если в тексте
// источника нет самого слова запроса (например, «voice» -> Haru-4B -> запись).
function stateEntityIds(DB, entityText) {
  const ids = [];
  const seen = new Set();
  const add = (id) => {
    const s = String(id || "");
    if (s && !seen.has(s)) { seen.add(s); ids.push(s); }
  };
  if (!entityText) return ids;
  if (/^ent:/.test(entityText)) add(entityText);
  for (const e of extractEntities(entityText, { limit: 8 })) add(e.id);
  const q = String(entityText).trim().toLowerCase();
  try {
    for (const r of DB.prepare(
      "SELECT id FROM entity WHERE id LIKE ? OR id LIKE ? LIMIT 8",
    ).all("%" + q + "%", "%" + q.replace(/[^a-z0-9а-яё]+/gi, "") + "%")) add(r.id);
  } catch { /* таблицы entity ещё нет — остаются понятия из текста */ }
  return ids;
}

// Типизированные связи вокруг понятия: part_of / depends_on. Это не любой
// graph-хоп, а именно структура проекта, поэтому в состояние она попадает
// отдельным разделом, а не растворяется в «событиях».
const TYPED_RELATIONS = ["part_of", "depends_on"];
function stateRelations(DB, entityIds, depth = 2) {
  if (!entityIds.length) return [];
  const relevant = new Set(entityIds);
  for (const id of graphReach(DB, entityIds, [], depth).keys()) relevant.add(id);
  const ids = [...relevant].filter((x) => /^ent:/.test(x));
  if (!ids.length) return [];
  const marks = ids.map(() => "?").join(",");
  let rows;
  try {
    rows = DB.prepare(`SELECT source, target, relation FROM graph
      WHERE relation IN (${TYPED_RELATIONS.map(() => "?").join(",")})
        AND (source IN (${marks}) OR target IN (${marks}))
      ORDER BY relation, source, target LIMIT 200`).all(...TYPED_RELATIONS, ...ids, ...ids);
  } catch { return []; }
  const names = new Map();
  const all = [...new Set(rows.flatMap((r) => [r.source, r.target]))];
  if (all.length) {
    try {
      const m2 = all.map(() => "?").join(",");
      for (const e of DB.prepare(`SELECT id, name, kind FROM entity WHERE id IN (${m2})`).all(...all)) {
        names.set(e.id, e);
      }
    } catch { /* старая база без entity — id останутся как есть */ }
  }
  const seen = new Set();
  const out = [];
  for (const r of rows) {
    const key = `${r.source}|${r.relation}|${r.target}`;
    if (seen.has(key)) continue;
    seen.add(key);
    const a = names.get(r.source) || {};
    const b = names.get(r.target) || {};
    // Адрес понятия — то же соглашение mem://entity, что и у записей:
    // UI/агент получают не только имя, но и стабильную ссылку.
    const uriOf = (id, meta) => (/^ent:/.test(String(id))
      ? memoryUri("entity", { id, kind: meta.kind, name: meta.name })
      : "");
    out.push({
      source: r.source, target: r.target, relation: r.relation,
      source_name: a.name || r.source, target_name: b.name || r.target,
      source_uri: uriOf(r.source, a), target_uri: uriOf(r.target, b),
    });
  }
  return out;
}

function stateClassify(row) {
  const type = String(row.type || "").toLowerCase();
  const text = String(row.content || "");
  if (/decision|solution|choice|решен/.test(type) || /решено|выбран|принято/i.test(text)) return "decisions";
  if (/constraint|restriction|огранич/.test(type) || /ограничен|нельзя|не более|лимит/i.test(text)) return "constraints";
  if (/task|todo|plan|задач/.test(type) || /надо|нужно|следующ|todo/i.test(text)) return "tasks";
  if (/lesson|rule|architecture|урок/.test(type)) return "knowledge";
  return "events";
}

const STATE_LABELS = {
  facts: "Факты",
  decisions: "Решения",
  tasks: "Задачи",
  constraints: "Ограничения",
  knowledge: "Знания",
  events: "События",
  relations: "Связи",
  contradictions: "Нерешённые противоречия",
  files: "Файлы",
};

export function memoryState(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const budget = Math.max(400, Math.min(8000, Number(opts.budgetTokens) || 2000));
  const limit = Math.max(3, Math.min(50, Number(opts.limit) || 12));
  const entityText = String(opts.entity || "").trim();
  const project = String(opts.project || "").trim();
  const q = entityText.toLowerCase();
  const entityIds = stateEntityIds(DB, entityText);

  // 1. Записи: прямые рёбра от понятий + совпадение слота/проекта. Текстовое
  //    совпадение оставлено как последний сигнал, а не как основной путь.
  const memRows = [];
  try {
    const all = DB.prepare(`SELECT * FROM memories
      WHERE superseded_by='' AND (tier IS NULL OR tier<>'archived')
      ORDER BY created DESC LIMIT 3000`).all();
    const linked = new Set();
    for (const ent of entityIds) {
      for (const r of DB.prepare(
        "SELECT source FROM graph WHERE target=? LIMIT 400",
      ).all(ent)) linked.add(r.source);
    }
    for (const r of all) {
      const hitLink = linked.has(r.id);
      const hitProject = project && String(r.project || "") === project;
      const hitTopic = q && String(r.topic_key || "").toLowerCase().includes(q);
      const hitText = q && String(r.content || "").toLowerCase().includes(q);
      // Пустой запрос — это «покажи последние записи»: карточка UI зовёт
      // memory_state без entity/project, и пустой снимок выглядел как сбой.
      const recent = !q && !project;
      if (hitLink || hitProject || hitTopic || hitText || recent) memRows.push(r);
      if (memRows.length >= limit * 2) break;
    }
  } catch { /* memories ещё не создана */ }

  const memIds = memRows.map((r) => String(r.id));
  const memSet = new Set(memIds);

  // 2. Факты: активные на момент at, связанные с понятиями или слотом.
  const facts = [];
  try {
    const factIds = new Set();
    for (const ent of entityIds) {
      // id факта не обязан начинаться с fact-/stage-: префикс резал реальные
      // записи. Проверка членства идёт по id из таблицы фактов ниже.
      for (const r of DB.prepare(
        "SELECT source FROM graph WHERE target=? LIMIT 400",
      ).all(ent)) factIds.add(r.source);
    }
    const rows = DB.prepare(`SELECT * FROM memory_fact
      WHERE (invalid_at IS NULL OR invalid_at='') AND valid_from<=?
      ORDER BY valid_from DESC LIMIT 500`).all(at);
    for (const f of rows) {
      const hitLink = factIds.has(f.id);
      const hitTopic = q && String(f.topic_key || "").toLowerCase().includes(q);
      if (hitLink || hitTopic || (!q && !project)) facts.push(f);
      if (facts.length >= limit) break;
    }
  } catch { /* старая база без фактов */ }

  // 3. Противоречия: открытые предложения, затрагивающие выбранные записи.
  const contradictions = [];
  try {
    const rows = DB.prepare(`SELECT id, topic_key, source, target, evidence
      FROM memory_proposal WHERE status='open' AND kind='contradiction'
      ORDER BY seen_at DESC LIMIT 100`).all();
    for (const p of rows) {
      if (memSet.has(p.source) || memSet.has(p.target)
        || (q && String(p.topic_key || "").toLowerCase().includes(q))) {
        contradictions.push(p);
      }
    }
  } catch { /* предложений ещё нет */ }

  const sections = { decisions: [], tasks: [], constraints: [], knowledge: [], events: [] };
  const layerCounts = { semantic: 0, episodic: 0, procedural: 0 };
  for (const r of memRows) {
    const key = stateClassify(r);
    const layer = memoryLayer(r);
    layerCounts[layer]++;
    sections[key].push({
      id: r.id,
      uri: memoryUri("memory", { ...r, layer }),
      content: r.content, type: r.type, tier: normalizeTier(r.tier), layer,
      topic_key: r.topic_key || "", provenance: r.provenance, created: r.created,
    });
  }
  for (const k of Object.keys(sections)) sections[k] = sections[k].slice(0, limit);

  // Связи проекта: part_of / depends_on вокруг понятия. Собираются до текста,
  // чтобы «Voice Engine — подсистема OpenCode Mobile» было видно, а не терялось.
  const relations = stateRelations(DB, entityIds, 2);

  // 4. Файлы: только пути .md, реально упомянутые в собранных строках.
  const files = new Set();
  const scan = [...memRows.map((r) => r.content), ...facts.map((f) => f.content)].join("\n");
  for (const m of String(scan).matchAll(/[\wА-Яа-яЁё./-]+\.md/g)) files.add(m[0]);
  // Путь из текста записи — ещё не ресурс: это может быть след старой
  // формулировки (файл переименован или удалён). Вызывающий передаёт
  // pathExists, и карточка не показывает файлы-призраки.
  const filePaths = [...files].filter((p) => !opts.pathExists || opts.pathExists(p));

  // Явное разделение (OpenViking-паттерн): Resources / Memories / Skills.
  const resources = filePaths.map((p) => ({ path: p, uri: memoryUri("resource", p) }));
  const memoriesGroup = { semantic: [], episodic: [] };
  const skillsGroup = [];
  for (const k of Object.keys(sections)) {
    for (const r of sections[k]) {
      const item = { ...r, section: k };
      if (r.layer === "procedural") skillsGroup.push(item);
      else if (r.layer === "semantic") memoriesGroup.semantic.push(item);
      else memoriesGroup.episodic.push(item);
    }
  }
  // Факты — семантическая память (временные), показываем отдельно, но тоже в memories.
  const factItems = facts.map((f) => ({
    ...f,
    uri: String(f.id || "").startsWith("fact:") ? `mem://memory/semantic/${encodeURIComponent(project || "_")}/${encodeURIComponent(f.id)}` : memoryUri("memory", { ...f, layer: "semantic", project }),
    layer: "semantic",
  }));

  // 5. Компактный текст: агент читает его первым, JSON остаётся для отладки.
  const lines = [];
  lines.push(`СОСТОЯНИЕ: ${entityText || project || "последние записи"}`);
  // Одна строка последнего авто-прохода: что ушло в архив/поднялось и каким
  // был гейт. Это статус, а не приглашение жать кнопки: решение уже принято
  // детерминированно, отменить можно только явно.
  const policyLine = lastAutoReport(DB);
  if (policyLine && policyLine.report) lines.push("", policyLine.report);
  const push = (label, rows, fmt) => {
    if (!rows.length) return;
    lines.push("", label + ":");
    for (const r of rows) lines.push("- " + fmt(r));
  };
  push("Resources", resources, (r) => `${r.uri}`);
  push("Memories · semantic", [...factItems, ...memoriesGroup.semantic], (r) => `${r.content || r.id} [${r.topic_key || r.tier || "без слота"}]`);
  push("Memories · episodic", memoriesGroup.episodic, (r) => `${r.content} [${r.tier || "working"}]`);
  push("Skills/Procedures", skillsGroup, (r) => `${r.content} [${r.tier || "working"}]`);
  push(STATE_LABELS.relations, relations, (r) => `${r.source_name} —${r.relation}→ ${r.target_name}`);
  push(STATE_LABELS.contradictions, contradictions, (p) => `${p.evidence || p.id} [${p.topic_key || "общий"}]`);
  const text = lines.join("\n").slice(0, budget * 4);

  return {
    query: { entity: entityText, project },
    entities: entityIds,
    budgetTokens: budget,
    counts: {
      facts: facts.length, decisions: sections.decisions.length,
      tasks: sections.tasks.length, constraints: sections.constraints.length,
      knowledge: sections.knowledge.length, events: sections.events.length,
      relations: relations.length, contradictions: contradictions.length, files: filePaths.length,
      resources: resources.length, skills: skillsGroup.length,
      memories: memoriesGroup.semantic.length + memoriesGroup.episodic.length + factItems.length,
      layers: layerCounts,
    },
    facts: factItems,
    ...sections,
    relations,
    contradictions,
    files: filePaths,
    resources,
    memories: memoriesGroup,
    skills: skillsGroup,
    policy: policyLine,
    text,
  };
}

// Приоритет источника при дедупликации одинакового текста:
// 0 — корневой эталон (СОСТОЯНИЕ.md, ХАРНЕС.md, ...),
// 1 — вложенная копия (AGENTS.md), 2 — архив.
function sourceRank(source) {
  const s = String(source || "");
  if (s.startsWith("архив") || s.includes("/архивы/")) return 2;
  if (s.includes("/")) return 1;
  return 0;
}

// Поднять авторитетность того kind, про который явно спрашивают в запросе.
// «советы молтбук» -> advice должен быть не ниже rule, даже при authority=0.5.
function effectiveAuthority(kind, anchors) {
  const boost = {
    advice: ["advice"], rule: ["rule"], state: ["state"], journal: ["journal", "history"],
    path: ["path"], catalog: ["catalog"], report: ["report"], apk: ["apk"], trust: ["trust"],
  };
  for (const [k, trig] of Object.entries(boost)) {
    if (k === kind && trig.some((t) => anchors.includes(t))) return Math.max(1.0, AUTHORITY[kind] ?? 0.6);
  }
  return AUTHORITY[kind] ?? 0.6;
}

// Настоящий графовый обход в скоринге: от якорей запроса и чанков якорного
// пула за 2 перехода по graph-таблице. Раньше здесь был дешёвый proxy — один
// SQL на каждый чанк и только прямое попадание в исходник. Обход считается
// один раз на запрос; при пустом графе (холодный индекс без фактов) он
// детерминированно даёт 0 и не влияет на gold.
function graphReach(DB, anchors, chunkIds, depth = 2) {
  const reach = new Map();
  let frontier = [...new Set([...(Array.isArray(anchors) ? anchors : []),
    ...(Array.isArray(chunkIds) ? chunkIds : [])])].filter(Boolean);
  // Стартовые узлы — не графовая связь: в reach не кладём, иначе все чанки
  // якорного пула получили бы graph=1.0 и сдвинули скоринг при пустом графе.
  const seen = new Set(frontier);
  for (let d = 1; d <= Math.min(depth, 3) && frontier.length; d++) {
    const marks = frontier.map(() => "?").join(",");
    let rows;
    try {
      rows = DB.prepare(`SELECT source, target FROM graph
        WHERE source IN (${marks}) OR target IN (${marks})
        ORDER BY source, target LIMIT 200`).all(...frontier, ...frontier);
    } catch { break; }
    const next = [];
    for (const e of rows) {
      const s = String(e.source || ""), t = String(e.target || "");
      const other = seen.has(s) && !seen.has(t) ? t : (seen.has(t) && !seen.has(s) ? s : "");
      if (!other || seen.has(other)) continue;
      seen.add(other);
      reach.set(other, d);
      next.push(other);
    }
    frontier = next;
  }
  return reach;
}

// Первый переход даёт 0.65, второй 0.3, третий 0. Стартовые узлы не считаются.
function graphProximity(reach, chunkId) {
  const d = reach && reach.get(chunkId);
  if (d == null) return 0;
  return clamp(1 - d * 0.35);
}

function queryFts(DB, table, query, limit) {
  try {
    return DB.prepare(`SELECT chunk_id, bm25(${table}) AS score FROM ${table}
      WHERE ${table} MATCH ? ORDER BY score LIMIT ?`).all(query, limit);
  } catch { return []; }
}

// Near-duplicate: те же слова в том же порядке, но с другой пунктуацией,
// регистром или ё/е. Раньше дедуп бил только по точному sha текста, поэтому
// stale-копия с переформатированием занимала отдельное место в топе. Ключ
// консервативный — разные тексты не сливаются: порядок слов сохраняется.
export function nearDuplicateKey(text) {
  const norm = String(text || "").toLowerCase().replace(/ё/g, "е")
    .replace(/[^a-z0-9а-я\s]/gi, " ").replace(/\s+/g, " ").trim();
  return sha256(norm).slice(0, 16);
}

// --- Волна 3: entity-алиасы (уровень 0, только mode:"l0") ------------------
// Составной идентификатор запроса (plugin.sha256, runtime/report-dir, apk-45)
// режется на части; каждая часть прогоняется через analyze(), чтобы получить
// тот же лемматизированный якорь, что и в индексе. Дополнительной модели нет:
// используем уже посчитанные v4-якоря из той же БД.
function l0QueryEntities(anchors, useRaw, query) {
  const raw = useRaw ? rawIdentifiers(query).map((x) => String(x).toLowerCase()) : [];
  const parts = raw.flatMap((x) => x.split(/[^a-z0-9а-я]+/).filter(Boolean));
  const alias = parts.flatMap((p) => analyze(p).anchors);
  return [...new Set([...anchors, ...raw, ...alias])];
}

function l0Rerank(DB, query, anchors, useRaw, head, bonus) {
  const ents = l0QueryEntities(anchors, useRaw, query);
  if (!ents.length || !bonus) return head;
  let v4Anchors;
  try {
    v4Anchors = new Map(DB.prepare(`SELECT chunk_id, anchors FROM ${ANCHOR_FTS_V4}`).all()
      .map((r) => [r.chunk_id, String(r.anchors || "").toLowerCase()]));
  } catch { return head; } // старый индекс без v4-таблицы — честный fallback
  const out = head.map((h) => {
    const hay = v4Anchors.get(h.id) || "";
    const cover = ents.filter((e) => hay.includes(e)).length / ents.length;
    return { ...h, score: h.score + bonus * cover,
      why: { ...h.why, entity: Math.round(cover * 1000) / 1000 } };
  });
  out.sort((x, y) => y.score - x.score);
  return out;
}

// --- Диверсификация головы выдачи -------------------------------------------
// Pareto-правка: НЕ меняем score и не трогаем веса. В первых пяти позициях
// разрешаем не больше perSource чанков одного источника, остальные уходят в
// хвост в прежнем порядке. Зачем: большой документ (архитектура/советы) иначе
// занимал весь топ-5 и вытеснял маленькие живые доки, хотя вопрос был про них.
// Замер на живом индексе (113 gold / 30 held-out): perSource=2 даёт recall@5
// 0.611→0.735 и MRR 0.479→0.513, differential (точный чанк) остаётся 1.000.
// perSource=1 — это прежняя Волна 4 (mode:"wave4"), её оставляем как режим.
function diversifyBySource(head, limit, perSource = 2) {
  const headLen = Math.min(5, limit);
  if (!(perSource > 0) || head.length <= headLen) return head.slice(0, limit);
  const used = new Map();
  const picked = [];
  const rest = [];
  for (const h of head) {
    const n = used.get(h.source) || 0;
    if (picked.length < headLen && n >= perSource) { rest.push(h); continue; }
    used.set(h.source, n + 1);
    picked.push(h);
  }
  return picked.concat(rest).slice(0, limit);
}

// Главный поиск. Возвращает топ-чанки с весами и объяснением `why`.
export function recallDocs(DB, query, opts = {}) {
  // Read Boundaries: если во время чтения в БД пришла запись, пересчитываем
  // результат один раз. v3/legacy поведение от этого не меняется (epoch есть
  // и в старых БД, счётчик просто растёт).
  return withEpoch(DB, () => recallDocsOnce(DB, query, opts));
}

function recallDocsOnce(DB, query, opts = {}) {
  ensureCoreSchema(DB);
  const now = Date.now();
  const limit = Math.max(1, Math.min(opts.limit || 10, 20));
  const mode = MODES.includes(opts.mode) ? opts.mode : DEFAULT_MODE;
  // l0 — это legacy + один entity-бонус ПОСЛЕ скоринга. Базовая формула и
  // детерминированные слои поэтому остаются побайтно legacy-ными.
  const v4 = mode !== "legacy" && mode !== "l0" && mode !== "wave4";
  // Детерминированные улучшения Волны 2 работают и в legacy — DEFAULT_MODE
  // остаётся прежним, но tokenchars-якоря и бюджет теперь часть ядра.
  const wave2 = mode === "wave2" || mode === "legacy" || mode === "l0" || mode === "wave4";
  const a = analyze(query);
  const anchors = a.anchors;
  // Trigram-FTS по умолчанию связывает слова через AND: длинная фраза «как агент
  // должен пользоваться памятью» не находит ничего, пока не разобьём её на OR.
  // Слова короче 3 символов trigram не индексирует вовсе — отбрасываем.
  const trigramWords = String(query).toLowerCase().replace(/ё/g, "е")
    .replace(/[^a-z0-9а-я\s]/gi, " ").split(/\s+/)
    .filter((w) => w.length >= 3);
  const trigramQuery = trigramWords.map((w) => `"${w}"`).join(" OR ");
  // Сырые идентификаторы: в legacy/wave2 включены после того, как замер на
  // 113 gold / 30 held-out показал выигрыш (held-out top1 0.8→0.9). В v4/rrf
  // остаются opt-in — это режимы сравнения с прежним поведением.
  const useRaw = wave2 || (v4 && opts.rawIds === true);
  const qAnchors = useRaw ? [...new Set([...anchors, ...rawIdentifiers(query)])] : anchors;
  const anchorQuery = qAnchors.length ? qAnchors.map((x) => `"${x}"`).join(" OR ") : "";

  // Фиксированный пул НЕ зависит от limit: раньше было limit*3, из-за чего
  // recallDocs(limit=5) и (limit=12) scoring-или разные наборы (разный состав
  // anchor-баллов и дедупа), top-5 не был префиксом top-12, и memoryPack (пул
  // 12) терял найденное. Размер 15 = прежний пул при limit=5, на котором
  // тюнился recall@5, поэтому поведение поиска не меняется, а ранжирование
  // становится монотонным: top-N всегда префикс большего-N.
  const FTS_POOL = 15;
  // Якорный пул чуть шире текстового: g11/g17/g20 находили нужный источник
  // в FTS, но он не попадал в первые 15 якорей и выпадал из скоринга.
  // 18 — минимальное значение, при котором свежий и живой индексы одновременно
  // дают gold 0.95 при hard 1.000 (проверено на обеих БД).
  const ANCHOR_POOL = 18;
  // Диверсификация кандидатов: первые места в anchor_fts иногда занимают
  // несколько чанков одного источника (у `commit` — КАТАЛОГ_ПЕРЕДЕЛОК.md),
  // из-за чего эталон из ХАРНЕС.md выпадал за пределы пула. Берём не более
  // трёх чанков с одного источника, затем добираем до ANCHOR_POOL.
  // read-time anchor budget: сколько чанков одного источника может попасть
  // в якорный пул. 4 — замеренный минимум, при котором held-out recall5 стал
  // 1.000; opts.anchorBudget позволяет прогнать 1/2/5/6 без правки ядра.
  const ANCHOR_PER_SOURCE = Math.max(1, Math.min(6,
    Number.isFinite(opts.anchorBudget) ? opts.anchorBudget
      : (mode === "wave2" || mode === "legacy" || mode === "l0" || mode === "wave4"
            ? WAVE2_ANCHOR_PER_SOURCE : 3)));
  const textHits = queryFts(DB, "doc_fts", trigramQuery, FTS_POOL);
  const anchorTable = useRaw ? ANCHOR_FTS_V4 : "anchor_fts";
  let anchorHits = anchorQuery ? queryFts(DB, anchorTable, anchorQuery, ANCHOR_POOL * 3) : [];
  const getChunk = DB.prepare("SELECT * FROM doc_chunks WHERE id = ?");
  if (anchorHits.length) {
    const getSource = DB.prepare("SELECT source FROM doc_chunks WHERE id = ?");
    const perSource = new Map();
    const picked = [];
    for (const h of anchorHits) {
      const row = getSource.get(h.chunk_id);
      const source = row ? row.source : "";
      const used = perSource.get(source) || 0;
      if (used >= ANCHOR_PER_SOURCE) continue;
      perSource.set(source, used + 1);
      picked.push(h);
      if (picked.length >= ANCHOR_POOL) break;
    }
    anchorHits = picked;
  }
  // Обход графа один раз на запрос, а не SQL на каждый кандидат.
  // Стартовые узлы — не только якоря и чанки: если в запросе есть понятие
  // (модель, железо, идентификатор, дата), стартуем и от узла ent:*.
  // Так «Haru-4B» доходит до чанка, где FTS не совпал ни одним словом.
  const qEntities = extractEntities(query, { limit: 6 })
    .filter((e) => e.kind !== "tech")
    .map((e) => e.id);
  const graphReached = graphReach(DB, [...anchors, ...qEntities], anchorHits.map((h) => h.chunk_id));
  const byId = new Map();
  for (const h of textHits) {
    const c = getChunk.get(h.chunk_id);
    if (c) byId.set(c.id, { chunk: c, textScore: normalizeBm25(h.score), anchorScore: 0 });
  }
  for (const h of anchorHits) {
    const cur = byId.get(h.chunk_id);
    const sc = normalizeBm25(h.score);
    if (cur) cur.anchorScore = sc;
    else {
      const c = getChunk.get(h.chunk_id);
      if (c) byId.set(c.id, { chunk: c, textScore: 0, anchorScore: sc });
    }
  }

  const scope = opts.scope || null; // 'rule' | 'state' | ... или массив
  // Самообучение: если агент ранее подтвердил полезность чанка для этого же
  // запроса — слегка поднимаем его. Эффект мягкий (≤6%), чтобы не сломать gate.
  const feedback = new Map();
  try {
    const qsha = sha256(String(query).toLowerCase().trim()).slice(0, 16);
    for (const r of DB.prepare("SELECT chunk_id, weight FROM memory_feedback WHERE query_sha=?").all(qsha)) {
      feedback.set(r.chunk_id, r.weight);
    }
  } catch { /* таблица ещё не создана — нормально */ }

  // Полезность Q и наблюдения — только в явных v4/wave2. В legacy читаются
  // дешёвые детерминированные слои (utilityStats/sourceCount), но НЕ Q/UCB:
  // ранжирование не зависит от исходов обучения, fallback остаётся стабильным.
  const utility = v4 ? utilityMap(DB) : new Map();
  const utilityStats = wave2 ? utilityStatsMap(DB) : new Map();
  const totalUses = wave2 ? [...utilityStats.values()].reduce((s, x) => s + x.uses, 0) : 0;
  // UCB — только явный opt-in: в legacy он менял бы ранжирование после
  // learnOutcome и ломал гарантию «legacy не зависит от обучения».
  const ucbW = mode === "wave2"
    ? (Number.isFinite(opts.ucbBonus) ? opts.ucbBonus : WAVE2_UCB)
    : 0;
  const observations = v4 ? observationMap(DB, qAnchors) : new Map();
  const textRanks = mode === "rrf" ? rrfRank(textHits) : null;
  const anchorRanks = mode === "rrf" ? rrfRank(anchorHits) : null;
  const sourceCount = new Map();
  // Волна 2: evidence-бонус работает и в legacy — раньше sourceCount считался
  // только в v4, поэтому legacy получал нулевой бонус даже при явном весе.
  if (v4 || wave2) {
    for (const item of byId.values()) {
      const s = item.chunk.source;
      sourceCount.set(s, (sourceCount.get(s) || 0) + 1);
    }
  }

  const results = [];
  for (const item of byId.values()) {
    const c = item.chunk;
    if (scope) {
      const kinds = Array.isArray(scope) ? scope : [scope];
      if (!kinds.includes(c.kind)) continue;
    }
    if (opts.as_of != null && c.created > opts.as_of) continue;
    const authority = effectiveAuthority(c.kind, anchors);
    const graph = graphProximity(graphReached, c.id);
    const recency = recencyOf(c.created, now);
    const trust = trustMultiplier(c.source, c.source, anchors);
    const fb = feedback.get(c.id) || 0;
    const fbMul = 1 + 0.06 * Math.max(-0.5, Math.min(1, fb));
    // Явный kind-якорь ("советы" -> advice, "правило" -> rule) — это более
    // сильный сигнал, чем случайное упоминание того же слова в другом источнике.
    // Без порога каталог/бенчмарк перебивают сам MOLTBOOK_ADVICE.md: gold g04/g14
    // выпадали из топ-5. Порог поднимает MRR 0.520 -> 0.553 при том же recall@5.
    const anchorScore = Math.max(item.anchorScore, anchors.includes(c.kind) ? 0.85 : 0);
    const sim =
      (W.bm25text * item.textScore +
       W.bm25anchor * anchorScore +
       W.graph * graph +
       W.authority * authority +
       W.recency * recency) * trust * fbMul;
    let score = sim;
    let q = 0.5;
    if (mode === "rrf") {
      // Reciprocal Rank Fusion: складываем ранги двух независимых списков,
      // а не сырые bm25 (разные шкалы и плотность у trigram/unicode61).
      const rrf = (textRanks.get(c.id) || 0) + (anchorRanks.get(c.id) || 0);
      score = clamp(rrf * 30) * trust * fbMul;
    } else if (v4 && utility.has(c.id)) {
      q = clamp(Number(utility.get(c.id)));
      // Non-parametric utility (MemRL/MEMOIR): (1−λ)·sim + λ·Q.
      // Применяется ТОЛЬКО к чанкам с реальным исходом. На холодном старте
      // Q-часть равна нулю (остальные надбавки v4/legacy описаны ниже).
      score = (1 - UTILITY_LAMBDA) * sim + UTILITY_LAMBDA * q;
    }
    // Read-time evidence chain + UCB. Волна 2 включается и в legacy: это
    // детерминированные надбавки к FTS5, не LLM и не новая модель.
    if (v4 || wave2) {
      const siblings = Math.max(0, (sourceCount.get(c.source) || 1) - 1);
      const evidenceW = Number.isFinite(opts.evidenceBonus)
        ? opts.evidenceBonus : (wave2 ? WAVE2_EVIDENCE : 0);
      score += evidenceW * clamp(siblings / 3);
      if (ucbW > 0) {
        // UCB1: неизведанные чанки получают бонус, но он убывает по мере
        // накопления исходов. totalUses=0 → все получают одинаково, порядок
        // не меняется (гарантия холодного старта).
        const st = utilityStats.get(c.id);
        const uses = st ? st.uses : 0;
        score += ucbW * Math.sqrt(Math.log(1 + totalUses) / (1 + uses));
      }
      for (const [topic, weight] of observations) {
        if (c.text.toLowerCase().includes(topic.toLowerCase())) {
          score += OBSERVATION_BONUS * weight;
          break;
        }
      }
    }
    results.push({
      id: c.id, source: c.source, heading: c.heading, kind: c.kind,
      line_from: c.line_from, line_to: c.line_to, text: c.text,
      score: Math.round(score * 10000) / 10000,
      why: {
        text: Math.round(item.textScore * 1000) / 1000,
        anchor: Math.round(anchorScore * 1000) / 1000,
        graph: Math.round(graph * 1000) / 1000,
        authority, recency: Math.round(recency * 1000) / 1000, trust, feedback: fb,
        anchors: anchors.filter((x) => c.anchors.split(" ").includes(x)),
        sim: Math.round(sim * 10000) / 10000,
        mode, utility: v4 ? Math.round(q * 1000) / 1000 : undefined,
        evidence: v4 ? Math.max(0, (sourceCount.get(c.source) || 1) - 1) : undefined,
      },
    });
  }
  results.sort((x, y) => y.score - x.score);
  // Дедупликация: один и тот же текст из рабочих доков и их архивных копий
  // занимал два места в топе. Оставляем первый (он уже отсортирован по score).
  // При почти равном score порядок дедупа решал случайно: живой индекс иногда
  // оставлял stale-копию вместо эталона, из-за чего g02/g06 выпадали из топ-5.
  // Дедуп обязан выбирать канонический источник.
  const seenText = new Map();
  const dedup = [];
  for (const r of results) {
    const key = nearDuplicateKey(r.text);
    const at = seenText.get(key);
    if (at === undefined) {
      seenText.set(key, dedup.length);
      dedup.push(r);
    } else if (sourceRank(r.source) < sourceRank(dedup[at].source)) {
      dedup[at] = r; // заменяем stale-копию на корневой источник
    }
  }
  // Замена дубля на канонический источник меняет score элемента, поэтому после
  // дедупа порядок обязан быть пересобран: иначе топ-N берёт старые позиции
  // и ранжирование перестаёт быть монотонным (живой p06: 0.4396 → 0.6940).
  dedup.sort((x, y) => y.score - x.score);
  // Волна 3: entity-слой применяется к голове ПОСЛЕ дедупа. 20 — тот же потолок,
  // на котором мерился прототип, поэтому mode:"l0" = legacy + один бонус,
  // а дефолтный legacy-путь не меняется вообще.
  if (mode === "l0" || mode === "wave4") {
    const head = l0Rerank(DB, query, anchors, useRaw, dedup.slice(0, 20), L0_ENTITY_BONUS);
    // l0 — это legacy + entity-бонус, поэтому диверсификация та же (2 на
    // источник), иначе «l0 без entity» перестаёт совпадать с legacy.
    return diversifyBySource(head, limit, mode === "wave4" ? 1 : 2);
  }
  // Дефолт: не больше двух чанков одного источника в голове. opt-out —
  // opts.perSource <= 0 (нужен замерам и точному чанк-поиску).
  const perSource = Number.isFinite(opts.perSource) ? Math.max(0, opts.perSource) : 2;
  return diversifyBySource(dedup, limit, perSource);
}

// Упаковка контекста в бюджет токенов по секциям. Главный инструмент агента.
export function memoryPack(DB, query, opts = {}) {
  ensureCoreSchema(DB);
  const budget = Math.max(256, Math.min(opts.budgetTokens || 2048, 8192));
  const want = Math.max(1, Math.min(opts.limit || 12, 20));
  // Пул кандидатов НЕ должен зависеть от того, сколько чанков мы потом уложим
  // в пак. Раньше recallDocs(limit=6) и recallDocs(limit=12) возвращали разные
  // наборы (FTS5 OR-запрос выбирает разный пул), из-за чего адаптивный пак
  // терял gold-источник при том же запросе. Берём стабильные 12 и режем потом.
  const docHits = recallDocs(DB, query, {
    limit: Math.max(want, 12), scope: opts.scope, as_of: opts.as_of, mode: opts.mode,
  });
  // Временны́е факты живут в отдельной таблице. Добавляем их в общий пул только
  // при явном совпадении с запросом; на старых 40 gold фактов нет, поэтому их
  // поведение не меняется. as_of честно переключает активное/архивное окно.
  const factHits = opts.facts === false ? [] : recallFacts(DB, query, {
    limit: Math.max(1, Math.min(want, 6)), as_of: opts.as_of,
  }).map((f) => ({
    id: f.id, source: f.id, heading: f.topic_key, kind: "fact",
    line_from: f.valid_from, line_to: f.invalid_at || 0, text: f.content,
    score: f.score, why: { ...f.why, fact: true },
  }));
  const hits = [...docHits, ...factHits].sort((a, b) => b.score - a.score);
  // Записи из разговорного слоя — отдельный, более слабый по доказательности
  // пул: идут после документов, чтобы не вытеснять цитаты из бюджета.
  const extraHits = (Array.isArray(opts.extraHits) ? opts.extraHits : [])
    .filter((h) => h && h.text)
    .sort((a, b) => (Number(b.score) || 0) - (Number(a.score) || 0));
  const sections = [
    ["rule", "ПРАВИЛА"], ["state", "СОСТОЯНИЕ"], ["journal", "ИСТОРИЯ"],
    ["path", "ПУТИ"], ["catalog", "КАТАЛОГ"], ["advice", "ДАННЫЕ/СОВЕТЫ"],
    ["memory", "ЗАПИСИ"], ["doc", "ДОКУМЕНТЫ"],
  ];
  const kindToTitle = new Map(sections);
  // ПАКУЕМ В ПОРЯДКЕ SCORE: самый релевантный чанк гарантированно попадёт в бюджет.
  // Раньше секции шли в фиксированном порядке (rule→state→…), из-за чего крупный
  // чанк из ПРАВИЛ съедал бюджет, а нужный ответ из ИСТОРИИ отрезался.
  const ordered = hits.slice().sort((a, b) => b.score - a.score).concat(extraHits);
  // Сколько примерно токенов: 1 токен ≈ 4 символа (кириллица консервативно).
  let used = 0;
  const out = [];
  const packedSources = new Set();
  const issued = []; // v5: receipt — какие чанки реально отданы модели
  let packedCount = 0;
  let curTitle = "";
  let buf = [];
  const flush = () => { if (buf.length > 1) out.push(buf.join("\n")); buf = []; };
  for (const h of ordered.slice(0, want + extraHits.length)) {
    const est = Math.ceil((h.text.length + h.source.length + 40) / 4);
    if (used + est > budget) continue; // не break: следующий чанк может быть короче
    used += est;
    packedCount++;
    packedSources.add(h.source);
    issued.push({
      id: String(h.id || `${h.source}:${h.line_from}`),
      sha: sha256(String(h.text || "")).slice(0, 16),
      source: h.source, line_from: h.line_from, line_to: h.line_to,
    });
    const title = kindToTitle.get(h.kind) || "ДОКУМЕНТЫ";
    if (title !== curTitle) { flush(); curTitle = title; buf = [`## ${title}`]; }
    buf.push(`### ${h.source} :: ${h.heading} (${h.line_from}-${h.line_to}) [score ${h.score}]`);
    buf.push(h.text);
    buf.push(`> why: ${JSON.stringify(h.why)}`);
  }
  flush();
  // v5: сохраняем receipt выданного набора, чтобы learnOutcome мог отличить
  // реально показанную моделью цитату от достроенной. Запись необязательна
  // для самой выдачи — при сбое пак остаётся прежним, просто без verify.
  const at = Date.now();
  const qsha = sha256(String(query || "").toLowerCase().trim()).slice(0, 16);
  let packId = "";
  try {
    packId = `pack-${sha256(qsha + "|" + issued.map((x) => x.id).join(",") + "|" + at).slice(0, 16)}`;
    DB.prepare(`INSERT OR IGNORE INTO memory_pack_receipt(pack_id, query_sha, ids, at)
      VALUES (?, ?, ?, ?)`).run(packId, qsha, JSON.stringify(issued), at);
    const n = Number(DB.prepare("SELECT count(*) n FROM memory_pack_receipt").get().n);
    if (n > 1000) {
      DB.prepare(`DELETE FROM memory_pack_receipt WHERE pack_id IN
        (SELECT pack_id FROM memory_pack_receipt ORDER BY at DESC LIMIT -1 OFFSET 500)`).run();
    }
  } catch { packId = ""; }
  return {
    query, budgetTokens: budget, usedTokensEstimate: used,
    packed: out.join("\n\n"), chunks: packedCount,
    sources: [...packedSources],
    topScore: hits.length ? hits[0].score : 0,
    index_sha: indexSha(DB), at, pack_id: packId, issued,
  };
}

export function indexSha(DB) {
  try {
    const rows = DB.prepare("SELECT path, sha FROM doc_sources ORDER BY path").all();
    return sha256(JSON.stringify(rows)).slice(0, 16);
  } catch { return ""; }
}

// Настоящий обход графа: от правила к подтверждающему коммиту и обратно.
/**
 * Полный снимок графа для визуализации. `followThread` даёт только окрестность
 * одного узла, а карту связей надо показать целиком. Ограничение super limited:
 * экран читают глазами, а не скроллом, — 200 рёбер хватает, остальное не рисуем.
 */
export function graphSnapshot(DB, limit = 200) {
  const n = Math.max(1, Math.min(500, Number(limit) || 200));
  const rows = DB.prepare(
    "SELECT source, target, relation FROM graph ORDER BY source, target LIMIT ?",
  ).all(n);
  const nodes = new Set();
  const edges = rows.map((r) => {
    nodes.add(r.source);
    nodes.add(r.target);
    return { from: r.source, to: r.target, relation: r.relation || "related" };
  });
  // Сколько всего, а не только в срезе: карта рисует limit рёбер, и без этих
  // чисел подпись «связей 200» читалась как «в памяти всего 200 связей».
  const totalEdges = DB.prepare("SELECT COUNT(*) c FROM graph").get().c;
  const totalNodes = DB.prepare(
    "SELECT COUNT(*) c FROM (SELECT source AS n FROM graph UNION SELECT target AS n FROM graph)",
  ).get().c;
  return { nodes: [...nodes].sort(), edges, total_nodes: totalNodes, total_edges: totalEdges };
}

export function followThread(DB, node, depth = 2) {
  const out = [];
  const seen = new Set([node]);
  let frontier = [node];
  for (let d = 0; d < Math.min(depth, 4); d++) {
    const next = [];
    for (const n of frontier) {
      const edges = DB.prepare("SELECT source, target, relation FROM graph WHERE source = ? OR target = ? LIMIT 20").all(n, n);
      for (const e of edges) {
        const other = e.source === n ? e.target : e.source;
        if (seen.has(other)) continue;
        seen.add(other);
        out.push({ from: n, to: other, relation: e.relation, depth: d + 1 });
        next.push(other);
      }
    }
    frontier = next;
  }
  return out;
}

// ---- Управление записью: staged → approve → audit → rollback ----------------

export function ingest(DB, args, provenanceModule) {
  const content = String(args.content || "").trim();
  if (!content) throw new Error("content required");
  const prov = provenanceModule ? provenanceModule.normalizeProvenance(args.provenance) : String(args.provenance || "unknown");
  const id = args.id || `stage-${sha256(content).slice(0, 16)}`;
  const sha = sha256(content);
  const kind = args.kind === "fact" ? "fact" : "doc";
  const topicKey = String(args.topic_key || "").trim();
  if (kind === "fact" && !topicKey) throw new Error("topic_key required for fact");
  const validFrom = Number.isFinite(args.valid_from) ? Number(args.valid_from) : Date.now();
  const confidence = clamp(Number.isFinite(args.confidence) ? Number(args.confidence) : 0.5);
  const links = Array.isArray(args.links) ? args.links : [];
  const project = String(args.project || "").trim();
  const tags = Array.isArray(args.tags) ? args.tags.join(",") : String(args.tags || "");
  ensureCoreSchema(DB);
  DB.prepare(`INSERT INTO memory_staged
    (id, content, sha, provenance, at, kind, topic_key, valid_from, confidence, reason, links, project, tags)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(id) DO UPDATE SET content=excluded.content, sha=excluded.sha,
      provenance=excluded.provenance, at=excluded.at, kind=excluded.kind,
      topic_key=excluded.topic_key, valid_from=excluded.valid_from,
      confidence=excluded.confidence, reason=excluded.reason, links=excluded.links,
      project=excluded.project, tags=excluded.tags`)
    .run(id, content, sha, prov, Date.now(), kind, topicKey, validFrom, confidence,
      String(args.reason || ""), JSON.stringify(links), project, tags);
  const auto = provenanceModule ? provenanceModule.autoApplyable(prov) : false;
  return { id, sha, provenance: prov, staged: true, auto_applyable: auto,
    kind, topic_key: topicKey, links: links.length };
}

// “Commit сессии” — одна команда: дельта сессии превращается в staged-запись
// со стабильным id (content+project+topic_key), поэтому повторный коммит того
// же текста обновляет строку, а не плодит копии. Staged only: памятью это
// станет только после approve.
export function commitSession(DB, args = {}, provenanceModule = null) {
  const a = args || {};
  const summary = String(a.summary || "").trim();
  const project = String(a.project || "").trim();
  const topicKey = String(a.topic_key || "").trim();
  const kind = a.kind === "fact" ? "fact" : "doc";
  if (kind === "fact" && !topicKey) {
    throw new Error("memory_commit_session: kind=fact requires topic_key");
  }
  // Пустые секции не попадают в текст и порядок фиксирован: один и тот же
  // вход обязан давать один и тот же id, иначе дедуп не работает.
  const sections = [];
  if (summary) sections.push("## Summary\n" + summary);
  const groups = [
    ["Decisions", a.decisions], ["Facts", a.facts],
    ["Lessons", a.lessons], ["Next", a.next_steps],
  ];
  for (const [title, items] of groups) {
    const lines = (Array.isArray(items) ? items : [])
      .map((s) => String(s || "").trim()).filter(Boolean);
    if (lines.length) sections.push("## " + title + "\n" + lines.map((s) => "- " + s).join("\n"));
  }
  const content = sections.join("\n\n");
  if (!content) throw new Error("memory_commit_session: content is empty (summary/decisions/facts/lessons/next_steps)");
  const dedup = sha256(content + "\n" + project + "\n" + topicKey);
  const id = "stage:session:" + dedup.slice(0, 16);
  const staged = ingest(DB, {
    content, id, kind, topic_key: topicKey, project,
    tags: Array.isArray(a.tags) ? a.tags : [],
    provenance: String(a.provenance || "own-runtime"),
    reason: "session-commit",
    links: Array.isArray(a.links) ? a.links : [],
  }, provenanceModule);
  return {
    ok: true, staged: true, auto_applyable: staged.auto_applyable,
    id: staged.id, sha: staged.sha, kind: staged.kind,
    dedup_key: id, content_preview: content.length > 240 ? content.slice(0, 240) + "…" : content,
  };
}

// Очередь staged: между ingest/commit_session и approve оператору нужен
// обзор — что лежит, от кого, по какому проекту и сколько ждёт. Без списка
// id одобряемой записи приходилось помнить наизусть.
export function listStaged(DB, args = {}) {
  ensureCoreSchema(DB);
  const limit = Math.max(1, Math.min(100, Number(args.limit) || 20));
  const rows = DB.prepare(`SELECT id, kind, project, tags, provenance, reason,
    at, sha, content FROM memory_staged ORDER BY at DESC LIMIT ${limit}`).all();
  const total = Number(DB.prepare("SELECT count(*) n FROM memory_staged").get().n);
  return {
    ok: true, total, count: rows.length,
    items: rows.map((r) => ({
      id: r.id,
      kind: r.kind || "doc",
      project: r.project || "",
      tags: r.tags || "",
      provenance: r.provenance || "unknown",
      reason: r.reason || "",
      at: r.at,
      sha: r.sha,
      auto_applyable: isOwnProvenance(r.provenance),
      chars: String(r.content || "").length,
      preview: String(r.content || "").replace(/\s+/g, " ").trim().slice(0, 180),
    })),
  };
}

// Отклонить staged-запись: не «молча удалить», а аудит + снимок, поэтому
// memory_rollback по audit_id вернёт её в очередь. rejected_by обязателен и
// сверяется с MCP_OPERATOR_ID на уровне сервера, как у approve.
export function rejectStaged(DB, id, rejectedBy = "operator", reason = "") {
  ensureCoreSchema(DB);
  const row = DB.prepare("SELECT * FROM memory_staged WHERE id = ?").get(id);
  if (!row) throw new Error("staged memory not found: " + id);
  const who = String(rejectedBy || "").trim();
  if (!who) throw new Error("staged reject: rejected_by required");
  const auditId = `audit-${sha256(id + Date.now()).slice(0, 16)}`;
  const at = Date.now();
  DB.exec("BEGIN");
  try {
    writeAudit(DB, auditId, "staged-reject", id, row.sha || "", String(reason || ""), at, who);
    DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
      .run(auditId, JSON.stringify({ stagedReject: true, staged: row }));
    DB.prepare("DELETE FROM memory_staged WHERE id = ?").run(id);
    bumpEpoch(DB);
    DB.exec("COMMIT");
  } catch (e) {
    DB.exec("ROLLBACK");
    throw e;
  }
  return { rejected: true, id, audit_id: auditId, sha: row.sha || "", kind: row.kind || "doc" };
}

export function approve(DB, id, approvedBy = "operator", reason = "", opts = {}) {
  ensureCoreSchema(DB);
  const row = DB.prepare("SELECT * FROM memory_staged WHERE id = ?").get(id);
  if (!row) throw new Error("staged memory not found: " + id);

  // v5: approve — настоящий гейт, а не формальная галочка. Раньше provenance и
  // auto_applyable только возвращались вызывающему: инжектированная модель с
  // токеном MCP могла сама approve внешний текст. Внешний/unknown источник
  // требует явного opts.externalApproval=true и непустой подписи.
  if (!String(approvedBy || "").trim()) throw new Error("approve: approved_by required");
  if (!isOwnProvenance(row.provenance) && opts.externalApproval !== true) {
    throw new Error("approve: external/unknown provenance requires externalApproval=true: " +
      String(row.provenance || "unknown"));
  }

  // Необязательный held-out gate: baseline меряем ДО коммита, иначе rollback
  // нечего сравнивать. По умолчанию opts.gate !== true — путь байтно прежний.
  const gateOn = opts && opts.gate === true;
  const gateSuite = String((opts && opts.suite) || "core");
  const gateGold = gateOn ? (Array.isArray(opts.gold) ? opts.gold : []) : [];
  if (gateOn && !gateGold.length) throw new Error("approve gate: gold required");
  const gateBaseline = gateOn
    ? (Number.isFinite(opts.baseline) ? Number(opts.baseline)
      : runBench(DB, gateSuite + "-pre", heldoutSubset(gateGold), { scope: opts.scope, index_sha: opts.index_sha }).recall5)
    : null;

  const auditId = `audit-${sha256(id + Date.now()).slice(0, 16)}`;
  const at = Date.now();
  if (row.kind === "fact") {
    let superseded = [];
    DB.exec("BEGIN");
    try {
      superseded = DB.prepare(
        "SELECT id FROM memory_fact WHERE topic_key=? AND invalid_at IS NULL ORDER BY valid_from DESC",
      ).all(row.topic_key);
      for (const old of superseded) {
        DB.prepare("UPDATE memory_fact SET invalid_at=?, reason=? WHERE id=?")
          .run(at, "superseded by " + id, old.id);
      }
      DB.prepare(`INSERT INTO memory_fact
        (id, topic_key, content, sha, provenance, valid_from, invalid_at,
         confidence, reason, created, approved_by, audit_id)
        VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)`)
        .run(row.id, row.topic_key, row.content, row.sha, row.provenance,
          row.valid_from || at, row.confidence, row.reason || reason, row.at, approvedBy, auditId);
      for (const link of parseLinks(row.links)) {
        const target = String(link.target || link.id || "");
        const relation = String(link.relation || "related");
        if (!target) continue;
        const evidence = String(link.evidence || reason || "");
        DB.prepare(`INSERT OR REPLACE INTO memory_fact_link
          (fact_id, target, relation, evidence, at) VALUES (?, ?, ?, ?, ?)`)
          .run(row.id, target, relation, evidence, at);
        DB.prepare(`INSERT OR REPLACE INTO graph(source, target, relation, evidence)
          VALUES (?, ?, ?, ?)`).run(row.id, target, relation, evidence);
      }
      // Мост к слою понятий: факт про Haru-4B должен находиться тем же
      // обходом, что и запись/чанк про него. Раньше связь была только через
      // явные links, которые никто не заполнял.
      linkEntities(DB, row.id, row.content + " " + row.topic_key, { at });
      writeAudit(DB, auditId, "approve-fact", id, row.sha, reason || row.reason, at, approvedBy);
      DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
        .run(auditId, JSON.stringify({ staged: row, previous: superseded.map((x) => x.id) }));
      DB.prepare("DELETE FROM memory_staged WHERE id = ?").run(id);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    const applied = { approved: true, id, sha: row.sha, audit_id: auditId, kind: "fact",
      topic_key: row.topic_key, superseded: superseded.length };
    return withApproveGate(DB, applied, gateOn, gateSuite, gateGold, gateBaseline, opts);
  }
  // doc-запись — это память, а не отметка в аудите. Раньше approve стирал
  // staged и ничего не создавал: memory_ingest/memory_commit_session после
  // одобрения пропадали молча. Теперь одна транзакция: строка в memories,
  // авто-рёбра (файлы/теги/похожие/понятия), явные links в граф.
  const docType = row.reason === "session-commit" ? "session" : "note";
  const docTags = String(row.tags || "");
  const docLayer = memoryLayer({ type: docType, tags: docTags });
  DB.exec("BEGIN");
  try {
    const prev = DB.prepare("SELECT * FROM memories WHERE id=?").get(id);
    DB.prepare(`INSERT OR REPLACE INTO memories
      (id, content, type, tags, project, created, provenance, modality, doubt,
       topic_key, slot_value, tier, layer)
      VALUES (?, ?, ?, ?, ?, ?, ?, 'observed', '', ?, '', 'working', ?)`)
      .run(id, row.content, docType, docTags, String(row.project || ""), at,
        row.provenance, row.topic_key || "", docLayer);
    // Повторный approve не должен воскрешать вытесненную запись: INSERT OR
    // REPLACE обнуляет эти поля, поэтому переносим их явно (как store).
    if (prev && prev.superseded_by) {
      DB.prepare("UPDATE memories SET superseded_by=?, superseded_at=? WHERE id=?")
        .run(prev.superseded_by, prev.superseded_at, id);
    }
    autoLinkMemory(DB, { id, content: row.content, tags: docTags, project: row.project || "" });
    linkEntities(DB, id, row.content + " " + String(row.topic_key || ""), { at });
    for (const link of parseLinks(row.links)) {
      const target = String(link.target || link.id || "");
      if (!target) continue;
      DB.prepare(`INSERT OR REPLACE INTO graph(source, target, relation, evidence)
        VALUES (?, ?, ?, ?)`).run(id, target, String(link.relation || "related"),
        String(link.evidence || reason || ""));
    }
    writeAudit(DB, auditId, "approve", id, row.sha, reason, at, approvedBy);
    DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
      .run(auditId, JSON.stringify({ appliedDoc: true, staged: row, previous: prev || null }));
    DB.prepare("DELETE FROM memory_staged WHERE id = ?").run(id);
    bumpEpoch(DB);
    DB.exec("COMMIT");
  } catch (e) {
    DB.exec("ROLLBACK");
    throw e;
  }
  const applied = { approved: true, id, sha: row.sha, audit_id: auditId, kind: "doc",
    applied: true, type: docType, project: String(row.project || "") };
  return withApproveGate(DB, applied, gateOn, gateSuite, gateGold, gateBaseline, opts);
}

// Добавочная обёртка: gate не меняет форму ответа без opts.gate.
function withApproveGate(DB, applied, gateOn, suite, gold, baseline, opts) {
  if (!gateOn) return applied;
  const maxDrop = Number.isFinite(opts.maxDrop) ? Number(opts.maxDrop) : 0.02;
  const gate = runHeldoutGate(DB, suite, gold, {
    scope: opts.scope,
    baseline,
    maxDrop,
    autoRollback: opts.autoRollback === true,
    audit_id: applied.audit_id,
    index_sha: opts.index_sha,
  });
  return { ...applied, gate };
}

export function rollback(DB, auditId, approvedBy = "system") {
  ensureCoreSchema(DB);
  const who = String(approvedBy || "system");
  const snap = DB.prepare("SELECT payload FROM memory_snapshot WHERE audit_id = ?").get(auditId);
  if (!snap) throw new Error("audit snapshot not found: " + auditId);
  const saved = JSON.parse(snap.payload);
  const row = saved && saved.staged ? saved.staged : saved;
  // Отклонённая staged-запись: возвращаем её в очередь ровно как была.
  if (saved && saved.stagedReject) {
    const st = saved.staged || {};
    const at = Date.now();
    DB.exec("BEGIN");
    try {
      DB.prepare(`INSERT OR REPLACE INTO memory_staged
        (id, content, sha, provenance, at, kind, topic_key, valid_from, confidence,
         reason, links, project, tags, agent_id)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
        .run(String(st.id || ""), String(st.content || ""), String(st.sha || ""),
          String(st.provenance || "unknown"), Number(st.at) || at, String(st.kind || "doc"),
          String(st.topic_key || ""), st.valid_from == null ? null : Number(st.valid_from),
          Number.isFinite(st.confidence) ? Number(st.confidence) : 0.5,
          String(st.reason || ""), String(st.links || "[]"), String(st.project || ""),
          String(st.tags || ""), String(st.agent_id || ""));
      writeAudit(DB, `rollback-${auditId}`, "rollback-staged-reject", String(st.id || ""),
        String(st.sha || ""), "compensating rollback of " + auditId, at, who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return { rolled_back: true, audit_id: auditId, restored: String(st.id || ""), kind: "staged" };
  }
  // Принятая консолидация: откат возвращает прежний tier. Строка не удаляется.
  if (saved && saved.consolidation) {
    const c = saved.consolidation;
    const tier = normalizeTier(c.tier || "working");
    const at = Date.now();
    DB.exec("BEGIN");
    try {
      DB.prepare("UPDATE memories SET tier=? WHERE id=?").run(tier, c.id);
      writeAudit(DB, `rollback-${auditId}`, "rollback-consolidation", c.id, "",
        "compensating rollback of " + auditId, at, who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return { rolled_back: true, audit_id: auditId, restored: c.id, kind: "consolidation", tier };
  }
  // Принятое противоречие разговорного слоя: откат возвращает старую запись в
  // активную выдачу. Строка памяти не удаляется — снимается только вытеснение.
  if (saved && saved.memory && saved.source) {
    const at = Date.now();
    DB.exec("BEGIN");
    try {
      DB.prepare("UPDATE memories SET superseded_by='', superseded_at=0 WHERE id=? AND superseded_by=?")
        .run(saved.memory.id, saved.source);
      writeAudit(DB, `rollback-${auditId}`, "rollback-memory-proposal", saved.memory.id,
        sha256(String(saved.memory.content || "")).slice(0, 16),
        "compensating rollback of " + auditId, at, who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return { rolled_back: true, audit_id: auditId, restored: saved.memory.id, kind: "memory" };
  }
  // Авто-политика вытесняет факт (дубль/проигравшее противоречие) без удаления:
  // снимок хранит прежние invalid_at/reason/superseded_by. Откат возвращает
  // окно действия ровно таким, каким оно было.
  if (saved && saved.factInvalidation) {
    const fi = saved.factInvalidation;
    const at = Date.now();
    DB.exec("BEGIN");
    try {
      for (const p of fi.previous || []) {
        DB.prepare(`UPDATE memory_fact SET invalid_at=?, reason=?, superseded_by=? WHERE id=?`)
          .run(p.invalid_at == null ? null : p.invalid_at, p.reason || "", p.superseded_by || "", p.id);
      }
      writeAudit(DB, `rollback-${auditId}`, "rollback-fact-invalidation", fi.ids.join(","), "",
        "compensating rollback of " + auditId, at, who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return {
      rolled_back: true, audit_id: auditId, restored: (fi.ids || []).join(","),
      kind: "fact-invalidation",
    };
  }
  if (row.kind === "fact") {
    DB.exec("BEGIN");
    try {
      DB.prepare("DELETE FROM memory_fact WHERE id = ?").run(row.id);
      for (const prevId of saved.previous || []) {
        DB.prepare("UPDATE memory_fact SET invalid_at=NULL, reason='' WHERE id=?").run(prevId);
      }
      DB.prepare("DELETE FROM memory_fact_link WHERE fact_id = ?").run(row.id);
      DB.prepare("DELETE FROM graph WHERE source = ?").run(row.id);
      DB.prepare(`INSERT INTO memory_staged
        (id, content, sha, provenance, at, kind, topic_key, valid_from, confidence, reason, links)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET content=excluded.content, sha=excluded.sha,
          provenance=excluded.provenance, at=excluded.at, kind=excluded.kind,
          topic_key=excluded.topic_key, valid_from=excluded.valid_from,
          confidence=excluded.confidence, reason=excluded.reason, links=excluded.links`)
        .run(row.id, row.content, row.sha, row.provenance, row.at, row.kind,
          row.topic_key, row.valid_from, row.confidence, row.reason, row.links);
      // v4: аудит append-only. Вместо тихого удаления пишем компенсирующую
      // запись — цепочка hash-chain остаётся непрерывной и проверяемой.
      writeAudit(DB, `rollback-${auditId}`, "rollback", row.id, row.sha,
        "compensating rollback of " + auditId, Date.now(), who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return { rolled_back: true, audit_id: auditId, restored: row.id, sha: row.sha, kind: "fact" };
  }
  // Новый approve(doc) материализует память. Откат снимает её и возвращает
  // staged в прежнем виде, включая project/tags, а прежнюю запись (если была)
  // восстанавливает как была — иначе откат оставлял бы применённую строку.
  if (saved && saved.appliedDoc) {
    const at = Date.now();
    DB.exec("BEGIN");
    try {
      DB.prepare("DELETE FROM memories WHERE id=?").run(row.id);
      DB.prepare("DELETE FROM graph WHERE source=?").run(row.id);
      try { DB.prepare("DELETE FROM terms WHERE memory_id=?").run(row.id); } catch { /* terms живёт в memory.js */ }
      if (saved.previous) {
        const p = saved.previous;
        DB.prepare(`INSERT OR REPLACE INTO memories
          (id, content, type, tags, project, created, provenance, modality, doubt,
           topic_key, slot_value, tier, layer, superseded_by, superseded_at)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
          .run(p.id, p.content, p.type, p.tags, p.project, p.created, p.provenance,
            p.modality, p.doubt, p.topic_key, p.slot_value, p.tier, p.layer,
            p.superseded_by, p.superseded_at);
      }
      DB.prepare(`INSERT INTO memory_staged
        (id, content, sha, provenance, at, kind, topic_key, valid_from, confidence, reason, links, project, tags)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET content=excluded.content, sha=excluded.sha,
          provenance=excluded.provenance, at=excluded.at, kind=excluded.kind,
          topic_key=excluded.topic_key, valid_from=excluded.valid_from,
          confidence=excluded.confidence, reason=excluded.reason, links=excluded.links,
          project=excluded.project, tags=excluded.tags`)
        .run(row.id, row.content, row.sha, row.provenance, row.at, row.kind,
          row.topic_key, row.valid_from, row.confidence, row.reason, row.links,
          row.project || "", row.tags || "");
      writeAudit(DB, `rollback-${auditId}`, "rollback", row.id, row.sha,
        "compensating rollback of " + auditId, at, who);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return { rolled_back: true, audit_id: auditId, restored: row.id, sha: row.sha, kind: "doc" };
  }
  DB.exec("BEGIN");
  try {
    DB.prepare(`INSERT INTO memory_staged(id, content, sha, provenance, at) VALUES (?, ?, ?, ?, ?)
      ON CONFLICT(id) DO UPDATE SET content=excluded.content, sha=excluded.sha,
        provenance=excluded.provenance, at=excluded.at`)
      .run(row.id, row.content, row.sha, row.provenance, row.at);
    writeAudit(DB, `rollback-${auditId}`, "rollback", row.id, row.sha,
      "compensating rollback of " + auditId, Date.now(), who);
    bumpEpoch(DB);
    DB.exec("COMMIT");
  } catch (e) {
    DB.exec("ROLLBACK");
    throw e;
  }
  return { rolled_back: true, audit_id: auditId, restored: row.id, sha: row.sha, kind: "doc" };
}

// Временны́е факты: детерминированный поиск по активным и архивным слотам.
// Не трогает веса recallDocs — это отдельный слой с собственным объяснением.
export function recallFacts(DB, query, opts = {}) {
  ensureCoreSchema(DB);
  const q = String(query || "").trim();
  if (!q) return [];
  const a = analyze(q);
  const qTokens = new Set([...a.anchors, ...a.lemmas]
    .map((x) => String(x).toLowerCase()).filter(Boolean));
  const now = Date.now();
  const asOf = Number.isFinite(opts.as_of) ? Number(opts.as_of) : now;
  const limit = Math.max(1, Math.min(opts.limit || 8, 20));
  const rows = opts.includeClosed
    ? DB.prepare("SELECT * FROM memory_fact WHERE valid_from<=?").all(asOf)
    : DB.prepare("SELECT * FROM memory_fact WHERE valid_from<=? AND (invalid_at IS NULL OR invalid_at>?)").all(asOf, asOf);
  const needle = q.toLowerCase();
  const scored = [];
  for (const f of rows) {
    const fa = analyze(f.content + " " + f.topic_key);
    const fTokens = new Set([...fa.anchors, ...fa.lemmas]
      .map((x) => String(x).toLowerCase()).filter(Boolean));
    let inter = 0;
    for (const t of qTokens) if (fTokens.has(t)) inter++;
    const inText = f.content.toLowerCase().includes(needle)
      || String(f.topic_key).toLowerCase().includes(needle);
    if (!inter && !inText) continue;
    const overlap = qTokens.size ? inter / qTokens.size : 0;
    const conf = clamp(Number(f.confidence ?? 0.5));
    const topicHit = String(f.topic_key).toLowerCase().includes(needle) ? 0.25 : 0;
    const score = clamp(0.6 * overlap + 0.25 * conf + topicHit);
    scored.push({
      id: f.id, topic_key: f.topic_key, content: f.content,
      valid_from: f.valid_from, invalid_at: f.invalid_at,
      score: Math.round(score * 10000) / 10000,
      why: {
        overlap: Math.round(overlap * 1000) / 1000,
        confidence: conf, topic_hit: topicHit > 0, as_of: asOf,
      },
    });
  }
  scored.sort((x, y) => y.score - x.score);
  return scored.slice(0, limit);
}

export function factStats(DB) {
  ensureCoreSchema(DB);
  return {
    facts: DB.prepare("SELECT count(*) n FROM memory_fact").get().n,
    active_facts: DB.prepare("SELECT count(*) n FROM memory_fact WHERE invalid_at IS NULL").get().n,
    fact_links: DB.prepare("SELECT count(*) n FROM memory_fact_link").get().n,
  };
}

// ---- Волна 2: ночной проход предложений -------------------------------------
// Проход НЕ меняет факты, веса и чанки. Он только складывает кандидатов в
// memory_proposal с детерминированным id. Решение остаётся за оператором:
// acceptProposal идёт через ingest→approve, rollbackProposal — через rollback.

function proposalId(kind, topicKey, source, target, proof) {
  return `prop-${sha256([kind, topicKey, source, target, proof].join("|")).slice(0, 20)}`;
}

export function proposalStats(DB) {
  ensureCoreSchema(DB);
  const by = { open: 0, accepted: 0, rejected: 0, rolled_back: 0 };
  for (const r of DB.prepare("SELECT status, count(*) n FROM memory_proposal GROUP BY status").all()) {
    if (Object.prototype.hasOwnProperty.call(by, r.status)) by[r.status] = r.n;
  }
  // Принятое предложение обязано иметь живой аудит. Если аудит исчез — это
  // не «ноль тихих удалений», а честный сигнал тревоги, а не заглушка.
  const silent = DB.prepare(`
    SELECT count(*) n FROM memory_proposal p
    WHERE p.status = 'accepted' AND p.audit_id <> ''
      AND NOT EXISTS (SELECT 1 FROM memory_audit a WHERE a.id = p.audit_id)
  `).get().n;
  return {
    proposals: by.open + by.accepted + by.rejected + by.rolled_back,
    open: by.open, accepted: by.accepted, rejected: by.rejected,
    rolled_back: by.rolled_back, silent_deletions: silent,
  };
}

export function runProposalPass(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const found = [];
  const put = (p) => {
    const id = proposalId(p.kind, p.topic_key, p.source, p.target, p.proof);
    DB.prepare(`INSERT INTO memory_proposal
      (id, kind, topic_key, content, sha, proof, source, target, evidence,
       contribution, valid_from, status, created, seen_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)
      ON CONFLICT(id) DO UPDATE SET
        proof=excluded.proof, evidence=excluded.evidence,
        contribution=excluded.contribution, seen_at=excluded.seen_at,
        status=CASE WHEN status IN ('accepted','rejected','rolled_back')
          THEN status ELSE excluded.status END`)
      .run(id, p.kind, p.topic_key, p.content, p.sha, p.proof, p.source, p.target,
        p.evidence, p.contribution, p.valid_from, at, at);
    found.push(id);
  };

  // 1. Дубли по слоту: активных в норме быть не должно, но импорт и старые базы
  //    оставляют конкурентов. Канонический — самый свежий, id для устойчивости.
  const dupTopics = DB.prepare(`
    SELECT topic_key FROM memory_fact WHERE topic_key <> ''
    GROUP BY topic_key HAVING count(*) > 1 ORDER BY topic_key
  `).all();
  for (const t of dupTopics) {
    const rows = DB.prepare(
      "SELECT * FROM memory_fact WHERE topic_key = ? ORDER BY valid_from DESC, id ASC",
    ).all(t.topic_key);
    const canonical = rows[0];
    for (const r of rows.slice(1)) {
      const proof = sha256(`${r.sha}|${canonical.sha}|${t.topic_key}|duplicate`).slice(0, 24);
      put({ kind: "duplicate", topic_key: t.topic_key, content: r.content, sha: r.sha,
        proof, source: r.id, target: canonical.id,
        evidence: `canonical=${canonical.id}; duplicate=${r.id}`,
        contribution: clamp(Number(r.confidence ?? 0.5)), valid_from: r.valid_from });
    }
  }

  // 2. Кандидаты на слияние: один и тот же текст в разных слотах.
  const sameSha = DB.prepare(`
    SELECT sha FROM memory_fact WHERE sha <> ''
    GROUP BY sha HAVING count(DISTINCT topic_key) > 1 ORDER BY sha
  `).all();
  for (const s of sameSha) {
    const rows = DB.prepare(
      "SELECT * FROM memory_fact WHERE sha = ? ORDER BY valid_from DESC, topic_key ASC",
    ).all(s.sha);
    const primary = rows[0];
    for (const r of rows.slice(1)) {
      const proof = sha256(`${s.sha}|${primary.topic_key}|${r.topic_key}|merge`).slice(0, 24);
      put({ kind: "merge", topic_key: r.topic_key, content: r.content, sha: r.sha,
        proof, source: r.id, target: primary.id,
        evidence: `same content: ${primary.topic_key} / ${r.topic_key}`,
        contribution: clamp(Number(r.confidence ?? 0.5)), valid_from: r.valid_from });
    }
  }

  // 3. Конфликты по типизированному ребру contradicts.
  const edges = DB.prepare(`
    SELECT source, target, relation, COALESCE(evidence, '') AS evidence
    FROM graph WHERE relation = 'contradicts' ORDER BY source, target
  `).all();
  for (const e of edges) {
    const a = DB.prepare("SELECT * FROM memory_fact WHERE id = ?").get(e.source);
    const b = DB.prepare("SELECT * FROM memory_fact WHERE id = ?").get(e.target);
    if (!a || !b) continue;
    const proof = sha256(`${a.sha}|${b.sha}|${e.relation}|${e.evidence}|contradiction`).slice(0, 24);
    put({ kind: "contradiction", topic_key: a.topic_key || b.topic_key,
      content: a.content, sha: a.sha, proof, source: a.id, target: b.id,
      evidence: e.evidence || `edge ${a.id} -> ${b.id}`,
      contribution: Math.max(clamp(Number(a.confidence ?? 0.5)), clamp(Number(b.confidence ?? 0.5))),
      valid_from: a.valid_from });
  }

  // 4. Backfill разговорного слоя: записи, созданные до появления слотов, не
  //    проходили детектор при store. Собираем противоречия по явным topic_key,
  //    чтобы после обновления APK старые записи тоже были видны оператору.
  let memoryContradictions = 0;
  try {
    const topics = DB.prepare(`
      SELECT topic_key FROM memories
      WHERE topic_key <> '' AND (superseded_by IS NULL OR superseded_by = '')
      GROUP BY topic_key HAVING count(DISTINCT slot_value) > 1
      ORDER BY max(created) DESC LIMIT 50
    `).all();
    for (const t of topics) {
      const newest = DB.prepare(`
        SELECT id, content, topic_key, slot_value, type, tags FROM memories
        WHERE topic_key = ? AND (superseded_by IS NULL OR superseded_by = '')
        ORDER BY created DESC LIMIT 1
      `).get(t.topic_key);
      if (!newest) continue;
      const ids = detectMemoryContradictions(DB, newest, { max: 5 });
      memoryContradictions += ids.length;
      found.push(...ids);
    }
  } catch { /* база без слота — штатно молчим */ }

  // 5. Консолидация: старая working/ephemeral-запись без слота, связей и
  //    процедурного смысла не удаляется. Она получает предложение
  //    kind=consolidate → tier=archived. Решение оператора: accept меняет tier
  //    с аудитом и снимком, rollback возвращает прежний уровень.
  let consolidations = 0;
  try {
    const afterDays = Number.isFinite(opts.consolidateAfterDays)
      ? Math.max(1, Number(opts.consolidateAfterDays)) : 90;
    const cutoff = at - afterDays * 86400000;
    const rows = DB.prepare(`SELECT id, content, type, tags, created, tier, topic_key, provenance
      FROM memories
      WHERE (superseded_by IS NULL OR superseded_by='')
        AND tier IN ('working','ephemeral')
        AND created>0 AND created<?
      ORDER BY created ASC LIMIT 200`).all(cutoff);
    for (const r of rows) {
      if (consolidations >= 20) break;
      if (String(r.topic_key || "")) continue;
      if (memoryLayer(r) === "procedural") continue;
      let degree = 0;
      try {
        degree = DB.prepare("SELECT count(*) n FROM graph WHERE source=? OR target=?")
          .get(r.id, r.id).n;
      } catch { /* граф ещё не поднят — связность нулевая */ }
      if (degree > 1) continue;
      const imp = memoryImportance(DB, r, { at }).importance;
      if (imp >= 0.62) continue;
      const content = String(r.content || "");
      const sha = sha256(content);
      const proof = sha256(`${sha}|${r.id}|consolidate`).slice(0, 24);
      put({
        kind: "consolidate", topic_key: "", content, sha, proof,
        source: r.id, target: "archived",
        evidence: `age>=${afterDays}d; tier=${normalizeTier(r.tier)}; degree=${degree}; importance=${imp}`,
        contribution: imp, valid_from: Number(r.created) || at,
      });
      consolidations++;
    }
  } catch { /* старая база без tier — штатно молчим */ }

  const stats = proposalStats(DB);
  return {
    suite: opts.suite || "proposal", at, found: found.length, proposals: found,
    memory_contradictions: memoryContradictions, consolidations,
    open: stats.open, accepted: stats.accepted, rejected: stats.rejected,
    rolled_back: stats.rolled_back, silent_deletions: stats.silent_deletions,
  };
}

export function acceptProposal(DB, id, approvedBy = "operator", reason = "", opts = {}) {
  ensureCoreSchema(DB);
  const p = DB.prepare("SELECT * FROM memory_proposal WHERE id = ?").get(id);
  if (!p) throw new Error("proposal not found: " + id);
  if (p.status === "accepted") return { reused: true, id, status: "accepted", audit_id: p.audit_id };
  if (p.status === "rejected") throw new Error("rejected proposal requires reopen: " + id);
  // Консолидация: не факт и не вытеснение, а смена tier на archived с аудитом
  // и снимком. Поэтому ветка идёт до proposalIsMemory: source — обычный mem-id.
  if (p.kind === "consolidate") {
    const row = DB.prepare("SELECT * FROM memories WHERE id = ?").get(p.source);
    if (!row) throw new Error("consolidation target not found: " + p.source);
    const prevTier = normalizeTier(row.tier);
    if (prevTier === "archived") {
      DB.prepare(`UPDATE memory_proposal
        SET status='accepted', decided_by=?, reason=?, seen_at=? WHERE id=?`)
        .run(approvedBy, reason || p.reason || "", Date.now(), id);
      return {
        approved: true, proposal: id, kind: p.kind, status: "accepted",
        reused: true, target: p.source, tier: "archived",
      };
    }
    const at = Date.now();
    const auditId = `audit-${sha256(id + at).slice(0, 16)}`;
    DB.exec("BEGIN");
    try {
      DB.prepare("UPDATE memories SET tier='archived' WHERE id=?").run(p.source);
      writeAudit(DB, auditId, "accept-consolidation", p.source,
        sha256(String(row.content || "")).slice(0, 16),
        `tier ${prevTier} -> archived`, at, approvedBy);
      DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
        .run(auditId, JSON.stringify({ consolidation: { id: p.source, tier: prevTier } }));
      DB.prepare(`UPDATE memory_proposal
        SET status='accepted', audit_id=?, decided_by=?, reason=?, seen_at=? WHERE id=?`)
        .run(auditId, approvedBy, reason || p.reason || "", at, id);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return {
      approved: true, proposal: id, kind: p.kind, status: "accepted",
      audit_id: auditId, target: p.source, tier: "archived", previous_tier: prevTier,
    };
  }
  // Противоречие в разговорном слое: новые записи не вытесняют старые сами.
  // accept — это и есть решение оператора «какая версия верна»; старая запись
  // остаётся в таблице и уходит из активной выдачи через superseded_by.
  if (proposalIsMemory(DB, p)) {
    const at = Date.now();
    const old = DB.prepare("SELECT * FROM memories WHERE id = ?").get(p.target);
    const fresh = DB.prepare("SELECT * FROM memories WHERE id = ?").get(p.source);
    if (!old || !fresh) throw new Error("proposal memories not found: " + p.target + " / " + p.source);
    if (old.superseded_by && old.superseded_by !== p.source) {
      throw new Error("target already superseded by " + old.superseded_by);
    }
    const auditId = `audit-${sha256(id + at).slice(0, 16)}`;
    const oldSha = sha256(String(old.content || "")).slice(0, 16);
    DB.exec("BEGIN");
    try {
      DB.prepare("UPDATE memories SET superseded_by=?, superseded_at=? WHERE id=?")
        .run(p.source, at, p.target);
      writeAudit(DB, auditId, "accept-memory-proposal", p.target, oldSha,
        `superseded by ${p.source}`, at, approvedBy);
      DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
        .run(auditId, JSON.stringify({ memory: old, source: p.source }));
      DB.prepare(`UPDATE memory_proposal
        SET status='accepted', audit_id=?, decided_by=?, reason=?, seen_at=? WHERE id=?`)
        .run(auditId, approvedBy, reason || p.reason || "", at, id);
      bumpEpoch(DB);
      DB.exec("COMMIT");
    } catch (e) {
      DB.exec("ROLLBACK");
      throw e;
    }
    return {
      approved: true, proposal: id, kind: p.kind, status: "accepted",
      audit_id: auditId, target: p.target, superseded: 1, superseded_by: p.source,
    };
  }
  const stagedId = `proposal-${id}`;
  // v5: раньше жёстко писалось "operator" — внешний факт, одобренный один раз,
  // «отмывался» в доверенный. Переносим provenance из исходного факта; approve
  // ниже его проверит и потребует externalApproval для чужих источников.
  const srcFact = p.source
    ? DB.prepare("SELECT provenance FROM memory_fact WHERE id = ?").get(p.source)
    : null;
  const prov = srcFact ? String(srcFact.provenance || "unknown") : "unknown";
  ingest(DB, {
    id: stagedId, content: p.content, kind: "fact", topic_key: p.topic_key,
    valid_from: p.valid_from, confidence: p.contribution || 0.5,
    provenance: prov,
    reason: reason || p.reason || `proposal ${p.kind}`,
    links: p.target ? [{
      target: p.target,
      relation: p.kind === "contradiction" ? "contradicts" : "supersedes",
      evidence: p.proof || p.evidence,
    }] : [],
  }, null);
  const applied = approve(DB, stagedId, approvedBy, reason || `proposal ${p.kind}`, opts);
  DB.prepare(`UPDATE memory_proposal
    SET status='accepted', audit_id=?, decided_by=?, reason=?, seen_at=? WHERE id=?`)
    .run(applied.audit_id, approvedBy, reason || "", Date.now(), id);
  return { ...applied, proposal: id, kind: p.kind, status: "accepted" };
}

export function rejectProposal(DB, id, approvedBy = "operator", reason = "") {
  ensureCoreSchema(DB);
  const p = DB.prepare("SELECT * FROM memory_proposal WHERE id = ?").get(id);
  if (!p) throw new Error("proposal not found: " + id);
  if (p.status === "rejected") return { reused: true, id, status: "rejected" };
  const at = Date.now();
  DB.prepare(`UPDATE memory_proposal
    SET status='rejected', decided_by=?, reason=?, seen_at=? WHERE id=?`)
    .run(approvedBy, reason, at, id);
  const auditId = `reject-${sha256(id + at).slice(0, 16)}`;
  writeAudit(DB, auditId, "reject-proposal", id, p.sha || "", reason, at, approvedBy);
  bumpEpoch(DB);
  return { rejected: true, id, status: "rejected", audit_id: auditId };
}

export function rollbackProposal(DB, id) {
  ensureCoreSchema(DB);
  const p = DB.prepare("SELECT * FROM memory_proposal WHERE id = ?").get(id);
  if (!p) throw new Error("proposal not found: " + id);
  if (!p.audit_id) throw new Error("proposal has no audit to roll back: " + id);
  const undone = rollback(DB, p.audit_id);
  DB.prepare("UPDATE memory_proposal SET status='rolled_back', reason=?, seen_at=? WHERE id=?")
    .run(`rolled back to ${undone.restored || ""}`, Date.now(), id);
  return { ...undone, proposal: id, status: "rolled_back" };
}

// ---- v4: credit/blame и офлайн-консолидация --------------------------------

// Credit/blame: что именно попало в контекст и к чему привело. Q обновляется
// из внешнего reward — веса модели и legacy-ранжирование не трогаются.
export function learnOutcome(DB, query, chunkIds, outcome = "success", reward = 1, note = "", opts = {}) {
  ensureCoreSchema(DB);
  const ids = [...new Set((chunkIds || []).map(String))].slice(0, 32);
  const r = clamp(Number.isFinite(reward) ? reward : (outcome === "success" ? 1 : outcome === "failure" ? -1 : 0), -1, 1);
  const qsha = sha256(String(query || "").toLowerCase().trim()).slice(0, 16);
  const id = `out-${sha256(qsha + "|" + ids.join(",") + "|" + r + "|" + Date.now()).slice(0, 16)}`;
  const at = Date.now();

  // v5: receipt-проверка. pack_id из memoryPack — самый строгий путь; без него
  // берём последний receipt того же запроса. Нет receipt вообще — старый путь
  // (обратная совместимость), но в ответе честно verified=false.
  const packId = String(opts.pack_id || "");
  let receipt = null;
  try {
    receipt = packId
      ? DB.prepare("SELECT ids FROM memory_pack_receipt WHERE pack_id = ?").get(packId)
      : DB.prepare("SELECT ids FROM memory_pack_receipt WHERE query_sha = ? ORDER BY at DESC LIMIT 1").get(qsha);
  } catch { receipt = null; }
  let allowed = null;
  if (receipt || packId) {
    allowed = new Set();
    try {
      for (const x of JSON.parse(receipt?.ids || "[]")) allowed.add(String(x && x.id ? x.id : x));
    } catch { /* пустой набор = всё не верифицировано */ }
  }
  const hallucinated = allowed ? ids.filter((cid) => !allowed.has(cid)) : [];
  const verified = allowed ? ids.filter((cid) => allowed.has(cid)) : ids.slice();
  const tx = DB.transaction(() => {
    DB.prepare(`INSERT INTO memory_outcome(id, query_sha, chunk_ids, outcome, reward, at, note)
      VALUES (?, ?, ?, ?, ?, ?, ?)`)
      .run(id, qsha, JSON.stringify(ids), String(outcome), r, at, String(note || ""));
    const get = DB.prepare("SELECT q, uses, successes, failures FROM memory_utility WHERE chunk_id=?");
    const put = DB.prepare(`INSERT INTO memory_utility(chunk_id, q, uses, successes, failures, last_used)
      VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT(chunk_id) DO UPDATE SET q=excluded.q, uses=excluded.uses,
        successes=excluded.successes, failures=excluded.failures, last_used=excluded.last_used`);
    // Неверифицированные (достроенные моделью) цитаты НЕ трогают Q — иначе
    // галлюцинация повышает полезность чанка, которого модель не видела.
    for (const cid of verified) {
      const cur = get.get(cid) || { q: 0.5, uses: 0, successes: 0, failures: 0 };
      const q = clamp(Number(cur.q) + UTILITY_ALPHA * (clamp((r + 1) / 2) - Number(cur.q)));
      put.run(cid, q, Number(cur.uses) + 1,
        Number(cur.successes) + (r > 0 ? 1 : 0), Number(cur.failures) + (r < 0 ? 1 : 0), at);
    }
    bumpEpoch(DB);
  });
  tx();
  return {
    id, query_sha: qsha, chunks: ids.length, reward: r, outcome: String(outcome),
    pack_id: packId, verified: verified.length, hallucinated,
  };
}

// «Dreaming»: дешёвая офлайн-сверка фактов в наблюдения с proof count
// (по Hindsight). Не сжимает и не удаляет исходники — только надстройка.
export function runDreamPass(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  // В proof count входят и архивные факты: они всё равно независимые
  // подтверждения темы, просто старше. Иначе слот с supersedes никогда не
  // даст observation с proof_count > 1.
  const groups = DB.prepare(`SELECT topic_key, count(*) n, avg(confidence) conf, min(valid_from) vf
    FROM memory_fact WHERE topic_key <> '' AND topic_key <> 'staged'
    GROUP BY topic_key HAVING count(*) > 1 ORDER BY topic_key`).all();
  let created = 0, updated = 0, invalidated = 0;
  const tx = DB.transaction(() => {
    const live = new Set();
    for (const g of groups) {
      const rows = DB.prepare(`SELECT id, content, sha FROM memory_fact
        WHERE topic_key=? ORDER BY id`).all(g.topic_key);
      const ids = rows.map((x) => x.id);
      const proof = sha256(ids.join("|") + "|" + g.topic_key).slice(0, 16);
      const oid = `obs-${proof}`;
      live.add(oid);
      const exists = DB.prepare("SELECT proof_count, sha FROM memory_observation WHERE id=?").get(oid);
      const confidence = clamp(Number(g.conf) || 0.5);
      if (exists) {
        DB.prepare(`UPDATE memory_observation SET proof_count=?, confidence=?, source_ids=?, sha=? WHERE id=?`)
          .run(ids.length, confidence, JSON.stringify(ids), proof, oid);
        updated++;
      } else {
        DB.prepare(`INSERT INTO memory_observation
          (id, topic_key, content, sha, proof_count, source_ids, confidence, valid_from, provenance, created, audit_id)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'own-runtime', ?, '')`)
          .run(oid, g.topic_key, rows.map((x) => x.content).join(" | ").slice(0, 800),
            proof, ids.length, JSON.stringify(ids), confidence, Number(g.vf) || at, at);
        created++;
      }
    }
    // Наблюдение, у которого больше нет живых исходников, закрывается, а не
    // удаляется — та же append-only логика, что и у аудита.
    for (const o of DB.prepare("SELECT id FROM memory_observation WHERE invalid_at IS NULL").all()) {
      if (!live.has(o.id)) {
        DB.prepare("UPDATE memory_observation SET invalid_at=? WHERE id=?").run(at, o.id);
        invalidated++;
      }
    }
    bumpEpoch(DB);
  });
  tx();
  return { created, updated, invalidated, groups: groups.length };
}

// Детерминированная подвыборка gold, общей для baseline и gate: baseline и
// пост-коммитный замер обязаны мерить один и тот же набор.
//
// Сплит закреплён в строке gold и НЕ пересчитывается при чтении. Первые 40
// кейсов backfill'ены по старому правилу `sha256(query)[0] % 5 === 0`, поэтому
// выборка осталась прежней. Для строк без явного split (старый формат) =
// fallback на то же старое правило — обратная совместимость на случай, если
// gold не был backfill'ен.
export function heldoutSubset(gold) {
  const all = Array.isArray(gold) ? gold : [];
  const frozen = all.some((g) => g && (g.split === "train" || g.split === "held-out"));
  const isHeld = (g) => frozen && (g.split === "train" || g.split === "held-out")
    ? g.split === "held-out"
    : sha256(String(g && g.query == null ? "" : g.query)).charCodeAt(0) % 5 === 0;
  const held = all.filter(isHeld);
  return held.length ? held : all;
}

// Допуск гейта не может быть меньше шага измерения. На 30 held-out кейсах
// один кейс = 0.033, и порог 0.02 превращал шум в «регресс»: status мигал
// pass/FAIL при неизменном коде. Верхний предел 0.2 — гейт, терпящий больше,
// уже не гейт (тот же порядок, что у масс-гарда авто-политики).
export function gateTolerance(heldout, explicit) {
  if (Number.isFinite(explicit)) return Number(explicit);
  const step = 1 / Math.max(1, Number(heldout) || 1);
  return Math.min(0.2, Math.max(0.02, Math.round(step * 1000) / 1000));
}

// Held-out gate: детерминированная fifth-подвыборка gold, которой не касались
// правки весов. При регрессе >maxDrop можно явно включить авто-откат по audit_id.
export function runHeldoutGate(DB, suite, gold, opts = {}) {
  ensureCoreSchema(DB);
  const evalGold = heldoutSubset(gold);
  const metric = runBench(DB, String(suite || "core") + "-holdout", evalGold, opts);
  const baseline = Number.isFinite(opts.baseline) ? Number(opts.baseline) : null;
  const maxDrop = gateTolerance(evalGold.length, opts.maxDrop);
  const delta = baseline == null ? 0 : metric.recall5 - baseline;
  // Эпсилон: 1/30 в double не равно ровно 0.033, без него один кейс шума
  // на границе допуска всё равно читался бы как FAIL.
  const pass = baseline == null || delta >= -maxDrop - 0.0005;
  let rolledBack = false;
  if (!pass && opts.autoRollback === true && opts.audit_id) {
    rollback(DB, String(opts.audit_id));
    rolledBack = true;
  }
  return {
    suite: String(suite || "core"), heldout: evalGold.length, total: gold.length,
    recall5: metric.recall5, baseline, delta: Math.round(delta * 1000) / 1000,
    maxDrop, status: pass ? "pass" : "FAIL", rolled_back: rolledBack, at: Date.now(),
    p50_ms: metric.p50_ms, p95_ms: metric.p95_ms,
  };
}

// ---- Бенчмарк ---------------------------------------------------------------

// Источники, реально лежащие в индексе. Gold, ссылающийся на удалённый док,
// не может быть найден ни при каком ранжировании: такие кейсы считаются
// отдельно, чтобы recall не выдавал пустоту за качество поиска.
export function corpusSources(DB) {
  try {
    return new Set(DB.prepare("SELECT path FROM doc_sources").all().map((r) => r.path));
  } catch { return new Set(); }
}

function plainText(s) {
  return String(s || "").toLowerCase().replace(/ё/g, "е").replace(/\s+/g, " ").trim();
}

// nearest-rank перцентиль: для 30 кейсов p95 — это максимум, и это честно.
// Пустой набор — null, а не нуль: «не мерили» и «0 мс» — разные факты.
function percentile(values, p) {
  if (!Array.isArray(values) || !values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const rank = Math.min(sorted.length, Math.max(1, Math.ceil(p * sorted.length)));
  return Math.round(sorted[rank - 1] * 1000) / 1000;
}

// Leave-one-out набор из живого корпуса: из чанка вырезается отличительный
// термин, запрос собирается из заголовка и оставшихся слов, а ожидание — «в
// топ-5 есть чанк этого источника, где термин сохранился». Корпус меняется —
// набор меняется вместе с ним, ceiling всегда 1.0. Это проверка конвейера
// (индекс, FTS, дедуп), а не семантики.
//
// На один чанк берём до двух терминов с разными окнами контекста: одного кейса
// на чанк мало — на живом корпусе выходило 15 кейсов, и MRR/nDCG на такой
// выборке дрожал сильнее, чем менялся от правок ранжирования. 60–100 кейсов
// дают устойчивую линейку, не превращая differential в семантический gold.
export function differentialGold(DB, limit = 96) {
  ensureCoreSchema(DB);
  let rows;
  try {
    rows = DB.prepare("SELECT id, source, heading, text, ord FROM doc_chunks ORDER BY source, ord, id").all();
  } catch { return []; }
  const sources = new Set(rows.map((r) => r.source)).size || 1;
  const max = Math.max(1, Math.min(Number(limit) || 96, 150));
  const cap = Math.max(1, Math.ceil(max / sources));
  const perChunk = 2;
  const perSource = new Map();
  const gold = [];
  for (const r of rows) {
    if (gold.length >= max) break;
    const text = String(r.text || "");
    if (text.length < 40) continue;
    if ((perSource.get(r.source) || 0) >= cap) continue;
    const heading = String(r.heading || "").replace(/^#+\s*/, "").trim();
    const words = [...text.matchAll(/[A-Za-zА-Яа-яЁё0-9_./-]{5,}/g)].map((m) => m[0]);
    const headingPlain = plainText(heading);
    const tokens = [...new Set(words.filter((w) => !headingPlain.includes(plainText(w))))]
      .sort((a, b) => b.length - a.length || (a < b ? -1 : a > b ? 1 : 0));
    let made = 0;
    for (const token of tokens) {
      if (made >= perChunk || gold.length >= max) break;
      if ((perSource.get(r.source) || 0) >= cap) break;
      const rest = words.filter((w) => w !== token);
      // Второй кейс чанка смотрит на следующее окно, а не повторяет тот же
      // контекст: иначе два запроса почти совпадают и меряют одно и то же.
      let clue = rest.slice(made * 5, made * 5 + 6).join(" ");
      if (clue.length < 8) clue = rest.slice(0, 6).join(" ");
      const query = (heading + " " + clue).trim().slice(0, 180);
      if (query.length < 12) continue;
      gold.push({
        id: `diff-${gold.length + 1}`, query,
        expect_text: token, expect_source: r.source, expect_kind: "differential",
      });
      perSource.set(r.source, (perSource.get(r.source) || 0) + 1);
      made++;
    }
  }
  return gold;
}

export function runBench(DB, suite, gold, opts = {}) {
  ensureCoreSchema(DB);
  const corpus = corpusSources(DB);
  let hit5 = 0, rr = 0, ndcg = 0, hit5Res = 0, resN = 0;
  const misses = [];
  const latency = [];
  const clock = () => (globalThis.performance && typeof performance.now === "function")
    ? performance.now() : Date.now();
  for (const g of gold) {
    const expectAny = Array.isArray(g.expect_any) && g.expect_any.length
      ? g.expect_any : (g.expect_source ? [g.expect_source] : []);
    // Кейс разрешим, если его ожидаемый источник (или любой из expect_any)
    // есть в индексе. Для differential ожидание — текст, он разрешим всегда.
    const resolvable = !expectAny.length || expectAny.some((s) => corpus.has(s));
    const t0 = clock();
    const hits = recallDocs(DB, g.query, { limit: 5, scope: opts.scope, as_of: g.as_of });
    latency.push(clock() - t0);
    let idx = -1;
    if (g.expect_text) {
      const needle = plainText(g.expect_text);
      idx = hits.findIndex((h) => plainText(h.text).includes(needle));
    } else {
      idx = hits.findIndex((h) => expectAny.includes(h.source));
    }
    if (resolvable) resN++;
    if (idx >= 0) {
      hit5++;
      if (resolvable) hit5Res++;
      rr += 1 / (idx + 1);
      ndcg += 1 / Math.log2(idx + 2);
    } else if (misses.length < 10) {
      misses.push({
        id: g.id || null, query: g.query,
        expect: g.expect_text || g.expect_source || null,
        reason: resolvable ? "rank" : "missing_source",
      });
    }
  }
  const n = Math.max(1, gold.length);
  // Ключ замера — подпись контейнера (доки + версия чанкера), если вызывающий
  // её передал: иначе замер писался под sha содержимого, а кэш гейта искал по
  // контейнеру, и после смены чанкера gate после рестарта оставался null.
  const sha = String((opts && opts.index_sha) || "") || indexSha(DB);
  const maxDrop = gateTolerance(n, opts.maxDrop);
  // Gate сравнивает только тот же suite на том же индексе. Раньше брался
  // MAX(recall5) по всей таблице: holdout (4 вопроса) и temporal-замеры
  // попадали в baseline полного прогона, и «регресс» был артефактом сравнения
  // несравнимого. Поскольку доки сами входят в индекс, без index_sha
  // замер после правки документации тоже давал ложный FAIL.
  const prev = DB.prepare(
    "SELECT MAX(recall5) best FROM bench_result WHERE suite=? AND index_sha=?"
  ).get(suite, sha);
  const recall5 = hit5 / n;
  let gate = { status: "no-baseline", delta: 0, maxDrop };
  if (prev && prev.best != null) {
    const delta = recall5 - prev.best;
    gate = {
      status: delta >= -maxDrop - 0.0005 ? "pass" : "FAIL",
      delta: Math.round(delta * 1000) / 1000,
      baseline: prev.best, maxDrop,
    };
  }
  const result = {
    suite, n, recall5, mrr: rr / n, ndcg: ndcg / n,
    // Латентность поиска по кейсам: p50/p95 в миллисекундах. Нужна, чтобы
    // качество не покупалось скоростью молча — гейт видит оба числа.
    p50_ms: percentile(latency, 0.5), p95_ms: percentile(latency, 0.95),
    // ceiling — доля кейсов, которые вообще разрешимы на этом индексе.
    // recall5_resolvable — качество после вычета исчезнувших источников.
    resolvable: resN, ceiling: Math.round((resN / n) * 1000) / 1000,
    recall5_resolvable: resN ? Math.round((hit5Res / resN) * 1000) / 1000 : 0,
    missing_sources: [...new Set(gold
      .map((g) => g.expect_source).filter((s) => s && !corpus.has(s)))],
    misses,
    index_sha: sha, at: Date.now(), gate,
  };
  // record=false нужен авто-политике: pre/post-замер гейта не должен оставлять
  // строку в bench_result, иначе следующий runBench примет её за baseline.
  if (opts.record !== false) {
    DB.prepare(`INSERT INTO bench_result(suite, recall5, mrr, ndcg, index_sha, at) VALUES (?, ?, ?, ?, ?, ?)`)
      .run(suite, result.recall5, result.mrr, result.ndcg, result.index_sha, result.at);
  }
  return result;
}

// Отдельный раннер для временно́го набора: здесь проверяем именно pack, потому
// что факт не является чанком документа и живёт в собственной таблице.
export function runTemporalBench(DB, suite, gold, opts = {}) {
  ensureCoreSchema(DB);
  let hit5 = 0;
  const misses = [];
  for (const g of gold) {
    const pack = memoryPack(DB, g.query, {
      limit: opts.limit || 5, budgetTokens: opts.budgetTokens || 2048, as_of: g.as_of,
    });
    const idx = pack.sources.indexOf(g.expect_source);
    if (idx >= 0) hit5++; else misses.push({ query: g.query, as_of: g.as_of || null });
  }
  const n = Math.max(1, gold.length);
  return { suite, n, recall5: hit5 / n, hits: hit5, misses, at: Date.now() };
}

// ---- Сценарный gold ---------------------------------------------------------
// Differential проверяет поиск, но не отвечает на вопрос «продолжай голосовой
// движок». Сценарии собирают маленькое состояние в SAVEPOINT, прогоняют на нём
// memory_state и проверяют, что решение, ограничение и типизированная связь
// действительно восстановились. Живая база не меняется: в конце — ROLLBACK.
const SCENARIO_CASES = [
  {
    id: "voice-engine",
    entity: "OpenCode Mobile",
    project: "voice",
    seed: [
      { id: "sc-voice-graph", type: "note", tier: "core",
        content: "Voice Engine — подсистема OpenCode Mobile." },
      { id: "sc-voice-dec", type: "decision", tier: "core",
        content: "Решено: Haru-4B — full-duplex слой Voice Engine." },
      { id: "sc-voice-lim", type: "constraint", tier: "core",
        content: "Ограничение: RTX 3080 10 ГБ видеопамяти." },
      { id: "sc-voice-old", type: "note", tier: "archived",
        content: "Старый вариант Qwen3-0.6B отложен." },
    ],
    check: (st) => ({
      "типизированная связь part_of": st.relations.some((r) =>
        r.relation === "part_of"
        && /Voice Engine/i.test(r.source_name)
        && /OpenCode Mobile/i.test(r.target_name)),
      "решение найдено по связям": st.decisions.some((r) => /Haru-4B/.test(r.content)),
      "ограничение найдено": st.constraints.some((r) => /10 ГБ/.test(r.content)),
      "архив не попал в состояние": ![...st.decisions, ...st.tasks, ...st.constraints,
        ...st.knowledge, ...st.events].some((r) => r.tier === "archived"),
      "решение отнесено к semantic": st.decisions
        .filter((r) => /Решено/.test(r.content)).every((r) => r.layer === "semantic"),
    }),
  },
  {
    id: "three-layers",
    project: "memory",
    seed: [
      { id: "sc-lay-sem", type: "decision", tier: "working",
        content: "Решено: память делится на семантический слой." },
      { id: "sc-lay-epi", type: "conversation", tier: "working",
        content: "Сегодня разбирали слои памяти на созвоне." },
      { id: "sc-lay-pro", type: "lesson", tier: "working",
        content: "Урок: как запускать проверку памяти — команда запуска тестов." },
    ],
    check: (st) => ({
      "semantic слой виден": st.counts.layers.semantic >= 1,
      "episodic слой виден": st.counts.layers.episodic >= 1,
      "procedural слой виден": st.counts.layers.procedural >= 1,
    }),
  },
  {
    id: "consolidation",
    project: "garden",
    propose: true,
    seed: [
      { id: "sc-old-note", type: "conversation", tier: "working", ageDays: 400,
        content: "Случайная заметка про погоду на даче." },
    ],
    check: (st, ctx) => {
      const p = ctx.db.prepare(`SELECT kind, source, target FROM memory_proposal
        WHERE kind='consolidate' AND source='sc-old-note' AND status='open'`).get();
      return {
        "старая запись предложена к архиву": !!p,
        "цель консолидации — archived": !!p && p.target === "archived",
      };
    },
  },
];

function scenarioColumns(DB) {
  try {
    return new Set(DB.prepare("PRAGMA table_info(memories)").all().map((r) => r.name));
  } catch { return new Set(); }
}

function insertScenarioMemory(DB, cols, row, at) {
  const values = {
    id: row.id,
    content: String(row.content || ""),
    type: row.type || "conversation",
    tags: "",
    project: row.project || "",
    created: row.created != null && Number.isFinite(Number(row.created))
      ? Number(row.created) : at - (Number(row.ageDays) || 0) * 86400000,
    provenance: "own-test",
    modality: "observed",
    doubt: "",
    topic_key: row.topic_key || "",
    slot_value: row.slot_value || "",
    tier: row.tier || "working",
    layer: row.layer || "",
    superseded_by: row.superseded_by || "",
    superseded_at: row.superseded_by ? at : 0,
  };
  const names = Object.keys(values).filter((k) => cols.has(k));
  if (!names.length) throw new Error("memories table has no usable columns");
  DB.prepare(`INSERT OR REPLACE INTO memories(${names.join(",")})
    VALUES(${names.map(() => "?").join(",")})`)
    .run(...names.map((k) => values[k]));
  linkEntities(DB, row.id, values.content, { at });
}

export function runScenarioBench(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const cols = scenarioColumns(DB);
  if (!cols.size) {
    return { suite: "scenario", at, ok: false, passed: 0, total: SCENARIO_CASES.length,
      cases: [], reason: "memories table not found" };
  }
  const cases = [];
  DB.exec("SAVEPOINT memory_scenario");
  try {
    for (const c of SCENARIO_CASES) {
      for (const row of c.seed) {
        insertScenarioMemory(DB, cols, { ...row, project: c.project }, at);
      }
      if (c.propose) runProposalPass(DB, { at, consolidateAfterDays: 90 });
      const st = memoryState(DB, {
        entity: c.entity || "", project: c.project || "", at, limit: 20,
      });
      const checks = c.check(st, { db: DB, at, state: st });
      const failed = Object.keys(checks).filter((k) => !checks[k]);
      cases.push({ id: c.id, ok: failed.length === 0, checks, failed });
      // Изоляция кейсов: свои строки и рёбра убираем сразу, чужие не трогаем.
      for (const row of c.seed) {
        try {
          DB.prepare("DELETE FROM memories WHERE id=?").run(row.id);
          DB.prepare("DELETE FROM graph WHERE source=?").run(row.id);
        } catch { /* таблица могла быть без строки — не повод падать */ }
      }
    }
  } finally {
    try { DB.exec("ROLLBACK TO memory_scenario"); } catch { /* сейвпоинт уже снят */ }
    try { DB.exec("RELEASE memory_scenario"); } catch { /* нечего освобождать */ }
  }
  const passed = cases.filter((c) => c.ok).length;
  return {
    suite: "scenario", at, ok: passed === cases.length,
    passed, total: cases.length, cases,
  };
}

// ---- Восстановление контекста (Context Reconstruction Accuracy) -------------
// Сценарий проверяет отдельные утверждения; здесь меряем долю восстановленного
// состояния: сколько засеянных решений/ограничений/задач/связей memory_state
// вернул в правильный раздел и сколько чужого/архивного/вытесненного протекло.
// Ошибка в классификации, фильтре tier или изоляции проекта роняет accuracy,
// поэтому это метрика конвейера состояния, а не булев тест. Живая база не
// меняется: кейсы идут в SAVEPOINT и откатываются.
const STATE_CASES = [
  {
    id: "orbital-relay",
    entity: "Orbital Relay",
    project: "orbital",
    seed: [
      { id: "st-o-graph", type: "note", tier: "core",
        content: "Orbital Relay — подсистема Ground Station." },
      { id: "st-o-dec1", type: "decision", tier: "core",
        content: "Решено: Orbital Relay работает на частоте 2.4 ГГц." },
      { id: "st-o-dec2", type: "decision", tier: "working",
        content: "Решено: телеметрия хранится в SQLite." },
      { id: "st-o-lim", type: "constraint", tier: "core",
        content: "Ограничение: не более 40 Вт на передатчик." },
      { id: "st-o-task", type: "task", tier: "working",
        content: "Надо: замерить задержку канала." },
      { id: "st-o-arch", type: "decision", tier: "archived",
        content: "Решено: старый протокол AX.25 отложен." },
      { id: "st-o-foreign", type: "decision", tier: "core", project: "garden",
        content: "Решено: купить семена для дачи." },
    ],
    expect: {
      sections: {
        decisions: [/2\.4 ГГц/, /SQLite/],
        constraints: [/40 Вт/],
        tasks: [/задержку канала/],
      },
      relations: [{ relation: "part_of", source: /Orbital Relay/, target: /Ground Station/ }],
      exclude: [/AX\.25/, /семена/],
    },
  },
  {
    id: "three-layers",
    entity: "Layer Probe",
    project: "layers",
    seed: [
      { id: "st-l-sem", type: "decision", content: "Решено: Layer Probe делит знание на слои." },
      { id: "st-l-epi", type: "conversation", content: "Сегодня обсуждали Layer Probe на созвоне." },
      { id: "st-l-pro", type: "lesson", content: "Урок: перед сборкой гонять тесты Layer Probe." },
    ],
    expect: {
      sections: {
        decisions: [/делит знание/],
        events: [/на созвоне/],
        knowledge: [/гонять тесты/],
      },
      layers: { semantic: 1, episodic: 1, procedural: 1 },
    },
  },
  {
    id: "superseded-hygiene",
    entity: "Slot Probe",
    project: "slots",
    seed: [
      { id: "st-s-new", type: "decision", topic_key: "db-engine", slot_value: "postgres",
        content: "Решено: Slot Probe использует postgres 16." },
      { id: "st-s-old", type: "decision", topic_key: "db-engine", slot_value: "sqlite",
        superseded_by: "st-s-new", content: "Решено: Slot Probe использует sqlite." },
    ],
    expect: {
      sections: { decisions: [/postgres 16/] },
      exclude: [/использует sqlite/],
    },
  },
  {
    id: "open-contradiction",
    entity: "Thermal Probe",
    project: "thermal",
    propose: true,
    seed: [
      { id: "st-c-a", type: "decision", topic_key: "thermal-limit", slot_value: "60",
        content: "Решено: Thermal Probe держит 60 градусов." },
      { id: "st-c-b", type: "decision", topic_key: "thermal-limit", slot_value: "85",
        content: "Решено: Thermal Probe держит 85 градусов." },
    ],
    expect: {
      sections: { decisions: [/60 градусов/, /85 градусов/] },
      contradictions: [/thermal-limit|градус/],
    },
  },
];

function stateCheckList(st, expect) {
  const checks = [];
  const add = (name, ok) => checks.push({ name, ok: !!ok });
  const sections = (expect && expect.sections) || {};
  for (const [section, patterns] of Object.entries(sections)) {
    for (const re of patterns) {
      add(`${section}: ${re}`,
        (st[section] || []).some((r) => re.test(String(r.content))));
    }
  }
  for (const rel of (expect && expect.relations) || []) {
    add(`relation:${rel.relation}`, st.relations.some((r) =>
      r.relation === rel.relation
      && rel.source.test(r.source_name) && rel.target.test(r.target_name)));
  }
  for (const re of (expect && expect.contradictions) || []) {
    add(`contradictions: ${re}`, st.contradictions.some((p) =>
      re.test([p.evidence, p.content, p.topic_key].filter(Boolean).join(" "))));
  }
  const all = [...st.decisions, ...st.tasks, ...st.constraints,
    ...st.knowledge, ...st.events, ...st.facts];
  for (const re of (expect && expect.exclude) || []) {
    add(`exclude: ${re}`, !all.some((r) => re.test(String(r.content))));
  }
  for (const [layer, need] of Object.entries((expect && expect.layers) || {})) {
    add(`layer:${layer}`, (st.counts.layers[layer] || 0) >= need);
  }
  return checks;
}

export function runStateBench(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const cols = scenarioColumns(DB);
  if (!cols.size) {
    return { suite: "state", at, ok: false, accuracy: 0, passed: 0, total: 0,
      cases: [], reason: "memories table not found" };
  }
  const cases = [];
  DB.exec("SAVEPOINT memory_state_bench");
  try {
    for (const c of STATE_CASES) {
      for (const row of c.seed) {
        insertScenarioMemory(DB, cols, { ...row, project: row.project || c.project }, at);
      }
      if (c.propose) runProposalPass(DB, { at, consolidateAfterDays: 90 });
      const st = memoryState(DB, {
        entity: c.entity || "", project: c.project || "", at, limit: 20,
      });
      const checks = stateCheckList(st, c.expect);
      const failed = checks.filter((x) => !x.ok).map((x) => x.name);
      cases.push({ id: c.id, ok: failed.length === 0, checks, failed });
      for (const row of c.seed) {
        try {
          DB.prepare("DELETE FROM memories WHERE id=?").run(row.id);
          DB.prepare("DELETE FROM graph WHERE source=?").run(row.id);
        } catch { /* строки могло не быть — не повод падать */ }
      }
    }
  } finally {
    try { DB.exec("ROLLBACK TO memory_state_bench"); } catch { /* сейвпоинт уже снят */ }
    try { DB.exec("RELEASE memory_state_bench"); } catch { /* нечего освобождать */ }
  }
  const total = cases.reduce((n, c) => n + c.checks.length, 0);
  const passed = cases.reduce((n, c) => n + c.checks.filter((x) => x.ok).length, 0);
  const accuracy = total ? Math.round((passed / total) * 1000) / 1000 : 0;
  return {
    suite: "state", at, ok: total > 0 && passed === total,
    accuracy, passed, total, cases,
  };
}

// ---- v6: автономная политика жизненного цикла -------------------------------
// Решение принимает формула, а не человек и не LLM. Проход ничего не удаляет:
// archived — это tier, дубли и проигравшие противоречия получают invalid_at,
// каждая правка идёт через аудит и снимок. Масс-гард и гейт могут остановить
// проход целиком; гейт откатывает его одним SAVEPOINT, поэтому «частично
// применённой» политики не бывает.
//
// utility = trust × recency × (1 + 0.6·usage + 0.4·connectivity) × tierFactor.
// recency здесь — настоящее затухание Ebbinghaus (MemoryBank), без пола 0.5:
// в ранжировании пол нужен, чтобы старый но релевантный документ не выпадал,
// а в жизненном цикле он бы делал запись вечной и порог 0.25 недостижимым.
// half-life зависит от слоя (ScrubJay-MEM): событие стареет за месяц, знание —
// за полгода, процедура не стареет никогда и не архивируется автоматически.
const POLICY_DAY_MS = 86400000;
const POLICY_TRUST = { own: 1, external: 0.85, unknown: 0.6 };
const POLICY_HALF_LIFE_DAYS = { semantic: 180, episodic: 30, procedural: 3650 };
const POLICY_TIER_FACTOR = { core: 1.5, working: 1, ephemeral: 0.6, archived: 0.3 };
const POLICY_ABSTAIN_DELTA = 0.05;

function policyTrust(provenance) {
  const p = String(provenance || "").trim().toLowerCase();
  if (["operator", "user", "own-log", "own-test", "own-runtime", "phone-agent"].includes(p)) {
    return POLICY_TRUST.own;
  }
  if (["moltbook", "external-agent", "guide", "web", "external"].includes(p)) {
    return POLICY_TRUST.external;
  }
  return POLICY_TRUST.unknown;
}

export function memoryUtility(DB, row, opts = {}) {
  const now = Number.isFinite(opts.now) ? Number(opts.now) : Date.now();
  const tier = normalizeTier(row && row.tier);
  const layer = memoryLayer(row || {});
  const trust = policyTrust(row && row.provenance);
  const created = Number(row && row.created) || 0;
  const ageDays = created ? Math.max(0, (now - created) / POLICY_DAY_MS) : 0;
  const halfLife = POLICY_HALF_LIFE_DAYS[layer] || 90;
  const recency = created ? Math.exp(-ageDays / halfLife) : 0;
  let u = null;
  try {
    u = DB.prepare(`SELECT q, uses, successes, failures FROM memory_utility WHERE chunk_id=?`)
      .get(String(row && row.id));
  } catch { u = null; }
  let usage = 0;
  if (u && Number(u.uses) > 0) {
    // Помогло — это successes/failures, а не «лежало в паке». Чистый q без
    // исходов не поднимает usage: иначе запись сама себя делает важной.
    const rate = clamp((Number(u.successes) - Number(u.failures)) / Math.max(1, Number(u.uses)));
    usage = clamp(0.5 * clamp(Number(u.q)) + 0.5 * rate);
  }
  let degree = 0;
  try {
    degree = DB.prepare("SELECT count(*) n FROM graph WHERE source=? OR target=?")
      .get(String(row && row.id), String(row && row.id)).n;
  } catch { /* граф ещё не поднят — связность нулевая */ }
  const connectivity = Math.min(1, degree / 4);
  const factor = POLICY_TIER_FACTOR[tier] || 1;
  const utility = trust * recency * (1 + 0.6 * usage + 0.4 * connectivity) * factor;
  return {
    id: String(row && row.id), tier, layer,
    utility: Math.round(utility * 1000) / 1000,
    age_days: Math.round(ageDays * 10) / 10, degree,
    parts: {
      trust, recency: Math.round(recency * 1000) / 1000,
      usage: Math.round(usage * 1000) / 1000,
      connectivity: Math.round(connectivity * 1000) / 1000, tier: factor,
    },
  };
}

// Метрики гейта снимаются одной функцией до и после прохода. runBench пишется
// с record=false: иначе post-замер сам стал бы baseline для следующего прохода.
function policyMetrics(DB, opts = {}) {
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const gold = Array.isArray(opts.gold) && opts.gold.length
    ? opts.gold : differentialGold(DB, 16);
  let bench = null;
  if (gold.length) {
    try {
      bench = runBench(DB, "policy-gate", gold, { scope: opts.scope, record: false });
    } catch { bench = null; }
  }
  let tokens = null;
  if (gold.length) {
    let sum = 0, n = 0;
    for (const g of gold.slice(0, 12)) {
      try {
        const p = memoryPack(DB, g.query, { budgetTokens: 2048, limit: 5 });
        sum += Number(p.usedTokensEstimate) || 0;
        n++;
      } catch { /* кейс без пака не ломает замер остальных */ }
    }
    tokens = n ? Math.round(sum / n) : null;
  }
  let scenario = null;
  try { scenario = runScenarioBench(DB, { at }); } catch {
    scenario = { ok: false, passed: 0, total: 0 };
  }
  let audit = { ok: false, broken: -1 };
  try { audit = verifyAuditChain(DB); } catch { /* цепочку не прочитать — это FAIL */ }
  return {
    recall5_resolvable: bench ? bench.recall5_resolvable : null,
    p95_ms: bench ? bench.p95_ms : null,
    missing_sources: bench ? bench.missing_sources.length : 0,
    tokens_per_pack: tokens,
    // Пустая база без memories не обязана проходить сценарии: total=0 значит
    // «нечего проверять», а не «зелено». Гейт так и различает.
    scenario_ok: scenario && scenario.total ? !!scenario.ok : true,
    scenario_total: scenario ? scenario.total : 0,
    scenario_passed: scenario ? scenario.passed : 0,
    audit_ok: !!(audit && audit.ok),
    audit_broken: audit ? audit.broken : -1,
    gold: gold.length, at,
  };
}

function policyGate(pre, post, opts = {}) {
  const maxDrop = Number.isFinite(opts.maxDrop) ? opts.maxDrop : 0.02;
  const maxP95 = Number.isFinite(opts.maxP95) ? opts.maxP95 : 0.20;
  const maxTokens = Number.isFinite(opts.maxTokens) ? opts.maxTokens : 0.10;
  const reasons = [];
  const r = (x) => x == null ? "n/a" : Number(x).toFixed(2);
  if (pre.recall5_resolvable != null && post.recall5_resolvable != null) {
    const delta = post.recall5_resolvable - pre.recall5_resolvable;
    if (delta < -maxDrop - 0.0005) {
      reasons.push(`recall ${r(pre.recall5_resolvable)}->${r(post.recall5_resolvable)}`);
    }
  }
  if (post.missing_sources > 0) reasons.push(`missing_sources=${post.missing_sources}`);
  if (pre.p95_ms && post.p95_ms
    && post.p95_ms > pre.p95_ms * (1 + maxP95)
    && post.p95_ms - pre.p95_ms > 3) {
    // Абсолютный пол 3 мс: на 5→8 мс это шум таймера, а не регресс. Без него
    // пустой проход «падал» на дрожании p95 и откатывал ноль изменений.
    reasons.push(`p95 ${pre.p95_ms}->${post.p95_ms}`);
  }
  if (pre.tokens_per_pack && post.tokens_per_pack
    && post.tokens_per_pack > pre.tokens_per_pack * (1 + maxTokens)
    && post.tokens_per_pack - pre.tokens_per_pack > 4) {
    reasons.push(`tokens ${pre.tokens_per_pack}->${post.tokens_per_pack}`);
  }
  if (!post.scenario_ok) {
    reasons.push("scenario " + post.scenario_passed + "/" + post.scenario_total);
  }
  if (!post.audit_ok) reasons.push("audit chain broken");
  return { status: reasons.length ? "FAIL" : "pass", reasons, maxDrop, maxP95, maxTokens };
}

// План строится до любых записей: масс-гард обязан видеть весь объём заранее,
// иначе «остановились на 20%» превращается в «остановились после 20%».
function policyPlan(DB, at) {
  const plan = {
    promote: [], downgrade: [], archive: [],
    facts: [], abstained: [], frozen: [],
  };
  let rows = [];
  try {
    rows = DB.prepare(`SELECT * FROM memories
      WHERE (superseded_by IS NULL OR superseded_by='') ORDER BY created ASC`).all();
  } catch { return plan; }

  // Осцилляция (CRT): запись, которую уже дважды двигали за 30 дней, не трогаем.
  // Без этого working<->ephemeral может флапать каждый проход и жечь аудит.
  const frozen = new Set();
  try {
    const hist = DB.prepare(`SELECT target_id, count(*) n FROM memory_audit
      WHERE at > ? AND op IN ('auto-archive','auto-downgrade','auto-promote','accept-consolidation')
      GROUP BY target_id HAVING n >= 2`).all(at - 30 * POLICY_DAY_MS);
    for (const h of hist) frozen.add(String(h.target_id));
  } catch { /* аудита ещё нет — морозить нечего */ }
  plan.frozen = [...frozen];

  for (const r of rows) {
    const id = String(r.id);
    if (frozen.has(id)) continue;
    if (!Number(r.created)) continue; // без даты возраст не определить
    if (String(r.topic_key || "")) continue; // слот — решение человека/агента, не политики
    const u = memoryUtility(DB, r, { now: at });
    if (u.tier === "core" || u.tier === "archived") continue;
    if (u.layer === "procedural") continue; // процедура не стареет
    const item = { id, content: String(r.content || ""), tier: u.tier,
      layer: u.layer, utility: u.utility, age_days: u.age_days, degree: u.degree };
    // Высокий usage — единственный сигнал, который может поднять в core.
    if (u.parts.usage >= 0.6 && u.utility >= 0.7 && u.age_days >= 7) {
      plan.promote.push(item);
      continue;
    }
    if (u.age_days < 90) continue;
    if (u.utility < 0.25) plan.archive.push(item);
    else if (u.tier === "working" && u.utility < 0.45) plan.downgrade.push(item);
  }

  // Факты: одинаковый sha в разных слотах — слияние; contradicts — арбитраж.
  // При неразличимости (Δ < 0.05) не выбираем победителя, а оставляем оба:
  // принудительный выбор — тихая порча состояния (CRT).
  const picked = new Set();
  try {
    const dups = DB.prepare(`SELECT sha FROM memory_fact
      WHERE sha<>'' AND (invalid_at IS NULL OR invalid_at='')
      GROUP BY sha HAVING count(DISTINCT topic_key)>1 ORDER BY sha LIMIT 50`).all();
    for (const d of dups) {
      const factRows = DB.prepare(`SELECT * FROM memory_fact
        WHERE sha=? AND (invalid_at IS NULL OR invalid_at='') ORDER BY valid_from DESC, id ASC`)
        .all(d.sha);
      const keep = factRows[0];
      for (const f of factRows.slice(1)) {
        if (String(f.topic_key) === String(keep.topic_key)) continue;
        if (picked.has(f.id)) continue;
        picked.add(f.id);
        plan.facts.push({ id: f.id, canonical: keep.id,
          reason: `merge: same sha as ${keep.id}` });
      }
    }
  } catch { /* старая база без фактов */ }
  try {
    const edges = DB.prepare(`SELECT source, target FROM graph
      WHERE relation='contradicts' ORDER BY source, target LIMIT 100`).all();
    for (const e of edges) {
      const a = DB.prepare(`SELECT * FROM memory_fact WHERE id=? AND (invalid_at IS NULL OR invalid_at='')`)
        .get(e.source);
      const b = DB.prepare(`SELECT * FROM memory_fact WHERE id=? AND (invalid_at IS NULL OR invalid_at='')`)
        .get(e.target);
      if (!a || !b) continue;
      const score = (f) => policyTrust(f.provenance) * clamp(Number(f.confidence ?? 0.5));
      const sa = score(a), sb = score(b);
      let winner = null, loser = null;
      if (Math.abs(sa - sb) >= POLICY_ABSTAIN_DELTA) {
        winner = sa > sb ? a : b;
        loser = sa > sb ? b : a;
      } else {
        // Близкие по доверию/уверенности версии разводит только свежесть.
        // Разница меньше недели — это не «старое против нового», а спор:
        // оставляем оба и не притворяемся, что знаем победителя (CRT).
        const fa = Number(a.valid_from) || 0;
        const fb = Number(b.valid_from) || 0;
        if (Math.abs(fa - fb) >= 7 * POLICY_DAY_MS) {
          winner = fa > fb ? a : b;
          loser = fa > fb ? b : a;
        }
      }
      if (!winner) {
        plan.abstained.push({
          a: a.id, b: b.id,
          delta: Math.round(Math.abs(sa - sb) * 1000) / 1000,
        });
        continue;
      }
      if (picked.has(loser.id)) continue;
      picked.add(loser.id);
      plan.facts.push({ id: loser.id, canonical: winner.id,
        reason: `contradiction: ${winner.id} wins (trust/confidence/recency)` });
    }
  } catch { /* графа нет — противоречий нет */ }
  return plan;
}

function applyTierChange(DB, at, action, item, approvedBy) {
  const target = action === "archive" ? "archived"
    : action === "downgrade" ? "ephemeral" : "core";
  const auditId = `auto-${action}-${sha256(item.id + "|" + at + "|" + action).slice(0, 16)}`;
  DB.prepare("UPDATE memories SET tier=? WHERE id=?").run(target, item.id);
  writeAudit(DB, auditId, `auto-${action}`, item.id,
    sha256(String(item.content || "")).slice(0, 16),
    `${item.tier} -> ${target}; utility=${item.utility}; age=${item.age_days}d`, at, approvedBy);
  DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
    .run(auditId, JSON.stringify({ consolidation: { id: item.id, tier: item.tier } }));
  return auditId;
}

function applyFactInvalidations(DB, at, entries, approvedBy) {
  if (!entries.length) return "";
  const ids = entries.map((e) => e.id);
  const auditId = `auto-fact-${sha256(ids.join(",") + "|" + at).slice(0, 16)}`;
  const previous = [];
  for (const e of entries) {
    const row = DB.prepare("SELECT invalid_at, reason, superseded_by FROM memory_fact WHERE id=?")
      .get(e.id);
    if (!row) continue;
    previous.push({ id: e.id, invalid_at: row.invalid_at,
      reason: row.reason || "", superseded_by: row.superseded_by || "" });
    DB.prepare("UPDATE memory_fact SET invalid_at=?, reason=?, superseded_by=? WHERE id=?")
      .run(at, e.reason, e.canonical, e.id);
    try {
      DB.prepare(`INSERT OR REPLACE INTO graph(source,target,relation,evidence,created)
        VALUES(?,?,?,?,?)`).run(e.id, e.canonical, "supersedes", e.reason, at);
    } catch { /* граф необязателен для окна действия */ }
  }
  writeAudit(DB, auditId, "auto-fact-invalidation", ids.join(","), "",
    entries.map((e) => e.reason).join("; "), at, approvedBy);
  DB.prepare("INSERT INTO memory_snapshot(audit_id, payload) VALUES (?, ?)")
    .run(auditId, JSON.stringify({ factInvalidation: { ids, previous } }));
  return auditId;
}

function policyReportLine(pre, post, counts, gate) {
  const r = (x) => x == null ? "n/a" : Number(x).toFixed(2);
  const p = (x) => x == null ? "n/a" : String(Math.round(x));
  const promoted = counts.promoted === 1 ? "поднята"
    : counts.promoted === 0 ? "поднято" : "подняты";
  const abstained = counts.abstained ? `, ${counts.abstained} спорных оставлено` : "";
  return `само: ${counts.archived} в архив, ${counts.downgraded} вытеснена, `
    + `${counts.promoted} ${promoted} в core. recall ${r(pre.recall5_resolvable)}→`
    + `${r(post.recall5_resolvable)}, p95 ${p(pre.p95_ms)}→${p(post.p95_ms)} мс. `
    + `gate: ${gate.status}${abstained}`;
}

function writePolicyRun(DB, run) {
  DB.prepare(`INSERT OR REPLACE INTO memory_policy_run
    (id, at, status, archived, downgraded, promoted, merged, superseded,
     guard, gate, report, reason, details)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
    .run(run.id, run.at, run.status, run.archived || 0, run.downgraded || 0,
      run.promoted || 0, run.merged || 0, run.superseded || 0, run.guard || 0,
      run.gate || "", run.report || "", run.reason || "", JSON.stringify(run.details || []));
  return run.id;
}

export function lastAutoReport(DB) {
  ensureCoreSchema(DB);
  try {
    const r = DB.prepare("SELECT * FROM memory_policy_run ORDER BY at DESC LIMIT 1").get();
    if (!r) return null;
    let details = [];
    try { details = JSON.parse(r.details || "[]"); } catch { details = []; }
    return { ...r, details, ok: r.status === "applied" || r.status === "noop" };
  } catch { return null; }
}

export function runAutoPolicy(DB, opts = {}) {
  ensureCoreSchema(DB);
  const at = Number.isFinite(opts.at) ? Number(opts.at) : Date.now();
  const approvedBy = String(opts.approvedBy || "auto-policy");
  const id = `pol-${sha256(String(at) + "|" + Math.random()).slice(0, 16)}`;
  const pre = policyMetrics(DB, { ...opts, at });
  const plan = policyPlan(DB, at);
  const counts = { archived: 0, downgraded: 0, promoted: 0,
    merged: plan.facts.filter((f) => /^merge/.test(f.reason)).length,
    superseded: plan.facts.filter((f) => /^contradiction/.test(f.reason)).length,
    abstained: plan.abstained.length };

  let live = 0;
  try {
    live = DB.prepare(`SELECT count(*) n FROM memories
      WHERE (superseded_by IS NULL OR superseded_by='')
        AND (tier IS NULL OR tier<>'archived')`).get().n;
  } catch { live = 0; }
  // >20% живых записей или >50 в архив — стоп. Пол 1 нужен маленьким базам:
  // иначе 20% от четырёх записей запрещает вообще любую автоматику.
  const cap = Math.max(1, Math.min(50, Math.floor(live * 0.2)));
  const touching = plan.archive.length + plan.downgrade.length;
  if (touching > cap) {
    const run = { id, at, status: "guard", guard: 1, merged: 0, superseded: 0,
      gate: "skip", reason: `mass guard: ${touching} > ${cap}`,
      report: `само: стоп, ${touching} изменений > лимита ${cap}. gate: skip`,
      details: [{ op: "guard", planned: touching, cap, live }] };
    writePolicyRun(DB, run);
    return { ...run, plan, pre, post: null };
  }
  if (opts.dryRun === true) {
    const run = { id, at, status: "dry_run", gate: "skip",
      reason: "dry run", report: `само: план ${touching} изменений. gate: skip`,
      details: plan.archive.concat(plan.downgrade).map((x) => ({
        op: "planned", id: x.id, tier: x.tier, utility: x.utility, age_days: x.age_days })) };
    return { ...run, plan, counts, pre, post: null };
  }

  let post = null;
  let gate = { status: "skip", reasons: [] };
  let status = "noop";
  const appliedAudits = [];
  DB.exec("SAVEPOINT memory_policy");
  try {
    const factAudit = applyFactInvalidations(DB, at, plan.facts, approvedBy);
    if (factAudit) appliedAudits.push(factAudit);
    for (const item of plan.promote) {
      appliedAudits.push(applyTierChange(DB, at, "promote", item, approvedBy));
      counts.promoted++;
    }
    for (const item of plan.downgrade) {
      appliedAudits.push(applyTierChange(DB, at, "downgrade", item, approvedBy));
      counts.downgraded++;
    }
    for (const item of plan.archive) {
      appliedAudits.push(applyTierChange(DB, at, "archive", item, approvedBy));
      counts.archived++;
    }
    bumpEpoch(DB);
    post = policyMetrics(DB, { ...opts, at });
    gate = policyGate(pre, post, opts);
    const changed = counts.archived + counts.downgraded + counts.promoted + plan.facts.length;
    if (!changed) {
      // Нечего откатывать: гейт на пустом проходе только шумит. Статус noop,
      // gate pass — но метрики всё равно в отчёте, чтобы шум был виден.
      // Целостность аудита — не шум: битую цепочку показываем даже на noop.
      const integrity = gate.reasons.filter((x) => /audit/.test(x));
      gate = { ...gate, status: integrity.length ? "FAIL" : "pass",
        reasons: integrity, skipped: true };
      status = integrity.length ? "rolled_back" : "noop";
    } else if (gate.status === "FAIL") {
      DB.exec("ROLLBACK TO memory_policy");
      status = "rolled_back";
      counts.archived = 0; counts.downgraded = 0; counts.promoted = 0;
      counts.merged = 0; counts.superseded = 0;
      // След провала остаётся в аудите: цепочка не рвётся, потому что запись
      // пишется уже после отката и не ссылается на исчезнувшие снимки.
      try {
        const auditId = `pol-fail-${sha256(id).slice(0, 16)}`;
        writeAudit(DB, auditId, "policy-gate-rollback", id, "", gate.reasons.join("; "), at, approvedBy);
        bumpEpoch(DB);
      } catch { /* аудит недоступен — причина всё равно уйдёт в policy_run */ }
    } else if (counts.archived + counts.downgraded + counts.promoted + plan.facts.length) {
      status = "applied";
    }
    DB.exec("RELEASE memory_policy");
  } catch (e) {
    try { DB.exec("ROLLBACK TO memory_policy"); } catch { /* сейвпоинт мог быть снят */ }
    try { DB.exec("RELEASE memory_policy"); } catch { /* нечего освобождать */ }
    const run = { id, at, status: "failed", gate: "FAIL",
      reason: String((e && e.message) || e),
      report: `само: ошибка прохода. gate: FAIL`, details: [] };
    writePolicyRun(DB, run);
    throw e;
  }

  const report = policyReportLine(pre, post, counts, gate);
  const mark = status === "rolled_back" ? "rolled-back:" : "";
  const run = {
    id, at, status, gate: gate.status, report,
    reason: gate.reasons.join("; "),
    archived: counts.archived, downgraded: counts.downgraded,
    promoted: counts.promoted, merged: counts.merged, superseded: counts.superseded,
    guard: 0,
    details: [
      ...plan.archive.map((x) => ({ op: mark + "archive", id: x.id, utility: x.utility, age_days: x.age_days })),
      ...plan.downgrade.map((x) => ({ op: mark + "downgrade", id: x.id, utility: x.utility, age_days: x.age_days })),
      ...plan.promote.map((x) => ({ op: mark + "promote", id: x.id, utility: x.utility })),
      ...plan.facts.map((x) => ({ op: mark + "fact-invalidate", id: x.id, canonical: x.canonical, reason: x.reason })),
      ...plan.abstained.map((x) => ({ op: "abstain", a: x.a, b: x.b, delta: x.delta })),
    ],
  };
  writePolicyRun(DB, run);
  return {
    ...run, plan, counts, pre, post, gate,
    audits: appliedAudits,
  };
}
