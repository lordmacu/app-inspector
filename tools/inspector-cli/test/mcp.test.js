import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { createServer } from '../bin/mcp.js';
import { close } from '../lib/transport.js';
import { fileURLToPath } from 'node:url';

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
  'inspector_ui_tree', 'inspector_network', 'inspector_heap_find', 'inspector_object', 'inspector_get', 'inspector_methods', 'inspector_summary', 'inspector_modules', 'inspector_native_read', 'inspector_native_find'];
const ACTIONS = ['inspector_call', 'inspector_webview', 'inspector_breakpoint', 'inspector_rule', 'inspector_native_hook', 'inspector_undo_all'];

test('--read-only lista 18 herramientas: 16 con readOnlyHint, inspector_launch e inspector_reconnect sin él', async () => {
  const { tools } = await (await connect({ readOnly: true })).listTools();
  assert.equal(tools.length, 18);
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
  assert.equal(tools.length, 24);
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

test('webview enable: llama setWebContentsDebuggingEnabled estático, sin on ni on-main', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_webview', arguments: { pkg: PKG, action: 'enable' } });
  assert.equal(srv.lines.at(-1), `call ${PKG} android.webkit.WebView.setWebContentsDebuggingEnabled [true]`);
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

test('líneas de comando: trace, events, net, net-get, heap, object, rule, net-rule, bp wait, undo_all', async () => {
  const c = await connect();
  const call = async (name, args) => { const r = await c.callTool({ name, arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  assert.equal(await call('inspector_trace', { session: 7, limit: 50, after: 3, include: ['a.b', 'c.d'], sinceSeconds: 2 }),
    `trace ${PKG} 7 --after 3 --limit 50 --since-ms 2000 --include a.b --include c.d`);
  assert.equal(await call('inspector_trace', { session: '12' }), `trace ${PKG} 12 --limit 200`);
  assert.equal(await call('inspector_events', { category: 'net', after: 5 }), `events ${PKG} live --category net --after 5 --limit 200`);
  assert.equal(await call('inspector_network', { session: 2, url: 'a/b' }), `net ${PKG} 2 --url a/b`);
  assert.equal(await call('inspector_network', { id: 9 }), `net-get ${PKG} live 9 --max-body 8192`);
  assert.equal(await call('inspector_heap_find', { class: '[Ljava.lang.String;', max: 10 }), `heap ${PKG} %5BLjava.lang.String%3B --max 10`);
  assert.equal(await call('inspector_object', { ref: '#12', field: 2 }), `object ${PKG} 12 --field 2`);
  assert.equal(await call('inspector_object', { ref: 'a.B$C@1f' }), `object ${PKG} a.B$C@1f`);
  assert.equal(await call('inspector_rule', { kind: 'value', action: 'add', valueKind: 'return', method: 'a.B.c', value: '99', once: true }), `rule ${PKG} return a.B.c 99 --once`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'add', httpMethod: 'GET', pattern: '*/config', status: 200, body: 'x' }), `net-rule ${PKG} GET %2A/config --status 200 --body x`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'list' }), `net-rule ${PKG} list`);
  assert.equal(await call('inspector_breakpoint', { action: 'wait', timeoutSeconds: 3 }), `bp ${PKG} wait --timeout 3`);
  // firma, condición y valor viajan con %XX (sin eso el Inspector responde "pedido no válido" y el MCP decía "no soporta bp")
  assert.equal(await call('inspector_breakpoint', { action: 'set', method: 'a.B.c', sig: '(Ljava/lang/String;[I)V', condition: 'arg0 == 1', once: true }),
    `bp ${PKG} set a.B.c --sig %28Ljava/lang/String%3B%5BI%29V --once --if arg0%20==%201`);
  assert.equal(await call('inspector_rule', { kind: 'value', action: 'add', valueKind: 'return', method: 'a.B.c', value: '"hola ñ"', sig: '()Ljava/lang/String;' }),
    `rule ${PKG} return a.B.c %22hola%20%C3%B1%22 --sig %28%29Ljava/lang/String%3B`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'add', httpMethod: 'POST', pattern: 'api/x?y=1', headers: ['X-A: 1'], body: '' }),
    `net-rule ${PKG} POST api/x%3Fy=1 --header X-A:%201`);
  assert.equal(await call('inspector_undo_all', {}), `iv ${PKG} undo-all`);
});

test('pkg inválido y salto de línea en un argumento → isError', async () => {
  const c = await connect();
  const n = srv.lines.length;
  const bad = await c.callTool({ name: 'inspector_screen', arguments: { pkg: 'no es paquete' } });
  assert.equal(bad.isError, true);
  const nl = await c.callTool({ name: 'inspector_get', arguments: { pkg: PKG, target: 'a\nb' } });
  assert.equal(nl.isError, true);
  assert.match(text(nl), /saltos de línea/);
  assert.equal(srv.lines.length, n, 'no se mandó nada al socket');
});

test('esquema inválido → error de validación del esquema, en español', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_screen', arguments: {} });
  assert.equal(r.isError, true);
  assert.match(text(r), /validation|Entrada inválida/);
  assert.match(text(r), /se esperaba texto/);
});

test('find_value: texto demasiado largo una vez codificado → error de uso; un error de una parte no pierde las otras', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'é'.repeat(100) } });
  assert.equal(r.isError, true);
  assert.match(text(r), /demasiado largo/);
  const r2 = await c.callTool({ name: 'inspector_find_value', arguments: { pkg: 'com.lordmacu.ausente', text: 'x' } });
  assert.ok(!r2.isError);
  const j = JSON.parse(text(r2));
  assert.match(j.origin.error, /no hay sesiones/);
  assert.match(j.heap.error, /no hay sesiones/);
});

test('anotaciones: call, rule y breakpoint destructivas; undo_all y launch no', async () => {
  const { tools } = await (await connect()).listTools();
  const d = Object.fromEntries(tools.map((t) => [t.name, t.annotations.destructiveHint]));
  assert.deepEqual([d.inspector_call, d.inspector_rule, d.inspector_breakpoint, d.inspector_undo_all, d.inspector_launch], [true, true, true, false, false]);
});

test('paginación: tras un recorte real de compact, after = next pide desde donde se cortó', async () => {
  srv.replies = { trace: JSON.stringify({ events: Array.from({ length: 5000 }, (_, i) => ({ seq: i + 1, method: 'a.B.c', args: 'x'.repeat(30) })), next: 5001, truncated: false }) };
  try {
    const c = await connect();
    const j = JSON.parse(text(await c.callTool({ name: 'inspector_trace', arguments: { pkg: PKG } })));
    assert.equal(j.truncated, true);
    assert.equal(j.next, j.events.at(-1).seq);
    assert.ok(j.next < 5000);
    await c.callTool({ name: 'inspector_trace', arguments: { pkg: PKG, after: j.next } });
    assert.equal(srv.lines.at(-1), `trace ${PKG} live --after ${j.next} --limit 200`);
  } finally { delete srv.replies; }
});

test('bin/mcp.js por stdio: stdout solo lleva JSON-RPC', async () => {
  const { spawn } = await import('node:child_process');
  const p = spawn(process.execPath, [fileURLToPath(new URL('../bin/mcp.js', import.meta.url)), '--serial', 'stdio-1', '--no-verify-peer'], { env: process.env });
  let out = '';
  p.stdout.on('data', (d) => { out += d; });
  const send = (o) => p.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...o }) + '\n');
  send({ id: 1, method: 'initialize', params: { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 't', version: '1' } } });
  send({ method: 'notifications/initialized' });
  send({ id: 2, method: 'tools/list' });
  send({ id: 3, method: 'tools/call', params: { name: 'inspector_screen', arguments: { pkg: PKG } } });
  await new Promise((res) => { const t = setInterval(() => { if (out.split('\n').filter(Boolean).length >= 3) { clearInterval(t); res(); } }, 20); });
  const done = new Promise((res) => p.on('close', res));
  p.stdin.end();
  await done;
  const lines = out.split('\n').filter(Boolean);
  assert.equal(lines.length, 3);
  for (const l of lines) assert.equal(JSON.parse(l).jsonrpc, '2.0');
  assert.equal(JSON.parse(lines[1]).result.tools.length, 24);
});

test('inspector_native_read arma la línea native-read (módulo+offset o dirección) y valida los argumentos', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, module: 'libp.so', offset: '0x1a2c', length: 64 } });
  assert.equal(srv.lines.at(-1), `native-read ${PKG} libp.so+0x1a2c 64`);
  await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, address: '0x7f001000', length: 8 } });
  assert.equal(srv.lines.at(-1), `native-read ${PKG} 0x7f001000 8`);
  const bad = await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, module: 'libp.so', length: 8 } });
  assert.equal(bad.isError, true);
  await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG } });
  assert.equal(srv.lines.at(-1), `modules ${PKG}`);
});
test('inspector_native_find arma la línea native-find (hex o texto, módulo, max)', async () => {
  const c = await connect({ readOnly: true });
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'de ad be ef', module: 'libp.so', max: 5 } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} deadbeef --module libp.so --max 5`);
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'a b', text: true } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} a%20b --text`);
});

test('inspector_native_hook arma las líneas set/list/clear y valida los argumentos', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libcrypto.so', pattern: '0400001e', dump: 'x0:32', maxHits: 2 } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libcrypto.so 0400001e --max-hits 2 --dump x0:32`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '0x7f12340000' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so 0x7f12340000`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', hw: true } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10 --hw`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', hw: false } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', hw: true, dump: 'x24:32' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10 --dump x24:32 --hw`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'list' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} list`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'clear', id: 'all' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} clear all`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'clear', id: 3 } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} clear 3`);
  const bad = await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so' } });
  assert.equal(bad.isError, true);
});
