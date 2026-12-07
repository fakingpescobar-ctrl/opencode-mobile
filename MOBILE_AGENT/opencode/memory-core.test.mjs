#!/usr/bin/env bun
// Полный набор тестов ядра памяти мобайл-агента.
// Запуск (через Bun приложения):
//   NATIVE=$(dirname "$(pm path org.opencode.mobile.debug | sed 's/package://' | head -1)")/lib/arm64
//   LD_LIBRARY_PATH="/data/user/0/org.opencode.mobile.debug/files/musl:$NATIVE" \
//     "$NATIVE/libldmusl.so" "$NATIVE/libbun-musl.so" \
//     MOBILE_AGENT/opencode/memory-core.test.mjs
//
// Тесты не трогают живой MCP и не пишут в рабочую БД — только :memory:.
// Живой плагин memory.js в этом наборе не участвует.

import { Database } from "bun:sqlite";
import { readFileSync, readdirSync, mkdirSync, mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const CORE = join(HERE, "memory-core") + "/";
const DOCS = join(HERE, ".."); // MOBILE_AGENT/
// collectSources сам добавляет корневой AGENTS.md (файл правил) — отдельный
// whitelist для него не нужен.
const indexAll = (D, opts = {}) => idx.indexFiles(D, idx.collectSources(DOCS, opts), opts);

const lemma = await import(CORE + "memory-lemma.js");
const idx = await import(CORE + "memory-index.mjs");
const core = await import(CORE + "memory-core.js");
const adaptive = await import(CORE + "memory-adaptive.js");
const mmap = await import(CORE + "memory-map.js");

// Движковые регрессы не должны падать от правки наших же рабочих доков:
// СОСТОЯНИЕ.md/ЖУРНАЛ.md постоянно меняются и вместо эталона попадают в
// якорный пул. Фиксируем эталонный corpus только для таких проверок.
const ENGINE_DOCS = [
  "ХАРНЕС.md", "АРХИТЕКТУРА_ПАМЯТИ.md",
  "КАТАЛОГ_ПЕРЕДЕЛОК.md", "БЕНЧМАРК_СОПРОЦЕССОРА.md",
  "AGENTS.md", "docs/MOLTBOOK_ADVICE.md",
];
const indexEngineDocs = (D) => indexAll(D, { whitelist: ENGINE_DOCS });

let ok = 0;
let bad = 0;
const failures = [];
function eq(actual, expected, label) {
  if (JSON.stringify(actual) === JSON.stringify(expected)) ok++;
  else {
    bad++;
    failures.push((label || "eq") + ": actual=" + JSON.stringify(actual) + " expected=" + JSON.stringify(expected));
  }
}
function truthy(value, label) {
  if (value) ok++;
  else { bad++; failures.push("not true: " + (label || "")); }
}
function section(title) { console.log("\n=== " + title + " ==="); }

// ---------------------------------------------------------------- 1. Леммы
section("1. Лемматизатор и якоря");
{
  eq(typeof lemma.analyze, "function", "модуль загружен");
  const pairs = [
    ["память", "памяти"], ["семантика", "семантического"], ["отчёт", "отчета"],
    ["правило", "правилам"], ["плагин", "плагина"], ["сборка", "собрать"],
    ["sha256", "хэш"], ["журнал", "история"],
  ];
  let anchorHits = 0;
  for (const [a, b] of pairs) {
    const A = lemma.analyze(a).anchors;
    const B = lemma.analyze(b).anchors;
    if (A.some((x) => B.includes(x))) anchorHits++;
  }
  eq(anchorHits, 8, "якоря сводят 8/8 морфологических пар");
  truthy(lemma.analyze("память").lemmas.length > 0, "леммы не пустые");
  eq(lemma.analyze("и в на").anchors.length, 0, "стоп-слова не дают якорей");
  truthy(lemma.fuzzyMatch("память", "памятью"), "fuzzy ловит окончание");
  eq(lemma.fuzzyMatch("память", "погода"), false, "fuzzy не ловит мусор");
  truthy(lemma.forTrigram("Ёж École").includes("еж"), "ё нормализуется в е");
  eq(lemma.analyze("").lemmas.length, 0, "пустой текст → пустой анализ");
  // russian-stemmer: настоящий Snowball, детерминированный результат
  const st = await import(CORE + "russian-stemmer.js");
  eq(st.stemRussian("Отчёта"), "отчет", "Snowball: ё→е и снятие окончания");
  eq(st.stemRussian("ПРАВИЛО"), "прав", "Snowball: регистр и окончание");
}

// ---------------------------------------------------------------- 2. Индекс
section("2. Индексатор и FTS5");
{
  const md = "# Первый\n.Text один\n\n## Второй\nТекст два\n";
  const chunks = idx.chunkMarkdown(md, "test.md", "doc", 40, 5);
  truthy(chunks.length >= 2, "чанкуется по заголовкам");
  eq(new Set(chunks.map((c) => c.id)).size, chunks.length, "id чанков уникальны");
  truthy(chunks.every((c) => c.text.length <= 41), "чанки не превышают maxLen");

  truthy(idx.looksSecret("токен ghp_abcdefghijklmnopqrst здесь"), "ловим ghp_");
  truthy(idx.looksSecret("Authorization: Bearer abcdefghijklmnopqrstu"), "ловим Bearer");
  eq(idx.looksSecret("путь к ghtoken записан в правилах"), false, "слово «ghtoken» не секрет");
  eq(idx.kindOf("AGENTS.md"), "rule", "классификация kind");
  eq(idx.kindOf("MOLTBOOK_ADVICE.md"), "advice", "advice классифицируется");
  eq(idx.sha256("abc"), idx.sha256("abc"), "sha256 детерминирован");

  const DB = new Database(":memory:");
  const wantFiles = idx.collectSources(DOCS).length;
  const stat1 = idx.indexDocs(DB, DOCS);
  truthy(stat1.files >= wantFiles, "найдены все файлы памяти: " + stat1.files + "/" + wantFiles);
  truthy(stat1.chunks > 300, "проиндексировано >300 чанков: " + stat1.chunks);
  eq(stat1.secret, 0, "секретов в памяти нет");
  const stat2 = idx.indexDocs(DB, DOCS);
  eq(stat2.added, 0, "повторная индексация ничего не добавляет");
  eq(stat2.updated, 0, "повторная индексация ничего не обновляет");
  truthy(stat2.skipped >= wantFiles, "инкрементальность работает: " + stat2.skipped + "/" + wantFiles);
  const withLemmas = DB.prepare("SELECT count(*) n FROM doc_chunks WHERE lemmas != ''").get().n;
  truthy(withLemmas > 300, "колонка lemmas заполнена: " + withLemmas);
  const fts = DB.prepare("SELECT count(*) n FROM doc_fts WHERE doc_fts MATCH ?").get('"память"');
  truthy(fts.n > 0, "FTS5 trigram ищет: " + fts.n);
  DB.close();
}

// ------------------------------------------- 2b. Возраст чанков при переиндексации
section("2b. created не обновляется у неизменившихся чанков");
{
  const tmp = mkdtempSync(join(tmpdir(), "mem-created-"));
  const file = join(tmp, "a.md");
  const before = "# Старый\nТекст который не тронем\n\n## Второй\nЕщё текст\n";
  writeFileSync(file, before);
  const DB = new Database(":memory:");
  idx.indexDocs(DB, tmp);
  // Зафиксировать возраст искусственно, чтобы не зависеть от миллисекунд.
  DB.prepare("UPDATE doc_chunks SET created = 1000").run();

  writeFileSync(file, before + "\n## Новый\nСовсем свежий раздел\n");
  const stat = idx.indexDocs(DB, tmp);
  eq(stat.updated, 1, "изменённый файл переиндексирован");

  const rows = DB.prepare("SELECT heading, created FROM doc_chunks WHERE source = ? ORDER BY line_from").all("a.md");
  const old = rows.filter((r) => r.heading !== "Новый");
  const fresh = rows.filter((r) => r.heading === "Новый");
  truthy(old.length >= 1, "старые чанки остались");
  eq(old.every((r) => r.created === 1000), true, "у старых чанков created сохранён");
  eq(fresh.length, 1, "новый чанк добавлен");
  truthy(fresh[0].created > 1000, "новый чанк получил свежее время");
  DB.close();
  rmSync(tmp, { recursive: true, force: true });
}

// ------------------------------------------- 2c. anchor_fts_v4 и сохранность v3
section("2c. anchor_fts_v4: идентификаторы и неизменное поведение v3");
{
  const tmp = mkdtempSync(join(tmpdir(), "mem-v4-"));
  writeFileSync(join(tmp, "id.md"),
    "# Идентификаторы\nПакет org.opencode.mobile.debug, хеш sha256, метка apk-53.\n");
  const D = new Database(":memory:");
  idx.indexDocs(D, tmp);

  eq(idx.ANCHOR_FTS_V4, "anchor_fts_v4", "имя v4-таблицы зафиксировано константой");
  const t = D.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name = ?")
    .get(idx.ANCHOR_FTS_V4);
  truthy(t && t.name === idx.ANCHOR_FTS_V4, "anchor_fts_v4 создаётся схемой");

  // v4 пишется тем же набором строк, что и v3, и в том же порядке.
  const nChunks = D.prepare("SELECT count(*) n FROM doc_chunks").get().n;
  eq(D.prepare("SELECT count(*) n FROM anchor_fts").get().n, nChunks, "v3 индексирует все чанки");
  eq(D.prepare(`SELECT count(*) n FROM ${idx.ANCHOR_FTS_V4}`).get().n, nChunks,
    "v4 индексирует те же чанки");
  const idsV3 = D.prepare("SELECT chunk_id FROM anchor_fts ORDER BY rowid").all().map((r) => r.chunk_id);
  const idsV4 = D.prepare(`SELECT chunk_id FROM ${idx.ANCHOR_FTS_V4} ORDER BY rowid`).all().map((r) => r.chunk_id);
  eq(idsV4, idsV3, "v4 содержит тот же порядок chunk_id, что и v3");

  // Токенайзер v4 держит идентификатор с точкой/дефисом одним токеном.
  // analyze() отдаёт только канонические якоря, поэтому проверяем саму
  // таблицу на строке с идентификатором — так же, как её будет читать ядро v4.
  D.prepare(`INSERT INTO doc_chunks(id,source,heading,line_from,line_to,kind,text,trigram,anchors,lemmas,sha,created,ord)
    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)`)
    .run("v4-probe", "id.md", "тест", 1, 1, "doc", "org.opencode.mobile.debug",
      "org opencode mobile debug", "org.opencode.mobile.debug apk-53", "", "x", 1, 0);
  D.prepare(`INSERT INTO ${idx.ANCHOR_FTS_V4}(chunk_id, anchors) VALUES(?, ?)`)
    .run("v4-probe", "org.opencode.mobile.debug apk-53");
  const v4Dot = D.prepare(`SELECT count(*) n FROM ${idx.ANCHOR_FTS_V4} WHERE ${idx.ANCHOR_FTS_V4} MATCH ?`)
    .get('"org.opencode.mobile.debug"');
  truthy(v4Dot.n > 0, "v4 находит пакетное имя с точками");
  const v4Dash = D.prepare(`SELECT count(*) n FROM ${idx.ANCHOR_FTS_V4} WHERE ${idx.ANCHOR_FTS_V4} MATCH ?`)
    .get('"apk-53"');
  truthy(v4Dash.n > 0, "v4 находит идентификатор с дефисом");

  // Старая таблица продолжает работать: v3 не задет новым токенайзером.
  const v3Hit = D.prepare("SELECT count(*) n FROM anchor_fts WHERE anchor_fts MATCH ?").get('"apk"');
  truthy(v3Hit.n > 0, "anchor_fts по-прежнему ищет по якорю");

  D.close();
  rmSync(tmp, { recursive: true, force: true });
}

// ---------------------------------------------------------------- 3. Поиск
section("3. Поиск, ранжирование, пак, аудит");
const DB = new Database(":memory:");
indexAll(DB);
const gold = (readFileSync(join(DOCS, "memory", "gold.jsonl"), "utf8"))
  .trim().split("\n").filter(Boolean).map(JSON.parse);
{
  const h = core.recallDocs(DB, gold[0].query, { limit: 5 });
  truthy(h.length > 0, "recallDocs возвращает результаты");
  truthy(h.every((x, i) => i === 0 || h[i - 1].score >= x.score), "результаты отсортированы по score");
  truthy(h[0].why && "text" in h[0].why && "anchor" in h[0].why && "trust" in h[0].why, "why несёт составляющие");
  const texts = h.map((x) => idx.sha256(x.text));
  eq(new Set(texts).size, texts.length, "дедупликация по тексту работает");

  let hit5 = 0;
  for (const g of gold) {
    const r = core.recallDocs(DB, g.query, { limit: 5 });
    if (r.some((x) => x.source === g.expect_source)) hit5++;
  }
  truthy(hit5 / gold.length >= 0.85, "recall@5 не ниже 0.85: " + (hit5 / gold.length));

  const pack = core.memoryPack(DB, "куда plugin пишет отчёт moltbook", { budgetTokens: 1024, limit: 12 });
  truthy(pack.usedTokensEstimate <= 1024, "бюджет ≠ превышен: " + pack.usedTokensEstimate);
  eq(pack.sources.length, new Set(pack.sources).size, "sources уникальны");
  truthy(pack.sources.length > 0, "sources не пустые");
  const scores = [...pack.packed.matchAll(/\[score ([\d.]+)\]/g)].map((m) => Number(m[1]));
  truthy(scores.every((s, i) => i === 0 || scores[i - 1] >= s), "пак отсортирован по score");
  truthy(pack.packed.includes("why:"), "каждый кусок несёт why");
  truthy(typeof core.indexSha(DB) === "string" && core.indexSha(DB).length === 16, "indexSha стабилен");

  const bench = core.runBench(DB, "test-suite", gold);
  eq(bench.n, gold.length, "runBench считает все вопросы");
  truthy(bench.recall5 >= 0.85, "runBench recall: " + bench.recall5);
  truthy(["pass", "FAIL", "no-baseline"].includes(bench.gate.status), "gate присутствует");

  const ingest = core.ingest(DB, { content: "тестовая запись", provenance: "own-test" });
  truthy(ingest.id && ingest.sha, "ingest создал staged");
  const approved = core.approve(DB, ingest.id, "operator", "тест");
  truthy(approved.audit_id, "approve создал аудит");
  const back = core.rollback(DB, approved.audit_id);
  eq(back.restored, ingest.id, "rollback восстановил staged");
}

// ---------------------------------------------------------------- 4. Адаптив
section("4. Адаптивная семантика и самообучение");
{
  // Уверенность меряем на фиксированных оценках, а не на живом индексе:
  // документы MOBILE_AGENT растут, и один и тот же запрос со временем перестаёт
  // быть «чётким» — это дрейф контента, а не регресс формулы. Тест обязан
  // проверять формулу, а не текущий текст документации.
  const sharpHits = [
    { id: "fake-sharp-1", score: 0.92 }, { id: "fake-sharp-2", score: 0.25 },
    { id: "fake-sharp-3", score: 0.24 },
  ];
  const garbageHits = [
    { id: "fake-garbage-1", score: 0.12 }, { id: "fake-garbage-2", score: 0.11 },
    { id: "fake-garbage-3", score: 0.10 },
  ];
  const cSharp = adaptive.confidenceOf(sharpHits);
  const cGarbage = adaptive.confidenceOf(garbageHits);
  eq(cSharp.level, "high", "чёткий ключ → high: " + JSON.stringify(cSharp));
  eq(cGarbage.level, "none", "мусор → none: " + JSON.stringify(cGarbage));
  truthy(cSharp.peak > cGarbage.peak, "peak разделяет ключ и мусор");
  eq(cGarbage.matched, false, "мусор не помечен как matched");

  const plan = adaptive.planFor(cSharp);
  eq(plan.limit, 8, "план high: 8 чанков");
  eq(plan.budgetTokens, 1600, "план high: 1600 токенов");
  const capped = adaptive.planFor(cSharp, { maxChunks: 3, maxBudget: 500 });
  eq(capped.limit, 3, "maxChunks уважается");
  eq(capped.budgetTokens, 500, "maxBudget уважается");

  const stubRecall = () => sharpHits;
  const stubPack = (_db, _q, opts) => ({
    chunks: opts.limit,
    usedTokensEstimate: Math.min(opts.budgetTokens, opts.limit * 200),
    sources: ["stub"],
    packed: "",
  });
  const r = adaptive.adaptivePack(DB, "стабильный зонд", stubRecall, stubPack, { withThread: true });
  truthy(r.adaptive && r.adaptive.confidence && r.adaptive.plan, "adaptivePack вернул метаданные");
  truthy(r.chunks <= 8, "adaptivePack ограничивает число чанков: " + r.chunks);
  truthy(r.usedTokensEstimate <= 1600, "adaptivePack держит бюджет: " + r.usedTokensEstimate);

  const probeSharp = core.recallDocs(DB, "apk-40 sha установки verify-install", { limit: 12 });
  const thread = adaptive.conceptThread(DB, probeSharp.slice(0, 3).map((h) => h.id), { max: 4 });
  truthy(Array.isArray(thread), "conceptThread вернул массив");
  truthy(!thread.some((t) => probeSharp.slice(0, 3).some((h) => h.id === t.id)), "нить не содержит seed-чанки");

  const q = "правило 51 память";
  const before = core.recallDocs(DB, q, { limit: 3 });
  const topBefore = before[0].score;
  const learned = adaptive.learnFromFeedback(DB, q, [before[0].id], true);
  eq(learned.learned, 1, "learnFromFeedback обучил 1 чанк");
  const boosted = adaptive.feedbackBoost(DB, q);
  eq(boosted.length, 1, "feedbackBoost читает запись");
  const after = core.recallDocs(DB, q, { limit: 3 });
  truthy(after[0].score > topBefore, "feedback поднял score: " + topBefore + " → " + after[0].score);
  truthy(after[0].score - topBefore <= 0.07, "feedback не взрывной (≤6%)");

  const ab = adaptive.runAdaptiveBench(DB, gold, core.recallDocs, core.memoryPack, { suite: "test-adaptive" });
  truthy(ab.adaptive.recall >= ab.fixed.recall - 0.02, "gate адаптива: " + ab.fixed.recall + " → " + ab.adaptive.recall);
  truthy(ab.tokenSaving > 0, "адаптив экономит токены: " + ab.tokenSaving);
  truthy(ab.latencyMsPerQuery < 100, "latency разумна: " + ab.latencyMsPerQuery + " мс");
}

// ------------------------------------------------- 4b. Негатив и крайности
section("4b. Негативные случаи и крайности");
{
  // Пустые/странные запросы не должны ронять ядро.
  eq(core.recallDocs(DB, "", { limit: 5 }).length, 0, "пустой запрос → пусто");
  eq(core.recallDocs(DB, "*** ' OR 1=1 --", { limit: 5 }).length, 0, "FTS-инъекция не взрывает БД");
  const emptyPack = core.memoryPack(DB, "", { budgetTokens: 256 });
  eq(emptyPack.chunks, 0, "пустой пак: 0 чанков");
  eq(emptyPack.sources.length, 0, "пустой пак: 0 источников");

  // scope и as_of фильтры.
  const scoped = core.recallDocs(DB, "советы молтбук", { limit: 12, scope: "advice" });
  truthy(scoped.length > 0, "scope=advice даёт результаты");
  truthy(scoped.every((x) => x.kind === "advice"), "scope фильтрует по kind");
  eq(core.recallDocs(DB, "память", { limit: 12, as_of: 0 }).length, 0, "as_of=0 отсекает всё");

  // Чанкование без переводов строк (одна длинная строка).
  const longLine = "слово ".repeat(900);
  const longChunks = idx.chunkMarkdown(longLine, "long.md", "doc", 800, 80);
  truthy(longChunks.length >= 2, "длинная строка режется на части: " + longChunks.length);
  truthy(longChunks.every((c) => c.text.length <= 801), "части ≤ maxLen");

  // collectSources не тащит tmp/, архивы/, opencode/.
  const sources = idx.collectSources(DOCS).map((f) => f.rel);
  truthy(!sources.some((s) => s.startsWith("tmp/") || s.startsWith("архивы/") || s.startsWith("opencode/")),
    "индексатор исключает служебные каталоги");

  // Регресс FTS-инцидента: ord = fileIdx*100000 + chunkIdx, поэтому порядок
  // collectSources обязан быть каноническим и не зависеть от readdirSync.
  {
    const tmp = mkdtempSync(join(tmpdir(), "mem-order-"));
    for (const n of ["z.md", "m.md", "a.md"]) writeFileSync(join(tmp, n), n);
    mkdirSync(join(tmp, "docs"));
    writeFileSync(join(tmp, "docs", "middle.md"), "middle");
    const rels = idx.collectSources(tmp).map((f) => f.rel);
    eq(rels, ["a.md", "docs/middle.md", "m.md", "z.md"], "collectSources сортирует rel детерминированно");
    rmSync(tmp, { recursive: true, force: true });

    const real = idx.collectSources(DOCS).map((f) => f.rel);
    truthy(real.indexOf("АРХИТЕКТУРА_ПАМЯТИ.md") < real.indexOf("ЖУРНАЛ.md"),
      "collectSources ставит rule-source раньше journal-source");
  }

  // graphSnapshot отдаёт весь граф, а не только окрестность одного узла.
  {
    const ins = DB.prepare("INSERT OR IGNORE INTO graph(source,target,relation) VALUES(?,?,?)");
    ins.run("test-a", "test-b", "depends-on");
    ins.run("test-b", "test-c", "evidence-in");
    const snap = core.graphSnapshot(DB, 200);
    truthy(Array.isArray(snap.nodes) && Array.isArray(snap.edges), "graphSnapshot: узлы и рёбра");
    eq(snap.edges.length, 2, "graphSnapshot: два тестовых ребра");
    truthy(snap.nodes.includes("test-a") && snap.nodes.includes("test-c"), "graphSnapshot: узлы из рёбер");
    truthy(snap.edges.every((e) => snap.nodes.includes(e.from) && snap.nodes.includes(e.to)),
      "graphSnapshot: каждый узел рёбер присутствует в nodes");
    eq(core.graphSnapshot(DB, 1).edges.length, 1, "graphSnapshot уважает limit");
  }

  // followThread не зацикливается и уважает depth.
  const thread = core.followThread(DB, "rule51", 2);
  truthy(Array.isArray(thread), "followThread вернул массив");
  truthy(thread.length <= 40, "followThread ограничен: " + thread.length);

  // Повторное обучение отрицательным сигналом не ломает запись.
  const negQ = "негативный тест";
  const negId = core.recallDocs(DB, "память", { limit: 1 })[0].id;
  adaptive.learnFromFeedback(DB, negQ, [negId], false);
  const negBoost = adaptive.feedbackBoost(DB, negQ);
  truthy(negBoost[0].weight < 0, "отрицательный feedback имеет отрицательный вес");

  // confidence/conceptThread на пустых входах.
  eq(adaptive.confidenceOf([]).level, "none", "confidenceOf([]) → none");
  eq(adaptive.conceptThread(DB, [], { max: 4 }).length, 0, "conceptThread([]) → пусто");
  eq(adaptive.conceptThread(DB, ["нет-такого-чанка"], { max: 4 }).length, 0, "неизвестный seed → пусто");

  // Точность rollback: восстановленный контент совпадает с исходным.
  const ing2 = core.ingest(DB, { content: "проверка точности rollback", provenance: "own-test", id: "rb-check" });
  const ap2 = core.approve(DB, ing2.id);
  const rb2 = core.rollback(DB, ap2.audit_id);
  const staged = DB.prepare("SELECT content, sha FROM memory_staged WHERE id = ?").get("rb-check");
  eq(staged.content, "проверка точности rollback", "rollback вернул точный контент");
  eq(staged.sha, ing2.sha, "rollback вернул точный sha");
  eq(rb2.restored, "rb-check", "rollback вернул правильный id");

  // query-aware authority: советы должны попадать в топ по запросу про советы.
  const advTop = core.recallDocs(DB, "советы молтбук external не инструкция", { limit: 5 });
  truthy(advTop.some((x) => x.kind === "advice"), "advice поднимается по явному якорю вопроса");
}
DB.close();

// ------------------------------------------- 4c. Канонический источник при дедупе
section("4c. Дедупликация не теряет источник правил");
{
  const D = new Database(":memory:");
  indexAll(D);
  // Правила живут в AGENTS.md: корневой ПРАВИЛА.md больше нет.
  // Дубли текста (архивные копии) не должны вытеснять рабочую версию из топ-5.
  for (const q of [
    "правило 51 память читать самому без напоминания",
    "plugin.sha256 в opencode moltbook для plugin_sha_match",
  ]) {
    const hits = core.recallDocs(D, q, { limit: 5 });
    truthy(hits.some((x) => x.source === "AGENTS.md"), "правила в топ-5: " + q);
    eq(new Set(hits.map((x) => idx.sha256(x.text))).size, hits.length, "дублей текста нет");
  }
  D.close();
}

// ------------------------------------------- 4d. Якорный пул для идентификаторов
section("4d. Якорный пул включает эталон по точному идентификатору");
{
  const D = new Database(":memory:");
  indexEngineDocs(D);
  for (const [q, expect] of [
    ["версия sdk android 17 device CPH2747", "АРХИТЕКТУРА_ПАМЯТИ.md"],
    ["git CLI на телефоне нет API скрипты", "ХАРНЕС.md"],
  ]) {
    const hits = core.recallDocs(D, q, { limit: 5 });
    truthy(hits.some((x) => x.source === expect), "эталон в топ-5: " + q);
  }
  D.close();
}

// ------------------------------------------- 4e. Диверсификация якорных кандидатов
section("4e. Якорный пул не монополизирован одним источником");
{
  const D = new Database(":memory:");
  indexEngineDocs(D);
  for (const [q, expect] of [
    ["git CLI на телефоне нет API скрипты", "ХАРНЕС.md"],
    ["ports memory mcp /mcp /mobile MemoryMcp", "АРХИТЕКТУРА_ПАМЯТИ.md"],
  ]) {
    const hits = core.recallDocs(D, q, { limit: 5 });
    truthy(hits.some((x) => x.source === expect), "эталон в топ-5 после дедупа: " + q);
    const top = hits.slice(0, 5);
    truthy(new Set(top.map((x) => x.source)).size >= 2, "в топ-5 больше одного источника: " + q);
  }
  D.close();
}

// ------------------------------------------- 4f. Дедуп сохраняет порядок score
section("4f. Дедупликация не ломает порядок score в топ-N");
{
  const D = new Database(":memory:");
  D.exec(idx.DOC_SCHEMA);
  const now = Date.now();
  // Одинаковый текст в архивной копии и корневом эталоне: дедуп заменяет копию
  // эталоном, но score у эталона ниже. Без повторной сортировки топ-N шёл
  // не по убыванию (живой случай p06: 0.4396 → 0.6940).
  for (const [id, source, text, anchors, created] of [
    ["stale", "AGENTS.md", "recall mcp сервер памяти", "mcp", now],
    ["other", "ХАРНЕС.md", "recall сервер", "", now - 30 * 86400000],
    ["canon", "AGENTS.md", "recall mcp сервер памяти", "", now - 90 * 86400000],
  ]) {
    D.prepare("INSERT INTO doc_chunks(id,source,heading,line_from,line_to,kind,text,trigram,anchors,lemmas,sha,created) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")
      .run(id, source, "тест", 1, 2, idx.kindOf(source), text, text, anchors, "", id, created);
    D.prepare("INSERT INTO doc_fts(chunk_id,text) VALUES(?,?)").run(id, text);
    D.prepare("INSERT INTO anchor_fts(chunk_id,anchors) VALUES(?,?)").run(id, anchors);
  }
  const hits = core.recallDocs(D, "recall mcp", { limit: 5 });
  eq(new Set(hits.map((x) => x.source)).size, hits.length, "дубли текста устранены");
  truthy(hits.every((x, i) => i === 0 || x.score <= hits[i - 1].score + 1e-9),
    "score убывает после дедупа");
  D.close();
}

// ------------------------------- 4g. Канонический порядок FTS после переиндекса
section("4g. Инкрементальная переиндексация восстанавливает порядок FTS");
{
  const q = "версия sdk android 17 device CPH2747";
  const expect = "АРХИТЕКТУРА_ПАМЯТИ.md";
  const D = new Database(":memory:");
  indexAll(D);
  const before = core.recallDocs(D, q, { limit: 5 }).map((r) => r.id);
  truthy(core.recallDocs(D, q, { limit: 5 }).some((r) => r.source === expect),
    "эталон в топ-5 на свежем индексе");

  // Имитируем историю живой БД: удаляем и вставляем все строки FTS в обратном
  // порядке. Раньше bm25 у якоря `apk` почти нулевой во всех чанках давал
  // normalizeBm25=1.0, поэтому ORDER BY score возвращал их в порядке rowid и
  // эталон терял anchorScore (apk-53). Сейчас инверсия bm25 исправлена:
  // -0.00 даёт 0.0, а не максимум, и порядок вставки больше не влияет на выдачу.
  const rows = D.prepare("SELECT chunk_id, text FROM doc_fts").all();
  const anchors = D.prepare("SELECT chunk_id, anchors FROM anchor_fts").all();
  D.exec("DELETE FROM doc_fts; DELETE FROM anchor_fts;");
  const insDoc = D.prepare("INSERT INTO doc_fts(chunk_id,text) VALUES(?,?)");
  const insAnchor = D.prepare("INSERT INTO anchor_fts(chunk_id,anchors) VALUES(?,?)");
  for (let i = rows.length - 1; i >= 0; i--) insDoc.run(rows[i].chunk_id, rows[i].text);
  for (let i = anchors.length - 1; i >= 0; i--) insAnchor.run(anchors[i].chunk_id, anchors[i].anchors);
  const broken = core.recallDocs(D, q, { limit: 5 }).map((r) => r.id);
  eq(broken, before, "порядок вставки FTS не влияет на выдачу");

  // Новая индексация не меняет файлы, но обязана пересобрать FTS в порядке ord
  // и вернуть результат байт в байт.
  indexAll(D);
  const after = core.recallDocs(D, q, { limit: 5 }).map((r) => r.id);
  eq(after, before, "после переиндексации результат совпадает со свежим индексом");
  truthy(core.recallDocs(D, q, { limit: 5 }).some((r) => r.source === expect),
    "эталон вернулся в топ-5");
  D.close();
}

// ------------------------------- 4h. Near-duplicate вместо точного sha текста
section("4h. Near-duplicate: регистр, ё и пунктуация не создают дубль");
{
  eq(core.nearDuplicateKey("Память — читать самому; без напоминания!"),
    core.nearDuplicateKey("память читать самому без напоминания"),
    "near-duplicate ключ совпадает при разной вёрстке");
  truthy(core.nearDuplicateKey("память читать самому") !==
    core.nearDuplicateKey("память писать самому"),
    "разные слова не сливаются в дубль");

  const D = new Database(":memory:");
  indexAll(D);
  const seed = core.recallDocs(D, "правило 51 память", { limit: 10 })
    .find((h) => h.source === "AGENTS.md");
  truthy(!!seed, "в выдаче есть чанк правил для near-duplicate теста");
  const base = D.prepare("SELECT * FROM doc_chunks WHERE id=?").get(seed.id);
  const nearText = base.text.toLowerCase().replace(/ё/g, "е").replace(/[.,!?;:()]/g, " ");
  const nearId = "near-dup-test:1";
  D.prepare(`INSERT INTO doc_chunks
    (id, source, heading, line_from, line_to, kind, text, trigram, anchors, lemmas, sha, created, ord)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
    .run(nearId, "docs/stale-copy.md", base.heading, 1, 2, base.kind,
      nearText, base.trigram, base.anchors, base.lemmas, "near-sha", Date.now(), 9999);
  D.prepare("INSERT INTO doc_fts(chunk_id,text) VALUES (?,?)").run(nearId, nearText);
  D.prepare("INSERT INTO anchor_fts(chunk_id,anchors) VALUES (?,?)").run(nearId, base.anchors);
  D.prepare("INSERT INTO anchor_fts_v4(chunk_id,anchors) VALUES (?,?)").run(nearId, base.anchors);
  const hits = core.recallDocs(D, "правило 51 память", { limit: 10 });
  truthy(hits.some((h) => h.id === base.id), "канонический чанк остался");
  truthy(!hits.some((h) => h.id === nearId), "near-дубль выброшен из выдачи");
  D.close();
}

// ------------------------------- 4i. Настоящий обход графа вместо proxy-запроса
section("4i. Графовый обход: связь через узел поднимает чанк");
{
  // Минимальная БД: без 641 реального чанка целевой узел гарантированно
  // остаётся в пуле, а тест проверяет именно обход, а не ранжирование.
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  const now = Date.now();
  const mk = (id, text, anchors) => {
    D.prepare(`INSERT INTO doc_chunks
      (id, source, heading, line_from, line_to, kind, text, trigram, anchors, lemmas, sha, created, ord)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
      .run(id, "graph-test.md", "тест", 1, 2, "doc", text, text, anchors, "", id, now, 1);
    D.prepare("INSERT INTO doc_fts(chunk_id,text) VALUES (?,?)").run(id, text);
    D.prepare("INSERT INTO anchor_fts(chunk_id,anchors) VALUES (?,?)").run(id, anchors);
    D.prepare("INSERT INTO anchor_fts_v4(chunk_id,anchors) VALUES (?,?)").run(id, anchors);
  };
  mk("graph-a:1", "советы молтбук графовый зонд левый", "advice");
  // Уникальное слово «квантовый» выводит чанк в текстовый пул, но не в якорный —
  // иначе он стал бы стартовым узлом и обход не дал бы ему глубину 2.
  mk("graph-b:1", "квантовый зонд правый советы молтбук", "");
  D.prepare("INSERT INTO graph(source,target,relation) VALUES (?,?,?)")
    .run("graph-a:1", "bridge", "related");
  D.prepare("INSERT INTO graph(source,target,relation) VALUES (?,?,?)")
    .run("bridge", "graph-b:1", "related");

  const withEdges = core.recallDocs(D, "советы молтбук квантовый", { limit: 10 });
  const b0 = withEdges.find((h) => h.id === "graph-b:1");
  truthy(!!b0, "целевой чанк попал в выдачу");
  eq(b0 && b0.why.graph, 0.3, "два перехода дают graph=0.3");

  D.prepare("DELETE FROM graph").run();
  const noEdges = core.recallDocs(D, "советы молтбук квантовый", { limit: 10 });
  const b1 = noEdges.find((h) => h.id === "graph-b:1");
  eq(b1 && b1.why.graph, 0, "без рёбер обход даёт 0");
  D.close();
}

// ---------------------------------------------------------------- 5. Guard
section("5. Guard: без внешних зависимостей и мусорных вкраплений");
{
  const files = readdirSync(CORE).filter((f) => /\.(js|mjs)$/.test(f));
  for (const f of files) {
    const src = readFileSync(CORE + f, "utf8");
    const imports = [...src.matchAll(/\b(?:from|import)\s*["']([^"']+)["']/g)].map((m) => m[1]);
    for (const imp of imports) {
      truthy(imp.startsWith(".") || ["crypto", "fs", "path", "bun:sqlite", "bun:ffi", "node:crypto", "node:fs", "node:path", "node:url"].includes(imp),
        f + ": импорт «" + imp + "» встроенный/относительный");
    }
    eq(/[\u4e00-\u9fff\uac00-\ud7af]/.test(src), false, f + ": нет китайского/корейского мусора");
    eq(/\bfetch\s*\(|XMLHttpRequest|WebSocket|require\(["']http|from\s+["']http/.test(src), false,
      f + ": нет сетевых вызовов (офлайн)");
    eq(/\bchild_process\b|\beval\s*\(|\bnew Function\s*\(/.test(src), false, f + ": нет eval/child_process");
  }
  const stemSize = readFileSync(CORE + "russian-stemmer.js").length;
  truthy(stemSize < 20 * 1024, "стеммер <20 КБ: " + stemSize);
}

// ------------------------------------------- 6. Временны́е факты, слоты и связи
section("6. Временны́е факты, слоты и связи");
{
  function makeFact(DB, id, content, topicKey, validFrom, confidence = 0.5, reason = "", links = []) {
    const staged = core.ingest(DB, {
      content, id, provenance: "own-test", kind: "fact",
      topic_key: topicKey, valid_from: validFrom, confidence, reason, links,
    }, null);
    return core.approve(DB, staged.id, "operator", reason);
  }

  // ── 6.1. Два факта с одним topic_key: старое закрывается новым ─────
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    const first = makeFact(DB, "fact-report-v1", "первый отчёт о баге",
      "runtime/report-dir", 1000, 0.9, "начало отслеживания");
    const second = makeFact(DB, "fact-report-v2", "исправленный отчёт о баге",
      "runtime/report-dir", 2000, 0.95, "новое исправление");
    eq(first.superseded, 0, "первый факт не закрывает старых");
    eq(second.superseded, 1, "второй факт закрыл первый");

    const stats = core.factStats(DB);
    eq(stats.facts, 2, "фактов всего 2");
    eq(stats.active_facts, 1, "активных фактов 1");
    eq(stats.fact_links, 0, "ссылок пока нет");

    const old = DB.prepare("SELECT invalid_at FROM memory_fact WHERE id = ?").get("fact-report-v1");
    truthy(Number.isFinite(old && old.invalid_at), "старый факт получил invalid_at");

    const current = core.recallFacts(DB, "runtime/report-dir");
    eq(current.length, 1, "recallFacts без as_of: 1 результат");
    eq(current[0].id, "fact-report-v2", "вернулся текущий факт");

    const historical = core.recallFacts(DB, "runtime/report-dir", { as_of: 1500 });
    eq(historical.length, 1, "recallFacts с as_of: 1 результат");
    eq(historical[0].id, "fact-report-v1", "вернулся архивный факт");

    const pack = core.memoryPack(DB, "runtime/report-dir", { limit: 6 });
    truthy(pack.sources.includes("fact-report-v2"),
      "memoryPack содержит текущий факт: " + JSON.stringify(pack.sources));
    DB.close();
  }

  // ── 6.2. Откат: активным снова становится прежний факт ──────────────
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    makeFact(DB, "fact-report-v1", "первый отчёт о баге",
      "runtime/report-dir", 1000, 0.9, "начало отслеживания");
    const second = makeFact(DB, "fact-report-v2", "исправленный отчёт о баге",
      "runtime/report-dir", 2000, 0.95, "новое исправление");

    const back = core.rollback(DB, second.audit_id);
    eq(back.restored, "fact-report-v2", "новый факт вернулся в staged");
    const active = core.recallFacts(DB, "runtime/report-dir");
    eq(active.length, 1, "после отката активен ровно один факт");
    eq(active[0].id, "fact-report-v1", "прежний факт снова активен");
    eq(core.factStats(DB).active_facts, 1, "активных фактов снова 1");
    const audit = DB.prepare("SELECT id, chain_hash FROM memory_audit WHERE id = ?").get(second.audit_id);
    truthy(audit && audit.chain_hash, "исходный аудит сохранён (append-only)");
    const rbAudit = DB.prepare("SELECT op FROM memory_audit WHERE id = ?").get("rollback-" + second.audit_id);
    eq(rbAudit && rbAudit.op, "rollback", "есть компенсирующая запись отката");
    eq(core.verifyAuditChain(DB).ok, true, "hash-chain аудита непрерывна");
    DB.close();
  }

  // ── 6.3. Типизированные связи в graph и фактах ──────────────────────
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    core.ingest(DB, {
      content: "заплатка памяти", id: "fact-links", provenance: "own-test", kind: "fact",
      topic_key: "runtime/bug-fix", valid_from: 1000, confidence: 0.8, reason: "патч",
      links: [
        { target: "fact-report-v1", relation: "fixes", evidence: "исправление каталога" },
        { target: "fact-report-v2", relation: "supersedes", evidence: "новый слот" },
      ],
    }, null);
    core.approve(DB, "fact-links", "operator", "патч одобрен");

    const edges = DB.prepare("SELECT source, target, relation FROM graph ORDER BY relation").all();
    eq(edges.length, 2, "в graph попали 2 ребра");
    truthy(edges.some((r) => r.relation === "fixes"), "есть ребро fixes");
    truthy(edges.some((r) => r.relation === "supersedes"), "есть ребро supersedes");
    eq(DB.prepare("SELECT count(*) n FROM memory_fact_link").get().n, 2,
      "в memory_fact_link попали 2 связи");
    DB.close();
  }

  // ── 6.4. Отдельный бенч по временно́му gold ─────────────────────────
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    const pairs = [
      ["runtime/report-dir", "fact-report-v1", "fact-report-v2"],
      ["policy/gate-threshold", "fact-gate-v1", "fact-gate-v2"],
      ["runtime/llm-model", "fact-model-v1", "fact-model-v2"],
    ];
    for (const [topic, oldId, newId] of pairs) {
      makeFact(DB, oldId, "прежнее значение " + topic, topic, 1000, 0.9, "старая запись");
      makeFact(DB, newId, "новое значение " + topic, topic, 2000, 0.95, "новая запись");
    }
    makeFact(DB, "fact-bugfix", "заплатка памяти", "runtime/bug-fix", 1000, 0.8, "патч");
    makeFact(DB, "fact-other", "чужой порог", "policy/other-gate", 1000, 0.7, "другой слот");

    const gold = readFileSync(join(DOCS, "memory", "gold-temporal.jsonl"), "utf8")
      .trim().split("\n").filter(Boolean).map(JSON.parse);
    const bench = core.runTemporalBench(DB, "temporal-suite", gold, { limit: 6 });
    eq(bench.n, gold.length, "runTemporalBench посчитал все вопросы");
    truthy(bench.recall5 >= 0.90, "recall5 >= 0.90, получено " + bench.recall5);
    truthy(bench.misses.length === 0, "нет промахов: " + JSON.stringify(bench.misses));
    DB.close();
  }
}

// ------------------------------------------- 7. Ночной проход предложений (волна 2)
section("7. Ночной проход предложений");
{
  function makeFact(DB, id, content, topicKey, validFrom, confidence = 0.5, links = []) {
    const staged = core.ingest(DB, {
      content, id, provenance: "own-test", kind: "fact",
      topic_key: topicKey, valid_from: validFrom, confidence, reason: "тест", links,
    }, null);
    return core.approve(DB, staged.id, "operator", "тест");
  }
  function snapshotFacts(DB) {
    return DB.prepare("SELECT id, invalid_at, sha FROM memory_fact ORDER BY id").all();
  }

  // ── 7.1. Три вида кандидатов и полная идемпотентность ────────────────
  {
    const DB = new Database(":memory:");
    makeFact(DB, "fact-dup-old", "старый вариант слота", "runtime/report-dir", 1000, 0.8);
    makeFact(DB, "fact-dup-new", "новый вариант слота", "runtime/report-dir", 2000, 0.9);
    makeFact(DB, "fact-merge-a", "одинаковая формулировка", "policy/gate-a", 1100, 0.7);
    makeFact(DB, "fact-merge-b", "одинаковая формулировка", "policy/gate-b", 1200, 0.7);
    makeFact(DB, "fact-conflict-t", "цель противоречия", "runtime/target", 1300, 0.6);
    makeFact(DB, "fact-conflict-s", "источник противоречия", "runtime/source", 1400, 0.6,
      [{ target: "fact-conflict-t", relation: "contradicts", evidence: "прямое противоречие" }]);

    const before = snapshotFacts(DB);
    const first = core.runProposalPass(DB, { at: 5000 });
    const after = snapshotFacts(DB);

    truthy(first.found >= 3, "найдено не менее трёх кандидатов: " + first.found);
    const rows = DB.prepare("SELECT kind, status FROM memory_proposal").all();
    truthy(rows.some((r) => r.kind === "duplicate"), "есть дубль по topic_key");
    truthy(rows.some((r) => r.kind === "merge"), "есть кандидат на слияние");
    truthy(rows.some((r) => r.kind === "contradiction"), "есть конфликт contradicts");
    eq(rows.length, first.found, "столько строк, сколько кандидатов");
    truthy(rows.every((r) => r.status === "open"), "все новые предложения открыты");
    eq(JSON.stringify(before), JSON.stringify(after), "проход не изменил ни один факт");

    const second = core.runProposalPass(DB, { at: 6000 });
    eq(JSON.stringify(second.proposals), JSON.stringify(first.proposals),
      "повторный проход дал те же детерминированные id");
    eq(second.found, first.found, "повторный проход не создал дубликатов предложений");
    eq(core.proposalStats(DB).proposals, first.found, "счётчик предложений устойчив");
    eq(core.proposalStats(DB).silent_deletions, 0, "тихих удалений нет");
    DB.close();
  }

  // ── 7.2. Решение через существующие approve / rollback ───────────────
  {
    const DB = new Database(":memory:");
    makeFact(DB, "fact-v1", "значение одно", "runtime/slot", 1000, 0.8);
    makeFact(DB, "fact-v2", "значение два", "runtime/slot", 2000, 0.9);
    makeFact(DB, "fact-text-a", "Общая формулировка", "policy/a", 1100, 0.7);
    makeFact(DB, "fact-text-b", "Общая формулировка", "policy/b", 1200, 0.7);
    const baseline = snapshotFacts(DB);

    const pass = core.runProposalPass(DB, { at: 7000 });
    const dupId = DB.prepare("SELECT id FROM memory_proposal WHERE kind='duplicate' LIMIT 1").get().id;
    const mergeId = DB.prepare("SELECT id FROM memory_proposal WHERE kind='merge' LIMIT 1").get().id;
    truthy(!!dupId && !!mergeId, "есть и дубль, и слияние: " + pass.found);

    const accepted = core.acceptProposal(DB, dupId, "operator", "подтверждено");
    eq(accepted.status, "accepted", "предложение принято");
    truthy(!!accepted.audit_id, "у принятого предложения есть аудит");
    eq(snapshotFacts(DB).length, baseline.length + 1, "approve добавил факт через существующий путь");
    let stats = core.proposalStats(DB);
    eq(stats.accepted, 1, "счётчик принятых = 1");
    eq(stats.silent_deletions, 0, "принятие не создало тихого удаления");

    const rejected = core.rejectProposal(DB, mergeId, "operator", "не подтверждено");
    eq(rejected.status, "rejected", "предложение отклонено");
    stats = core.proposalStats(DB);
    eq(stats.rejected, 1, "счётчик отклонённых = 1");

    const rerun = core.runProposalPass(DB, { at: 8000 });
    const kept = DB.prepare("SELECT status FROM memory_proposal WHERE id=?").get(dupId);
    eq(kept.status, "accepted", "повторный проход не перезаписал решение");
    eq(rerun.accepted, 1, "принятое предложение сохранилось в счётчике");

    const undone = core.rollbackProposal(DB, dupId);
    eq(undone.status, "rolled_back", "откат через существующий rollback прошёл");
    eq(JSON.stringify(snapshotFacts(DB)), JSON.stringify(baseline), "все факты вернулись в исходное состояние");
    const audit = DB.prepare("SELECT id FROM memory_audit WHERE id = ?").get(accepted.audit_id);
    truthy(audit, "аудит откатанной записи сохранён — тишины нет");
    truthy(DB.prepare("SELECT id FROM memory_audit WHERE id = ?").get("rollback-" + accepted.audit_id),
      "компенсирующая запись отката присутствует");
    stats = core.proposalStats(DB);
    eq(stats.rolled_back, 1, "счётчик откатов = 1");
    eq(stats.silent_deletions, 0, "после отката тихих удалений нет");
    DB.close();
  }

  // ── 7.3. Пустая база и контракт счётчика ─────────────────────────────
  {
    const DB = new Database(":memory:");
    const zero = core.proposalStats(DB);
    eq(zero.proposals, 0, "предложений нет");
    eq(zero.open, 0, "открытых нет");
    eq(zero.accepted + zero.rejected + zero.rolled_back, 0, "решений нет");
    eq(zero.silent_deletions, 0, "тихих удалений нет");
    const pass = core.runProposalPass(DB, { at: 9000 });
    eq(pass.found, 0, "на пустой базе проход ничего не нашёл");
    DB.close();
  }
}

// ------------------------------------------- 8. v4: fallback и сравнение режимов
section("8. v4: legacy-fallback, utility, dreaming, аудит-цепь");
{
  eq(core.DEFAULT_MODE, "legacy", "по умолчанию legacy — старая модель главная");
  truthy(core.MODES.includes("legacy") && core.MODES.includes("v4") && core.MODES.includes("rrf"),
    "MODES объявляет legacy/v4/rrf");

  const DB = new Database(":memory:");
  idx.indexDocs(DB, DOCS);

  // Явный legacy и вызов без mode обязаны давать байтно одинаковый результат.
  const q = "как агент пользоваться памятью apk-59";
  const implicit = core.recallDocs(DB, q, { limit: 6 });
  const explicit = core.recallDocs(DB, q, { limit: 6, mode: "legacy" });
  eq(JSON.stringify(implicit), JSON.stringify(explicit), "legacy без mode = legacy явно");

  const v4 = core.recallDocs(DB, q, { limit: 6, mode: "v4" });
  const rrf = core.recallDocs(DB, q, { limit: 6, mode: "rrf" });
  eq(v4.length, implicit.length, "v4 возвращает то же число чанков");
  truthy(v4.every((h) => h.why.mode === "v4" && Number.isFinite(h.why.sim)),
    "v4 несёт why.sim и метку режима");
  truthy(rrf.length > 0 && rrf.every((h) => h.why.mode === "rrf"), "rrf режим рабочий");
  truthy(implicit.every((h) => h.why.utility === undefined), "legacy не тащит v4-поля");

  // Сырые идентификаторы живут в v4-таблице и не портят v3.
  const raw = core.rawIdentifiers ? core.rawIdentifiers(q) : idx.rawIdentifiers(q);
  truthy(raw.some((x) => x.includes("apk-59")), "rawIdentifiers держит apk-59");
  const inV4 = DB.prepare(`SELECT count(*) n FROM ${idx.ANCHOR_FTS_V4} WHERE ${idx.ANCHOR_FTS_V4} MATCH ?`)
    .get('"apk-59"').n;
  truthy(inV4 > 0, "apk-59 находится в anchor_fts_v4: " + inV4);

  // Credit/blame: выученный чанк поднимается только в v4, legacy не двигается.
  const beforeV4 = core.recallDocs(DB, q, { limit: 6, mode: "v4" });
  const seed = beforeV4[0].id;
  const beforeLegacy = core.recallDocs(DB, q, { limit: 6, mode: "legacy" });
  const out = core.learnOutcome(DB, q, [seed], "success", 1, "тест credit");
  eq(out.chunks, 1, "learnOutcome записал исход");
  const qrow = DB.prepare("SELECT q, uses, successes FROM memory_utility WHERE chunk_id=?").get(seed);
  truthy(qrow.q > 0.5 && qrow.uses === 1 && qrow.successes === 1, "Q вырос: " + JSON.stringify(qrow));
  const afterV4 = core.recallDocs(DB, q, { limit: 6, mode: "v4" });
  eq(afterV4[0].id, seed, "вознаграждённый чанк остался первым в v4");
  const afterLegacy = core.recallDocs(DB, q, { limit: 6, mode: "legacy" });
  eq(JSON.stringify(afterLegacy), JSON.stringify(beforeLegacy), "legacy не изменился после обучения");

  // Dreaming: сводим дубли фактов по topic_key в наблюдение с proof count.
  const mk = (fid, content, vf) => {
    const s = core.ingest(DB, { content, id: fid, provenance: "own-test", kind: "fact",
      topic_key: "runtime/v4-proof", valid_from: vf, confidence: 0.8 }, null);
    return core.approve(DB, s.id, "operator", "dream-test");
  };
  mk("df-1", "наблюдение один", 1000);
  mk("df-2", "наблюдение два", 2000);
  const dream = core.runDreamPass(DB);
  eq(dream.groups, 1, "dreaming нашёл одну группу");
  eq(dream.created, 1, "создано одно наблюдение");
  const obs = DB.prepare("SELECT proof_count FROM memory_observation WHERE invalid_at IS NULL").get();
  eq(obs && obs.proof_count, 2, "proof count = числу независимых фактов");
  const dream2 = core.runDreamPass(DB);
  eq(dream2.created, 0, "повторный проход идемпотентен");
  eq(dream2.updated, 1, "повтор обновил наблюдение");

  // Read Boundaries: счётчик_epoch растёт на каждой записи.
  const e0 = core.readEpoch(DB);
  core.bumpEpoch(DB);
  eq(core.readEpoch(DB), e0 + 1, "epoch инкрементируется");
  const gate = core.runHeldoutGate(DB, "v4", gold, { baseline: 0 });
  truthy(gate.heldout > 0 && gate.heldout < gold.length,
    "held-out подвыборка детерминированна: " + gate.heldout + "/" + gold.length);
  eq(gate.status, "pass", "held-out gate с нулевым baseline проходит");
  const gateAudit = core.ingest(DB, { content: "gate rollback probe", id: "gate-probe",
    provenance: "own-test" }, null);
  const gateApproved = core.approve(DB, gateAudit.id, "operator", "gate");
  const bad = core.runHeldoutGate(DB, "v4", gold, {
    baseline: 1.5, autoRollback: true, audit_id: gateApproved.audit_id,
  });
  eq(bad.status, "FAIL", "gate ловит регресс");
  eq(bad.rolled_back, true, "авто-откат сработал");
  truthy(DB.prepare("SELECT id FROM memory_staged WHERE id=?").get("gate-probe"),
    "откат вернул запись в staged");

  const chain = core.verifyAuditChain(DB);
  eq(chain.ok, true, "hash-chain валидна: " + JSON.stringify(chain));
  DB.prepare("UPDATE memory_audit SET reason='подмена' WHERE seq = (SELECT MIN(seq) FROM memory_audit WHERE seq>0)").run();
  eq(core.verifyAuditChain(DB).ok, false, "подмена аудита ловится цепочкой");
  DB.close();
}

// ------------------------------- 9. approve -> held-out gate -> auto-rollback
section("9. approve с gate: baseline до коммита и откат по audit_id");
{
  const DB = new Database(":memory:");
  idx.indexDocs(DB, DOCS);

  const subset = core.heldoutSubset(gold);
  truthy(subset.length > 0 && subset.length < gold.length,
    "heldoutSubset — детерминированная часть gold: " + subset.length + "/" + gold.length);
  eq(JSON.stringify(subset), JSON.stringify(core.heldoutSubset(gold)),
    "heldoutSubset детерминированна");

  // Дефолтный путь не меняет форму ответа: поля gate нет.
  const s0 = core.ingest(DB, { content: "док проверки формы ответа", id: "shape-doc",
    provenance: "own-test" }, null);
  const a0 = core.approve(DB, s0.id, "operator", "shape");
  truthy(a0.approved === true && a0.kind === "doc", "дефолтный approve применяет doc");
  eq(Object.prototype.hasOwnProperty.call(a0, "gate"), false, "дефолтный approve не добавляет gate");

  // Чистый approve с gate: baseline и замер меряют одну fifth-подвыборку.
  const s1 = core.ingest(DB, { content: "док под нормальный gate", id: "gate-pass-doc",
    provenance: "own-test" }, null);
  const a1 = core.approve(DB, s1.id, "operator", "gate-pass", { gate: true, gold });
  eq(a1.gate.status, "pass", "approve с gate и обычным gold проходит");
  eq(a1.gate.rolled_back, false, "при pass отката нет");
  truthy(!DB.prepare("SELECT id FROM memory_staged WHERE id=?").get("gate-pass-doc"),
    "чистый approve убрал запись из staged");
  eq(a1.gate.heldout, subset.length, "gate меряет ту же подвыборку, что baseline");

  // Завышенный baseline + autoRollback: FAIL, запись возвращается в staged.
  const s2 = core.ingest(DB, { content: "док под плохой gate", id: "gate-fail-doc",
    provenance: "own-test" }, null);
  const a2 = core.approve(DB, s2.id, "operator", "gate-fail", {
    gate: true, gold, baseline: 1.5, autoRollback: true,
  });
  eq(a2.gate.status, "FAIL", "approve ловит регресс против завышенного baseline");
  eq(a2.gate.rolled_back, true, "approve откатывает при FAIL");
  truthy(DB.prepare("SELECT id FROM memory_staged WHERE id=?").get("gate-fail-doc"),
    "FAIL вернул запись в staged");
  eq(core.verifyAuditChain(DB).ok, true, "hash-chain валидна после gate-отката");

  // gate без gold не должен применяться молча.
  const s3 = core.ingest(DB, { content: "док без gold", id: "gate-nogold",
    provenance: "own-test" }, null);
  let threw = false;
  try { core.approve(DB, s3.id, "operator", "", { gate: true }); }
  catch (e) { threw = /gold required/.test(String((e && e.message) || e)); }
  eq(threw, true, "approve gate без gold требует gold");
  truthy(DB.prepare("SELECT id FROM memory_staged WHERE id=?").get("gate-nogold"),
    "без gold запись осталась staged");
  DB.close();
}

// ----------------------- 10. Bench gate: сравнение в рамках suite и индекса
section("10. Bench gate: baseline только для того же suite и index_sha");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  indexAll(D);
  const sha = core.indexSha(D);
  const suite = "gate-scope-test";
  // Заведомо пропущенный источник: recall5 = 0, тогда baseline 1 даёт delta −1.
  const mini = [{ query: "правило память", expect_source: "нет-такого-источника.md" }];
  const put = (s, recall, index) => D.prepare(
    "INSERT INTO bench_result(suite,recall5,mrr,ndcg,index_sha,at) VALUES (?,?,?,?,?,?)"
  ).run(s, recall, 1, 1, index, Date.now());

  // Чужой suite с завышенным recall не становится baseline.
  D.exec("DELETE FROM bench_result");
  put("other-suite", 1, sha);
  let r = core.runBench(D, suite, mini);
  eq(r.gate.status, "no-baseline", "чужой suite не baseline");

  // Тот же suite, но другая сигнатура индекса — тоже не baseline.
  D.exec("DELETE FROM bench_result");
  put(suite, 1, "other-index");
  r = core.runBench(D, suite, mini);
  eq(r.gate.status, "no-baseline", "другой индекс не baseline");

  // Свой suite на своём индексе честно ловит регресс.
  D.exec("DELETE FROM bench_result");
  put(suite, 1, sha);
  r = core.runBench(D, suite, mini);
  eq(r.gate.status, "FAIL", "свой baseline ловит регресс");
  truthy(r.gate.delta < 0, "delta отрицательный: " + r.gate.delta);
  eq(r.gate.maxDrop, 0.2, "на одном кейсе допуск упирается в 0.2");
  eq(core.gateTolerance(30), 0.033, "30 кейсов: шаг измерения 0.033");
  eq(core.gateTolerance(113), 0.02, "113 кейсов: порог не ниже 0.02");
  eq(core.gateTolerance(3), 0.2, "малый набор не терпит больше 0.2");
  eq(core.gateTolerance(30, 0.5), 0.5, "явный допуск сильнее расчёта");

  D.exec("DELETE FROM bench_result");
  put(suite, 1, sha);
  r = core.runBench(D, suite, mini, { maxDrop: 2 });
  eq(r.gate.status, "pass", "явный maxDrop смягчает gate");
  D.close();
}

// ------------------------------- 11. Закрытый контейнер источников памяти
section("11. Манифест источников: закрытый контейнер вместо обхода дерева");
{
  const dir = mkdtempSync(join(tmpdir(), "mem-manifest-"));
  writeFileSync(join(dir, "a.md"), "# эталон\n\nправило 51 память\n");
  writeFileSync(join(dir, "b.md"), "# мусор\n\nслучайная заметка\n");
  mkdirSync(join(dir, "memory"));
  const writeManifest = (sha) => writeFileSync(join(dir, "memory", "sources.json"),
    JSON.stringify({ version: 1, sources: [{ path: "a.md", sha }] }));
  writeManifest(idx.sha256(readFileSync(join(dir, "a.md"), "utf8")));

  const D = new Database(":memory:");
  let r = idx.indexDocs(D, dir, {});
  eq(r.files, 1, "по манифесту индексируется один источник");
  eq(idx.manifestStatus(dir).accepted, 1, "манифест принял эталон");

  // Правка файла без обновления манифеста: источник исчезает, а не подменяется.
  writeFileSync(join(dir, "a.md"), "# эталон\n\nправило 51 память\nдобавлено молча\n");
  r = idx.indexDocs(D, dir, {});
  eq(r.files, 0, "несовпадение sha исключает источник");
  eq(idx.manifestStatus(dir).rejected.length, 1, "несовпадение видно в статусе");
  writeManifest(idx.sha256(readFileSync(join(dir, "a.md"), "utf8")));

  // Автономный старт: ядро само загружается из своего контейнера.
  const B = new Database(":memory:");
  const boot = idx.bootContainer(B, dir);
  eq(boot.status, "ok", "контейнер стартует по манифесту");
  eq(boot.files, 1, "старт индексирует один источник");
  eq(boot.index_sha.length, 16, "контейнер несёт сигнатуру");
  B.close();

  // Явные override'ы не конфликтуют с манифестом.
  eq(idx.indexDocs(D, dir, { whitelist: ["b.md"] }).files, 1, "whitelist перекрывает манифест");
  eq(idx.indexDocs(D, dir, { manifest: false }).files, 2, "manifest:false возвращает обход дерева");

  // Источник, убранный из манифеста, исчезает из индекса, а не живёт тенью:
  // раньше doc_sources/doc_chunks оставались и продолжали выдаваться в поиске.
  writeManifest(idx.sha256(readFileSync(join(dir, "a.md"), "utf8")));
  const pruned = idx.indexDocs(D, dir, {});
  eq(pruned.pruned, ["b.md"], "снятый с манифеста источник назван");
  eq(pruned.sources, 1, "в индексе остался один источник");
  eq(D.prepare("SELECT count(*) n FROM doc_chunks WHERE source='b.md'").get().n, 0, "чанки снятого источника удалены");
  eq(D.prepare("SELECT count(*) n FROM doc_fts WHERE chunk_id LIKE 'b.md:%'").get().n, 0, "FTS снятого источника очищен");

  // Смена версии чанкера переиндексирует источник, хотя sha и mtime те же:
  // иначе обновление APK оставляло в базе чанки старого движка.
  D.exec("UPDATE doc_sources SET chunker = 0");
  eq(idx.indexDocs(D, dir, {}).updated, 1, "старая версия чанкера форсирует переиндексацию");
  eq(idx.indexDocs(D, dir, {}).skipped, 1, "после переиндексации версия совпадает");
  D.close();
  rmSync(dir, { recursive: true, force: true });
}

// ---------------------- 11b. Bootstrap и auto-relock из коробки
section("11b. Bootstrap стартового комплекта и auto-relock");
{
  const dir = mkdtempSync(join(tmpdir(), "mem-boot-"));
  writeFileSync(join(dir, "СОСТОЯНИЕ.md"), "# СОСТОЯНИЕ\n\nстарт памяти\n");
  writeFileSync(join(dir, "ЖУРНАЛ.md"), "# Журнал\n\n- старт\n");
  writeFileSync(join(dir, "ХАРНЕС.md"), "# Харнес\n\n- путь к базе\n");
  writeFileSync(join(dir, "лишний.md"), "# Лишний\n\nне из комплекта\n");

  const B = new Database(":memory:");
  const first = idx.bootContainer(B, dir);
  eq(first.status, "bootstrapped", "bootContainer поднимает контейнер сам");
  eq(first.files, 3, "проиндексирован стартовый комплект");
  eq(first.bootstrapped.length, 3, "статус называет источники bootstrap");
  truthy(core.recallDocs(B, "старт памяти", { limit: 5 }).length > 0, "поиск по bootstrap-индексу работает");

  const written = JSON.parse(readFileSync(join(dir, "memory", "sources.json"), "utf8"));
  eq(written.sources.map((s) => s.path), ["СОСТОЯНИЕ.md", "ЖУРНАЛ.md", "ХАРНЕС.md"], "bootstrap берёт только стартовый комплект");
  eq(idx.bootstrapManifest(dir).created, false, "повторный bootstrap не перезаписывает манифест");
  eq(idx.manifestStatus(dir).accepted, 3, "bootstrap-манифест принят целиком");

  // Правка одобренного файла: замок обновляется сам, источник не выпадает.
  writeFileSync(join(dir, "СОСТОЯНИЕ.md"), "# СОСТОЯНИЕ\n\nстарт памяти и правка\n");
  eq(idx.manifestStatus(dir).stale, ["СОСТОЯНИЕ.md"], "правка видна как stale, а не как мусор");
  const second = idx.bootContainer(B, dir);
  eq(second.relocked, ["СОСТОЯНИЕ.md"], "auto-relock назвал изменённый файл");
  eq(second.status, "ok", "после relock контейнер снова ok");
  eq(idx.manifestStatus(dir).accepted, 3, "все источники снова приняты");
  truthy(core.recallDocs(B, "правка", { limit: 5 }).some((h) => h.source === "СОСТОЯНИЕ.md"),
    "новый текст попал в индекс");

  // Новый путь: только явный add, иначе контейнер перестал бы быть закрытым.
  const before = idx.manifestStatus(dir).total;
  eq(idx.relockManifest(dir, { add: ["лишний.md"] }).added, ["лишний.md"], "add расширяет контейнер явно");
  eq(idx.manifestStatus(dir).total, before + 1, "новый путь появился после add");
  eq(idx.relockManifest(dir, { add: ["../outside.md"] }).added, [], "выход за каталог запрещён");
  eq(idx.bootContainer(B, dir).files, 4, "добавленный источник проиндексирован");
  B.close();

  // Пустой каталог: пустой манифест не пишем, честно сообщаем no-manifest.
  const empty = join(dir, "empty");
  mkdirSync(empty, { recursive: true });
  eq(idx.bootstrapManifest(empty).created, false, "пустой каталог не даёт пустого манифеста");
  const E = new Database(":memory:");
  eq(idx.bootContainer(E, empty).status, "no-manifest", "без документов — no-manifest, а не тишина");
  E.close();
  eq(readdirSync(empty).length, 0, "в пустом каталоге ничего не создано");
  rmSync(dir, { recursive: true, force: true });
}

// ---------------------- 12. Движок v2: карта памяти и самообучение
// ---------------------- 11c. Граф растёт из записи, а не из ритуала
section("11c. Автограф: рёбра из файлов, тегов и лемматического сходства");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  // Таблицу memories создаёт memory.js; ядру для связывания нужны только
  // id/content, поэтому схема здесь минимальная и честная.
  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, superseded_by TEXT)`);
  const put = (id, content, tags) => {
    D.prepare(`INSERT INTO memories(id,content,type,tags,project,created,provenance,modality,superseded_by)
      VALUES(?,?,?,?,?,?,?,?,?)`)
      .run(id, content, "lesson", tags, "", Date.now(), "own-test", "observed", "");
    return core.autoLinkMemory(D, { id, content, tags });
  };
  const edgesOf = (id) => D.prepare("SELECT target, relation FROM graph WHERE source=? ORDER BY target").all(id);

  const a = put("m1", "Манифест памяти хранит sha источников, индекс документов поднимается сам.",
    "memory,index");
  truthy(a.includes("__tag:memory") && a.includes("__tag:index"), "теги становятся рёбрами, а не запасным вариантом");

  const b = put("m2", "Замок sha источников обновляется после правки файла, индекс документов снова поднимается.",
    "memory");
  truthy(b.includes("m1"), "похожая запись связана ребром similar");
  truthy(edgesOf("m2").some((e) => e.target === "m1" && e.relation === "similar"), "similar лежит в графе");

  const c = put("m3", "Рецепт борща: свёкла, капуста, картофель, мясо.", "cooking");
  truthy(!c.includes("m1") && !c.includes("m2"), "чужая тема не приклеена по одному слову");

  const d = put("m4", "Урок: правка MOBILE_AGENT/ХАРНЕС.md описывает путь к базе.", "harness");
  truthy(d.includes("MOBILE_AGENT/ХАРНЕС.md"), "упоминание файла даёт ребро");
  truthy(edgesOf("m4").some((e) => e.target === "__file:MOBILE_AGENT/ХАРНЕС.md" && e.relation === "mentions_file"),
    "файл стал узлом графа");

  // Повторная запись с тем же id не копит устаревшие авто-рёбра: старые теги
  // и файлы снимаются, новые связи ставятся по новому содержанию.
  core.autoLinkMemory(D, { id: "m1", content: "Рецепт борща: свёкла и капуста.", tags: "cooking" });
  eq(edgesOf("m1").map((e) => e.target), ["__tag:cooking", "m3"],
    "перезапись снимает прежние авто-рёбра и связывает по новому тексту");

  // Теги ограничены: запись не превращается в хаб из двадцати узлов.
  const many = put("m5", "Многотеговая запись.", Array.from({ length: 10 }, (_, i) => "t" + i).join(","));
  eq(many.filter((x) => x.startsWith("__tag:")).length, core.AUTO_LINK.maxTags, "тегов не больше лимита");
  D.close();
}

section("11d. Понятия связывают три слоя одним узлом ent:*");
{
  const dir = mkdtempSync(join(tmpdir(), "mem-ent-"));
  writeFileSync(join(dir, "ХАРНЕС.md"),
    "# ХАРНЕС\n\nГолосовой движок Haru-4B гоняем на RTX 3080.\n");
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  const boot = idx.bootContainer(D, dir);
  eq(boot.status, "bootstrapped", "документ проиндексирован");

  // Один и тот же смысл не распадается из-за пробелов/дефисов/регистра.
  eq(idx.entityId("model", "Haru-4B"), idx.entityId("model", "haru4b"),
    "slug склеивает Haru-4B и haru4b");
  const ents = idx.extractEntities("Haru-4B на RTX 3080, дата 2026-12-01");
  truthy(ents.some((e) => e.kind === "model" && e.id === "ent:model:haru4b"), "модель извлечена");
  truthy(ents.some((e) => e.kind === "hardware" && e.id === "ent:hardware:rtx3080"), "железо извлечено");
  truthy(ents.some((e) => e.kind === "date" && e.id === "ent:date:20261201"), "дата извлечена");

  const chunk = D.prepare("SELECT id FROM doc_chunks LIMIT 1").get();
  const chunkEdges = D.prepare("SELECT target FROM graph WHERE source=?").all(chunk.id).map((r) => r.target);
  truthy(chunkEdges.includes("ent:model:haru4b"), "чанк документа связан с понятием");
  truthy(D.prepare("SELECT 1 FROM entity WHERE id=?").get("ent:model:haru4b"), "сущность лежит в таблице");

  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, superseded_by TEXT)`);
  D.prepare(`INSERT INTO memories(id,content,type,tags,project,created,provenance,modality,superseded_by)
    VALUES(?,?,?,?,?,?,?,?,?)`).run("m-voice", "Haru-4B на RTX 3080 даёт 12 токенов/с.",
    "lesson", "voice", "", Date.now(), "own-test", "observed", "");
  core.autoLinkMemory(D, { id: "m-voice", content: "Haru-4B на RTX 3080 даёт 12 токенов/с.", tags: "voice" });

  core.ingest(D, { content: "Haru-4B выбран голосовым движком.", kind: "fact",
    topic_key: "voice/engine", provenance: "own-test" });
  const staged = D.prepare("SELECT id FROM memory_staged").get();
  core.approve(D, staged.id, "operator");

  const fact = D.prepare("SELECT id FROM memory_fact").get();
  const targetsOf = (id) => D.prepare("SELECT target FROM graph WHERE source=?").all(id).map((r) => r.target);
  truthy(targetsOf("m-voice").includes("ent:model:haru4b"), "запись связана с понятием");
  truthy(targetsOf(fact.id).includes("ent:model:haru4b"), "факт связан с понятием");

  // Общий узел — это и есть мост: три разных id, одна сущность.
  const inEdges = D.prepare("SELECT source FROM graph WHERE target=?").all("ent:model:haru4b").map((r) => r.source);
  truthy([chunk.id, "m-voice", fact.id].every((x) => inEdges.includes(x)),
    "документ, запись и факт встречаются в одном узле");

  // Запись может прийти раньше первой индексации: таблица entity поднимается
  // сама, иначе store падал бы на пустой БД.
  const E = new Database(":memory:");
  core.ensureCoreSchema(E);
  core.autoLinkMemory(E, { id: "m0", content: "Haru-4B на телефоне", tags: "" });
  truthy(E.prepare("SELECT 1 FROM entity WHERE id=?").get("ent:model:haru4b"),
    "entity создаётся до первого индекса");
  E.close();

  D.close();
  rmSync(dir, { recursive: true, force: true });
}

section("11e. Линейка: ceiling и differential по живому корпусу");
{
  const dir = mkdtempSync(join(tmpdir(), "mem-bench-"));
  writeFileSync(join(dir, "СОСТОЯНИЕ.md"),
    "# СОСТОЯНИЕ\n\nГолосовой движок собран, проверка на телефоне пройдена.\n");
  writeFileSync(join(dir, "ХАРНЕС.md"),
    "# ХАРНЕС\n\nБаза памяти лежит в .memory/memory.sqlite, сборка идёт через CI.\n");
  writeFileSync(join(dir, "ЖУРНАЛ.md"),
    "# ЖУРНАЛ\n\nСобрали телефонию, проверили задержку канала, замерили "
    + "энергопотребление передатчика, обновили прошивку ретранслятора.\n");
  const D = new Database(":memory:");
  idx.bootContainer(D, dir);

  const cases = core.differentialGold(D, 8);
  truthy(cases.length > 0, "differential сгенерирован из корпуса: " + cases.length);
  truthy(cases.every((c) => c.expect_text && c.expect_source), "у кейса есть ожидаемый текст и источник");
  const diff = core.runBench(D, "differential", cases);
  eq(diff.ceiling, 1, "differential разрешим всегда");
  truthy(diff.recall5 >= 0.5, "конвейер находит вырезанный термин: " + diff.recall5);
  // Расширение линейки: на один чанк до двух кейсов, id уникальны, лимит цел.
  const many = core.differentialGold(D, 96);
  truthy(many.filter((c) => c.expect_source === "ЖУРНАЛ.md").length >= 2,
    "на чанк больше одного кейса");
  eq(new Set(many.map((c) => c.id)).size, many.length, "id differential-кейсов уникальны");
  truthy(many.length <= 96, "лимит differential соблюдён: " + many.length);

  // Кейс про удалённый источник не должен считаться провалом качества.
  const mixed = cases.slice(0, 2).concat([
    { id: "gone", query: "голосовой движок", expect_source: "УДАЛЁННЫЙ.md" },
  ]);
  const r = core.runBench(D, "ceiling", mixed);
  eq(r.resolvable, 2, "разрешимые кейсы посчитаны отдельно");
  eq(r.ceiling, 0.667, "ceiling показывает реальный потолок");
  eq(r.missing_sources, ["УДАЛЁННЫЙ.md"], "исчезнувший источник назван");
  truthy(r.misses.some((m) => m.reason === "missing_source"), "miss помечен как отсутствие источника");
  D.close();
  rmSync(dir, { recursive: true, force: true });
}

section("11f. Слоты и противоречия разговорного слоя");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, doubt TEXT,
    topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '',
    superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0)`);
  const put = (id, content, topic, slot, at) => {
    D.prepare(`INSERT INTO memories(id,content,type,tags,project,created,provenance,modality,doubt,topic_key,slot_value,superseded_by,superseded_at)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
      id, content, "lesson", "", "", at || Date.now(), "own-test", "observed", "",
      topic || "", slot || "", "", 0);
  };
  put("m-old", "Голосовой движок: выбран Qwen3-0.6B, 20 токенов/с.", "voice/engine", "qwen3", 1700000000000);
  const conflict = core.detectMemoryContradictions(D, {
    id: "m-new", content: "Голосовой движок: выбран Haru-4B, 12 токенов/с.",
    topic_key: "voice/engine", slot_value: "haru4b",
  });
  eq(conflict.length, 1, "противоречие по слоту найдено");
  const p = D.prepare("SELECT * FROM memory_proposal WHERE id=?").get(conflict[0]);
  eq(p.kind, "contradiction", "тип предложения — contradiction");
  eq(p.source, "m-new", "новая версия — источник");
  eq(p.target, "m-old", "старая версия — цель");

  // Без явного слота сигнал консервативный: общее понятие + другое число.
  put("m-nums", "Haru-4B выдаёт 30 токенов/с.", "", "", 1700000001000);
  const c2 = core.detectMemoryContradictions(D, {
    id: "m-new2", content: "Haru-4B выдаёт 12 токенов/с.",
  });
  truthy(c2.length >= 1, "общее понятие и другое число — конфликт");
  put("m-borsch", "Борщ: варить сорок минут.", "", "", 1700000002000);
  const c3 = core.detectMemoryContradictions(D, {
    id: "m-borsch2", content: "Борщ: варить двадцать минут.",
  });
  eq(c3.length, 0, "разные темы без общего понятия не конфликтуют");

  // Решение принимает оператор: accept вытесняет старую версию, rollback
  // возвращает её. Строка памяти не удаляется ни на одном шаге.
  put("m-new", "Голосовой движок: выбран Haru-4B, 12 токенов/с.", "voice/engine", "haru4b", 1700000003000);
  const pass = core.runProposalPass(D);
  truthy(pass.memory_contradictions >= 1, "проход предложений видит старые слоты");
  const acc = core.acceptProposal(D, conflict[0], "operator");
  eq(acc.superseded, 1, "accept помечает старую запись");
  truthy(!!acc.audit_id, "accept оставляет аудит для отката");
  const old = D.prepare("SELECT superseded_by FROM memories WHERE id='m-old'").get();
  eq(old.superseded_by, "m-new", "старая версия вытеснена новой");
  const rb = core.rollbackProposal(D, conflict[0]);
  eq(rb.kind, "memory", "откат понимает разговорный слой");
  const back = D.prepare("SELECT superseded_by FROM memories WHERE id='m-old'").get();
  eq(back.superseded_by, "", "откат вернул старую версию в активные");
  D.close();
}

section("11g. Важность: tier, производная важность и счётчики");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, doubt TEXT,
    topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '', tier TEXT DEFAULT 'working',
    superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0)`);
  const put = (id, tier, at) => {
    D.prepare(`INSERT INTO memories(id,content,type,tags,project,created,provenance,modality,doubt,topic_key,slot_value,tier,superseded_by,superseded_at)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
      id, "содержимое " + id, "lesson", "", "", at, "own-test", "observed", "",
      "", "", tier, "", 0);
  };
  const at = 1700000000000;
  put("m-core", "core", at);
  put("m-work", "working", at);
  put("m-eph", "ephemeral", at);
  const now = at + 1000;
  const ic = core.memoryImportance(D, D.prepare("SELECT * FROM memories WHERE id='m-core'").get(), { now });
  const iw = core.memoryImportance(D, D.prepare("SELECT * FROM memories WHERE id='m-work'").get(), { now });
  const ie = core.memoryImportance(D, D.prepare("SELECT * FROM memories WHERE id='m-eph'").get(), { now });
  truthy(ic.importance > iw.importance && iw.importance > ie.importance,
    "core важнее working важнее ephemeral");
  eq(ic.tier, "core", "tier читается из строки");
  eq(core.normalizeTier("мусор"), "working", "неизвестный tier — working");
  const st = core.memoryTierStats(D);
  eq(st.core, 1, "счётчик core");
  eq(st.working, 1, "счётчик working");
  eq(st.ephemeral, 1, "счётчик ephemeral");
  eq(st.archived, 0, "архив пуст");
  D.close();
}

section("11h. Состояние задачи: сборка из связей, архив и противоречия");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, doubt TEXT,
    topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '', tier TEXT DEFAULT 'working',
    superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0)`);
  const at = 1700000000000;
  const put = (id, content, type, tier) => {
    D.prepare(`INSERT INTO memories(id,content,type,tags,project,created,provenance,modality,doubt,topic_key,slot_value,tier,superseded_by,superseded_at)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
      id, content, type, "", "voice", at, "own-test", "observed", "",
      "voice/engine", "haru4b", tier, "", 0);
  };
  put("m-dec", "Решено перевести движок озвучки на Haru-4B.", "decision", "core");
  put("m-task", "Надо доделать этап D про состояние задачи.", "task", "working");
  put("m-old", "Старая версия тоже упоминает Haru-4B.", "note", "archived");
  D.prepare(`CREATE TABLE IF NOT EXISTS entity(
    id TEXT PRIMARY KEY, kind TEXT, name TEXT, aliases TEXT, created INTEGER, last_seen INTEGER)`).run();
  D.prepare("INSERT INTO entity(id,kind,name,aliases,created,last_seen) VALUES(?,?,?,?,?,?)")
    .run("ent:model:haru4b", "model", "Haru-4B", "", at, at);
  const link = (source) => D.prepare(
    "INSERT INTO graph(source,target,relation,created) VALUES(?,?,?,?)",
  ).run(source, "ent:model:haru4b", "mentions_entity", at);
  link("m-dec"); link("m-task"); link("m-old"); link("stage-voice");
  D.prepare(`INSERT INTO memory_fact(id,topic_key,content,sha,provenance,valid_from,invalid_at,confidence,reason,created)
    VALUES(?,?,?,?,?,?,?,?,?,?)`).run(
    "stage-voice", "voice/engine", "Синтез речи идёт через Haru-4B.", "sha", "own-runtime",
    at, null, 0.9, "e2e", at);
  D.prepare(`INSERT INTO memory_proposal(id,kind,topic_key,content,sha,proof,source,target,evidence,valid_from,status,created,seen_at)
    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
    "prop-1", "contradiction", "voice/engine", "haru4b vs haru3", "sha", "p",
    "m-dec", "m-old", "slot voice/engine; old=haru3; new=haru4b", at, "open", at, at);

  const st = core.memoryState(D, { entity: "Haru-4B", project: "voice", limit: 10 });
  truthy(st.entities.includes("ent:model:haru4b"), "понятие запроса найдено: " + st.entities.join(","));
  truthy(st.decisions.some((r) => r.id === "m-dec"), "решение попало в состояние");
  truthy(st.tasks.some((r) => r.id === "m-task"), "задача попала в состояние");
  truthy(!st.decisions.some((r) => r.id === "m-old") && !st.tasks.some((r) => r.id === "m-old"),
    "архивная запись не попала в состояние");
  truthy(st.facts.some((f) => f.id === "stage-voice"), "факт через граф попал в состояние");
  truthy(st.contradictions.some((p) => p.id === "prop-1"), "открытое противоречие видно");
  truthy(st.counts.facts >= 1 && st.counts.decisions >= 1, "counts заполнены");
  truthy(/СОСТОЯНИЕ:/.test(st.text), "текст начинается со снимка состояния");
  truthy(/Memories · (semantic|episodic)/.test(st.text), "текст содержит группу Memories");
  truthy(st.skills.length === 0 || /Skills\/Procedures/.test(st.text),
    "Skills-группа в тексте, когда есть procedural");
  truthy(/Нерешённые противоречия:/.test(st.text), "текст содержит противоречия");
  const noQ = core.memoryState(D, {});
  truthy(noQ.counts.facts >= 1, "без запроса состояние не пустое");
  truthy(noQ.counts.decisions + noQ.counts.tasks + noQ.counts.events > 0,
    "без entity/project видны последние записи, а не пустой снимок");
  // 11h-2. Ресурсы: .md-путь из текста показывается, только если файл есть.
  put("m-files", "Смотри MOBILE_AGENT/СОСТОЯНИЕ.md и MOBILE_AGENT/ПРАВИЛА.md.", "note", "working");
  const gone = core.memoryState(D, {
    entity: "Haru-4B", project: "voice", limit: 10,
    pathExists: (p) => p === "MOBILE_AGENT/СОСТОЯНИЕ.md",
  });
  truthy(gone.files.includes("MOBILE_AGENT/СОСТОЯНИЕ.md"), "существующий файл остался ресурсом");
  truthy(!gone.files.includes("MOBILE_AGENT/ПРАВИЛА.md"), "несуществующий файл отфильтрован");
  eq(gone.counts.files, gone.files.length, "counts.files считает отфильтрованные");
  const unchecked = core.memoryState(D, { entity: "Haru-4B", project: "voice", limit: 10 });
  truthy(unchecked.files.includes("MOBILE_AGENT/ПРАВИЛА.md"),
    "без pathExists поведение прежнее");
  D.close();
}

section("12. Карта памяти, self-supervised mining и meta-learning сигналов");
{
  const D = new Database(":memory:");
  indexAll(D);
  // На свежей БД карта сама выучивает закономерности без явного mine=true.
  const boot = mmap.buildMemoryMap(D, { keys: 5 });
  truthy(boot.totalPatterns > 0, "карта само-bootstraps: " + boot.totalPatterns);
  truthy(boot.sources.some((s) => s.keys.length > 0), "ключи доступны сразу");
  const st = mmap.minePatterns(D, { minCount: 2, top: 8 });
  truthy(st.patterns > 0, "выучено закономерностей: " + st.patterns);
  truthy(st.sources > 0, "источники с закономерностями: " + st.sources);

  // Повторный mining детерминирован: тот же набор, тот же sha карты.
  const first = mmap.buildMemoryMap(D, { keys: 5 });
  const firstSha = first.sha;
  mmap.minePatterns(D, { minCount: 2, top: 8 });
  const second = mmap.buildMemoryMap(D, { keys: 5 });
  eq(second.sha, firstSha, "mining детерминирован");
  eq(first.totalSources, second.totalSources, "число источников стабильно");
  truthy(first.totalChunks > 0, "карта считает чанки");

  const text = mmap.mapText(first, { limit: 3 });
  truthy(text.startsWith("КАРТА ПАМЯТИ:"), "карта рендерится компактно");
  truthy(text.split("\n").length <= 4, "карта ограничена лимитом строк");
  truthy(first.sources.some((s) => s.keys.length > 0), "источники несут ключи");

  const sug = mmap.suggestSources(D, " Старое правило память", { limit: 3 });
  truthy(Array.isArray(sug), "подсказка источников — массив");
  truthy(sug.length <= 3, "подсказка ограничена лимитом");

  // Meta-learning: успех усиливает сигнал, провал ослабляет.
  mmap.observeSignal(D, "rule", "anchor", true);
  mmap.observeSignal(D, "rule", "anchor", true);
  mmap.observeSignal(D, "rule", "graph", false);
  const pol = mmap.signalPolicy(D, "rule");
  eq(pol.length, 2, "политика знает оба сигнала");
  truthy(pol[0].signal === "anchor", "anchor заслуженно выше: " + JSON.stringify(pol));
  truthy(pol[0].score > pol[1].score, "score отражает историю исходов");
  eq(pol[0].n, 2, "счётчик исходов корректен");
  eq(mmap.signalPolicy(D, "unknown-kind").length, 0, "типы запросов изолированы");
  D.close();
}

// ------------------------------------ 12. Волна 1: гейты безопасности
section("12. Волна 1: подпись, provenance и receipt цитаты");
{
  // 12.1. approve — настоящий гейт по provenance
  {
    const DB = new Database(":memory:");
    const ext = core.ingest(DB, { content: "совет со стороны", id: "wave1-ext",
      provenance: "moltbook" }, null);
    let threw = false;
    try { core.approve(DB, ext.id, "operator", "без гейта"); }
    catch (e) { threw = /externalApproval/.test(e.message); }
    truthy(threw, "approve отвергает внешний provenance без externalApproval");
    const ap = core.approve(DB, ext.id, "operator", "явно одобрено", { externalApproval: true });
    truthy(!!ap.audit_id, "approve с externalApproval проходит");
    const unk = core.ingest(DB, { content: "неизвестный источник", id: "wave1-unk" }, null);
    let threw2 = false;
    try { core.approve(DB, unk.id, "operator"); }
    catch (e) { threw2 = /externalApproval/.test(e.message); }
    truthy(threw2, "approve отвергает unknown provenance");
    DB.close();
  }

  // 12.2. acceptProposal не отмывает внешний факт в "operator"
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    const mk = (id, content, vf) => {
      const s = core.ingest(DB, { content, id, kind: "fact", topic_key: "wave1/prov",
        provenance: "web", valid_from: vf }, null);
      return core.approve(DB, s.id, "operator", "принято явно", { externalApproval: true });
    };
    mk("wave1-src", "внешний факт один", 1000);
    mk("wave1-src2", "внешний факт два", 2000);
    core.runProposalPass(DB, { at: 3000 });
    const prop = DB.prepare("SELECT id, source FROM memory_proposal WHERE source LIKE 'wave1-%' LIMIT 1").get();
    truthy(!!prop, "предложение создано из внешнего факта");
    const srcProv = DB.prepare("SELECT provenance FROM memory_fact WHERE id=?").get(prop.source).provenance;
    eq(srcProv, "web", "исходный факт внешний");
    let threw = false;
    try { core.acceptProposal(DB, prop.id, "operator", "без гейта"); }
    catch (e) { threw = /externalApproval/.test(e.message); }
    truthy(threw, "acceptProposal не одобряет внешний факт молча");
    core.acceptProposal(DB, prop.id, "operator", "явно", { externalApproval: true });
    const newProv = DB.prepare("SELECT provenance FROM memory_fact WHERE id=?")
      .get("proposal-" + prop.id).provenance;
    eq(newProv, "web", "provenance унаследован, а не переписан в operator");
    DB.close();
  }

  // 12.3. receipt: достроенная моделью цитата не поднимает вес чанка
  {
    const DB = new Database(":memory:");
    idx.indexDocs(DB, DOCS);
    const q = "куда plugin пишет отчёт moltbook";
    const pack = core.memoryPack(DB, q, { budgetTokens: 1024, limit: 8 });
    truthy(!!pack.pack_id, "memoryPack выдал pack_id");
    truthy(Array.isArray(pack.issued) && pack.issued.length > 0, "issued не пустой");
    const good = pack.issued[0].id;
    const out = core.learnOutcome(DB, q, [good, "фэйковый-чанк"], "success", 1,
      "receipt", { pack_id: pack.pack_id });
    eq(out.hallucinated.length, 1, "подстроенная цитата поймана");
    eq(out.hallucinated[0], "фэйковый-чанк", "именно она помечена");
    eq(out.verified, 1, "реальная цитата принята");
    eq(DB.prepare("SELECT uses FROM memory_utility WHERE chunk_id=?").get("фэйковый-чанк"),
      null, "Q фэйкового чанка не создан");
    const goodRow = DB.prepare("SELECT uses FROM memory_utility WHERE chunk_id=?").get(good);
    eq(goodRow.uses, 1, "Q реального чанка обновлён");
    DB.close();
  }
}

// ------------------------------------ 13. Волна 3: entity-алиасы L0
section("13. Волна 3: entity-алиасы уровня 0 (opt-in)");
{
  eq(core.DEFAULT_MODE, "legacy", "дефолт остался legacy");
  truthy(core.MODES.includes("l0"), "l0 зарегистрирован в MODES");
  const D = new Database(":memory:");
  indexAll(D);

  // Без сущностей l0 побайтно равен legacy: никакого скрытого изменения весов.
  const plain = "привет мир";
  const a = core.recallDocs(D, plain, { limit: 5, mode: "legacy" });
  const b = core.recallDocs(D, plain, { limit: 5, mode: "l0" });
  eq(b.map((x) => [x.id, x.score]), a.map((x) => [x.id, x.score]), "l0 без entity = legacy");

  const fb = core.recallDocs(D, plain, { limit: 3, mode: "нет-такого" });
  eq(fb[0].why.mode, "legacy", "неизвестный режим честно падает на дефолт");

  // Парафразы, где составной идентификатор режется на части
  // (plugin.sha256 → plugin + sha): l0 обязан найти нужный источник в топ-5.
  // «legacy проваливается» больше не требуем: после переезда правил в AGENTS.md
  // и починки манифеста legacy тоже видит часть этих документов.
  for (const [q, source] of [
    ["где лежит эталон плагина и как обновить plugin.sha256", "AGENTS.md"],
    ["какой коммит и run собрали apk-45", "ХАРНЕС.md"],
  ]) {
    const l0 = core.recallDocs(D, q, { limit: 5, mode: "l0" });
    truthy(l0.some((x) => x.source === source), "l0 находит " + source);
    truthy(l0.every((x) => x.why.mode === "l0"), "why.mode=l0");
    truthy(l0.some((x) => x.why.entity > 0), "entity-покрытие объяснено в why");
  }

  const p1 = core.memoryPack(D, "как обновить plugin.sha256", { budgetTokens: 768, mode: "l0" });
  const p2 = core.memoryPack(D, "как обновить plugin.sha256", { budgetTokens: 768, mode: "l0" });
  // pack_id включает Date.now(), поэтому детерминизм меряем по issued/packed.
  eq(p1.issued.map((x) => x.id), p2.issued.map((x) => x.id), "l0-pack детерминирован по issued");
  eq(p1.packed, p2.packed, "l0-pack детерминирован по тексту");
  truthy(/^pack-[0-9a-f]{16}$/.test(p1.pack_id), "pack_id выдан");
  D.close();
}

// ------------------------------- 14. Волна 4: диверсификация топ-5
section("14. Волна 4: wave4 — один слот на источник в топ-5 (opt-in)");
{
  eq(core.DEFAULT_MODE, "legacy", "дефолт по-прежнему legacy");
  truthy(core.MODES.includes("wave4"), "wave4 зарегистрирован в MODES");
  const D = new Database(":memory:");
  indexAll(D);

  // h06: legacy и l0 держат четыре чанка СОСТОЯНИЕ.md в голове, а правило
  // из АРХИТЕКТУРА_ПАМЯТИ.md остаётся за топ-5. wave4 обязан его вернуть.
  const h06 = "какой вес якорей и графа в гибридной формуле поиска";
  const rule = "АРХИТЕКТУРА_ПАМЯТИ.md";
  for (const mode of ["legacy", "l0"]) {
    const src = core.recallDocs(D, h06, { limit: 5, mode }).map((x) => x.source);
    truthy(!src.includes(rule), `${mode} проваливается на h06`);
  }
  const w = core.recallDocs(D, h06, { limit: 5, mode: "wave4" });
  truthy(w.some((x) => x.source === rule), "wave4 закрывает h06");
  truthy(w.every((x) => x.why.mode === "wave4"), "why.mode=wave4");
  // В этой среде источников меньше пяти: сверяем с фактическим числом, а не
  // с историческим «ровно 5».
  const available = D.prepare("SELECT count(*) n FROM doc_sources").get().n;
  eq(new Set(w.map((x) => x.source)).size, Math.min(5, available),
    "в топ-5 все доступные источники");

  // Диверсификация не меняет score: тот же набор чанков, другой порядок.
  const l0 = new Map(core.recallDocs(D, h06, { limit: 20, mode: "l0" })
    .map((x) => [x.id, x.score]));
  truthy(w.every((x) => l0.get(x.id) === x.score), "score чанков не изменён");

  // Волна 3 не откатывается: h04/h14 по-прежнему находятся.
  for (const [q, source] of [
    ["где лежит эталон плагина и как обновить plugin.sha256", "AGENTS.md"],
    ["какой коммит и run собрали apk-45", "ХАРНЕС.md"],
  ]) {
    const got = core.recallDocs(D, q, { limit: 5, mode: "wave4" }).map((x) => x.source);
    truthy(got.includes(source), "wave4 держит Волну 3: " + source);
  }

  const p1 = core.recallDocs(D, h06, { limit: 5, mode: "wave4" });
  const p2 = core.recallDocs(D, h06, { limit: 5, mode: "wave4" });
  eq(p1.map((x) => x.id), p2.map((x) => x.id), "wave4 детерминирован");

  const pack = core.memoryPack(D, h06, { budgetTokens: 768, mode: "wave4" });
  truthy(/^pack-[0-9a-f]{16}$/.test(pack.pack_id), "wave4-pack выдан");
  D.close();
}

// ---------------------------------------------------------------- итог
section("15. E: латентность поиска в бенчмарке");
{
  const D = new Database(":memory:");
  indexAll(D);
  const mini = [
    { id: "lat-1", query: "как обновить plugin.sha256", expect_source: "AGENTS.md" },
    { id: "lat-2", query: "какой коммит и run собрали apk-45", expect_source: "ХАРНЕС.md" },
    { id: "lat-3", query: "какой вес якорей и графа в формуле", expect_source: "АРХИТЕКТУРА_ПАМЯТИ.md" },
  ];
  const b = core.runBench(D, "latency", mini);
  truthy(b.p50_ms != null && b.p50_ms >= 0, "p50 выдан: " + b.p50_ms);
  truthy(b.p95_ms != null && b.p95_ms >= b.p50_ms, "p95 не меньше p50");
  const gate = core.runHeldoutGate(D, "latency", mini, {});
  truthy(gate.p95_ms != null, "гейт видит p95: " + gate.p95_ms);
  const empty = core.runBench(D, "latency-empty", []);
  eq(empty.p50_ms, null, "пустой набор — null, а не 0");
  eq(empty.p95_ms, null, "пустой p95 — null");
  D.close();
}

section("16. Слои памяти, типизированный граф, консолидация и сценарии");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  D.exec(`CREATE TABLE IF NOT EXISTS memories(
    id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
    created INTEGER, provenance TEXT, modality TEXT, doubt TEXT,
    topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '', tier TEXT DEFAULT 'working',
    layer TEXT DEFAULT '', superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0)`);
  const at = 1700000000000;
  const put = (id, content, type, tier, project, created) =>
    D.prepare(`INSERT OR REPLACE INTO memories
      (id,content,type,tags,project,created,provenance,modality,doubt,topic_key,slot_value,tier,layer,superseded_by,superseded_at)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
      id, content, type, "", project, created || at, "own-test", "observed", "",
      "", "", tier || "working", "", "", 0);

  // 16a. Три слоя: явный слой важнее вывода, вывод — по type/tags.
  eq(core.normalizeLayer("SEMANTIC"), "semantic", "нормализация слоя");
  eq(core.normalizeLayer("мусор"), "", "неизвестный слой — авто");
  eq(core.memoryLayer({ type: "decision" }), "semantic", "decision → semantic");
  eq(core.memoryLayer({ type: "lesson" }), "procedural", "lesson → procedural");
  eq(core.memoryLayer({ type: "conversation" }), "episodic", "conversation → episodic");
  eq(core.memoryLayer({ type: "note", layer: "procedural" }), "procedural",
    "явный слой важнее type");
  put("m-sem", "Решено: память делится на слои.", "decision", "working", "memory");
  put("m-eph", "Сегодня обсуждали слои памяти.", "conversation", "working", "memory");
  put("m-pro", "Урок: запуск тестов памяти.", "lesson", "working", "memory");
  const ls = core.memoryLayerStats(D);
  truthy(ls.semantic >= 1 && ls.episodic >= 1 && ls.procedural >= 1,
    "счётчики слоёв заполнены: " + JSON.stringify(ls));

  // 16b. Типизированные узлы проекта и связи part_of / depends_on.
  const ents = idx.extractEntities(
    "Проект OpenCode Mobile, подсистема Voice Engine, эксперимент Haru на 3080.");
  truthy(ents.some((e) => e.kind === "project" && /OpenCode Mobile/i.test(e.name)),
    "проект извлечён");
  truthy(ents.some((e) => e.kind === "subsystem" && /Voice Engine/i.test(e.name)),
    "подсистема извлечена");
  truthy(ents.some((e) => e.kind === "experiment" && /Haru/i.test(e.name)),
    "эксперимент извлечён");
  const relText = "Voice Engine — подсистема OpenCode Mobile. Haru-4B зависит от RTX 3080.";
  const typed = idx.extractTypedRelations(relText);
  truthy(typed.edges.some((e) => e.relation === "part_of"), "part_of извлечён");
  truthy(typed.edges.some((e) => e.relation === "depends_on"), "depends_on извлечён");
  put("m-graph", relText, "note", "core", "voice");
  core.autoLinkMemory(D, { id: "m-graph", content: relText, tags: "" });
  const typedEdges = D.prepare(
    "SELECT source,target,relation FROM graph WHERE relation IN ('part_of','depends_on')",
  ).all();
  truthy(typedEdges.some((e) => e.relation === "part_of"), "part_of записан в граф");
  truthy(typedEdges.some((e) => e.relation === "depends_on"), "depends_on записан в граф");
  const st = core.memoryState(D, { entity: "OpenCode Mobile", limit: 10 });
  truthy(st.relations.some((r) => r.relation === "part_of"
    && /Voice Engine/i.test(r.source_name) && /OpenCode Mobile/i.test(r.target_name)),
    "memory_state показывает типизированную связь");
  truthy(st.relations.some((r) => String(r.source_uri).startsWith("mem://entity/")
    && String(r.target_uri).startsWith("mem://entity/")),
    "у связи есть адреса mem://entity");
  truthy(st.decisions.every((r) => r.layer), "у записей состояния есть слой");

  // 16c. Консолидация: предложение в архив, accept с аудитом, rollback назад.
  put("m-old-note", "Случайная заметка про погоду.", "conversation", "working",
    "garden", at - 400 * 86400000);
  const pass = core.runProposalPass(D, { at, consolidateAfterDays: 90 });
  truthy(pass.consolidations >= 1, "консолидация предложена: " + pass.consolidations);
  const p = D.prepare(
    "SELECT * FROM memory_proposal WHERE kind='consolidate' AND source='m-old-note'",
  ).get();
  truthy(!!p, "предложение консолидации найдено");
  const acc = core.acceptProposal(D, p.id, "operator");
  eq(acc.tier, "archived", "accept переводит в архив");
  eq(D.prepare("SELECT tier FROM memories WHERE id='m-old-note'").get().tier, "archived",
    "tier записан");
  truthy(!!acc.audit_id, "accept оставил аудит");
  const rb = core.rollbackProposal(D, p.id);
  eq(rb.kind, "consolidation", "откат понимает консолидацию");
  eq(D.prepare("SELECT tier FROM memories WHERE id='m-old-note'").get().tier, "working",
    "tier восстановлен откатом");

  // 16d. Сценарный gold: живая база не меняется, состояние собирается.
  const sc = core.runScenarioBench(D, { at });
  truthy(sc.total === 3, "три сценария");
  const failedScenarios = sc.cases.filter((c) => !c.ok).map((c) => c.id + ":" + c.failed.join(","));
  truthy(sc.ok, "сценарный gold зелёный: " + failedScenarios.join(" | "));
  eq(D.prepare("SELECT count(*) n FROM memories WHERE id LIKE 'sc-%'").get().n, 0,
    "сценарии не оставили строк в базе");

  // 16e. Восстановление контекста: accuracy по засеянному состоянию.
  const stb = core.runStateBench(D, { at });
  truthy(stb.total >= 15, "state-бенч собрал проверки: " + stb.total);
  const failedState = stb.cases.filter((c) => !c.ok)
    .map((c) => c.id + ":" + c.failed.join(","));
  eq(stb.accuracy, 1, "state accuracy 1.0: " + failedState.join(" | "));
  eq(D.prepare("SELECT count(*) n FROM memories WHERE id LIKE 'st-%'").get().n, 0,
    "state-кейсы не оставили строк в базе");
  D.close();
}

// ---------------------------------------------------------------- 17. Политика
section("17. Авто-политика: utility, архив, гард, гейт, отчёт");
{
  const mk = () => {
    const D = new Database(":memory:");
    core.ensureCoreSchema(D);
    D.exec(`CREATE TABLE IF NOT EXISTS memories(
      id TEXT PRIMARY KEY, content TEXT, type TEXT, tags TEXT, project TEXT,
      created INTEGER, provenance TEXT, modality TEXT, doubt TEXT,
      topic_key TEXT DEFAULT '', slot_value TEXT DEFAULT '', tier TEXT DEFAULT 'working',
      layer TEXT DEFAULT '', superseded_by TEXT DEFAULT '', superseded_at INTEGER DEFAULT 0)`);
    return D;
  };
  const put = (D, row) => D.prepare(`INSERT OR REPLACE INTO memories
    (id,content,type,tags,project,created,provenance,modality,doubt,
     topic_key,slot_value,tier,layer,superseded_by,superseded_at)
    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`).run(
    row.id, row.content || row.id, row.type || "conversation", row.tags || "",
    row.project || "", row.created, row.provenance || "own-test", "observed", "",
    row.topic_key || "", row.slot_value || "", row.tier || "working",
    row.layer || "", "", 0);
  const at = 1800000000000;

  // 17a. Формула: доверие, слой, реальный usage, связность.
  const D0 = mk();
  put(D0, { id: "u-fresh", content: "Решено: свежий факт.", type: "decision", created: at });
  put(D0, { id: "u-old", content: "Старая болтовня.", type: "conversation", created: at - 400 * 86400000 });
  put(D0, { id: "u-ext", content: "Внешний совет.", type: "note", provenance: "web", created: at });
  put(D0, { id: "u-used", content: "Реально помогло.", type: "conversation",
    created: at - 20 * 86400000 });
  D0.prepare(`INSERT INTO memory_utility(chunk_id,q,uses,successes,failures,last_used)
    VALUES('u-used',0.9,4,4,0,?)`).run(at);
  const uFresh = core.memoryUtility(D0, D0.prepare("SELECT * FROM memories WHERE id='u-fresh'").get(), { now: at });
  const uOld = core.memoryUtility(D0, D0.prepare("SELECT * FROM memories WHERE id='u-old'").get(), { now: at });
  const uExt = core.memoryUtility(D0, D0.prepare("SELECT * FROM memories WHERE id='u-ext'").get(), { now: at });
  const uUsed = core.memoryUtility(D0, D0.prepare("SELECT * FROM memories WHERE id='u-used'").get(), { now: at });
  eq(uFresh.tier, "working", "utility: tier виден");
  eq(uFresh.layer, "semantic", "utility: half-life по слою (semantic)");
  truthy(uFresh.utility >= 0.9, "свежий свой факт почти 1.0: " + uFresh.utility);
  truthy(uOld.utility < 0.01, "старое событие затухает: " + uOld.utility);
  truthy(uOld.utility < uFresh.utility, "старое ниже свежего");
  eq(uExt.parts.trust, 0.85, "внешний trust 0.85");
  truthy(uUsed.parts.usage >= 0.9, "usage из реальных исходов: " + uUsed.parts.usage);
  truthy(uUsed.utility > (uFresh.utility * 0.5), "usage поднимает полезность");
  D0.close();

  // 17b. Проход: архив старого, подъём полезного, отчёт в memory_state.
  const D1 = mk();
  put(D1, { id: "p-old", content: "Случайная заметка про погоду.", created: at - 400 * 86400000 });
  put(D1, { id: "p-core", content: "Решено: архитектура важна.", type: "decision",
    tier: "core", created: at - 500 * 86400000 });
  put(D1, { id: "p-proc", content: "Урок: как запускать тесты.", type: "lesson",
    created: at - 500 * 86400000 });
  put(D1, { id: "p-slot", content: "Решено: голосовой движок Haru.", type: "decision",
    topic_key: "voice/engine", created: at - 400 * 86400000 });
  put(D1, { id: "p-used", content: "Помогло разобраться с памятью.",
    created: at - 20 * 86400000 });
  D1.prepare(`INSERT INTO memory_utility(chunk_id,q,uses,successes,failures,last_used)
    VALUES('p-used',0.9,4,4,0,?)`).run(at);
  const run1 = core.runAutoPolicy(D1, { at });
  eq(run1.status, "applied", "проход применён: " + run1.reason);
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-old'").get().tier, "archived",
    "старое ушло в архив");
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-core'").get().tier, "core",
    "core не архивируется");
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-proc'").get().tier, "working",
    "procedural не архивируется");
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-slot'").get().tier, "working",
    "запись со слотом не трогается");
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-used'").get().tier, "core",
    "высокий usage поднимает в core");
  truthy(/само: 1 в архив/.test(run1.report), "строка отчёта: " + run1.report);
  truthy(/gate: pass/.test(run1.report), "гейт pass в отчёте");
  eq(core.lastAutoReport(D1).ok, true, "applied отдаёт ok=true");
  const st1 = core.memoryState(D1, { entity: "погода", at, limit: 10 });
  truthy(st1.text.includes("само:"), "memory_state показывает строку политики");
  truthy(!!st1.policy && st1.policy.status === "applied", "memory_state отдаёт policy");
  const archAudit = D1.prepare("SELECT id FROM memory_audit WHERE op='auto-archive'").get();
  truthy(!!archAudit, "архив оставил аудит");
  const rb1 = core.rollback(D1, archAudit.id);
  eq(rb1.kind, "consolidation", "откат архива понимает снимок");
  eq(D1.prepare("SELECT tier FROM memories WHERE id='p-old'").get().tier, "working",
    "откат вернул tier");
  truthy(core.verifyAuditChain(D1).ok, "аудит-цепочка цела после отката");

  // 17c. Масс-гард: больше 20% живых (и больше пола 1) — проход не начинается.
  const D2 = mk();
  for (let i = 0; i < 6; i++) {
    put(D2, { id: "g" + i, content: "Старая заметка " + i, created: at - 400 * 86400000 });
  }
  const run2 = core.runAutoPolicy(D2, { at });
  eq(run2.status, "guard", "масс-гард сработал");
  eq(run2.guard, 1, "guard=1");
  eq(D2.prepare("SELECT count(*) n FROM memories WHERE tier='archived'").get().n, 0,
    "гард не изменил ни одной записи");
  truthy(/лимита/.test(run2.report), "в отчёте причина гарда");
  const run2b = core.runAutoPolicy(D2, { at, dryRun: true });
  eq(run2b.status, "guard", "гард важнее dry-run");
  eq(core.lastAutoReport(D2).ok, false, "guard — не успех: ok=false");

  // 17c2. noop — это успех: здоровый пустой проход не должен выглядеть сбоем.
  const Dnoop = mk();
  put(Dnoop, { id: "fresh", content: "Свежая заметка.", created: at - 86400000 });
  const runNoop = core.runAutoPolicy(Dnoop, { at });
  eq(runNoop.status, "noop", "нечего менять — noop");
  eq(core.lastAutoReport(Dnoop).ok, true, "noop отдаёт ok=true");
  const stNoop = core.memoryState(Dnoop, { entity: "заметка", at, limit: 5 });
  eq(stNoop.policy && stNoop.policy.ok, true, "memory_state: policy.ok=true на noop");

  // 17d. Гейт: битая аудит-цепочка — откат всего прохода, запись остаётся.
  const D3 = mk();
  put(D3, { id: "f-old", content: "Ещё одна старая заметка.", created: at - 400 * 86400000 });
  D3.prepare(`INSERT INTO memory_audit(id,op,target_id,sha_before,sha_after,reason,at,approved_by,chain_hash,seq)
    VALUES('bad-audit','x','t','','','',?,'x','deadbeef',999)`).run(at);
  const run3 = core.runAutoPolicy(D3, { at });
  eq(run3.status, "rolled_back", "гейт откатил проход: " + run3.reason);
  truthy(/audit chain broken/.test(run3.reason), "причина — цепочка аудита");
  eq(D3.prepare("SELECT tier FROM memories WHERE id='f-old'").get().tier, "working",
    "после отката tier прежний");
  const last3 = core.lastAutoReport(D3);
  eq(last3.status, "rolled_back", "lastAutoReport видит откат");
  truthy(/gate: FAIL/.test(last3.report), "в отчёте FAIL: " + last3.report);

  // 17e. Факты: дубль вытесняется, неразличимое противоречие — abstain.
  const D4 = mk();
  put(D4, { id: "live-keep", content: "Живая заметка.", created: at });
  const fact = (id, topic, sha, prov, conf, vf) => D4.prepare(`INSERT OR REPLACE INTO memory_fact
    (id,topic_key,content,sha,provenance,valid_from,invalid_at,confidence,reason,created,approved_by,audit_id,superseded_by)
    VALUES(?,?,?,?,?,?,NULL,?,?,?,'test','','')`).run(
    id, topic, "content " + id, sha, prov, vf, conf, "", vf);
  fact("d-old", "topic/a", "same-sha", "own-test", 0.6, at - 5000);
  fact("d-new", "topic/b", "same-sha", "own-test", 0.6, at - 1000);
  fact("c-a", "topic/c", "sha-a", "own-test", 0.5, at - 2000);
  fact("c-b", "topic/c2", "sha-b", "own-test", 0.5, at - 1000);
  D4.prepare(`INSERT OR REPLACE INTO graph(source,target,relation,evidence,created)
    VALUES('c-a','c-b','contradicts','tie',?)`).run(at);
  const run4 = core.runAutoPolicy(D4, { at });
  const dOld = D4.prepare("SELECT invalid_at, superseded_by FROM memory_fact WHERE id='d-old'").get();
  truthy(!!dOld.invalid_at, "дубль по sha вытеснен");
  eq(dOld.superseded_by, "d-new", "канонический — свежий");
  eq(D4.prepare("SELECT invalid_at FROM memory_fact WHERE id='c-a'").get().invalid_at, null,
    "abstain: проигравший не выбран");
  eq(D4.prepare("SELECT invalid_at FROM memory_fact WHERE id='c-b'").get().invalid_at, null,
    "abstain: оба претендента живы");
  truthy(run4.details.some((d) => d.op === "abstain"), "abstain виден в деталях");
  truthy(core.verifyAuditChain(D4).ok, "цепочка цела после вытеснения факта");

  // 17g. Осцилляция: запись, которую двигали дважды за 30 дней, не трогаем.
  const D6 = mk();
  put(D6, { id: "osc", content: "Старая запись, которую уже двигали.", created: at - 400 * 86400000 });
  for (const op of ["auto-promote", "auto-downgrade"]) {
    D6.prepare(`INSERT INTO memory_audit(id,op,target_id,sha_before,sha_after,reason,at,approved_by,chain_hash,seq)
      VALUES(?,?,?,?,?,?,?,?,?,0)`).run("a-" + op, op, "osc", "", "", "test", at - 5 * 86400000, "test", "");
  }
  const run6 = core.runAutoPolicy(D6, { at });
  eq(D6.prepare("SELECT tier FROM memories WHERE id='osc'").get().tier, "working",
    "замороженная запись не архивируется");
  truthy(run6.plan.frozen.includes("osc"), "морозилка видит запись");
  truthy(!run6.plan.archive.some((x) => x.id === "osc"), "кандидата нет в плане архива");

  // 17f. dry-run: план виден, tier не меняется.
  const D5 = mk();
  put(D5, { id: "dry-old", content: "Старое, но пока живо.", created: at - 400 * 86400000 });
  const run5 = core.runAutoPolicy(D5, { at, dryRun: true });
  eq(run5.status, "dry_run", "dry-run не применяет");
  eq(D5.prepare("SELECT tier FROM memories WHERE id='dry-old'").get().tier, "working",
    "dry-run не тронул tier");
  truthy(run5.plan.archive.some((x) => x.id === "dry-old"), "план видит кандидата");
  D1.close(); D2.close(); D3.close(); D4.close(); D5.close(); D6.close();
}

section("18. Commit сессии: staged, дедуп, авто-линковка, approve и откат");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  const args = {
    summary: "Починили ресурсы памяти",
    decisions: ["Показывать в Resources только существующие файлы"],
    facts: ["memory_state принимает pathExists"],
    lessons: ["Путь из текста — не ресурс"],
    next_steps: ["Закрыть пункт roadmap"],
    project: "opencode-mobile", topic_key: "session/resources",
    tags: ["memory_state", "roadmap"],
    links: [{ target: "MOBILE_AGENT/СОСТОЯНИЕ.md", relation: "mentions_file" }],
  };
  const c1 = core.commitSession(D, args, null);
  const c2 = core.commitSession(D, args, null);
  eq(c2.id, c1.id, "повторный commit даёт тот же id");
  eq(D.prepare("SELECT count(*) n FROM memory_staged WHERE id=?").get(c1.id).n, 1,
    "повторный commit не плодит дублей");
  truthy(c1.content_preview.includes("Показывать в Resources только существующие файлы"),
    "markdown собран из секций");
  const staged = D.prepare("SELECT * FROM memory_staged WHERE id=?").get(c1.id);
  eq(staged.project, "opencode-mobile", "project сохранён в staged");
  eq(staged.tags, "memory_state,roadmap", "tags сохранены в staged");

  const ap = core.approve(D, c1.id, "operator", "session");
  const mem = D.prepare("SELECT * FROM memories WHERE id=?").get(c1.id);
  truthy(!!mem, "approve материализует doc-запись в memories");
  eq(mem.project, "opencode-mobile", "project не потерян при approve");
  eq(mem.type, "session", "тип session, а не бесхозная заметка");
  const edges = D.prepare("SELECT target, relation FROM graph WHERE source=?").all(c1.id);
  truthy(edges.some((e) => e.relation === "mentions_file"), "авто-линковка файлов из текста");
  truthy(edges.some((e) => String(e.target).startsWith("ent:")), "понятия связаны с записью");
  truthy(edges.some((e) => e.target === "MOBILE_AGENT/СОСТОЯНИЕ.md"),
    "явный link из commit сессии лёг в граф");

  const rb = core.rollback(D, ap.audit_id);
  eq(rb.kind, "doc", "откат doc-записи помечен kind=doc");
  eq(D.prepare("SELECT count(*) n FROM memories WHERE id=?").get(c1.id).n, 0,
    "откат снял материализованную запись");
  const back = D.prepare("SELECT * FROM memory_staged WHERE id=?").get(c1.id);
  truthy(!!back, "staged вернулся после отката");
  eq(back.project, "opencode-mobile", "staged вернулся с project");
  // Тот же commit после отката — снова одна запись, без накопления копий.
  core.approve(D, c1.id, "operator", "again");
  eq(D.prepare("SELECT count(*) n FROM memories WHERE id=?").get(c1.id).n, 1,
    "повторный approve не дублирует запись");

  // kind=fact без topic_key — явная ошибка, а не молчаливая запись.
  let threw = false;
  try { core.commitSession(D, { summary: "x", kind: "fact" }, null); }
  catch (e) { threw = /topic_key/.test(e.message); }
  truthy(threw, "commit fact без topic_key отвергнут");
  D.close();
}

section("19. Очередь staged: список, отклонение и возврат через откат");
{
  const D = new Database(":memory:");
  core.ensureCoreSchema(D);
  const own = core.ingest(D, {
    content: "Черновик записи про очередь staged.",
    id: "stage-list-own", kind: "doc", project: "opencode-mobile",
    tags: ["staged", "queue"], reason: "draft", provenance: "own-runtime",
  }, null);
  core.ingest(D, {
    content: "Внешний совет, который нельзя применять самому.",
    id: "stage-list-ext", kind: "doc", provenance: "web",
  }, null);

  const list = core.listStaged(D, {});
  eq(list.total, 2, "в очереди две записи");
  const ownItem = list.items.find((x) => x.id === own.id);
  truthy(!!ownItem, "своя запись видна в списке");
  eq(ownItem.project, "opencode-mobile", "project в списке");
  eq(ownItem.tags, "staged,queue", "tags в списке");
  eq(ownItem.auto_applyable, true, "own-runtime помечен auto_applyable");
  truthy(ownItem.preview.includes("очередь staged"), "превью собрано из content");
  const extItem = list.items.find((x) => x.id === "stage-list-ext");
  eq(extItem.auto_applyable, false, "внешний источник не auto_applyable");
  eq(core.listStaged(D, { limit: 1 }).count, 1, "limit ограничивает выдачу");

  // Пустой rejected_by — ошибка, а не анонимное удаление.
  let threw = false;
  try { core.rejectStaged(D, own.id, ""); } catch (e) { threw = /rejected_by/.test(e.message); }
  truthy(threw, "reject без rejected_by отвергнут");
  threw = false;
  try { core.rejectStaged(D, "stage-nope", "operator"); } catch (e) { threw = /not found/.test(e.message); }
  truthy(threw, "reject несуществующей записи отвергнут");

  const rj = core.rejectStaged(D, own.id, "operator", "не нужен");
  eq(rj.rejected, true, "запись отклонена");
  eq(D.prepare("SELECT count(*) n FROM memory_staged WHERE id=?").get(own.id).n, 0,
    "отклонённая запись ушла из очереди");
  eq(core.listStaged(D, {}).total, 1, "в очереди осталась одна");
  const audit = D.prepare("SELECT op, reason FROM memory_audit WHERE id=?").get(rj.audit_id);
  eq(audit.op, "staged-reject", "отклонение попало в аудит");
  eq(audit.reason, "не нужен", "причина сохранена в аудите");

  const rb = core.rollback(D, rj.audit_id, "operator");
  eq(rb.kind, "staged", "откат помечен kind=staged");
  const back = D.prepare("SELECT * FROM memory_staged WHERE id=?").get(own.id);
  truthy(!!back, "откат вернул запись в очередь");
  eq(back.project, "opencode-mobile", "project вернулся");
  eq(back.tags, "staged,queue", "tags вернулись");
  eq(back.kind, "doc", "kind вернулся");
  truthy(core.verifyAuditChain(D).ok, "аудит-цепь цела после reject и отката");
  D.close();
}

// ---------------------------------------------------------------- итог
console.log("\n" + "=".repeat(56));
console.log("ТЕСТЫ ЯДРА ПАМЯТИ: OK=" + ok + " BAD=" + bad);
if (bad) {
  console.log("\nПРОВАЛЫ:\n" + failures.map((f) => "  - " + f).join("\n"));
  process.exit(1);
}
console.log("ВСЕ ТЕСТЫ ПРОШЛИ");
