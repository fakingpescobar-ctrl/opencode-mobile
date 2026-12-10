import fs from "node:fs";
const isLetter = (c) => /\p{L}/u.test(c);
const isAlnum = (c) => /\p{L}|\p{N}/u.test(c);
const cur = (t) => {
  const letters = [...t].filter(isLetter).length;
  const visible = [...t].filter((c) => !/\s/.test(c)).length;
  const content = [...t].filter(isAlnum).length;
  return t.length >= 2 && !t.includes("```") && !t.includes("|") && letters >= 4 && visible > 0 && content / visible >= 0.5;
};
const next = (t) => {
  const letters = [...t].filter(isLetter).length;
  const digits = [...t].filter((c) => /\p{N}/u.test(c)).length;
  const visible = [...t].filter((c) => !/\s/.test(c)).length;
  const content = [...t].filter(isAlnum).length;
  // Состояние на 10.12: порог 3 буквы, числа рядом с 3 буквами и короткий
  // двухбуквенный ответ («Да.») — см. SpeechFilter.MIN_LETTERS / shortCyrillic.
  const short = /^[А-Яа-яЁё]{2,3}[.!?]*$/.test(t.trim());
  const words = letters >= 3 || (digits > 0 && letters >= 3) || short;
  return t.length >= 2 && !t.includes("```") && !t.includes("|") && words && visible > 0 && content / visible >= 0.5;
};
for (const path of process.argv.slice(2)) {
  const lines = fs.readFileSync(path, "utf8").split("\n").map((l) => l.trim()).filter((l) => l.length >= 2);
  const flipped = [];
  for (const l of lines) if (!cur(l) && next(l)) flipped.push(l.slice(0, 100));
  console.log(`${path}: lines=${lines.length} newly_speechable=${flipped.length}`);
  console.log(flipped.slice(0, 12).map((l) => "  + " + l).join("\n"));
}
