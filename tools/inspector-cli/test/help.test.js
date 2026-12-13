import test from 'node:test';
import assert from 'node:assert/strict';
import { TOPICS, readTopic, helpIndex, toolsCatalog, toolsIndex, INSTRUCTIONS } from '../lib/help.js';
import { toolDefinitions } from '../lib/tools.js';
import { InspectorError } from '../lib/transport.js';

const fails = (p, code, re) => assert.rejects(p, (e) => e instanceof InspectorError && e.code === code && re.test(e.message));

test('cada tema con archivo resuelve a texto no vacío que empieza por su encabezado', async () => {
  for (const [name, t] of Object.entries(TOPICS)) {
    if (!t.file) continue;
    const txt = await readTopic(name);
    assert.ok(txt.trim().length > 50, name);
    if (t.section) {
      assert.ok(txt.startsWith(`## ${t.section}`), `${name}: ${txt.slice(0, 40)}`);
      assert.ok(!/\n## /.test(txt), `${name}: se coló la sección siguiente`);
    }
  }
});

test('el índice nombra todos los temas', () => {
  const idx = helpIndex();
  for (const name of Object.keys(TOPICS)) assert.match(idx, new RegExp(`^- ${name}: `, 'm'));
});

test('herramientas lista todas las de toolDefinitions()', () => {
  const cat = toolsCatalog(toolDefinitions());
  for (const d of toolDefinitions()) assert.ok(cat.includes(d.name), d.name);
  assert.match(cat, /inspector_apps.*\(solo lectura\)/);
});

test('toolsIndex lista todas las tools, compacto, y marca las de solo lectura', () => {
  const idx = toolsIndex(toolDefinitions());
  for (const d of toolDefinitions()) assert.ok(idx.includes(`- ${d.name}`), d.name);
  assert.match(idx, /^- inspector_apps \(solo lectura\): /m);
  assert.ok(idx.length < toolsCatalog(toolDefinitions()).length, 'debe ser más compacto que el catálogo');
});

test('INSTRUCTIONS mandan el primer gesto: inspector_help sin argumentos', () => {
  assert.match(INSTRUCTIONS, /inspector_help SIN argumentos/);
});

test('tema desconocido da código 2 con la lista de temas', async () => {
  await fails(readTopic('nada'), 2, /tema desconocido: nada; temas: .*flujo/);
});

test('una sección inexistente da código 4 nombrando archivo y sección', async () => {
  const alt = { roto: { summary: 'x', file: 'mcp-app-inspector.md', section: '9. No existe' } };
  await fails(readTopic('roto', alt), 4, /help\/mcp-app-inspector\.md § 9\. No existe/);
});

test('el tema estado-en-vivo existe, resuelve y las instrucciones nombran inspector_state', async () => {
  assert.ok(TOPICS['estado-en-vivo']);
  assert.match(await readTopic('estado-en-vivo'), /Vigilar campos/);
  assert.match(INSTRUCTIONS, /inspector_state/); assert.match(INSTRUCTIONS, /estado-en-vivo/);
});

test('tema panel y línea de INSTRUCTIONS', async () => {
  assert.ok(TOPICS.panel);
  assert.match(await readTopic('panel'), /inspector_panel/);
  assert.match(INSTRUCTIONS, /Panel web: .*inspector_panel.*127\.0\.0\.1.*inspector_help panel/);
});

test('estado y estado-en-vivo se distinguen en el índice y en INSTRUCTIONS', () => {
  assert.match(TOPICS.estado.summary, /no es el estado en vivo de la app.*estado-en-vivo/);
  assert.match(TOPICS['estado-en-vivo'].summary, /^estado en vivo de la app:/);
  assert.match(INSTRUCTIONS, /NO es el estado en vivo de la app/);
});
