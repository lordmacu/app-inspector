import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const cliDir = path.join(root, 'website/cli');
const read = (f) => fs.readFileSync(path.join(root, f), 'utf8');
const pages = (re) => (fs.existsSync(cliDir) ? fs.readdirSync(cliDir).filter((f) => re.test(f)) : []).map((f) => fs.readFileSync(path.join(cliDir, f), 'utf8'));
const ctlPages = pages(/^ctl-.*\.md$/);
const nodePages = pages(/^node\.md$/);

/** ¿Alguna página tiene una línea que empiece por `## \`prefix cmd\``? */
const hasSection = (mds, prefix, cmd) => mds.some((md) => md.split(/\r?\n/).some((l) => l.startsWith(`## \`${prefix} ${cmd}\``)));

// ctl: literales antes de `->` en el `when (args.firstOrNull())` de InspectorCtl.main.
const kt = read('app/src/main/java/com/lordmacu/inspector/daemon/InspectorCtl.kt');
const whenBlock = kt.slice(kt.indexOf('when (args.firstOrNull())'), kt.indexOf('else -> usage()'));
const ctlCmds = [...new Set(whenBlock.split(/\r?\n/).flatMap((l) => {
  const head = l.split('->')[0];
  return l.includes('->') ? [...head.matchAll(/"([\w-]+)"/g)].map((m) => m[1]) : [];
}))];

// inspector: `case 'x':` de primer nivel (4 espacios) en plan(), más los `cmd === 'x'` que main atiende antes de plan().
const js = read('tools/inspector-cli/bin/inspector.js');
const planSrc = js.slice(js.indexOf('function plan('), js.indexOf('async function ask('));
const mainSrc = js.slice(js.indexOf('export async function main('));
const nodeCmds = [...new Set([
  ...planSrc.split(/\r?\n/).filter((l) => /^ {4}case '/.test(l)).flatMap((l) => [...l.matchAll(/case '([\w-]+)':/g)].map((m) => m[1])),
  ...[...mainSrc.matchAll(/cmd === '([\w-]+)'/g)].map((m) => m[1]),
])];

test('docs-cli: la extracción de comandos de ctl no quedó vacía', () => {
  console.log(`ctl: ${ctlCmds.length} comandos`);
  assert.ok(ctlCmds.length >= 50, `solo se extrajeron ${ctlCmds.length} comandos de ctl`);
});
test('docs-cli: la extracción de comandos de inspector no quedó vacía', () => {
  console.log(`inspector: ${nodeCmds.length} comandos`);
  assert.ok(nodeCmds.length >= 20, `solo se extrajeron ${nodeCmds.length} comandos de inspector`);
});

for (const c of ctlCmds) {
  test(`docs-cli: ctl ${c} documentado en website/cli`, () => {
    assert.ok(hasSection(ctlPages, 'ctl', c), `falta la sección de ctl ${c}`);
  });
}
for (const c of nodeCmds) {
  test(`docs-cli: inspector ${c} documentado en website/cli/node.md`, () => {
    assert.ok(hasSection(nodePages, 'inspector', c), `falta la sección de inspector ${c}`);
  });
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

const cliFiles = fs.existsSync(cliDir) ? fs.readdirSync(cliDir).filter((f) => f.endsWith('.md')) : [];
for (const f of cliFiles) {
  test(`docs-cli: ${f} con columna Ejemplo en cada fila de opciones`, () => {
    const lines = fs.readFileSync(path.join(cliDir, f), 'utf8').split(/\r?\n/);
    const errs = [];
    let sec = '(sin sección)';
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].startsWith('## ')) sec = lines[i].slice(3).trim();
      const l = lines[i].trim();
      if (!l.startsWith('| Argumento / opción |') && !l.startsWith('| Opción |')) continue;
      const head = splitRow(l);
      if (head[head.length - 1] !== 'Ejemplo') errs.push(`${f} ${sec}: la tabla "${head[0]}" no termina en | Ejemplo |`);
      for (let k = i + 2; k < lines.length && lines[k].trim().startsWith('|'); k++) {
        const c = splitRow(lines[k].trim());
        if (emptyEx(c[c.length - 1])) errs.push(`${f} ${sec}: fila \`${c[0]}\` sin ejemplo`);
      }
    }
    assert.equal(errs.length, 0, errs.join('\n'));
  });
}
