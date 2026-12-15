#!/usr/bin/env node
// Genera website/llms.txt (índice para agentes) y website/llms-full.txt (TODA la doc concatenada)
// desde los .md en español de website/. Lo corre el workflow docs.yml antes de `mkdocs build`, y
// también se puede correr a mano: `node tools/gen-llms.mjs`. NO editar los .txt a mano.
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const docs = path.join(root, 'website');
const SITE = 'https://lordmacu.github.io/app-inspector/';

function walk(dir) {
  const out = [];
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) out.push(...walk(p));
    else if (e.name.endsWith('.md') && !e.name.endsWith('.en.md')) out.push(p);
  }
  return out;
}

const rel = (f) => path.relative(docs, f).replace(/\\/g, '/');
const top = (f) => (rel(f).includes('/') ? rel(f).split('/')[0] : '');
const title = (md, f) => (md.match(/^#\s+(.+)$/m)?.[1].trim()) || rel(f);
const url = (f) => {                       // mkdocs use_directory_urls: foo.md → foo/, index.md → ./
  let r = rel(f).replace(/\.md$/, '');
  if (r === 'index') return SITE;
  r = r.replace(/\/index$/, '');
  return SITE + r + '/';
};

// Orden: index raíz primero, luego recetas, mcp, cli, guias, el resto; alfabético dentro de cada grupo.
const ORDER = ['', 'recetas', 'mcp', 'cli', 'guias'];
const grp = (f) => { const i = ORDER.indexOf(top(f)); return (i < 0 ? ORDER.length : i); };
const files = walk(docs).sort((a, b) => grp(a) - grp(b) || (rel(a) < rel(b) ? -1 : 1));

const LEAD = 'Inspección dinámica de apps Android en un dispositivo con root (aunque sean release y ofuscadas): mira métodos y datos en ejecución, red, pantalla, heap y memoria nativa; y, con permiso, llama métodos y cambia valores o respuestas de red. No modifica ni re-firma el APK.';

// --- llms-full.txt: toda la doc en un archivo ---
let full = `# App Inspector — documentación completa (para agentes)\n\n> ${LEAD}\n> Sitio: ${SITE} · Este archivo concatena TODA la documentación para que un agente la ingiera de una. Generado por tools/gen-llms.mjs — no editar a mano.\n`;
for (const f of files) {
  const md = readFileSync(f, 'utf8').trim();
  full += `\n\n\n${'='.repeat(70)}\n# ${title(md, f)}\n# fuente: ${url(f)}\n${'='.repeat(70)}\n\n${md}\n`;
}
writeFileSync(path.join(docs, 'llms-full.txt'), full);

// --- llms.txt: índice curado con links ---
const LABEL = { '': 'General', recetas: 'Recetas (flujos paso a paso)', mcp: 'Referencia del MCP', cli: 'CLI (Node)', guias: 'Guías' };
let idx = `# App Inspector\n\n> ${LEAD}\n\n> Toda la documentación en un solo archivo: ${SITE}llms-full.txt\n`;
let cur = null;
for (const f of files) {
  if (top(f) !== cur) { cur = top(f); idx += `\n## ${LABEL[cur] ?? cur}\n\n`; }
  idx += `- [${title(readFileSync(f, 'utf8'), f)}](${url(f)})\n`;
}
writeFileSync(path.join(docs, 'llms.txt'), idx);

console.log(`ok: website/llms.txt (${files.length} páginas) + website/llms-full.txt (${(full.length / 1024).toFixed(0)} KiB)`);
