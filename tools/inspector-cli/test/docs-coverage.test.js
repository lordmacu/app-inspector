import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { z } from 'zod';
import { toolDefinitions } from '../lib/tools.js';

const mcpDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../website/mcp');
const readPages = (en) => (fs.existsSync(mcpDir) ? fs.readdirSync(mcpDir).filter((f) => (en ? f.endsWith('.en.md') : f.endsWith('.md') && !f.endsWith('.en.md'))) : []).map((f) => ({ f, md: fs.readFileSync(path.join(mcpDir, f), 'utf8') }));
const LANGS = {
  es: { name: 'es', pages: readPages(false), header: '| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |' },
  en: { name: 'en', pages: readPages(true), header: '| Parameter | Type | Required | Default | Description | Example |' },
};

/** Texto de la sección `## \`name\`` (hasta el siguiente "## " o el fin), o null. */
function section(name, L) {
  for (const { md } of L.pages) {
    const lines = md.split(/\r?\n/);
    const i = lines.findIndex((l) => l.startsWith(`## \`${name}\``));
    if (i < 0) continue;
    let j = i + 1;
    while (j < lines.length && !lines[j].startsWith('## ')) j++;
    return lines.slice(i, j).join('\n');
  }
  return null;
}

/** Celdas de una fila de tabla Markdown: `\|` no separa y un `|` dentro de backticks tampoco. */
export function splitRow(line) {
  const out = [];
  let cur = '';
  let tick = false;
  for (let i = 0; i < line.length; i++) {
    const c = line[i];
    if (c === '\\' && line[i + 1] === '|') { cur += '|'; i++; }
    else if (c === '`') { tick = !tick; cur += c; }
    else if (c === '|' && !tick) { out.push(cur.trim()); cur = ''; }
    else cur += c;
  }
  out.push(cur.trim());
  if (out[0] === '') out.shift();
  if (out[out.length - 1] === '') out.pop();
  return out;
}
const emptyEx = (c) => !c || c === '—' || c === '-';


test('docs: splitRow separa celdas', () => {
  assert.deepEqual(splitRow('| a | `b` | c |'), ['a', '`b`', 'c']);
  assert.deepEqual(splitRow('| a \\| b | c |'), ['a | b', 'c']);
  assert.deepEqual(splitRow('| `x|y` | z |'), ['`x|y`', 'z']);
});

for (const L of Object.values(LANGS)) {
  for (const t of toolDefinitions({ readOnly: false })) {
    const tag = `docs[${L.name}]: ${t.name}`;
    test(`${tag} documentada en website/mcp`, () => {
      const sec = section(t.name, L);
      assert.ok(sec, `[${L.name}] falta la sección "## \`${t.name}\`" en website/mcp/*${L.name === 'en' ? '.en' : ''}.md`);
      const s = t.inputSchema;
      const obj = s instanceof z.ZodType ? s : z.object(s || {});
      const params = Object.keys(z.toJSONSchema(obj, { unrepresentable: 'any' }).properties || {});
      const missing = params.filter((p) => !sec.includes(`\`${p}\``));
      assert.equal(missing.length, 0, missing.map((p) => `[${L.name}] ${t.name}: parámetro \`${p}\` sin documentar`).join('\n'));
    });

    test(`${tag} con ejemplo por parámetro`, () => {
      const sec = section(t.name, L);
      if (!sec) return; // ya lo reporta el test anterior
      const s = t.inputSchema;
      const obj = s instanceof z.ZodType ? s : z.object(s || {});
      const params = Object.keys(z.toJSONSchema(obj, { unrepresentable: 'any' }).properties || {});
      if (!params.length) return;
      const lines = sec.split(/\r?\n/);
      const h = lines.findIndex((l) => l.trim() === L.header);
      assert.ok(h >= 0, `[${L.name}] ${t.name}: falta la tabla de parámetros "${L.header}"`);
      const rows = [];
      for (let k = h + 2; k < lines.length && lines[k].trim().startsWith('|'); k++) rows.push(splitRow(lines[k].trim()));
      const bad = params.filter((p) => {
        const r = rows.find((c) => c[0] && c[0].includes(`\`${p}\``));
        const ex = r && r[r.length - 1];
        return !r || emptyEx(ex) || !ex.includes(p);
      });
      assert.equal(bad.length, 0, bad.map((p) => `[${L.name}] ${t.name}: parámetro \`${p}\` sin ejemplo`).join('\n'));
    });
  }
}

// Paridad: mismos encabezados "## `…`" (parte en backticks) en cada página ES y su .en.md.
const headings = (md) => md.split(/\r?\n/).map((l) => /^## `([^`]*)`/.exec(l)).filter(Boolean).map((m) => m[1]);
for (const { f, md } of LANGS.es.pages) {
  const enF = f.replace(/\.md$/, '.en.md');
  if (!fs.existsSync(path.join(mcpDir, enF))) continue;
  test(`docs: paridad de encabezados ES/EN en website/mcp/${f}`, () => {
    const en = fs.readFileSync(path.join(mcpDir, enF), 'utf8');
    assert.deepEqual(headings(en), headings(md), `website/mcp/${enF}: encabezados distintos a ${f}`);
  });
}
