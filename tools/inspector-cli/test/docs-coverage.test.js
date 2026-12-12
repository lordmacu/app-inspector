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
}
