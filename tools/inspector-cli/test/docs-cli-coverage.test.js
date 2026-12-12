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
