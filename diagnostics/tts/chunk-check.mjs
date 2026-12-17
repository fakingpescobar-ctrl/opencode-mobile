// Порт боевого пути: снапшоты -> SpeechFilter.delta -> SentenceChunker (с fence-скиппером) -> speechableText.
//
// Чего здесь НЕТ: SpeechSanitizer (транслитерация, словарь терминов, вырезание
// путей), RuNumbers и RuAccent. Их порт в JS разошёлся бы с Kotlin и врал бы
// правдоподобнее, чем честная пометка. Поэтому `spoken` ниже — верхняя граница
// «что дойдёт до синтеза», а точный вход движка показывает живой `synth_text`
// из /v1/ui/tts/test (см. diagnostics/stt/README.md).
const HARD = 'HARD', SOFTISH = 'SOFTISH', SOFT = 'SOFT', NONE = 'NONE';
const marks = () => ({ hard: NONE, soft: NONE, softish: NONE });

function endsSentence(text, i) {
  const next = text[i + 1];
  return next === undefined || next === ' ' || next === '\n';
}
function markAt(text, i) {
  const c = text[i];
  if (c === '.' || c === '!' || c === '?') return endsSentence(text, i) ? HARD : NONE;
  if (c === '\n') return SOFTISH;
  if (c === ';' || c === ':') return SOFT;
  return NONE;
}
function record(m, kind, at, limit) {
  if (kind === HARD) { m.hard = at; return true; }
  if (kind === SOFTISH) { m.softish = at; return at <= limit; }
  if (kind === SOFT) { m.soft = at; return at <= limit; }
  return false;
}
function best(m) {
  const softWins = m.soft !== NONE && (m.hard === NONE || m.soft < m.hard);
  const softishWins = !softWins && m.softish !== NONE && (m.hard === NONE || m.softish < m.hard);
  if (softWins) return m.soft;
  if (softishWins) return m.softish;
  if (m.hard !== NONE) return m.hard;
  return 0;
}
function findSentenceBoundary(text, limit) {
  const m = marks();
  let i = 0;
  while (i < text.length) {
    const kind = markAt(text, i);
    if (kind !== NONE && record(m, kind, i + 1, limit)) break;
    i++;
  }
  return best(m);
}

class FenceSkipper {
  constructor() { this.inFence = false; this.ticks = 0; }
  reset() { this.inFence = false; this.ticks = 0; }
  feed(text) {
    let out = '';
    for (const c of text) {
      if (c === '`') { this.ticks++; continue; }
      if (this.ticks > 0) {
        if (this.ticks >= 3) this.inFence = !this.inFence;
        else if (!this.inFence) out += '`'.repeat(this.ticks);
        this.ticks = 0;
      }
      if (!this.inFence) out += c;
    }
    return out;
  }
}

class SentenceChunker {
  constructor(maxChars = 90, firstChunkChars = 60) {
    this.maxChars = maxChars; this.firstChunkChars = firstChunkChars;
    this.buffer = ''; this.firstChunkDone = false; this.fence = new FenceSkipper();
  }
  reset() { this.buffer = ''; this.firstChunkDone = false; this.fence.reset(); }
  push(text) { if (text === '') return []; this.buffer += this.fence.feed(text); return this.drain(false); }
  flush() { return this.drain(true); }
  drain(force) {
    const out = [];
    for (;;) {
      const chunk = this.takeChunk(force);
      if (chunk === null) break;
      if (chunk.trim() !== '') out.push(chunk);
    }
    return out;
  }
  takeChunk(force) {
    if (this.buffer === '') return null;
    const limit = this.firstChunkDone ? this.maxChars : this.firstChunkChars;
    const text = this.buffer;
    const found = findSentenceBoundary(text, limit);
    let boundary = found >= 1 && found <= limit ? found : 0;
    if (boundary === 0 && (text.length > limit || force)) boundary = longCut(text, limit);
    if (boundary === 0) return null;
    const chunk = text.substring(0, boundary);
    this.buffer = text.substring(boundary);
    if (chunk.trim() !== '') this.firstChunkDone = true;
    return chunk;
  }
}
function isPause(text, i) {
  const c = text[i];
  if (c !== ',' && c !== '—' && c !== '–') return false;
  return i + 1 < text.length && /\s/.test(text[i + 1]);
}
function longCut(text, limit) {
  if (text.length <= limit) return text.length;
  let punct = 0, space = 0;
  for (let i = 0; i < limit; i++) {
    if (isPause(text, i)) punct = i + 1;
    else if (/\s/.test(text[i])) space = i + 1;
  }
  if (punct > 0) return punct;
  if (space > 0) return space;
  return limit;
}

// --- SpeechFilter ---
const fenceRe = /```[\s\S]*?```/g;
const whitespace = /\s+/g;
const MIN_CONTENT_RATIO = 0.5;
const MIN_CHUNK_LEN = 2;
const MIN_LETTERS = 3;
const MIN_LETTERS_WITH_DIGITS = 3;
const shortCyrillic = /^[А-Яа-яЁё]{2,3}[.!?]*$/;
const isLetter = (c) => /\p{L}/u.test(c);
function isSpeechable(text) {
  const chars = [...text];
  const letters = chars.filter(isLetter).length;
  const digits = chars.filter((c) => /\p{N}/u.test(c)).length;
  const visible = chars.filter((c) => !/\s/.test(c)).length;
  const content = chars.filter((c) => /[\p{L}\p{N}]/u.test(c)).length;
  const words = letters >= MIN_LETTERS ||
    (digits > 0 && letters >= MIN_LETTERS_WITH_DIGITS) ||
    shortCyrillic.test(text.trim());
  return text.length >= MIN_CHUNK_LEN && !text.includes('```') && !text.includes('|') &&
    words && visible > 0 && content / visible >= MIN_CONTENT_RATIO;
}
function stripMarkup(text) {
  return text.replace(fenceRe, ' ').split('\n').filter((l) => !l.includes('|')).join('\n').replace(/`+/g, '');
}
function speechableText(text) {
  const cleaned = stripMarkup(text).replace(whitespace, ' ').trim();
  return isSpeechable(cleaned) ? cleaned : null;
}
function commonPrefix(a, b) {
  const limit = Math.min(a.length, b.length);
  let i = 0;
  while (i < limit && a[i] === b[i]) i++;
  return i;
}
function delta(text, consumed) {
  if (text.startsWith(consumed)) return { kind: 'tail', text: text.substring(consumed.length) };
  if (text.length >= consumed.length) {
    const from = commonPrefix(text, consumed);
    return { kind: 'rewritten', text: text.substring(from), from };
  }
  return { kind: 'rollback', text };
}

// --- Тест на том же тексте, что ушёл в чат ---
const RAW = `Окей, вот набор для прослушивания — читаю сверху вниз, каждое предложение отдельно.

1. Короткая фраза: озвучка должна звучать целиком.
2. В этой фразе есть \`SentenceChunker\`, \`SpeechFilter\` и \`sha256\` — все три слова должны быть слышны.
3. Числа тоже важны: rtf 0.36, 188 790 211 байт и 44 100 герц.
4. Длинная фраза для проверки стыка кусков: когда текст длиннее двухсот двадцати символов, чанкер режет его на части, и здесь важно, чтобы на стыке не потерялось ни одно слово, ни запятая, ни продолжение мысли, потому что раньше именно на таких длинных предложениях очередь могла оборваться и середина фразы просто исчезала из речи, хотя в чате текст оставался на месте.
5. Фраза с тире — и с уточнением (в скобках), плюс «кавычки» и многоточие…
6. А теперь блок кода: он должен молчать.

\`\`\`kotlin
val backlog = playUntil.get() - playedFrames(t)
\`\`\`

7. А вот эта фраза после блока кода должна прозвучать полностью — если она пропала, значит фильтр съел лишнее.
8. Финальная проверка: mixed language, \`AudioTrackPlayer\`, supertonic-3-tts-int8, sid 7.

Скажи, какие номера пропали или оборвались — по ним сразу пойму, где ещё дыра.`;

const chunker = new SentenceChunker();
let consumed = '';
const allChunks = [];
for (let n = 0; n <= RAW.length + 7; n += 7) {
  const text = RAW.substring(0, Math.min(n, RAW.length));
  const d = delta(text, consumed);
  consumed = text;
  allChunks.push(...chunker.push(d.text));
}
allChunks.push(...chunker.flush());
const spoken = allChunks.map(speechableText).filter((x) => x !== null);

const expected = stripMarkup(RAW).replace(whitespace, ' ').trim();
const norm = (s) => s.toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
const words = (s) => norm(s).split(' ').filter(Boolean);
const expWords = words(expected);
const gotWords = words(spoken.join(' '));

const n = expWords.length, m = gotWords.length;
const dp = Array.from({ length: n + 1 }, () => new Uint16Array(m + 1));
for (let i = 1; i <= n; i++) {
  for (let j = 1; j <= m; j++) {
    dp[i][j] = expWords[i - 1] === gotWords[j - 1] ? dp[i - 1][j - 1] + 1 : Math.max(dp[i - 1][j], dp[i][j - 1]);
  }
}
const lcs = [];
for (let i = n, j = m; i > 0 && j > 0;) {
  if (expWords[i - 1] === gotWords[j - 1]) { lcs.push(expWords[i - 1]); i--; j--; }
  else if (dp[i - 1][j] >= dp[i][j - 1]) i--; else j--;
}
lcs.reverse();
const missing = [];
for (let k = 0, w = 0; w < expWords.length; w++) {
  if (k < lcs.length && lcs[k] === expWords[w]) k++;
  else missing.push(expWords[w]);
}
const extra = [];
for (let k = 0, w = 0; w < gotWords.length; w++) {
  if (k < lcs.length && lcs[k] === gotWords[w]) k++;
  else extra.push(gotWords[w]);
}
console.log(JSON.stringify({
  rawChars: RAW.length, chunks: allChunks.length, spokenChunks: spoken.length,
  expectedWords: expWords.length, gotWords: gotWords.length, missing, extra,
  notSimulated: ['SpeechSanitizer', 'RuNumbers', 'RuAccent'],
}, null, 2));
console.log('--- SPOKEN ---');
console.log(spoken.join('\n'));
