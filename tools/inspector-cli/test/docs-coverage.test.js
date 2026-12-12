import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { z } from 'zod';
import { toolDefinitions } from '../lib/tools.js';

const mcpDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../website/mcp');
const pages = fs.existsSync(mcpDir) ? fs.readdirSync(mcpDir).filter((f) => f.endsWith('.md')).map((f) => fs.readFileSync(path.join(mcpDir, f), 'utf8')) : [];

/** Texto de la sección `## \`name\`` (hasta el siguiente "## " o el fin), o null. */
function section(name) {
  for (const md of pages) {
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

const HEADER = '| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |';

test('docs: splitRow separa celdas', () => {
  assert.deepEqual(splitRow('| a | `b` | c |'), ['a', '`b`', 'c']);
  assert.deepEqual(splitRow('| a \\| b | c |'), ['a | b', 'c']);
  assert.deepEqual(splitRow('| `x|y` | z |'), ['`x|y`', 'z']);
});

for (const t of toolDefinitions({ readOnly: false })) {
  test(`docs: ${t.name} documentada en website/mcp`, () => {
    const sec = section(t.name);
    assert.ok(sec, `falta la sección de ${t.name}`);
    const s = t.inputSchema;
    const obj = s instanceof z.ZodType ? s : z.object(s || {});
    const params = Object.keys(z.toJSONSchema(obj, { unrepresentable: 'any' }).properties || {});
    const missing = params.filter((p) => !sec.includes(`\`${p}\``));
    assert.equal(missing.length, 0, missing.map((p) => `${t.name}: parámetro \`${p}\` sin documentar`).join('\n'));
  });

  test(`docs: ${t.name} con ejemplo por parámetro`, () => {
    const sec = section(t.name);
    if (!sec) return; // ya lo reporta el test anterior
    const s = t.inputSchema;
    const obj = s instanceof z.ZodType ? s : z.object(s || {});
    const params = Object.keys(z.toJSONSchema(obj, { unrepresentable: 'any' }).properties || {});
    if (!params.length) return;
    const lines = sec.split(/\r?\n/);
    const h = lines.findIndex((l) => l.trim() === HEADER);
    assert.ok(h >= 0, `${t.name}: falta la tabla de parámetros con columna Ejemplo`);
    const rows = [];
    for (let k = h + 2; k < lines.length && lines[k].trim().startsWith('|'); k++) rows.push(splitRow(lines[k].trim()));
    const bad = params.filter((p) => {
      const r = rows.find((c) => c[0] && c[0].includes(`\`${p}\``));
      const ex = r && r[r.length - 1];
      return !r || emptyEx(ex) || !ex.includes(p);
    });
    assert.equal(bad.length, 0, bad.map((p) => `${t.name}: parámetro \`${p}\` sin ejemplo`).join('\n'));
  });
}
