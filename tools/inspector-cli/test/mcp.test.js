import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { createServer } from '../bin/mcp.js';
import { close } from '../lib/transport.js';

let srv, n = 0;
before(async () => {
  srv = await startFakeServer();
  process.env.ADB_PATH = makeFakeAdb(srv.port).path;
});
after(async () => { await close(); await srv.close(); });

const PKG = 'com.lordmacu.fixture';
async function connect(opts = {}) {
  const [a, b] = InMemoryTransport.createLinkedPair();
  const server = createServer({ serial: `mcp-${n++}`, ...opts }); // un serial nuevo por prueba: forward y verificación propios
  const client = new Client({ name: 't', version: '1' });
  await Promise.all([server.connect(a), client.connect(b)]);
  return client;
}
const text = (r) => r.content[0].text;
const READ = ['inspector_apps', 'inspector_sessions', 'inspector_trace', 'inspector_events', 'inspector_find_value', 'inspector_screen',
  'inspector_ui_tree', 'inspector_network', 'inspector_heap_find', 'inspector_object', 'inspector_get', 'inspector_methods', 'inspector_summary'];
const ACTIONS = ['inspector_call', 'inspector_breakpoint', 'inspector_rule', 'inspector_undo_all'];

test('--read-only lista 14 herramientas: 13 con readOnlyHint e inspector_launch sin él', async () => {
  const { tools } = await (await connect({ readOnly: true })).listTools();
  assert.equal(tools.length, 14);
  const ro = tools.filter((t) => t.annotations.readOnlyHint === true).map((t) => t.name).sort();
  assert.deepEqual(ro, [...READ].sort());
  const l = tools.find((t) => t.name === 'inspector_launch');
  assert.equal(l.annotations.readOnlyHint, false);
  assert.equal(l.annotations.destructiveHint, false);
});

test('Review Focus 2: con --read-only no hay herramientas de acción', async () => {
  const names = (await (await connect({ readOnly: true })).listTools()).tools.map((t) => t.name);
  for (const a of ACTIONS) assert.ok(!names.includes(a), a);
});

test('por defecto aparecen las acciones, con readOnlyHint:false para que Claude Code pida permiso', async () => {
  const { tools } = await (await connect()).listTools();
  assert.equal(tools.length, 18);
  for (const a of ACTIONS) {
    const t = tools.find((x) => x.name === a);
    assert.ok(t, a);
    assert.equal(t.annotations.readOnlyHint, false);
  }
});

test('inspector_get arma la línea get y devuelve el JSON', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_get', arguments: { pkg: PKG, target: 'a.B.c' } });
  assert.ok(!r.isError);
  assert.equal(srv.lines.at(-1), `get ${PKG} a.B.c`);
  assert.ok(JSON.parse(text(r)));
});

test('error del Inspector → isError con el mensaje', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_screen', arguments: { pkg: 'com.lordmacu.ausente' } });
  assert.equal(r.isError, true);
  assert.match(text(r), /no hay sesiones de com\.lordmacu\.ausente/);
});

test('comando que la versión no conoce → isError "no soporta"', async () => {
  srv.unsupported.add('summary');
  try {
    const r = await (await connect()).callTool({ name: 'inspector_summary', arguments: { pkg: PKG } });
    assert.equal(r.isError, true);
    assert.match(text(r), /esta versión del Inspector no soporta `summary`/);
  } finally { srv.unsupported.delete('summary'); }
});

test('esquema inválido (falta pkg) → error de validación', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_screen', arguments: {} }).catch((e) => ({ isError: true, content: [{ text: e.message }] }));
  assert.equal(r.isError, true);
});

test('find_value: una parte no soportada sale como unavailable, no como error', async () => {
  srv.unsupported.add('find-value');
  try {
    const r = await (await connect()).callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'a b' } });
    assert.ok(!r.isError);
    const j = JSON.parse(text(r));
    assert.match(j.origin.unavailable, /no soporta/);
    assert.ok(j.heap && j.captures && !j.heap.unavailable);
    assert.ok(srv.lines.includes(`heap-text ${PKG} a%20b --max 50`));
  } finally { srv.unsupported.delete('find-value'); }
});

test('acciones: call y breakpoint arman la línea del protocolo', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_call', arguments: { pkg: PKG, method: 'a.B.c', args: [2, 3] } });
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [2,3]`);
  await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', once: true, timeoutSeconds: 3 } });
  assert.equal(srv.lines.at(-1), `bp ${PKG} set a.B.c --once --timeout 3`);
  const r = await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'clear' } });
  assert.equal(r.isError, true); // falta id
});
