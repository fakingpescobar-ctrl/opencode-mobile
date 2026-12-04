// Индексатор markdown-памяти мобайл-агента в SQLite FTS5.
// Работает на встроенном musl-Bun (bun:sqlite), без внешних зависимостей.
// Экспортируемые функции используются и самостоятельно (тесты/бенч),
// и из memory.js через import при встраивании ядра в APK.

import { createHash } from "crypto";
import { readFileSync, statSync, readdirSync, mkdirSync, writeFileSync } from "fs";
import { join, relative, basename } from "path";
import { analyze, forTrigram } from "./memory-lemma.js";

// Слой сущностей. Раньше у трёх хранилищ (записи, документы, факты) не было
// общих узлов: связать их можно было только через имя файла. Понятия
// («Haru-4B», «RTX 3080», «memory_index_relock») живут здесь и получают
// стабильный id ent:<kind>:<slug>, на который ссылаются рёбра graph.
// DDL вынесен отдельно: linkEntities вызывается и из store, до первой
// индексации, поэтому таблица должна подниматься сама.
export const ENTITY_SCHEMA = `
CREATE TABLE IF NOT EXISTS entity (
  id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
  aliases TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, last_seen INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_entity_kind ON entity(kind);
CREATE INDEX IF NOT EXISTS idx_entity_name ON entity(name);
`;

// Версия чанкера. Меняется при любой правке нарезки: sha и mtime файла не
// отражают код, поэтому без этого поля обновление APK оставляло в базе старые
// чанки (144 из 146-й сборки), и новый чанкер не применялся до правки каждого
// документа. Смена версии = одноразовая переиндексация всех источников.
// 0 — строки, записанные до появления колонки.
export const CHUNKER_VERSION = 1;

export const DOC_SCHEMA = `
CREATE TABLE IF NOT EXISTS doc_sources (
  path TEXT PRIMARY KEY, sha TEXT NOT NULL, mtime INTEGER NOT NULL,
  chunks INTEGER NOT NULL, kind TEXT NOT NULL, indexed_at INTEGER NOT NULL,
  chunker INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS doc_chunks (
  id TEXT PRIMARY KEY, source TEXT NOT NULL, heading TEXT NOT NULL,
  line_from INTEGER NOT NULL, line_to INTEGER NOT NULL, kind TEXT NOT NULL,
  text TEXT NOT NULL, trigram TEXT NOT NULL, anchors TEXT NOT NULL,
  lemmas TEXT NOT NULL DEFAULT '',
  sha TEXT NOT NULL, created INTEGER NOT NULL,
  ord INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_doc_chunks_source ON doc_chunks(source);
CREATE INDEX IF NOT EXISTS idx_doc_chunks_kind ON doc_chunks(kind);
CREATE VIRTUAL TABLE IF NOT EXISTS doc_fts USING fts5(
  chunk_id UNINDEXED, text, tokenize='trigram'
);
CREATE VIRTUAL TABLE IF NOT EXISTS anchor_fts USING fts5(
  chunk_id UNINDEXED, anchors, tokenize='unicode61 remove_diacritics 2'
);
-- v4: тот же набор строк, но токенайзер держит технические идентификаторы
-- (UUID, пакетные имена, пути с точками/дефисами) одним токеном. v3 читает
-- anchor_fts и не меняется; v4-ядро подключается к anchor_fts_v4.
CREATE VIRTUAL TABLE IF NOT EXISTS anchor_fts_v4 USING fts5(
  chunk_id UNINDEXED, anchors, tokenize='unicode61 remove_diacritics 2 tokenchars ''-_.'''
);
-- Слой сущностей. Раньше у трёх хранилищ (записи, документы, факты) не было
-- общих узлов: связать их можно было только через имя файла. Понятия
-- («Haru-4B», «RTX 3080», «memory_index_relock») живут здесь и получают
-- стабильный id ent:<kind>:<slug>, на который ссылаются рёбра graph.
${ENTITY_SCHEMA}
`;

// Имя v4-таблицы якорей — единственный контракт, который нужно ядру v4.
export const ANCHOR_FTS_V4 = "anchor_fts_v4";

// v4: сырые технические идентификаторы (org.opencode.mobile.debug, apk-53,
// sha256-строки, пути) не попадают в канонические якоря analyze(). Добавляем
// их ТОЛЬКО в v4-таблицу — v3-колонка anchors остаётся байтно прежней.
export function rawIdentifiers(text, limit = 16) {
  const seen = new Set();
  for (const m of String(text || "").matchAll(/[a-z0-9][a-z0-9_.-]{2,}/gi)) {
    const s = m[0];
    if (/[.-]/.test(s) && /[a-z]/i.test(s) && !seen.has(s.toLowerCase())) seen.add(s.toLowerCase());
  }
  return [...seen].slice(0, limit);
}

// Классификацияkind по имени файла — вес авторитетности берётся отсюда же.
export const KIND_BY_FILE = {
  // legacy: старые чанки в живой БД до переезда правил в AGENTS.md
  "ПРАВИЛА.md": "rule",
  "agent-rules.md": "rule",
  "AGENTS.md": "rule",
  "СОСТОЯНИЕ.md": "state",
  "ЖУРНАЛ.md": "journal",
  "ХАРНЕС.md": "path",
  "АРХИТЕКТУРА_ПАМЯТИ.md": "rule",
  "КАТАЛОГ_ПЕРЕДЕЛОК.md": "catalog",
  "АРХИВ_СОСТОЯНИЯ.md": "journal",
  "MOLTBOOK_ADVICE.md": "advice",
  // Отчёт разового исследования — справочный артефакт, не рабочее правило.
  // Классифицируем ниже advice, чтобы его массив чанков не сдвигал ord
  // канонических источников в FTS (иначе падал gold recall по якорю advice).
  "ИССЛЕДОВАНИЕ_ПАМЯТИ_АГЕНТОВ.md": "report",
};
export const AUTHORITY = { rule: 1.0, state: 0.95, path: 0.9, catalog: 0.8, journal: 0.7, doc: 0.6, advice: 0.5, report: 0.4 };
export function kindOf(relPath) {
  const base = basename(relPath);
  return KIND_BY_FILE[base] || "doc";
}

// Ищем только РЕАЛЬНЫЕ значения секретов, а не упоминания слов «ghtoken»:
// в правилах эти слова встречаются как текст (путь к файлу токена), и если
// отфильтровать по самому слову — потеряем большую часть рабочей памяти.
const SECRET_PATTERNS = [
  /\bghp_[A-Za-z0-9]{20,}/i,                 // GitHub personal access token
  /\bgithub_pat_[A-Za-z0-9_]{30,}/i,          // GitHub fine-grained token
  /-----BEGIN [A-Z ]*PRIVATE KEY/i,           // приватный ключ
  /(?:authorization\s*[:=]\s*)?Bearer\s+[A-Za-z0-9._-]{20,}/i, // Bearer + значение
  /\b(?:token|secret|password|pars?k)\s*[:=]\s*['\"]?[A-Za-z0-9._-]{24,}['\"]?/i,
];
export function looksSecret(text) {
  return SECRET_PATTERNS.some((re) => re.test(text));
}

// ---- Сущности: детерминированное извлечение понятий -------------------------
// Слой нужен не ради красоты, а чтобы связать три хранилища (разговорные
// записи, чанки документов, факты) одним пространством узлов. Раньше общий
// мост был только «имя файла», поэтому граф не мог ответить на «что мы знаем
// про Haru-4B» одним обходом. Здесь только шаблоны с низким риском ошибки:
// без LLM, без сети, одинаковый результат на одном и том же тексте.
export const ENTITY_LIMIT = 12;
const ENTITY_MODEL_RE = /\b(?:qwen|gemma|llama|haru|whisper|mistral|deepseek|falcon|phi)[a-z0-9._-]*/gi;
const ENTITY_HW_RE = /\b(?:rtx|gtx|adreno|snapdragon|dimensity|exynos)\s?\d{0,4}[a-z0-9]*/gi;
const ENTITY_DEVICE_RE = /\bcph\d{3,5}\b/gi;
const ENTITY_TECH = [
  "android", "linux", "sqlite", "fts5", "mcp", "bun", "kotlin", "gradle", "apk",
  "adb", "gguf", "ncnn", "vulkan", "opengl", "ffmpeg", "opencode", "moltbook",
  "github", "typescript", "javascript", "termux", "magisk", "wasm", "python",
];
const ENTITY_TECH_RE = new RegExp("\\b(?:" + ENTITY_TECH.join("|") + ")\\b", "gi");
const ENTITY_FILE_EXT_RE = /\.(?:md|markdown|jsonl?|js|mjs|kt|kts|so|sh|apk|sqlite|db|txt|log|zip|tar|gz|png|jpg|webp)$/i;

// Один и тот же смысл не должен распадаться из-за пробелов и дефисов:
// «RTX 3080» и «rtx3080», «Haru-4B» и «haru4b» — это один узел.
export function entitySlug(name) {
  return String(name || "").toLowerCase().replace(/ё/g, "е")
    .replace(/[^a-z0-9а-я]+/gi, "").slice(0, 64);
}

export function entityId(kind, name) {
  const slug = entitySlug(name);
  return slug ? `ent:${kind}:${slug}` : "";
}

// Типизированные понятия проекта. Ключевое слово обязательно: иначе любое
// словосочетание с заглавной буквы стало бы «проектом» и граф заполнился бы
// шумом. Имя — до четырёх слов, каждое следующее должно начинаться с заглавной
// или цифры, поэтому «проект OpenCode Mobile использует» даёт только имя.
// Точка не входит в имя намеренно: иначе «OpenCode Mobile. Haru-4B» склеилось
// бы в один проект, перепрыгнув границу предложения.
const PROPER_NAME = String.raw`[A-ZА-ЯЁ][\wА-Яа-яЁё+-]*(?:\s+[A-ZА-ЯЁ0-9][\wА-Яа-яЁё+-]*){0,3}`;
const ENTITY_PROJECT_RE = new RegExp(
  String.raw`(?<![\p{L}])(?:[Пп]роект\p{L}*|[Pp]roject\p{L}*)\s+[«"'“]?(${PROPER_NAME})`, "gu");
const ENTITY_SUBSYSTEM_RE = new RegExp(
  String.raw`(?<![\p{L}])(?:[Пп]одсистем\p{L}*|[Ss]ubsystem\p{L}*|[Кк]омпонент\p{L}*|[Cc]omponent\p{L}*|[Мм]одул\p{L}*|[Mm]odule\p{L}*)\s+[«"'“]?(${PROPER_NAME})`, "gu");
const ENTITY_EXPERIMENT_RE = new RegExp(
  String.raw`(?<![\p{L}])(?:[Ээ]ксперимент\p{L}*|[Ee]xperiment\p{L}*|[Ии]сследован\p{L}*|[Rr]esearch\p{L}*)\s+[«"'“]?(${PROPER_NAME})`, "gu");

// Порядок важен: сначала самые специфичные виды (проект, подсистема,
// эксперимент, модель, железо, дата, идентификатор), иначе общие tech-слова
// съедят лимит и понятие потеряется.
export function extractEntities(text, opts = {}) {
  const s = String(text || "");
  const limit = Math.max(1, Math.min(Number(opts.limit) || ENTITY_LIMIT, 32));
  const out = new Map();
  const perKind = new Map();
  const caps = {
    project: 3, subsystem: 3, experiment: 2,
    model: 4, hardware: 4, date: 2, identifier: 6, tech: 4,
  };
  const add = (kind, raw) => {
    if (out.size >= limit) return;
    const name = String(raw || "").replace(/\s+/g, " ").trim();
    if (name.length < 2 || name.length > 80) return;
    if (kind === "identifier" && ENTITY_FILE_EXT_RE.test(name)) return;
    if ((perKind.get(kind) || 0) >= (caps[kind] || 4)) return;
    const id = entityId(kind, name);
    if (!id || out.has(id)) return;
    out.set(id, { id, kind, name });
    perKind.set(kind, (perKind.get(kind) || 0) + 1);
  };
  for (const m of s.matchAll(ENTITY_PROJECT_RE)) add("project", m[1]);
  for (const m of s.matchAll(ENTITY_SUBSYSTEM_RE)) add("subsystem", m[1]);
  for (const m of s.matchAll(ENTITY_EXPERIMENT_RE)) add("experiment", m[1]);
  for (const m of s.matchAll(ENTITY_MODEL_RE)) add("model", m[0]);
  for (const m of s.matchAll(ENTITY_HW_RE)) add("hardware", m[0]);
  for (const m of s.matchAll(ENTITY_DEVICE_RE)) add("hardware", m[0]);
  // Даты — ось времени: без них «ноябрь/декабрь» остаются прозой.
  for (const m of s.matchAll(/\b(20\d{2})-(\d{2})-(\d{2})\b/g)) add("date", `${m[1]}-${m[2]}-${m[3]}`);
  for (const m of s.matchAll(/\b(\d{2})\.(\d{2})\.(20\d{2})\b/g)) add("date", `${m[3]}-${m[2]}-${m[1]}`);
  // Технические идентификаторы в бэктиках и «слитные» имена вида snake_case.
  for (const m of s.matchAll(/`([^`\n]{3,60})`/g)) add("identifier", m[1]);
  for (const m of s.matchAll(/\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b/gi)) add("identifier", m[0]);
  for (const m of s.matchAll(ENTITY_TECH_RE)) add("tech", m[0]);
  return [...out.values()];
}

// Типизированные связи между понятиями: не «упоминается рядом», а «A — часть B»
// или «A зависит от B». Паттерны намеренно узкие: связь создаётся только когда
// обе стороны названы явно. Для depends_on оба конца должны быть уже известными
// понятиями (модель/железо/технология), иначе узел не выдумывается из прозы.
const PART_OF_MARK = String.raw`(?:подсистем\p{L}*|компонент\p{L}*|част\p{L}*|модул\p{L}*|subsystem\p{L}*|component\p{L}*|module\p{L}*)`;
const TYPED_REL_PATTERNS = [
  {
    relation: "part_of", left: "subsystem", right: "project",
    // Флаги без i: PROPER_NAME должен требовать заглавную букву, а не
    // принимать «зависит» за продолжение имени.
    re: new RegExp(String.raw`(${PROPER_NAME})\s*(?:—|–|-|is|является|это)?\s*${PART_OF_MARK}\s+(?:проект\p{L}*\s+|of\s+)?(${PROPER_NAME})`, "gu"),
  },
  {
    relation: "part_of", left: "subsystem", right: "project",
    re: new RegExp(String.raw`(${PROPER_NAME})\s+(?:входит в|является частью|в составе)\s+(?:проект\p{L}*\s+)?(${PROPER_NAME})`, "gu"),
  },
  {
    relation: "depends_on",
    re: new RegExp(String.raw`(${PROPER_NAME})\s+(?:зависит от|depends on)\s+(${PROPER_NAME})`, "gu"),
  },
];

function cleanEntityName(raw) {
  return String(raw || "").replace(/\s+/g, " ").trim()
    .replace(/^[«"'“]+|[.,;:»"'”]+$/g, "").slice(0, 80);
}

export function extractTypedRelations(text, entities) {
  const s = String(text || "");
  const nodes = new Map();
  const edges = [];
  const addNode = (kind, raw) => {
    const name = cleanEntityName(raw);
    if (name.length < 2) return "";
    const id = entityId(kind, name);
    if (!id) return "";
    if (!nodes.has(id)) nodes.set(id, { id, kind, name });
    return id;
  };
  const known = new Map();
  const list = Array.isArray(entities) ? entities : extractEntities(s, { limit: 32 });
  for (const e of list) known.set(entitySlug(e.name), e.id);
  for (const pat of TYPED_REL_PATTERNS) {
    for (const m of s.matchAll(pat.re)) {
      const a = String(m[1] || "").trim();
      const b = String(m[2] || "").trim();
      if (!a || !b) continue;
      const from = pat.left ? addNode(pat.left, a) : (known.get(entitySlug(a)) || "");
      const to = pat.right ? addNode(pat.right, b) : (known.get(entitySlug(b)) || "");
      if (!from || !to || from === to) continue;
      if (edges.some((e) => e.from === from && e.to === to && e.relation === pat.relation)) continue;
      edges.push({ from, to, relation: pat.relation });
    }
  }
  return { nodes: [...nodes.values()], edges };
}

// Upsert сущности + ребро от записи к понятию. Если таблицы graph нет (индекс
// используется отдельно от ядра), молча возвращаем пусто: связывание — надстройка,
// а не условие индексации.
export function linkEntities(DB, refId, text, opts = {}) {
  const at = Number(opts.at) || Date.now();
  const relation = String(opts.relation || "mentions_entity");
  const entities = extractEntities(text, opts);
  const typed = extractTypedRelations(text, entities);
  const all = new Map(entities.map((e) => [e.id, e]));
  for (const n of typed.nodes) if (!all.has(n.id)) all.set(n.id, n);
  if (!all.size) return [];
  try { DB.prepare("SELECT 1 FROM graph LIMIT 1").get(); } catch { return []; }
  // store может прийти раньше первой индексации — таблица поднимается сама.
  try { DB.exec(ENTITY_SCHEMA); } catch { return []; }
  const up = DB.prepare(`INSERT INTO entity(id, kind, name, created, last_seen)
    VALUES (?, ?, ?, ?, ?)
    ON CONFLICT(id) DO UPDATE SET last_seen=excluded.last_seen`);
  const ins = DB.prepare("INSERT OR IGNORE INTO graph(source, target, relation, created) VALUES (?, ?, ?, ?)");
  const insOld = DB.prepare("INSERT OR IGNORE INTO graph(source, target, relation) VALUES (?, ?, ?)");
  const put = (source, target, rel) => {
    try { ins.run(source, target, rel, at); } catch { insOld.run(source, target, rel); }
  };
  for (const e of all.values()) {
    up.run(e.id, e.kind, e.name, at, at);
    put(refId, e.id, relation);
  }
  for (const edge of typed.edges) put(edge.from, edge.to, edge.relation);
  return [...all.keys()];
}


export function sha256(text) {
  return createHash("sha256").update(text).digest("hex");
}

// Чанкование: режем по заголовкам, затем длинные секции — на куски ≤ maxLen
// с перекрытием overlap (чтобы фраза на стыке не потерялась).
export function chunkMarkdown(text, source, kind, maxLen = 800, overlap = 80) {
  const lines = String(text).split("\n");
  const sections = [];
  let heading = "";
  let buf = [];
  let start = 1;
  const flush = (endLine) => {
    const body = buf.join("\n").trim();
    if (body) sections.push({ heading, body, line_from: start, line_to: endLine });
    buf = [];
  };
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const m = /^(#{1,6})\s+(.*)$/.exec(line);
    if (m) {
      flush(i); // предыдущая секция заканчивается перед новым заголовком
      heading = m[2].trim();
      start = i + 1;
      buf = [line];
    } else {
      if (buf.length === 0) start = i + 1;
      buf.push(line);
    }
  }
  flush(lines.length);

  const out = [];
  for (const sec of sections) {
    const body = sec.body;
    if (body.length <= maxLen) {
      out.push({ ...sec, text: body });
      continue;
    }
    let pos = 0;
    let part = 0;
    while (pos < body.length) {
      const end = Math.min(pos + maxLen, body.length);
      let slice = body.slice(pos, end);
      // Не рвём последнюю строку без необходимости: откатываемся к переводу строки.
      if (end < body.length) {
        const cut = slice.lastIndexOf("\n");
        if (cut > maxLen * 0.6) {
          slice = slice.slice(0, cut);
        }
      }
      const from = sec.line_from + Math.floor((pos / body.length) * (sec.line_to - sec.line_from));
      const to = sec.line_from + Math.floor((Math.min(end, body.length) / body.length) * (sec.line_to - sec.line_from));
      out.push({
        heading: part === 0 ? sec.heading : `${sec.heading} (${part + 1})`,
        body: slice,
        text: slice,
        line_from: from,
        line_to: Math.max(from, to),
      });
      if (end >= body.length) break;
      pos = Math.max(pos + 1, end - overlap);
      part++;
    }
  }
  return out.map((c, idx) => ({
    ...c,
    id: `${source}:${c.line_from}:${idx}:${sha256(c.text).slice(0, 12)}`,
    source,
    kind,
  }));
}

// Закрытый контейнер источников. Приоритет без конфликтов:
//   opts.whitelist  — явный override для тестов (манифест не читается);
//   opts.manifest===false — явный открытый режим;
//   манифест есть   — индексируем только перечисленные в нём файлы;
//   манифеста нет   — bootstrap из allowlist стартового комплекта; обход дерева
//                     остаётся только для whitelist/тестов.
// sha256 в манифесте — не «версия контента», а замок: несовпадение исключает
// источник, чтобы подброшенный файл не попал в индекс молча.
const MANIFEST_REL = "memory/sources.json";

// Стартовый комплект WorkspaceSeed кладёт в MOBILE_AGENT при первом запуске.
// Раньше без манифеста индекс просто не поднимался, и на чистой установке
// память по документам молчала: документы есть, разрешения на индексацию нет.
// Bootstrap индексирует ровно эти имена — новые пути по-прежнему требуют
// явного relock, поэтому контейнер остаётся закрытым.
export const BOOTSTRAP_SOURCES = ["СОСТОЯНИЕ.md", "ЖУРНАЛ.md", "ХАРНЕС.md"];

function readSourceManifest(docsDir, opts) {
  if (opts.whitelist || opts.manifest === false) return null;
  try {
    const m = JSON.parse(readFileSync(join(docsDir, MANIFEST_REL), "utf8"));
    return Array.isArray(m && m.sources) ? m : null;
  } catch { return null; }
}

function sha256File(full) {
  return sha256(readFileSync(full, "utf8"));
}

function writeSourceManifest(docsDir, sources) {
  mkdirSync(join(docsDir, "memory"), { recursive: true });
  const manifest = {
    version: 1,
    note: "Источники ядра памяти. sha — замок: правка одобренного файла обновляет замок при следующем индексе, новый путь требует memory_index_relock.",
    sources,
  };
  writeFileSync(join(docsDir, MANIFEST_REL), JSON.stringify(manifest, null, 2) + "\n", "utf8");
  return manifest;
}

// Пересчёт замка без ручного sha256sum. Обновляем только уже одобренные пути:
// их содержимое меняет сам агент/пользователь, и требовать правки JSON после
// каждой строки — это способ держать индекс мёртвым. Новые пути появляются
// только через add (memory_index_relock), то есть явное решение.
export function relockManifest(docsDir, opts = {}) {
  const m = readSourceManifest(docsDir, {});
  if (!m) return { ok: false, reason: "no-manifest", relocked: [], added: [], missing: [] };
  const relocked = [];
  const missing = [];
  const added = [];
  const byPath = new Map();
  for (const s of m.sources) {
    const rel = String((s && s.path) || "");
    if (!rel || byPath.has(rel)) continue;
    const full = join(docsDir, rel);
    let sha;
    try {
      if (relative(docsDir, full).startsWith("..") || !statSync(full).isFile()) {
        missing.push(rel);
        continue;
      }
      sha = sha256File(full);
    } catch {
      missing.push(rel);
      continue;
    }
    if (String(s.sha || "").toLowerCase() !== sha) relocked.push(rel);
    byPath.set(rel, sha);
  }
  for (const raw of Array.isArray(opts.add) ? opts.add : []) {
    const rel = String(raw || "").trim().replace(/^\.\//, "");
    if (!rel || byPath.has(rel) || !rel.endsWith(".md")) continue;
    const full = join(docsDir, rel);
    try {
      if (relative(docsDir, full).startsWith("..") || !statSync(full).isFile()) {
        missing.push(rel);
        continue;
      }
      byPath.set(rel, sha256File(full));
      added.push(rel);
    } catch {
      missing.push(rel);
    }
  }
  if (relocked.length || added.length) {
    writeSourceManifest(docsDir, [...byPath].map(([path, sha]) => ({ path, sha })));
  }
  return { ok: true, relocked, added, missing, total: byPath.size };
}

// Первый запуск: манифеста нет, но стартовый комплект уже на диске. Собираем
// контейнер из него, чтобы память работала из коробки. Пустой каталог — не
// повод писать пустой манифест: честнее остаться в no-manifest и сказать об этом.
export function bootstrapManifest(docsDir) {
  if (readSourceManifest(docsDir, {})) return { created: false, sources: [] };
  const sources = [];
  for (const rel of BOOTSTRAP_SOURCES) {
    try {
      const full = join(docsDir, rel);
      if (statSync(full).isFile()) sources.push({ path: rel, sha: sha256File(full) });
    } catch {
      // нет файла — это не ошибка старта, просто источник не создан
    }
  }
  if (!sources.length) return { created: false, sources: [] };
  writeSourceManifest(docsDir, sources);
  return { created: true, sources: sources.map((s) => s.path) };
}

export function manifestStatus(docsDir) {
  const m = readSourceManifest(docsDir, {});
  if (!m) return { enabled: false, accepted: 0, stale: [], missing: [], rejected: [], total: 0 };
  const stale = [];
  const missing = [];
  let accepted = 0;
  for (const s of m.sources) {
    const rel = String((s && s.path) || "");
    try {
      const full = join(docsDir, rel);
      if (relative(docsDir, full).startsWith("..") || !statSync(full).isFile()) {
        missing.push(rel);
      } else if (s.sha && sha256(readFileSync(full, "utf8")) !== String(s.sha).toLowerCase()) {
        stale.push(rel);
      } else accepted++;
    } catch {
      missing.push(rel);
    }
  }
  // rejected оставлен для совместимости со старыми читателями статуса.
  return { enabled: true, accepted, stale, missing, rejected: [...stale, ...missing], total: m.sources.length };
}

// Точка автономного старта: ядро само читает свой контейнер, сверяет замки
// и индексирует только доверенные источники. Нет манифеста — пробуем bootstrap
// из стартового комплекта; нет и его — честный no-manifest (при
// requireManifest:false — явный открытый режим для миграции/тестов).
export function bootContainer(DB, root, opts = {}) {
  const initial = manifestStatus(root);
  if (!initial.enabled && opts.requireManifest === false) {
    const r = indexDocs(DB, root, { ...opts, manifest: false });
    return { ...r, status: "open", root, accepted: r.files, stale: [], missing: [],
      rejected: [], total: r.files, bootstrapped: [], relocked: [], index_sha: containerSha(DB) };
  }
  let status = initial;
  let bootstrapped = [];
  if (!status.enabled) {
    const boot = bootstrapManifest(root);
    if (!boot.created) {
      return { status: "no-manifest", root, files: 0, ...status, bootstrapped, relocked: [],
        index_sha: containerSha(DB) };
    }
    bootstrapped = boot.sources;
    status = manifestStatus(root);
  }
  let relocked = [];
  if (status.stale.length) {
    const rl = relockManifest(root, {});
    relocked = rl.relocked || [];
    if (rl.ok) status = manifestStatus(root);
  }
  const r = indexDocs(DB, root, opts);
  return {
    ...r,
    status: bootstrapped.length ? "bootstrapped" : (status.rejected.length ? "partial" : "ok"),
    root, ...status, bootstrapped, relocked, index_sha: containerSha(DB),
  };
}

export function containerSha(DB) {
  try {
    const rows = DB.prepare("SELECT path, sha FROM doc_sources ORDER BY path").all();
    // Версия чанкера входит в сигнатуру: правка нарезки меняет то, что лежит
    // в индексе, хотя sha документов прежние. Без этого cached-гейт и baseline
    // сравнивали бы разные движки под одним index_sha.
    return createHash("sha256").update(JSON.stringify({ chunker: CHUNKER_VERSION, rows })).digest("hex").slice(0, 16);
  } catch { return ""; }
}

// Собрать список .md-файлов: корень MOBILE_AGENT + docs/, без tmp/ и архивов/.
export function collectSources(docsDir, opts = {}) {
  const files = [];
  const whitelist = opts.whitelist || null;
  const manifest = readSourceManifest(docsDir, opts);
  if (manifest) {
    const seen = new Set();
    for (const s of manifest.sources) {
      const rel = String(s && s.path || "");
      if (!rel || seen.has(rel)) continue;
      const full = join(docsDir, rel);
      // Запрет выхода за каталог памяти: манифест не может сослаться на /etc.
      if (relative(docsDir, full).startsWith("..")) continue;
      try {
        if (!statSync(full).isFile()) continue;
        if (s.sha && sha256(readFileSync(full, "utf8")) !== String(s.sha).toLowerCase()) continue;
      } catch { continue; }
      seen.add(rel);
      files.push({ full, rel });
    }
  } else {
    const walk = (dir, prefix = "") => {
      let entries;
      try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
      for (const ent of entries) {
        if (ent.name === "tmp" || ent.name === "архивы" || ent.name === "opencode" || ent.name === "tools") continue;
        if (ent.name.startsWith(".")) continue;
        const full = join(dir, ent.name);
        const rel = prefix ? `${prefix}/${ent.name}` : ent.name;
        if (ent.isDirectory()) {
          if (prefix === "" && ent.name !== "docs") continue; // только docs/ вложенностью
          walk(full, rel);
        } else if (ent.isFile() && ent.name.endsWith(".md")) {
          if (whitelist && !whitelist.includes(rel)) continue;
          files.push({ full, rel });
        }
      }
    };
    walk(docsDir);
  }
  // Канонический порядок: сначала авторитетные источники, затем путь.
  // ord = fileIdx*100000 + chunkIdx, поэтому порядок обхода не может зависеть
  // от readdirSync — иначе пересборка FTS меняет топ ядра (/apk-53/).
  files.sort((a, b) =>
    (AUTHORITY[kindOf(b.rel)] ?? 0.6) - (AUTHORITY[kindOf(a.rel)] ?? 0.6) ||
    (a.rel < b.rel ? -1 : a.rel > b.rel ? 1 : 0));
  // Правила живут в корневом AGENTS.md рядом с MOBILE_AGENT. Индексируем его
  // неявно: манифест запрещает выход за docsDir, а правила нужны поиску.
  // Добавляем после сортировки, чтобы не сдвигать ord рабочих доков.
  if (!files.some((f) => f.rel === "AGENTS.md")) {
    const full = join(docsDir, "..", "AGENTS.md");
    try {
      if (statSync(full).isFile()) files.push({ full, rel: "AGENTS.md" });
    } catch {}
  }
  return files;
}

function statsOf(DB) {
  const r = DB.prepare("SELECT count(*) n FROM doc_chunks").get();
  const s = DB.prepare("SELECT count(*) n FROM doc_sources").get();
  return { chunks: r?.n || 0, sources: s?.n || 0 };
}

// Проиндексировать список файлов [{full, rel}]. Возвращает статистику.
// Инкрементально: если sha и mtime совпадают с записанными — файл пропускается.
export function indexFiles(DB, files, opts = {}) {
  DB.exec(DOC_SCHEMA);
  // Старые базы не знают про ord — добавляем колонку точечно, без миграции.
  try { DB.exec("ALTER TABLE doc_chunks ADD COLUMN ord INTEGER NOT NULL DEFAULT 0"); } catch {}
  // Та же точечная миграция для версии чанкера: 0 = нарезка до 148-й сборки.
  try { DB.exec("ALTER TABLE doc_sources ADD COLUMN chunker INTEGER NOT NULL DEFAULT 0"); } catch {}
  const now = Date.now();
  let added = 0, updated = 0, skipped = 0, secret = 0;
  const getSource = DB.prepare("SELECT sha, mtime, chunks, chunker FROM doc_sources WHERE path = ?");
  const delChunks = DB.prepare("DELETE FROM doc_chunks WHERE source = ?");
  const delFtsDoc = DB.prepare("DELETE FROM doc_fts WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source = ?)");
  const delFtsAnchor = DB.prepare("DELETE FROM anchor_fts WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source = ?)");
  // v4 чистится и наполняется тем же набором строк, что и v3, в том же порядке.
  const delFtsAnchorV4 = DB.prepare(`DELETE FROM ${ANCHOR_FTS_V4} WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source = ?)`);
  const insSource = DB.prepare(`INSERT INTO doc_sources(path, sha, mtime, chunks, kind, indexed_at, chunker)
    VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(path) DO UPDATE SET
    sha=excluded.sha, mtime=excluded.mtime, chunks=excluded.chunks, kind=excluded.kind, indexed_at=excluded.indexed_at, chunker=excluded.chunker`);
  const insChunk = DB.prepare(`INSERT INTO doc_chunks(id, source, heading, line_from, line_to, kind, text, trigram, anchors, lemmas, sha, created, ord)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`);
  const insFtsDoc = DB.prepare("INSERT INTO doc_fts(chunk_id, text) VALUES (?, ?)");
  const insFtsAnchor = DB.prepare("INSERT INTO anchor_fts(chunk_id, anchors) VALUES (?, ?)");
  const insFtsAnchorV4 = DB.prepare(`INSERT INTO ${ANCHOR_FTS_V4}(chunk_id, anchors) VALUES (?, ?)`);

  const run = DB.transaction(() => {
    for (let fileIdx = 0; fileIdx < files.length; fileIdx++) {
      const { full, rel } = files[fileIdx];
      let text, mtime;
      try {
        text = readFileSync(full, "utf8");
        mtime = Math.floor(statSync(full).mtimeMs);
      } catch (e) {
        continue;
      }
      const sha = sha256(text);
      const prev = getSource.get(rel);
      if (prev && prev.sha === sha && prev.mtime === mtime && prev.chunker === CHUNKER_VERSION) { skipped++; continue; }
      if (looksSecret(text)) { secret++; continue; }
      const kind = kindOf(rel);
      const chunks = chunkMarkdown(text, rel, kind, opts.maxLen || 800, opts.overlap || 80);
      // created — это возраст конкретного чанка, а не время переиндексации файла.
      // Иначе правка одного абзаца делает «свежими» все чанки документа, и
      // составляющая свежести вытесняет эталон, который вообще не менялся.
      // id чанка включает source, номер строки и sha текста, поэтому у
      // неизменившегося чанка он совпадает — старое время и сохраняем.
      const oldCreated = prev
        ? new Map(
            DB.prepare("SELECT id, created FROM doc_chunks WHERE source = ?")
              .all(rel)
              .map((r) => [r.id, r.created]),
          )
        : new Map();
      if (prev) {
        delFtsDoc.run(rel);
        delFtsAnchor.run(rel);
        delFtsAnchorV4.run(rel);
        // Старые рёбра чанков этого файла снимаются вместе с чанками: id чанка
        // включает sha текста, поэтому правка абзаца рождает новый id, а ребро
        // старого осталось бы висеть в графе мёртвым узлом.
        try {
          DB.prepare("DELETE FROM graph WHERE source IN (SELECT id FROM doc_chunks WHERE source=?)").run(rel);
        } catch { /* графа нет — индекс живёт отдельно */ }
        delChunks.run(rel);
      }
      let ci = 0;
      for (const c of chunks) {
        const parsed = analyze(c.text);
        const anchors = parsed.anchors.join(" ");
        const lemmas = parsed.lemmas.join(" ");
        const trigram = forTrigram(c.text);
        // ord — позиция чанка в каноническом порядке обхода файлов. Он не
        // меняется при инкрементальных правках: файл всегда занимает одно и
        // то же место в массиве files, поэтому переиндексация одного документа
        // не перемещает его чанки относительно остальных.
        insChunk.run(c.id, c.source, c.heading, c.line_from, c.line_to, c.kind, c.text, trigram, anchors, lemmas, sha, oldCreated.get(c.id) ?? now, fileIdx * 100000 + ci);
        // Понятия из чанка становятся узлами графа. Это и есть мост между
        // документами и остальной памятью: запрос по сущности дойдёт до чанка
        // даже там, где FTS не совпал ни одним словом.
        linkEntities(DB, c.id, c.heading + "\n" + c.text, { at: now });
        ci++;
      }
      insSource.run(rel, sha, mtime, chunks.length, kind, now, CHUNKER_VERSION);
      if (prev) updated++; else added++;
    }
    // Пересчитать ord для ВСЕХ чанков, включая те, что достались от старой БД
    // с нулевым ord. Порядок файлов берём из того же массива files, который
    // обошёл индексатор, номер чанка — из его id (source:line:idx:sha).
    const fileOrder = new Map(files.map((f, i) => [f.rel, i]));
    const updOrd = DB.prepare("UPDATE doc_chunks SET ord = ? WHERE id = ?");
    for (const c of DB.prepare("SELECT id, source FROM doc_chunks").all()) {
      const fi = fileOrder.get(c.source);
      const ci = Number(String(c.id).split(":")[2]) || 0;
      updOrd.run((fi == null ? 1000000 : fi) * 100000 + ci, c.id);
    }
    // Пересобрать FTS целиком в порядке ord. Иначе удаление и повторная вставка
    // чанков при правке документа меняет rowid в FTS; у частого якоря (`apk`)
    // bm25 почти нулевой во всех строках, и ORDER BY score возвращает их в
    // порядке rowid — эталон выпадал из якорного пула (инцидент g11, apk-53).
    // Теперь порядок строк FTS детерминирован содержимым и не зависит от истории.
    DB.exec("DELETE FROM doc_fts; DELETE FROM anchor_fts; DELETE FROM " + ANCHOR_FTS_V4 + ";");
    const all = DB.prepare("SELECT id, text, anchors FROM doc_chunks ORDER BY ord, id").all();
    for (const c of all) {
      insFtsDoc.run(c.id, c.text);
      insFtsAnchor.run(c.id, c.anchors);
      // v4: канонические якоря + сырые идентификаторы. v3-строка не меняется.
      insFtsAnchorV4.run(c.id, (c.anchors + " " + rawIdentifiers(c.text).join(" ")).trim());
    }
  });
  run();
  return { added, updated, skipped, secret, ...statsOf(DB), at: now };
}

// Удобная обёртка: индексировать всю рабочую память.
export function indexDocs(DB, docsDir, opts = {}) {
  const files = collectSources(docsDir, opts);
  const res = indexFiles(DB, files, opts);
  // Источник, убранный из манифеста, должен исчезнуть из индекса: иначе он
  // остаётся в doc_sources/doc_chunks и продолжает выдаваться в поиске, хотя
  // замок его больше не разрешает. Патчим только авторитетный набор: whitelist
  // и manifest:false — это фильтр вызова, а не весь корпус.
  const authoritative = opts.prune !== false && !opts.whitelist && opts.manifest !== false;
  const pruned = authoritative ? pruneSources(DB, files) : [];
  const out = { files: files.length, ...res, pruned };
  // statsOf снят до чистки: после удаления источников счётчики обязаны быть
  // честными, иначе «sources: 2» врёт о том, что реально лежит в индексе.
  if (pruned.length) Object.assign(out, statsOf(DB));
  return out;
}

// Снять с индекса источники, которых больше нет в авторитетном списке.
// Возвращает их пути — молчаливое исчезновение доков хуже, чем видимый список.
function pruneSources(DB, files) {
  const keep = new Set(files.map((f) => f.rel));
  let stale = [];
  try {
    stale = DB.prepare("SELECT path FROM doc_sources").all()
      .map((r) => r.path).filter((p) => !keep.has(p));
  } catch { return []; }
  for (const rel of stale) {
    try {
      DB.prepare("DELETE FROM graph WHERE source IN (SELECT id FROM doc_chunks WHERE source=?)").run(rel);
    } catch { /* графа нет — индекс живёт отдельно */ }
    for (const sql of [
      "DELETE FROM doc_fts WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source=?)",
      "DELETE FROM anchor_fts WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source=?)",
      `DELETE FROM ${ANCHOR_FTS_V4} WHERE chunk_id IN (SELECT id FROM doc_chunks WHERE source=?)`,
      "DELETE FROM doc_chunks WHERE source=?",
      "DELETE FROM doc_sources WHERE path=?",
    ]) {
      try { DB.prepare(sql).run(rel); } catch { /* таблицы может не быть в старой базе */ }
    }
  }
  return stale;
}
