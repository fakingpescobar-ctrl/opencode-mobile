#!/usr/bin/env bun
// Интеграционный gate между ядром и живым APK-кодом.
// Проверяет ровно то, что будет запушено: staged-ассеты совпадают с
// протестированными модулями, memory.js регистрирует и диспатчит новые/tools,
// Kotlin копирует все модули и передаёт MCP_DOCS_DIR. Плюс один реальный pack
// на staged-модулях — чтобы импорты не были «бумажными».
//
// Тест не трогает живой MCP и не пишет в рабочую БД.

import { Database } from "bun:sqlite";
import { existsSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, "..");
const TMP = join(ROOT, "tmp");
const CORE = join(HERE, "memory-core") + "/";
const STAGE = join(TMP, "apk-integrate", "mcp") + "/";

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

const CORE_FILES = [
  "memory-core.js", "memory-adaptive.js", "memory-adaptive-store.js",
  "memory-lemma.js", "memory-index.mjs", "memory-llm.js", "memory-map.js",
  "memory-outline.js", "russian-stemmer.js",
];

// ---------------------------------------------------------------- 1. Ассеты
section("1. Staged-ассеты совпадают с протестированным ядром");
for (const f of CORE_FILES) {
  const src = readFileSync(CORE + f);
  const staged = readFileSync(STAGE + f);
  eq(staged.length, src.length, f + ": размер ассета");
  eq(Buffer.compare(src, staged), 0, f + ": байт в байт");
}
{
  const src = readFileSync(join(ROOT, "memory", "gold.jsonl"));
  const staged = readFileSync(STAGE + "memory-gold.jsonl");
  eq(Buffer.compare(src, staged), 0, "memory-gold.jsonl: байт в байт");
  const srcTemporal = readFileSync(join(ROOT, "memory", "gold-temporal.jsonl"));
  const stagedTemporal = readFileSync(STAGE + "gold-temporal.jsonl");
  eq(Buffer.compare(srcTemporal, stagedTemporal), 0,
    "gold-temporal.jsonl: байт в байт");
  const js = readFileSync(join(TMP, "memory.js"));
  const stagedJs = readFileSync(STAGE + "memory.js");
  eq(Buffer.compare(js, stagedJs), 0, "memory.js: staged копия байт в байт");
}
{
  // Дрейф копий — не гипотеза: 06.12 тестовые копии отставали от shipped-
  // ассетов, и оба зелёных прогона проверяли не тот код. Этот блок закрывает
  // разрыв: всё, что уходит в APK, обязано совпадать с тем, что гоняют тесты.
  section("1b. Shipped-ассеты совпадают с тестовыми копиями");
  const APP = join(ROOT, "..", "app", "src", "main", "assets", "mcp") + "/";
  for (const f of CORE_FILES) {
    const app = readFileSync(APP + f);
    eq(Buffer.compare(app, readFileSync(CORE + f)), 0,
      f + ": app == протестированное ядро");
    eq(Buffer.compare(app, readFileSync(STAGE + f)), 0,
      f + ": app == staging");
  }
  const appJs = readFileSync(APP + "memory.js");
  eq(Buffer.compare(appJs, readFileSync(join(TMP, "memory.js"))), 0,
    "memory.js: app == tmp");
  eq(Buffer.compare(appJs, readFileSync(join(STAGE, "memory.js"))), 0,
    "memory.js: app == staging");
  eq(Buffer.compare(readFileSync(APP + "memory-gold.jsonl"),
    readFileSync(join(ROOT, "memory", "gold.jsonl"))), 0,
  "memory-gold.jsonl: app == эталон");
  eq(Buffer.compare(readFileSync(APP + "gold-temporal.jsonl"),
    readFileSync(join(ROOT, "memory", "gold-temporal.jsonl"))), 0,
  "gold-temporal.jsonl: app == эталон");
}
{
  // Сид приложения: единственный AGENTS.md без отдельного ПРАВИЛА.md и с
  // авто-политикой. Иначе новый пользователь получает устаревшую инструкцию.
  const appDir = join(ROOT, "..", "app", "src", "main", "assets", "agent");
  const seed = readFileSync(join(appDir, "AGENTS.md"), "utf8");
  truthy(seed.includes("memory_auto_policy"), "сид знает memory_auto_policy");
  truthy(seed.includes("memory_state"), "сид знает memory_state");
  truthy(seed.includes("part_of"), "сид знает типизированные связи");
  truthy(seed.includes("memory_index_relock"), "сид знает замок индекса");
  truthy(seed.includes("Отдельного файла правил нет"), "сид — единственный источник правил");
  eq(existsSync(join(appDir, "rules.md")), false, "ПРАВИЛА.md больше не кладётся");
  const kt = readFileSync(join(ROOT, "..", "app", "src", "main", "java",
    "org", "opencode", "mobile", "server", "WorkspaceSeed.kt"), "utf8");
  eq(kt.includes("agent/rules.md"), false, "WorkspaceSeed не создаёт ПРАВИЛА.md");
  truthy(kt.includes("ensureAgentFile"), "старый сид обновляется мягко");
}

// ---------------------------------------------------------------- 2. memory.js
section("2. Живой memory.js: импорты, инструменты, диспатч");
{
  const js = readFileSync(join(TMP, "memory.js"), "utf8");
  for (const f of ["memory-core.js", "memory-index.mjs", "memory-adaptive.js",
    "memory-adaptive-store.js", "memory-llm.js"]) {
    truthy(js.includes('from "./' + f + '"'), "импорт " + f);
  }
  // lemma/stemmer приходят транзитивно через core/index/adaptive — это дешевле
  // и не создаёт второй экземпляр модуля с другим состоянием.
  truthy(js.includes("memory-lemma.js") === false && js.includes("russian-stemmer.js") === false,
    "транзитивные модули не импортируются дважды");
  truthy(js.includes("CORE_SCHEMA"), "схема ядра инициализируется");
  truthy(js.includes("MCP_DOCS_DIR"), "каталог памяти приходит через env");
  truthy(js.includes("bootLlm();"), "LLM греется при старте MCP, а не по запросу");
  truthy(js.includes("memoryPack(DB, q"), "fallback внутри memory_llm_search = pack ядра");
  truthy(js.includes("Math.min(12, Number(a.limit) || 5)"), "коридор кандидатов 5–12, по умолчанию 5");
  truthy(js.includes('conf.level === "high" || conf.level === "medium"'),
    "LLM не вызывается при уверенном ответе ядра");
  truthy(js.includes('a.force === true'), "force=true вызывает LLM принудительно");

  const tools = [
    "memory_pack", "memory_recall_doc", "memory_adaptive", "memory_feedback",
    "memory_thread", "memory_graph", "memory_bench", "memory_index_stats",
    "memory_ingest", "memory_approve", "memory_rollback",
    "memory_proposal_accept", "memory_proposal_reject", "memory_proposal_rollback",
    "memory_proposal_list",
    "memory_outcome", "memory_dream", "memory_audit_verify", "memory_gate",
    "memory_llm_status", "memory_llm_search",
    "memory_map", "memory_suggest", "memory_signal", "memory_tier", "memory_state",
    "memory_auto_policy",
  ];
  for (const t of tools) {
    truthy(js.includes('name: "' + t + '"'), t + ": зарегистрирован");
    truthy(js.includes('case "' + t + '"'), t + ": есть dispatch");
  }
  // Проводка саморастущего корпуса: memory_signal только расширяется, старый
  // dispatch и имя тула не меняются.
  truthy(js.includes("recordSignalCandidate(DATA_DIR"),
    "memory_signal пишет кандидата в data-plane");
  truthy(js.includes('goldSha(coreGold({}))'),
    "сигнал несёт gold_sha снимка");
  truthy(js.includes('a.success === true ? "control" : "miss"'),
    "успех = control, провал = miss");
  truthy(js.includes("noteBoot(\"recordSignalCandidate:"),
    "сбой буфера не роняет MCP");
  // Волна 1: fail-closed контейнер, подпись оператора, receipt цитат.
  truthy(js.includes("bootContainer(DB, DOCS_DIR)"), "ensureCoreIndex поднимает контейнер по манифесту");
  truthy(js.includes('noteBoot("index bootstrapped'), "bootstrap стартового комплекта виден в boot.log");
  truthy(js.includes('noteBoot("index relocked'), "auto-relock одобренных файлов виден в boot.log");
  truthy(js.includes('case "memory_index_relock"'), "relock — явный инструмент, а не тихая правка");
  const idxJs = readFileSync(CORE + "memory-index.mjs", "utf8");
  truthy(idxJs.includes('status: "no-manifest"'), "без документов индекс не строится молча");
  truthy(idxJs.includes("BOOTSTRAP_SOURCES"), "bootstrap ограничен allowlist, а не обходом дерева");
  truthy(js.includes("MCP_OPERATOR_ID"), "подпись оператора — отдельный env, недоступный модели");
  truthy(js.includes("requireOperator("), "approve/rollback требуют подпись оператора");
  truthy(js.includes("externalApproval === true"), "внешний provenance требует явного одобрения");
  truthy(js.includes("{ pack_id: a.pack_id }"), "memory_outcome передаёт pack_id в receipt-проверку");
  const coreJs = readFileSync(CORE + "memory-core.js", "utf8");
  truthy(coreJs.includes("memory_pack_receipt"), "receipt-таблица в схеме ядра");
  truthy(coreJs.includes("externalApproval !== true"), "гейт provenance в ядре");
  const adviceTrustGuard = "/moltbook|advice/i.test(String(source";
  truthy(coreJs.includes(adviceTrustGuard), "внешние советы понижены ДО ветки .md");
  truthy(js.includes("approved_by required"), "approve требует подпись");
  truthy(js.includes("ingest(DB, args"), "ingest передаёт DB первым аргументом");
  truthy(js.includes("approve(DB,") && js.includes("rollback(DB,"), "approve/rollback передают DB");
  truthy(js.includes("не притворяемся"), "нет docs-dir — честный отказ");
  eq(/[\u4e00-\u9fff\uac00-\ud7af]/.test(js), false, "memory.js: без CJK-мусора");
  eq(/\bchild_process\b|\beval\s*\(|\bnew Function\s*\(/.test(js), false, "ядро без eval/child_process");
}

// ---------------------------------------------------------------- 3. Kotlin
section("3. Kotlin: копирование ассетов и env");
{
  checkKotlin("OpencodeRuntime.kt");
  function checkKotlin(file) {
    const kt = readFileSync(join(TMP, file), "utf8");
    for (const f of [...CORE_FILES, "memory-gold.jsonl", "gold-temporal.jsonl"]) {
      truthy(kt.includes('"mcp/' + f + '" to "' + f + '"'), f + ": в CORE_ASSETS");
    }
    truthy(kt.includes('"MCP_DOCS_DIR" to moltbookReportDir(context)'), "MCP_DOCS_DIR в env памяти");
    truthy(kt.includes("CORE_ASSETS.all"), "отсутствие модуля = отказ MCP, а не тишина");
    // Реестр счётчиков не трогаем: он спрашивает live tools/list, а не хардкодит числа.
    truthy(kt.includes("MemoryMcp.MEMORY_PATH") || kt.includes("MCP_TCP_PORT"), "маршрут памяти не сломан");
    eq(/[\u4e00-\u9fff\uac00-\ud7af]/.test(kt), false, file + ": без CJK-мусора");
  }
}

// ---------------------------------------------------------------- 4. Реальный pack
section("4. Pack на staged-модулях (изолированная БД)");
{
  const idx = await import(pathToFileURL(STAGE + "memory-index.mjs").href);
  const core = await import(pathToFileURL(STAGE + "memory-core.js").href);
  const adaptive = await import(pathToFileURL(STAGE + "memory-adaptive.js").href);
  const DB = new Database(":memory:");
  const stat = idx.indexDocs(DB, ROOT);
  truthy(stat.chunks > 300, "проиндексировано >300 чанков: " + stat.chunks);
  const wantSources = idx.collectSources(ROOT).length;
  truthy(stat.sources >= wantSources, "источников >= " + wantSources + ": " + stat.sources);

  const hits = core.recallDocs(DB, "как агент пользоваться памятью", { limit: 6 });
  truthy(hits.length > 0, "поиск вернул чанки");
  truthy(hits.every((h) => h.why && typeof h.why === "object"), "каждый чанк несёт why");

  const pack = core.memoryPack(DB, "как агент пользоваться памятью", { budgetTokens: 1536 });
  truthy(pack.chunks > 0, "пак не пустой");
  truthy(pack.usedTokensEstimate <= 1536, "бюджет соблюдён");
  truthy(pack.packed.includes("why:"), "в пак есть why");
  truthy(pack.sources.every((s) => pack.packed.includes(s)), "sources только из упакованных чанков");
  // Считаем только наши заголовки пакета (`### source :: heading ... [score N]`):
  // текст самих чанков тоже может содержать строки, начинающиеся с `### `.
  truthy((pack.packed.match(/^### .+ \[score [\d.]+\]$/gm) || []).length === pack.chunks, "число чанков совпадает с паком");

  const conf = adaptive.confidenceOf(hits);
  truthy(["none", "low", "medium", "high"].includes(conf.level), "confidence level корректен");
  const plan = adaptive.planFor(conf);
  truthy(plan.budgetTokens > 0 && plan.limit > 0, "план адаптива не пустой");
  const ap = adaptive.adaptivePack(DB, "как агент пользоваться памятью", core.recallDocs, core.memoryPack);
  truthy(ap.adaptive && ap.adaptive.confidence, "adaptivePack вернул Confidence");
  DB.close();
}

// ---------------------------------------------------------------- 5. LLM-сопроцессор
section("5. LLM-сопроцессор: коридор, структурированный ответ, фоллбэк");
{
  const llm = await import(pathToFileURL(STAGE + "memory-llm.js").href);
  const many = Array.from({ length: 15 }, (_, i) => ({
    id: "chunk-" + i, source: "s" + i, heading: "h" + i,
    text: "текст " + i, score: 1 - i / 20, why: { text: 0.5, anchor: 0.2 },
  }));
  const prompt = llm.buildPrompt("где отчёт", many, "chatml");
  truthy(prompt.includes("ID:") && prompt.includes("ПОИСК:") && prompt.includes("EVIDENCE:"),
    "промпт требует структурированный ответ");
  truthy(prompt.includes("[L]"), "коридор до буквы L включительно");
  eq(prompt.includes("[M]"), false, "13-й кандидат в промпт не попал");
  truthy(prompt.includes("(0.2)") && !prompt.includes("0.0"),
    "в промпт входит только ненулевая цифра why ядра");
  truthy(prompt.includes("/no_think") === false, "chatml без /no_think");
  truthy(llm.buildPrompt("q", many, "qwen3").includes("/no_think"), "qwen гасит пустой think");

  const parsed = llm.parseStructured(
    "<think>\n\n</think>\nID: A, C\nПОИСК: отчёт; moltbook, плагин\n" +
    "EVIDENCE: отчёт пишется в каталог плагина.", 12);
  eq(parsed.letters, [0, 2], "Structured ID разобран");
  truthy(parsed.reformulations.length >= 2, "синонимы для второго прохода ядра");
  truthy(parsed.evidence.includes("каталог"), "evidence строго по кандидатам");
  eq(llm.parseLetters("ID: B", 12), [1], "parseLetters обратно совместим");
  eq(llm.parseStructured("ID: Z", 12).letters, [], "невалидная буква отсеяна");
  eq(llm.parseStructured("ничего", 12).letters, [], "пустой ответ не выглядит выбором");

  const fb = llm.fallbackResult("q", many, "тест");
  eq(fb.fallback, true, "фоллбэк помечен");
  eq(fb.selectedIds, ["chunk-0", "chunk-1", "chunk-2"], "фоллбэк = детерминированный топ");
  eq(fb.reformulations, [], "у фоллбэка нет выдуманных синонимов");
  const src = readFileSync(STAGE + "memory-llm.js", "utf8");
  eq(/\bchild_process\b|\beval\s*\(|\bnew Function\s*\(/.test(src), false, "LLM-модуль без eval/child_process");
  truthy(src.includes('from "bun:ffi"') && src.includes('from "node:crypto"'),
    "только встроенные модули Bun/Node");
}

console.log("\n" + "=".repeat(56));
console.log("ИНТЕГРАЦИОННЫЕ ТЕСТЫ: OK=" + ok + " BAD=" + bad);
if (bad) {
  console.log("\nПРОВАЛЫ:\n" + failures.map((f) => "  - " + f).join("\n"));
  process.exit(1);
}
console.log("ВСЕ ИНТЕГРАЦИОННЫЕ ТЕСТЫ ПРОШЛИ");
