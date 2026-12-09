import fs from "node:fs";
const isLetter = (c) => /\p{L}/u.test(c);
const isAlnum = (c) => /\p{L}|\p{N}/u.test(c);
const oldOk = (t) => {
  const letters = [...t].filter(isLetter).length;
  return t.length >= 2 && !t.includes("```") && !t.includes("|") && letters >= 4 && letters / t.length >= 0.5;
};
const newOk = (t) => {
  const letters = [...t].filter(isLetter).length;
  const visible = [...t].filter((c) => !/\s/.test(c)).length;
  const content = [...t].filter(isAlnum).length;
  return t.length >= 2 && !t.includes("```") && !t.includes("|") && letters >= 4 && visible > 0 && content / visible >= 0.5;
};

for (const path of process.argv.slice(2)) {
  const lines = fs.readFileSync(path, "utf8").split("\n").map((l) => l.trim()).filter((l) => l.length >= 8);
  let oldN = 0, newN = 0, both = 0;
  const flipped = [];
  for (const l of lines) {
    const a = oldOk(l), b = newOk(l);
    if (a) oldN++;
    if (b) newN++;
    if (a && b) both++;
    if (!a && b) flipped.push(l.slice(0, 110));
  }
  console.log(`${path}: lines=${lines.length} old=${oldN} new=${newN} both=${both} newly=${flipped.length}`);
  console.log(flipped.slice(0, 6).map((l) => "  + " + l).join("\n"));
}
