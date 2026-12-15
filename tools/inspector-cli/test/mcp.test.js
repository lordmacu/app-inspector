import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { createServer } from '../bin/mcp.js';
import { closeWebviewSessions } from '../lib/tools.js';
import { compact, LIMITS } from '../lib/compact.js';
import { withRecompute } from '../lib/cryptoops.js';
import { close } from '../lib/transport.js';
import { fileURLToPath } from 'node:url';
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';

let srv, n = 0;
before(async () => {
  srv = await startFakeServer();
  process.env.ADB_PATH = makeFakeAdb(srv.port).path;
});
after(async () => { await closeWebviewSessions(); await close(); await srv.close(); });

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
  'inspector_ui_tree', 'inspector_screenshot', 'inspector_network', 'inspector_heap_find', 'inspector_object', 'inspector_get', 'inspector_methods', 'inspector_summary', 'inspector_prefs', 'inspector_file', 'inspector_sqlite', 'inspector_modules', 'inspector_native_read', 'inspector_native_find', 'inspector_native_crypto_scan', 'inspector_native_hwbp', 'inspector_native_hwbp_watch', 'inspector_native_hwbp_poll', 'inspector_native_hwbp_stop', 'inspector_native_hwbp_resume', 'inspector_native_trace_value', 'inspector_pcap', 'inspector_native_dump', 'inspector_export_postman', 'inspector_dex_dump', 'inspector_class_dump', 'inspector_decompile', 'inspector_classes', 'inspector_methods_live', 'inspector_help', 'inspector_intervention', 'inspector_analysis', 'inspector_heap_stats'];
const ACTIONS = ['inspector_call', 'inspector_webview', 'inspector_breakpoint', 'inspector_rule', 'inspector_native_hook', 'inspector_tap', 'inspector_swipe', 'inspector_input', 'inspector_undo_all', 'inspector_permission', 'inspector_pin'];

test('--read-only lista 49 herramientas: 39 con readOnlyHint; inspector_launch, inspector_stop, inspector_analyze, inspector_reconnect, inspector_device, inspector_state, inspector_capture, inspector_panel e inspector_trace_set sin él', async () => {
  const { tools } = await (await connect({ readOnly: true })).listTools();
  assert.equal(tools.length, 49);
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

test('inspector_trace_set en --read-only: encender/filtrar bloqueado, apagar permitido', async () => {
  const c = await connect({ readOnly: true });
  assert.ok((await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, on: true } })).isError);          // encender la traza perturba la app
  assert.ok((await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, exclude: ['io.a.'] } })).isError); // fijar filtros también muta el agente
  const off = await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, on: false } });
  assert.ok(!off.isError, text(off));  // apagar la traza REDUCE la perturbación → permitido en solo lectura
});

test('por defecto aparecen las acciones, con readOnlyHint:false para que Claude Code pida permiso', async () => { // 60 = 49 read + 11 acciones
  const { tools } = await (await connect()).listTools();
  assert.equal(tools.length, 60);
  for (const a of ACTIONS) {
    const t = tools.find((x) => x.name === a);
    assert.ok(t, a);
    assert.equal(t.annotations.readOnlyHint, false);
  }
});

test('inspector_ui_tree: trae screenW/H y recorta al tope de respuesta sin partir la lista a la mitad', async () => {
  const big = (n) => ({ pkg: PKG, screenW: 1080, screenH: 2400, truncated: false,
    nodes: Array.from({ length: n }, (_, i) => ({ id: i, parent: i === 0 ? -1 : 0, depth: i === 0 ? 0 : 1, window: 0,
      cls: 'android.widget.TextView', viewId: `${PKG}:id/n${i}`, text: 'x'.repeat(40), desc: null, l: 0, t: i, r: 100, b: i + 10,
      clickable: false, enabled: true, visible: true })) });
  const c = await connect();
  try {
    // árbol chico: vuelve entero y sin truncar
    srv.dyn = (cmd) => (cmd === 'ui' ? JSON.stringify(big(5)) : undefined);
    let r = JSON.parse(text(await c.callTool({ name: 'inspector_ui_tree', arguments: { pkg: PKG } })));
    assert.equal(r.screenW, 1080); assert.equal(r.screenH, 2400);
    assert.equal(r.nodes.length, 5); assert.ok(!r.truncated);
    // árbol grande (no cabe en ~24 KB): deja el mayor prefijo que cabe, truncated=true, en orden del árbol
    srv.dyn = (cmd) => (cmd === 'ui' ? JSON.stringify(big(2000)) : undefined);
    r = JSON.parse(text(await c.callTool({ name: 'inspector_ui_tree', arguments: { pkg: PKG } })));
    assert.ok(r.truncated);
    assert.ok(r.nodes.length < 2000);
    // empacado al tope (el compactador genérico partiría la lista a la mitad y dejaría bastante menos que lo que cabe)
    const bytes = Buffer.byteLength(JSON.stringify(r));
    assert.ok(bytes <= 24 * 1024, `cabe en 24 KB: ${bytes}`);
    assert.ok(bytes >= 24 * 1024 - 400, `empacado al tope (una partición a la mitad dejaría mucho hueco): ${bytes}`);
    assert.deepEqual(r.nodes.map((n) => n.id), r.nodes.map((_, i) => i)); // prefijo en orden del árbol
    // maxNodes baja el tope
    r = JSON.parse(text(await c.callTool({ name: 'inspector_ui_tree', arguments: { pkg: PKG, maxNodes: 3 } })));
    assert.equal(r.nodes.length, 3); assert.ok(r.truncated);
  } finally { srv.dyn = undefined; }
});

test('inspector_tap / inspector_input arman las líneas ui-tap / ui-input', async () => {
  const c = await connect();
  srv.dyn = (cmd) => (cmd === 'ui-tap' || cmd === 'ui-input' ? '{"ok":true}' : undefined);
  const last = async (name, args) => { const r = await c.callTool({ name, arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  try {
    assert.equal(await last('inspector_tap', { id: 7 }), `ui-tap ${PKG} --id 7`);
    assert.equal(await last('inspector_tap', { view: 'com.x:id/b' }), `ui-tap ${PKG} --view com.x:id/b`);
    assert.equal(await last('inspector_tap', { id: 7, longPress: true }), `ui-tap ${PKG} --id 7 --long`);
    assert.equal(await last('inspector_input', { text: 'a b' }), `ui-input ${PKG} --text a%20b`);
    assert.equal(await last('inspector_input', { view: 'com.x:id/e', key: 'enter' }), `ui-input ${PKG} --view com.x:id/e --key enter`);
    assert.ok((await c.callTool({ name: 'inspector_tap', arguments: { pkg: PKG } })).isError); // ni view ni id
    assert.ok((await c.callTool({ name: 'inspector_tap', arguments: { pkg: PKG, id: 1, view: 'x' } })).isError); // los dos
    assert.ok((await c.callTool({ name: 'inspector_input', arguments: { pkg: PKG } })).isError); // ni text ni key
  } finally { srv.dyn = undefined; }
});

test('inspector_methods_live arma la línea methods-live con after/limit', async () => {
  const c = await connect();
  let r = await c.callTool({ name: 'inspector_methods_live', arguments: { pkg: PKG, after: 5, limit: 50 } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `methods-live ${PKG} --after 5 --limit 50`);
  r = await c.callTool({ name: 'inspector_methods_live', arguments: { pkg: PKG } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `methods-live ${PKG}`);
});

test('inspector_trace_set arma la línea trace-set con on/off y filtros', async () => {
  const c = await connect();
  let r = await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, on: true, exclude: ['io.appmetrica.', 'io.reactivex.'] } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `trace-set ${PKG} --on --exclude io.appmetrica.,io.reactivex.`);
  r = await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, on: false } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `trace-set ${PKG} --off`);
  r = await c.callTool({ name: 'inspector_trace_set', arguments: { pkg: PKG, include: ['com.x.'] } });
  assert.equal(srv.lines.at(-1), `trace-set ${PKG} --include com.x.`);
});

test('inspector_classes --all vuelca todas las clases inApp (fuerza in-app) y es excluyente', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, all: true } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `classes ${PKG} --all --in-app --max 100`);
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, all: true, implements: 'a.B' } })).isError);  // XOR
});

test('inspector_swipe arma ui-swipe por nodo (dir/frac) y por coordenadas, y valida los modos', async () => {
  const c = await connect();
  srv.dyn = (cmd) => (cmd === 'ui-swipe' ? '{"ok":true}' : undefined);
  const last = async (args) => { const r = await c.callTool({ name: 'inspector_swipe', arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  const bad = async (args) => assert.ok((await c.callTool({ name: 'inspector_swipe', arguments: { pkg: PKG, ...args } })).isError);
  try {
    assert.equal(await last({ id: 3, dir: 'up' }), `ui-swipe ${PKG} --id 3 --dir up`);
    assert.equal(await last({ view: 'com.x:id/list', dir: 'down', frac: 0.8 }), `ui-swipe ${PKG} --view com.x:id/list --dir down --frac 0.8`);
    assert.equal(await last({ fromX: 100, fromY: 1500, toX: 100, toY: 300, durMs: 400 }), `ui-swipe ${PKG} --from 100,1500 --to 100,300 --dur 400`);
    await bad({});                                   // ni dir ni coordenadas
    await bad({ dir: 'up', fromX: 1, fromY: 2, toX: 3, toY: 4 });  // los dos modos
    await bad({ dir: 'up' });                        // por nodo sin view/id
    await bad({ id: 1, view: 'x', dir: 'up' });      // view e id a la vez
    await bad({ fromX: 1, fromY: 2 });               // coordenadas incompletas
  } finally { srv.dyn = undefined; }
});

test('inspector_classes arma classes por interfaz o por retorno JNI y exige exactamente uno', async () => {
  const c = await connect();
  const last = async (args) => { const r = await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  assert.equal(await last({ implements: 'okhttp3.Interceptor' }), `classes ${PKG} --implements okhttp3.Interceptor --max 100`); // sin max, 100 por defecto: una página de 500 no cabe en 24 KB
  assert.equal(await last({ returns: '[B', inApp: true, from: 5, max: 50 }), `classes ${PKG} --returns [B --in-app --from 5 --max 50`);
  assert.equal(await last({ assignableTo: 'android.app.Activity', inApp: true }), `classes ${PKG} --assignable-to android.app.Activity --in-app --max 100`);
  assert.equal(await last({ annotated: 'retrofit2.http.', inApp: true }), `classes ${PKG} --annotated retrofit2.http. --in-app --max 100`);
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, annotated: 'Firma' } })).isError);                // annotated sin inApp
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, annotated: 'Firma', returns: '[B', inApp: true } })).isError); // annotated + returns
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, assignableTo: 'a.B', implements: 'a.C' } })).isError); // assignableTo + implements
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG } })).isError);                                  // ni implements ni returns
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, implements: 'a.B', returns: '[B' } })).isError); // los dos a la vez
  assert.equal(await last({ declares: 'mkSumStrings', inApp: true }), `classes ${PKG} --declares mkSumStrings --in-app --max 100`);
  assert.equal(await last({ nameContains: 'Result' }), `classes ${PKG} --name-contains Result --max 100`);  // VM-wide, sin --in-app
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, nameContains: 'Result', implements: 'a.B' } })).isError);  // nameContains + implements
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, declares: 'm', returns: '[B' } })).isError);   // declares + returns
  assert.ok((await c.callTool({ name: 'inspector_classes', arguments: { pkg: PKG, declares: 'a.b' } })).isError);                // declares con '.'
});

test('inspector_screenshot: snapshot + shot, guarda el PNG en un archivo del PC (bytes fuera del chat salvo base64)', async () => {
  const PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 250, 251, 252]);
  srv.dyn = (cmd) => {
    if (cmd === 'snapshot') return JSON.stringify({ id: 9, ts: 1, screen: 's', png: PNG.length, screenW: 1080, screenH: 2400, truncated: false, nodes: [] });
    if (cmd === 'shot') return PNG;
    return undefined;
  };
  const rel = `shot-test-${process.pid}.png`; // relativa al cwd (la regla de readToFile: nada fuera del directorio actual)
  const file = path.resolve(rel);
  fs.rmSync(file, { force: true });
  const c = await connect();
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: rel } })));
    assert.equal(r.path, file); assert.equal(r.bytes, PNG.length);
    assert.equal(r.screenW, 1080); assert.equal(r.screenH, 2400);
    assert.equal(r.base64, undefined);
    assert.deepEqual(fs.readFileSync(file), PNG); // el archivo tiene el PNG tal cual
    assert.ok(srv.lines.includes(`snapshot ${PKG}`) && srv.lines.includes(`shot ${PKG} 9`));
    // no pisa un archivo que ya existe
    const dup = await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: rel } });
    assert.ok(dup.isError); assert.match(text(dup), /ya existe/);
    fs.rmSync(file, { force: true });
    const r2 = JSON.parse(text(await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: rel, base64: true } })));
    assert.equal(r2.base64, PNG.toString('base64'));
    // rutas absolutas o que se salen del cwd: rechazadas, sin escribir nada
    const outside = path.join(os.tmpdir(), `shot-out-${process.pid}.png`);
    for (const bad of [outside, '../escape.png']) {
      const e = await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: bad } });
      assert.ok(e.isError, bad);
    }
    assert.ok(!fs.existsSync(outside));
  } finally { srv.dyn = undefined; fs.rmSync(file, { force: true }); }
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

test('find_value where=heap: un heap grande se recorre en páginas con after = scannedTo y hay pista; sin coincidencias no cuelga', async () => {
  const TOTAL = 10_000, PAGE = 3_000, LATE = 8_500;  // heap simulado: el agente recorre PAGE objetos por plazo
  const asked = [];
  srv.dyn = (cmd, t) => {
    if (cmd !== 'heap-text') return undefined;
    const after = t.includes('--after') ? Number(t[t.indexOf('--after') + 1]) : 0;
    asked.push(after);
    const to = Math.min(after + PAGE, TOTAL);
    const hits = t[2] === 'tardio' && LATE > after && LATE <= to ? [{ handle: 7 }] : [];
    return JSON.stringify({ total: hits.length, truncated: to < TOTAL, hits, ...(to < TOTAL ? { scannedTo: to } : {}) });
  };
  try {
    const c = await connect();
    const find = async (text, after) => JSON.parse(text_(await c.callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text, where: 'heap', after } }))).heap;
    const text_ = (r) => r.content[0].text;
    let h = await find('tardio'), pages = 1;
    assert.equal(h.total, 0); assert.equal(h.truncated, true); assert.equal(h.scannedTo, PAGE); assert.match(h.hint, /after=3000/);
    while (h.truncated && h.total === 0) { h = await find('tardio', h.scannedTo); pages++; }
    assert.equal(h.total, 1);  // la coincidencia tardía sale al continuar
    assert.equal(pages, 3);
    assert.deepEqual(asked, [0, 3000, 6000]);
    h = await find('nada'); while (h.truncated) h = await find('nada', h.scannedTo);
    assert.equal(h.total, 0); assert.equal(h.truncated, false); assert.equal(h.hint, undefined);  // termina: no cuelga
    // sin progreso (truncated y scannedTo no pasa de after): no invita a repetir el mismo after
    srv.dyn = (cmd) => (cmd === 'heap-text' ? JSON.stringify({ total: 0, truncated: true, hits: [] }) : undefined);
    const st = await find('tardio', 5000);
    assert.equal(st.noProgress, true); assert.match(st.hint, /no se pudo avanzar/); assert.doesNotMatch(st.hint, /sigue con after/);
    srv.dyn = (cmd) => (cmd === 'heap-text' ? JSON.stringify({ total: 0, truncated: true, hits: [], scannedTo: 5000 }) : undefined);
    assert.equal((await find('tardio', 5000)).noProgress, true);
    await assert.rejects(c.callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'x', where: 'heap', after: -1 } }).then((r) => { if (r.isError) throw new Error('x'); }));
  } finally { srv.dyn = undefined; }
});

test('webview enable: llama setWebContentsDebuggingEnabled estático en el hilo UI (--on-main)', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_webview', arguments: { pkg: PKG, action: 'enable' } });
  assert.equal(srv.lines.at(-1), `call ${PKG} android.webkit.WebView.setWebContentsDebuggingEnabled [true] --on-main`);
});

test('inspector_pin arma pin/unpin', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_pin', arguments: { pkg: PKG, action: 'pin', ref: '#12' } });
  assert.equal(srv.lines.at(-1), `pin ${PKG} 12`);
  await c.callTool({ name: 'inspector_pin', arguments: { pkg: PKG, action: 'unpin', ref: 'all' } });
  assert.equal(srv.lines.at(-1), `unpin ${PKG} all`);
  assert.equal((await c.callTool({ name: 'inspector_pin', arguments: { pkg: PKG, action: 'pin', ref: 'all' } })).isError, true);
});

test('acciones: call y breakpoint arman la línea del protocolo', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_call', arguments: { pkg: PKG, method: 'a.B.c', args: [2, 3] } });
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [2,3]`);
  await c.callTool({ name: 'inspector_call', arguments: { pkg: PKG, method: 'a.B.c', args: [1], sig: '([BII)[B' } });
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [1] --sig ([BII)[B`);
  await c.callTool({ name: 'inspector_call', arguments: { pkg: PKG, method: 'a.B.c', onNew: true, pin: true } });
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [] --on-new --pin`);
  await c.callTool({ name: 'inspector_call', arguments: { pkg: PKG, method: 'a.B.c', onMain: true, observe: true } });
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [] --on-main --observe`);
  await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', once: true, timeoutSeconds: 3 } });
  assert.equal(srv.lines.at(-1), `bp ${PKG} set a.B.c --once --timeout 3`);
  // G3: acción automática en el set (el valor va en %XX)
  await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', bpAction: 'force-return:false' } });
  assert.equal(srv.lines.at(-1), `bp ${PKG} set a.B.c --action force-return:false`);
  await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', bpAction: 'set-local:3:"x"' } });
  assert.equal(srv.lines.at(-1), `bp ${PKG} set a.B.c --action set-local:3:%22x%22`);
  assert.equal((await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', bpAction: 'bogus' } })).isError, true);
  const r = await c.callTool({ name: 'inspector_breakpoint', arguments: { pkg: PKG, action: 'clear' } });
  assert.equal(r.isError, true); // falta id
});

test('líneas de comando: trace, events, net, net-get, heap, object, rule, net-rule, bp wait, undo_all', async () => {
  const c = await connect();
  const call = async (name, args) => { const r = await c.callTool({ name, arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  assert.equal(await call('inspector_trace', { session: 7, limit: 50, after: 3, include: ['a.b', 'c.d'], sinceSeconds: 2 }),
    `trace ${PKG} 7 --after 3 --limit 50 --since-ms 2000 --include a.b --include c.d`);
  assert.equal(await call('inspector_trace', { session: '12' }), `trace ${PKG} 12 --limit 200`);
  assert.equal(await call('inspector_trace', { method: 'a.b' }), `trace ${PKG} live --limit 200 --match a.b`);
  assert.equal(await call('inspector_trace', { method: '^a\\.b(', regex: true }), `trace ${PKG} live --limit 200 --match-re %5Ea%5C.b%28`);
  assert.equal(await call('inspector_events', { category: 'net', after: 5 }), `events ${PKG} live --category net --after 5 --limit 200`);
  assert.equal(await call('inspector_network', { session: 2, url: 'a/b' }), `net ${PKG} 2 --url a/b`);
  assert.equal(await call('inspector_network', { id: 9 }), `net-get ${PKG} live 9 --max-body 8192`);
  assert.equal(await call('inspector_network', { action: 'pin', id: 9, session: 2 }), `net-pin ${PKG} 2 9`);
  assert.equal(await call('inspector_network', { action: 'unpin', id: 9 }), `net-pin ${PKG} live 9 --off`);
  assert.equal(await call('inspector_network', { action: 'rule-add', pattern: 'api/variants' }), `net-capture-rule ${PKG} api/variants`);
  // un patrón exactamente list/clear no puede ejecutar el subcomando: la primera letra va como %XX
  assert.equal(await call('inspector_network', { action: 'rule-add', pattern: 'clear' }), `net-capture-rule ${PKG} %63lear`);
  assert.equal(await call('inspector_network', { action: 'rule-add', pattern: 'list' }), `net-capture-rule ${PKG} %6Cist`);
  assert.equal(await call('inspector_network', { action: 'rule-add', pattern: 'clear/x' }), `net-capture-rule ${PKG} clear/x`);
  assert.equal(await call('inspector_network', { action: 'rule-list' }), `net-capture-rule ${PKG} list`);
  assert.equal(await call('inspector_network', { action: 'rule-clear', pattern: 'api/variants' }), `net-capture-rule ${PKG} clear api/variants`);
  assert.equal(await call('inspector_heap_find', { class: '[Ljava.lang.String;', max: 10 }), `heap ${PKG} %5BLjava.lang.String%3B --max 10`);
  assert.equal(await call('inspector_object', { ref: '#12', field: 2 }), `object ${PKG} 12 --field 2`);
  assert.equal(await call('inspector_object', { ref: 'a.B$C@1f' }), `object ${PKG} a.B$C@1f`);
  assert.equal(await call('inspector_rule', { kind: 'value', action: 'add', valueKind: 'return', method: 'a.B.c', value: '99', once: true }), `rule ${PKG} return a.B.c 99 --once`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'add', httpMethod: 'GET', pattern: '*/config', status: 200, body: 'x' }), `net-rule ${PKG} GET %2A/config --status 200 --body x`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'list' }), `net-rule ${PKG} list`);
  assert.equal(await call('inspector_breakpoint', { action: 'wait', timeoutSeconds: 3 }), `bp ${PKG} wait --timeout 3`);
  assert.equal(await call('inspector_breakpoint', { action: 'clear', all: true }), `bp ${PKG} clear all`);
  assert.equal(await call('inspector_breakpoint', { action: 'hold', parkId: 'all' }), `bp ${PKG} hold all`);
  assert.equal(await call('inspector_breakpoint', { action: 'hold', parkId: 4 }), `bp ${PKG} hold 4`);
  // set-local: cambia un local/arg del marco detenido; valor con el mismo formato que rule
  assert.equal(await call('inspector_breakpoint', { action: 'set-local', parkId: 1, slot: 3, value: '"x"' }), `bp ${PKG} set-local 1 0 3 %22x%22`);
  assert.equal(await call('inspector_breakpoint', { action: 'set-local', parkId: 1, depth: 2, slot: 3, value: '"x"' }), `bp ${PKG} set-local 1 2 3 %22x%22`);
  assert.equal(await call('inspector_breakpoint', { action: 'set-local', parkId: 1, slot: 0, value: 'true' }), `bp ${PKG} set-local 1 0 0 true`);
  // force-return (G2): fuerza el retorno del marco 0 del hilo detenido con un valor
  assert.equal(await call('inspector_breakpoint', { action: 'force-return', parkId: 1, value: '99' }), `bp ${PKG} force-return 1 99`);
  assert.equal(await call('inspector_breakpoint', { action: 'force-return', parkId: 2, value: '"x"' }), `bp ${PKG} force-return 2 %22x%22`);
  // firma, condición y valor viajan con %XX (sin eso el Inspector responde "pedido no válido" y el MCP decía "no soporta bp")
  assert.equal(await call('inspector_breakpoint', { action: 'set', method: 'a.B.c', sig: '(Ljava/lang/String;[I)V', condition: 'arg0 == 1', once: true }),
    `bp ${PKG} set a.B.c --sig %28Ljava/lang/String%3B%5BI%29V --once --if arg0%20==%201`);
  assert.equal(await call('inspector_rule', { kind: 'value', action: 'add', valueKind: 'return', method: 'a.B.c', value: '"hola ñ"', sig: '()Ljava/lang/String;' }),
    `rule ${PKG} return a.B.c %22hola%20%C3%B1%22 --sig %28%29Ljava/lang/String%3B`);
  assert.equal(await call('inspector_rule', { kind: 'net', action: 'add', httpMethod: 'POST', pattern: 'api/x?y=1', headers: ['X-A: 1'], body: '' }),
    `net-rule ${PKG} POST api/x%3Fy=1 --header X-A:%201`);
  assert.equal(await call('inspector_undo_all', {}), `iv ${PKG} undo-all`);
  assert.equal(await call('inspector_permission', { permission: 'call', on: true }), `allow-call ${PKG} on`);
  assert.equal(await call('inspector_permission', { permission: 'intervene', on: false }), `iv ${PKG} allow off`);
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
  assert.equal(JSON.parse(lines[1]).result.tools.length, 60);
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
  await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, address: '0x7f001000', length: 8, pid: 26141 } });
  assert.equal(srv.lines.at(-1), `native-read ${PKG} 0x7f001000 8 --pid 26141`);
  await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG, pid: 26141 } });
  assert.equal(srv.lines.at(-1), `modules ${PKG} --pid 26141`);
  await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG, procs: true } });
  assert.equal(srv.lines.at(-1), `modules ${PKG} --procs`);
  await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG, pid: 7, regions: true } });
  assert.equal(srv.lines.at(-1), `modules ${PKG} --pid 7 --regions`);
  await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG, pid: 7, regions: true, all: true, from: '0x7a00000000', to: '0x7b00000000' } });
  assert.equal(srv.lines.at(-1), `modules ${PKG} --pid 7 --regions --all --from 0x7a00000000 --to 0x7b00000000`);
  const before = srv.lines.length;
  for (const args of [{ regions: true }, { pid: 5, regions: true, procs: true }, { pid: 5, all: true }, { pid: 5, regions: true, from: '7a' }, { pid: 5, procs: true },{ pid: 0 }, { pid: 4194305 }, { pid: 1.5 }]) {
    const r = await c.callTool({ name: 'inspector_modules', arguments: { pkg: PKG, ...args } });
    assert.equal(r.isError, true);
  }
  const r2 = await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, address: '0x1000', length: 8, pid: 0 } });
  assert.equal(r2.isError, true);
  assert.equal(srv.lines.length, before);
});
test('inspector_native_find arma la línea native-find (hex o texto, módulo, max)', async () => {
  const c = await connect({ readOnly: true });
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'de ad be ef', module: 'libp.so', max: 5 } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} deadbeef --module libp.so --max 5`);
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'a b', text: true } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} a%20b --text`);
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'aa', from: '0x7000', to: '0x9000', after: '0x7800' } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} aa --from 0x7000 --to 0x9000 --after 0x7800`);
  const before = srv.lines.length;
  for (const bad of [{ from: 'zz' }, { to: '1234' }, { after: '0x' }]) {
    const r = await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'aa', ...bad } });
    assert.equal(r.isError, true);
  }
  assert.equal(srv.lines.length, before);  // validado en el MCP, no llega al daemon
  await c.callTool({ name: 'inspector_native_find', arguments: { pkg: PKG, pattern: 'aa', pid: 26141 } });
  assert.equal(srv.lines.at(-1), `native-find ${PKG} aa --pid 26141`);
});

test('inspector_native_crypto_scan busca cada constante cripto por native-find y etiqueta los hits por algoritmo', async () => {
  const c = await connect({ readOnly: true });
  srv.dyn = (cmd) => cmd === 'native-find' ? JSON.stringify({ hits: [{ module: 'libp.so+0xcd2c', address: '0x7b00000d2c', patternOffset: 16 }] })
    : cmd === 'native-hwbp-watch' ? JSON.stringify({ token: '7:hwbp-1.ndjson' }) : undefined;
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_native_crypto_scan', arguments: { pkg: PKG, module: 'libp.so' } })));
    const algos = new Set(r.found.map((f) => f.algo));
    assert.ok(algos.has('SHA-256 K-table') && algos.has('AES S-box'), [...algos].join());
    assert.equal(r.found[0].module, 'libp.so+0xcd2c');
    // busca la K de SHA-256 (LE) y la S-box de AES, acotado al módulo
    assert.ok(srv.lines.includes(`native-find ${PKG} 982f8a4291443771cffbc0b5a5dbb5e9 --module libp.so --max 4`), 'SHA-256 K');
    assert.ok(srv.lines.includes(`native-find ${PKG} 637c777bf26b6fc53001672bfed7ab76 --module libp.so --max 4`), 'AES S-box');
    // watch:true -> tapea: arma un rw-watch (follow) sobre la 1ª tabla y devuelve el token
    const w = JSON.parse(text(await c.callTool({ name: 'inspector_native_crypto_scan', arguments: { pkg: PKG, module: 'libp.so', pid: 9, watch: true } })));
    assert.equal(w.armed.token, '7:hwbp-1.ndjson');
    assert.equal(w.armed.address, '0x7b00000d2c');
    assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x7b00000d2c --pid 9 --type rw --count 8 --timeout 60000 --len 8 --follow-threads`);
    // watch sin pid -> isError (el watchpoint es por proceso)
    const bad = await c.callTool({ name: 'inspector_native_crypto_scan', arguments: { pkg: PKG, module: 'libp.so', watch: true } });
    assert.ok(bad.isError, text(bad));
  } finally { srv.dyn = undefined; }
});

test('hwbp v2 (deref/ret), watch/poll/stop y pcap arman sus líneas y validan', async () => {
  const c = await connect({ readOnly: true });
  const call = (name, args) => c.callTool({ name, arguments: args });
  await call('inspector_native_hwbp', { pkg: PKG, pid: 9, address: '0x10', deref: 'x0:0:32,sp:-8:16', ret: true });
  assert.equal(srv.lines.at(-1), `native-hwbp ${PKG} 0x10 --pid 9 --deref x0:0:32,sp:-8:16 --ret`);
  await call('inspector_native_hwbp_watch', { pkg: PKG, pid: 9, address: '0x10', timeoutMs: 600000, count: 3 });
  assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x10 --pid 9 --count 3 --timeout 600000`);
  await call('inspector_native_hwbp_poll', { pkg: PKG, token: '12:hwbp-3.ndjson' });
  assert.equal(srv.lines.at(-1), `native-hwbp-poll ${PKG} --token 12:hwbp-3.ndjson`);
  await call('inspector_native_hwbp_stop', { pkg: PKG, token: '12:hwbp-3.ndjson' });
  assert.equal(srv.lines.at(-1), `native-hwbp-stop ${PKG} --token 12:hwbp-3.ndjson`);
  // chase (@off2:len2) + followThreads + stop (freeze-on-hit)
  await call('inspector_native_hwbp_watch', { pkg: PKG, pid: 9, address: '0x10', deref: 'x0:0x10:8@0:64', followThreads: true, stop: true });
  assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x10 --pid 9 --deref x0:0x10:8@0:64 --follow-threads --stop`);
  await call('inspector_native_hwbp_watch', { pkg: PKG, pid: 9, address: '0x10', filter: 'x2:eq:20', chain: 'x0:2e8:0:0:w:8:1' });
  assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x10 --pid 9 --filter x2:eq:20 --chain x0:2e8:0:0:w:8:1`);
  await call('inspector_native_hwbp_resume', { pkg: PKG, pid: 9 });
  assert.equal(srv.lines.at(-1), `native-hwbp-resume ${PKG} --pid 9`);
  const before = srv.lines.length;
  for (const [n, a] of [['inspector_native_hwbp', { deref: 'x31:0:4' }], ['inspector_native_hwbp', { deref: 'x0:0' }], ['inspector_native_hwbp', { ret: 'si' }],
    ['inspector_native_hwbp', { deref: 'x0:0x10:8@0' }], ['inspector_native_hwbp', { deref: 'x0:0x10:8@:8' }],
    ['inspector_native_hwbp_watch', { timeoutMs: 600001 }], ['inspector_native_hwbp_poll', { token: '../x' }], ['inspector_native_hwbp_stop', { token: 'x' }],
    ['inspector_pcap', { port: 0, out: 'a.pcap' }], ['inspector_pcap', { port: 80, host: 'a.b', out: 'a.pcap' }], ['inspector_pcap', { port: 80, seconds: 121, out: 'a.pcap' }], ['inspector_pcap', { port: 80 }]]) {
    const r = await call(n, { pkg: PKG, pid: 9, address: '0x10', token: '1:hwbp-1.ndjson', ...a });
    assert.equal(r.isError, true, n + JSON.stringify(a));
  }
  assert.equal(srv.lines.length, before);
});

test('inspector_native_dump arma la línea pdump y valida address/length/pid', async () => {
  const c = await connect({ readOnly: true });
  srv.replies = { pdump: JSON.stringify({ devicePath: '/data/local/tmp/inspectord/dump-1.bin', bytes: 4096 }) };
  try {
    // happy path: manda la línea; el pull por adb no existe en el test, así que la llamada termina en error TRAS mandarla
    await c.callTool({ name: 'inspector_native_dump', arguments: { pkg: PKG, pid: 9, address: '0x7aea222000', length: 4096, out: 'd.bin' } });
    assert.equal(srv.lines.at(-1), `pdump ${PKG} 0x7aea222000 4096 --pid 9`);
    const before = srv.lines.length;
    for (const bad of [{ address: 'zz' }, { length: 0 }, { length: 512 * 1024 * 1024 + 1 }, { out: undefined }, { pid: undefined }]) {
      const e = await c.callTool({ name: 'inspector_native_dump', arguments: { pkg: PKG, pid: 9, address: '0x10', length: 16, out: 'd.bin', ...bad } });
      assert.equal(e.isError, true, JSON.stringify(bad));
    }
    assert.equal(srv.lines.length, before, 'un argumento inválido no llega al daemon');
  } finally { delete srv.replies; }
});

test('inspector_native_hwbp arma la línea native-hwbp (defaults y flags) y valida address/pid', async () => {
  const c = await connect({ readOnly: true });
  await c.callTool({ name: 'inspector_native_hwbp', arguments: { pkg: PKG, pid: 26141, address: '0x7f12340000' } });
  assert.equal(srv.lines.at(-1), `native-hwbp ${PKG} 0x7f12340000 --pid 26141`);
  await c.callTool({ name: 'inspector_native_hwbp', arguments: { pkg: PKG, pid: 26141, address: '0x7f12340000', type: 'rw', count: 3, timeoutMs: 8000, len: 8 } });
  assert.equal(srv.lines.at(-1), `native-hwbp ${PKG} 0x7f12340000 --pid 26141 --type rw --count 3 --timeout 8000 --len 8`);
  const before = srv.lines.length;
  for (const bad of [{ address: 'zz' }, { address: '12' }, { pid: 0 }, { type: 'q' }, { count: 65 }, { timeoutMs: 30001 }, { len: 3 }, { pid: undefined }]) {
    const r = await c.callTool({ name: 'inspector_native_hwbp', arguments: { pkg: PKG, pid: 26141, address: '0x10', ...bad } });
    assert.equal(r.isError, true, JSON.stringify(bad));
  }
  assert.equal(srv.lines.length, before);
});

test('inspector_native_trace_value compone native-find + native-hwbp-watch(rw,follow)', async () => {
  const c = await connect({ readOnly: true });
  const text_ = (r) => r.content[0].text;
  srv.dyn = (cmd) => {
    if (cmd === 'native-find') return JSON.stringify({ truncated: false, hits: [{ module: 'libx.so+0x10', address: '0x7b00001000', patternOffset: 0, hex: 'aa', ascii: '.' }, { address: '0x7b00002000' }] });
    if (cmd === 'native-hwbp-watch') return JSON.stringify({ token: '99:hwbp-7.ndjson' });
    return undefined;
  };
  try {
    // value -> busca, toma el 1er match, arma watch rw+follow
    let r = JSON.parse(text_(await c.callTool({ name: 'inspector_native_trace_value', arguments: { pkg: PKG, pid: 9, value: 'a869c8b4', module: 'libx.so' } })));
    assert.equal(r.address, '0x7b00001000'); assert.equal(r.token, '99:hwbp-7.ndjson'); assert.equal(r.matches, 2);
    assert.equal(srv.lines.at(-2), `native-find ${PKG} a869c8b4 --module libx.so --max 8 --pid 9`);
    assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x7b00001000 --pid 9 --type rw --count 4 --timeout 60000 --len 8 --follow-threads`);
    // address directa -> no busca, arma con stop
    r = JSON.parse(text_(await c.callTool({ name: 'inspector_native_trace_value', arguments: { pkg: PKG, pid: 9, address: '0x7b00009000', stop: true } })));
    assert.equal(r.address, '0x7b00009000'); assert.equal(r.matches, null);
    assert.equal(srv.lines.at(-1), `native-hwbp-watch ${PKG} 0x7b00009000 --pid 9 --type rw --count 4 --timeout 60000 --len 8 --follow-threads --stop`);
  } finally { srv.dyn = undefined; }
  const before = srv.lines.length;
  for (const bad of [{ pid: 9 }, { pid: 9, value: 'zz' }, { pid: 9, value: 'abc' }, { pid: 0, address: '0x10' }, { pid: 9, address: 'nope' }]) {
    const r = await c.callTool({ name: 'inspector_native_trace_value', arguments: { pkg: PKG, ...bad } });
    assert.equal(r.isError, true, JSON.stringify(bad));
  }
  assert.equal(srv.lines.length, before);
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
  // allModules: añade --all (tras --hw); y el módulo acepta ruta parcial con '/' para desambiguar dos del mismo nombre
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libcrypto.so', pattern: 'SHA256_Update', dump: 'x1:64,x2', allModules: true } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libcrypto.so SHA256_Update --dump x1:64,x2 --all`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'conscrypt/lib64/libcrypto.so', pattern: 'SHA256_Update', dump: 'x1:64,x2' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set conscrypt/lib64/libcrypto.so SHA256_Update --dump x1:64,x2`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', hw: true, allModules: true } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10 --hw --all`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'list' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} list`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'clear', id: 'all' } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} clear all`);
  await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'clear', id: 3 } });
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} clear 3`);
  // deref encadenado: la línea al socket lleva el dump intacto (con '->'; por el socket no hay sh)
  const chain = 'x2->+0xc10:256,x0:32,x1->+8->+0x20:8192,x3=>+12:16,x4->+0x10=>+0:32';
  const okc = await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', dump: chain } });
  assert.notEqual(okc.isError, true);
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10 --dump ${chain}`);
  // offset base REG+OFF antes de la primera flecha (*(x0+0xc10)); sin flechas, leer en REG+OFF
  const based = 'x0+0xc10->+0:256,x1+16:32,sp+8=>+12:4';
  const okb = await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', dump: based } });
  assert.notEqual(okb.isError, true);
  assert.equal(srv.lines.at(-1), `native-hook ${PKG} set libfoo.so +0x10 --dump ${based}`);
  const before = srv.lines.length;
  for (const d of ['x0+0x10', 'x0+0x10:0', 'x0+:16', 'x0+zz:16', 'x0+0x10+8:16', 'x0-0x10:8', 'x0+0x10->+1->+2->+3->+4->+5:8', 'x2->+zz:256', 'x0->:256', 'x2->+0xc10', 'x0->+1->+2->+3->+4->+5:16', 'x0->+1:12345', 'x0=>:16', 'x0=>+1', 'x0=>+1=>+2=>+3=>+4=>+5:16', 'x0=+1:16', 'x2->+8:0', 'x2=>+8:0']) {
    const r = await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so', pattern: '+0x10', dump: d } });
    assert.equal(r.isError, true, `debe rechazar ${d}`);
  }
  assert.equal(srv.lines.length, before, 'ningún dump inválido llega al socket');
  const bad = await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'set', module: 'libfoo.so' } });
  assert.equal(bad.isError, true);
});

// --- inspector_webview por CDP contra un DevTools falso (http /json/list + WebSocket) ---

const wsOut = (o) => { const p = Buffer.from(JSON.stringify(o)); return Buffer.concat([p.length < 126 ? Buffer.from([0x81, p.length]) : Buffer.from([0x81, 126, p.length >> 8, p.length & 255]), p]); };
const wsFrames = (b) => { const out = []; while (b.length) { let len = b[1] & 0x7f, o = 2; if (len === 126) { len = b.readUInt16BE(2); o = 4; } out.push(wsIn(b.subarray(0, o + 4 + len))); b = b.subarray(o + 4 + len); } return out; };
const wsIn = (b) => { let len = b[1] & 0x7f, o = 2; if (len === 126) { len = b.readUInt16BE(2); o = 4; } const k = b.subarray(o, o + 4), d = Buffer.from(b.subarray(o + 4, o + 4 + len)); for (let i = 0; i < d.length; i++) d[i] ^= k[i % 4]; return JSON.parse(d.toString()); };

async function withDevtools(targets, fn) {
  const state = { paths: [], conns: 0, socks: new Set(), msgs: [] };
  const s = http.createServer((req, res) => {
    if (req.url !== '/json/list') { res.statusCode = 404; return res.end(); }
    res.setHeader('Content-Type', 'application/json'); res.end(JSON.stringify(targets));
  });
  s.on('upgrade', (req, sock) => {
    state.paths.push(req.url); state.conns++; state.socks.add(sock); sock.on('error', () => {});
    const acc = crypto.createHash('sha1').update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
    sock.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acc}\r\n\r\n`);
    sock.on('data', (buf) => { for (const m of wsFrames(buf)) {
      state.msgs.push({ method: m.method, params: m.params });
      if (m.method === 'Runtime.evaluate') sock.write(wsOut({ id: m.id, result: { result: { type: 'string', value: 'https://ex.com/p' } } }));
      else if (m.method === 'Network.enable') {
        sock.write(wsOut({ id: m.id, result: {} }));
        sock.write(wsOut({ method: 'Network.requestWillBeSent', params: { requestId: 'R1', request: { url: 'https://ex.com/api', method: 'POST' } } }));
        sock.write(wsOut({ method: 'Network.responseReceived', params: { requestId: 'R1', response: { url: 'https://ex.com/api', status: 201, mimeType: 'application/json' } } }));
        sock.write(wsOut({ method: 'Network.loadingFinished', params: { requestId: 'R1', encodedDataLength: 42 } }));
      } else if (m.method === 'Debugger.enable') {
        sock.write(wsOut({ id: m.id, result: {} }));
        sock.write(wsOut({ method: 'Debugger.scriptParsed', params: { scriptId: 'S1', url: 'https://ex.com/app.min.js', length: 1234 } }));
        sock.write(wsOut({ method: 'Debugger.scriptParsed', params: { scriptId: 'S2', url: 'https://ex.com/vendor.js', length: 50 } }));
      } else if (m.method === 'Debugger.getScriptSource') sock.write(wsOut({ id: m.id, result: { scriptSource: `/* ${m.params.scriptId} */ console.log(1)` } }));
      else sock.write(wsOut({ id: m.id, result: { frameId: 'F' } }));
    } });
  });
  await new Promise((r) => s.listen(0, '127.0.0.1', r));
  const prev = process.env.ADB_PATH;
  process.env.ADB_PATH = makeFakeAdb(s.address().port).path;
  try { await fn(state); } finally { process.env.ADB_PATH = prev; s.close(); s.closeAllConnections?.(); }
}
const T = (id, url) => ({ id, type: 'page', url, title: id, webSocketDebuggerUrl: `ws://localhost/devtools/page/${id}` });
const wv = (c, args) => c.callTool({ name: 'inspector_webview', arguments: { pkg: PKG, pid: 4321, ...args } });

test('webview targets: lista las páginas del pid dado', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async () => {
    const r = await wv(await connect(), { action: 'targets' });
    assert.ok(!r.isError, text(r));
    assert.deepEqual(JSON.parse(text(r)).targets.map((t) => t.id), ['A']);
  });
});

test('webview eval: devuelve el valor, elige la última página o la pedida, y reusa la sesión', async () => {
  await withDevtools([T('A', 'https://ex.com/a'), T('B', 'https://ex.com/b')], async (st) => {
    const c = await connect();
    const r = await wv(c, { action: 'eval', expression: 'location.href' });
    assert.ok(!r.isError, text(r));
    assert.equal(JSON.parse(text(r)).value, 'https://ex.com/p');
    await wv(c, { action: 'eval', expression: '1' });
    assert.equal(st.conns, 1, 'sesión reusada');
    assert.deepEqual(st.paths, ['/devtools/page/A'], 'sin target: la más reciente = la primera de /json/list');
    await wv(c, { action: 'eval', expression: '1', target: 'ex.com/b' });
    assert.equal(st.paths.at(-1), '/devtools/page/B');
    // sesión muerta: reconecta
    for (const s of st.socks) s.destroy();
    await new Promise((r2) => setTimeout(r2, 50));
    const r3 = await wv(c, { action: 'eval', expression: '1' });
    assert.ok(!r3.isError, text(r3));
    assert.equal((await wv(c, { action: 'close' })).isError, undefined);
  });
});

test('webview network: junta los intercambios durante seconds', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async () => {
    const r = await wv(await connect(), { action: 'network', seconds: 1 });
    assert.ok(!r.isError, text(r));
    const j = JSON.parse(text(r));
    assert.deepEqual(j.exchanges, [{ requestId: 'R1', url: 'https://ex.com/api', method: 'POST', status: 201, mimeType: 'application/json', finished: true, encodedDataLength: 42 }]);
  });
});

test('webview source: lista los scripts; con script vuelca la fuente (getScriptSource)', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async (st) => {
    const c = await connect();
    const list = JSON.parse(text(await wv(c, { action: 'source', seconds: 1 })));
    // un `debugger;` del JS no debe pausar la página, y el Debugger no queda encendido en la sesión reutilizada
    const dbg = st.msgs.filter((m) => m.method?.startsWith('Debugger.')).map((m) => m.method);
    assert.deepEqual(dbg, ['Debugger.enable', 'Debugger.setSkipAllPauses', 'Debugger.disable']);
    assert.deepEqual(st.msgs.find((m) => m.method === 'Debugger.setSkipAllPauses').params, { skip: true });
    assert.deepEqual(list.scripts.map((s) => s.url).sort(), ['https://ex.com/app.min.js', 'https://ex.com/vendor.js']);
    const src = JSON.parse(text(await wv(c, { action: 'source', seconds: 1, script: 'app.min.js' })));
    assert.equal(src.scriptId, 'S1'); assert.equal(src.url, 'https://ex.com/app.min.js'); assert.match(src.source, /console\.log/);
    const bad = await wv(c, { action: 'source', seconds: 1, script: 'no-existe.js' });
    assert.equal(bad.isError, true); assert.match(text(bad), /no hay script/);
  });
});

test('webview navigate/reload funcionan; sin páginas o sin url → error claro', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async (st) => {
    const c = await connect();
    assert.ok(!(await wv(c, { action: 'navigate', url: 'https://x.y/' })).isError);
    assert.ok(!(await wv(c, { action: 'reload' })).isError);
    assert.deepEqual(st.msgs.find((m) => m.method === 'Page.navigate').params, { url: 'https://x.y/' });
    assert.ok(st.msgs.some((m) => m.method === 'Page.reload'));
    const bad = await wv(c, { action: 'navigate' });
    assert.equal(bad.isError, true); assert.match(text(bad), /necesita url/);
    const bad2 = await wv(c, { action: 'eval', expression: '1', target: 'nada' });
    assert.match(text(bad2), /no hay ninguna página/);
  });
  await withDevtools([], async () => {
    const r = await wv(await connect(), { action: 'eval', expression: '1' });
    assert.equal(r.isError, true); assert.match(text(r), /no tiene páginas/);
  });
});

test('webview: dos evals concurrentes al mismo target abren UNA sola sesión', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async (st) => {
    const c = await connect();
    const [r1, r2] = await Promise.all([wv(c, { action: 'eval', expression: '1' }), wv(c, { action: 'eval', expression: '2' })]);
    assert.ok(!r1.isError && !r2.isError, text(r1) + text(r2));
    assert.equal(st.conns, 1);
  });
});

test('webview network concurrente: ref-count, un solo enable y disable solo al terminar la última ventana', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async (st) => {
    const c = await connect();
    const long = wv(c, { action: 'network', seconds: 2 });
    await new Promise((r) => setTimeout(r, 300));
    const short = await wv(c, { action: 'network', seconds: 1 });
    // la corta empezó con la captura ya activa (no emite eventos propios), la larga no se apagó a mitad
    assert.ok(!short.isError, text(short));
    assert.equal(st.msgs.filter((m) => m.method === 'Network.disable').length, 0, 'no se apagó mientras la larga seguía');
    const l = JSON.parse(text(await long));
    assert.equal(l.exchanges.length, 1);
    assert.equal(st.msgs.filter((m) => m.method === 'Network.enable').length, 1);
    assert.equal(st.msgs.filter((m) => m.method === 'Network.disable').length, 1);
  });
});

test('webview: un send que vence evicciona la sesión y la siguiente llamada reconecta; close filtra por pkg', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async (st) => {
    const c = await connect();
    assert.ok(!(await wv(c, { action: 'eval', expression: '1' })).isError);
    for (const s of st.socks) s.destroy();
    await new Promise((r) => setTimeout(r, 50));
    const r = await wv(c, { action: 'eval', expression: '1' });
    assert.ok(!r.isError, text(r));
    assert.equal(st.conns, 2);
    const other = await c.callTool({ name: 'inspector_webview', arguments: { pkg: 'com.otra.app', pid: 4321, action: 'close' } });
    assert.equal(JSON.parse(text(other)).closed, 0);
    assert.equal(JSON.parse(text(await wv(c, { action: 'close' }))).closed, 1);
  });
});

test('webview network: seconds > 50 se rechaza', async () => {
  const r = await wv(await connect(), { action: 'network', seconds: 51 });
  assert.equal(r.isError, true);
});

test('find_value codifica el texto también en origin (find-value)', async () => {
  await (await connect()).callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'a@b c', where: 'trace' } });
  assert.equal(srv.lines.at(-1), `find-value ${PKG} live a%40b%20c`);
});

test('find_value: hit en heap pero sin productor en la traza → origin lleva una pista en vez de quedar en blanco', async () => {
  srv.dyn = (cmd) => {
    if (cmd === 'find-value') return JSON.stringify({ query: 'xsign', first: null, origin: null, outsideTrace: false, path: [], total: 0, truncated: false });
    if (cmd === 'heap-text') return JSON.stringify({ sessionId: 1, total: 1, truncated: false, hits: [{ handle: 7, excerpt: 'xsign' }] });
    return undefined;
  };
  try {
    const r = JSON.parse(text(await (await connect()).callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'xsign' } })));
    assert.equal(r.heap.total, 1);
    assert.match(r.origin.hint, /sin productor trazado/);
    // con origen trazado no se mete la pista
    srv.dyn = (cmd) => (cmd === 'find-value' ? JSON.stringify({ query: 'xsign', first: { seq: 1 }, origin: { seq: 1 }, outsideTrace: false, path: [], total: 1, truncated: false })
      : cmd === 'heap-text' ? JSON.stringify({ sessionId: 1, total: 1, truncated: false, hits: [{ handle: 7 }] }) : undefined);
    const r2 = JSON.parse(text(await (await connect()).callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'xsign' } })));
    assert.equal(r2.origin.hint, undefined);
  } finally { srv.dyn = undefined; }
});

test('net-rule con cuerpo largo: --body-len y el cuerpo crudo tras la línea (el token --body topa en 300)', async () => {
  const c = await connect();
  const body = 'ñ{"k":"' + 'v'.repeat(500) + '"}';
  const r = await c.callTool({ name: 'inspector_rule', arguments: { pkg: PKG, kind: 'net', action: 'add', httpMethod: 'GET', pattern: 'cfg', body } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `net-rule ${PKG} GET cfg --body-len ${Buffer.byteLength(body)}`);
  assert.equal(srv.bodies.at(-1).toString('utf8'), body);
});

test('inspector_intervention: status y log con session/after/limit', async () => {
  const c = await connect({ readOnly: true });
  const call = async (args) => { const r = await c.callTool({ name: 'inspector_intervention', arguments: { pkg: PKG, ...args } }); assert.ok(!r.isError, text(r)); return srv.lines.at(-1); };
  assert.equal(await call({ action: 'status' }), `iv ${PKG} status`);
  assert.equal(await call({ action: 'log' }), `iv ${PKG} log`);
  assert.equal(await call({ action: 'log', session: 7, after: 3, limit: 50 }), `iv ${PKG} log --session 7 --after 3 --limit 50`);
  assert.ok((await c.callTool({ name: 'inspector_intervention', arguments: { pkg: PKG, action: 'log', limit: 1001 } })).isError);
});

test('inspector_mapping: sube el archivo crudo tras la línea, versión por defecto de apps, validaciones; sigue en --read-only', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'map-'));
  const f = path.join(dir, 'mapping.txt');
  const body = 'a.B -> a.b:\n    int x -> a\n';
  fs.writeFileSync(f, body);
  const c = await connect({ readOnly: true });
  const r = await c.callTool({ name: 'inspector_mapping', arguments: { pkg: PKG, path: f } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `mapping ${PKG} 1.0 ${body.length}`); // 1.0 = versionName de la respuesta de apps
  assert.equal(srv.bodies.at(-1).toString('utf8'), body);
  assert.ok(!(await c.callTool({ name: 'inspector_mapping', arguments: { pkg: PKG, path: f, version: '2.0 beta+1' } })).isError);
  assert.equal(srv.lines.at(-1), `mapping ${PKG} 2.0%20beta+1 ${body.length}`);
  const bad = async (args) => (await c.callTool({ name: 'inspector_mapping', arguments: { pkg: PKG, ...args } })).isError;
  assert.ok(await bad({ path: path.join(dir, 'nada.txt') }));
  assert.ok(await bad({ path: dir }));
  fs.writeFileSync(path.join(dir, 'vacio.txt'), '');
  assert.ok(await bad({ path: path.join(dir, 'vacio.txt') }));
  assert.ok(await bad({ path: f, version: 'v'.repeat(65) }));
  srv.dyn = (cmd) => (cmd === 'apps' ? '{"apps":[{"pkg":"com.lordmacu.fixture","versionName":null}]}' : undefined);
  try { assert.match(text(await c.callTool({ name: 'inspector_mapping', arguments: { pkg: PKG, path: f } })), /pásala en version/); } finally { srv.dyn = undefined; }
  fs.rmSync(dir, { recursive: true });
});

test('esquemas zod con los límites del servidor: bp depth, ids, trace include, call args', async () => {
  const c = await connect();
  const bad = async (name, args) => { let r; try { r = await c.callTool({ name, arguments: { pkg: PKG, ...args } }); } catch { return true; } return r.isError === true; };
  assert.ok(await bad('inspector_breakpoint', { action: 'frame', parkId: 1, depth: 256 }));
  assert.ok(await bad('inspector_breakpoint', { action: 'clear', id: 65536 }));
  assert.ok(await bad('inspector_breakpoint', { action: 'set-local', slot: 1, value: '1' }));
  assert.ok(await bad('inspector_breakpoint', { action: 'set-local', parkId: 1, value: '1' }));
  assert.ok(await bad('inspector_breakpoint', { action: 'set-local', parkId: 1, slot: 1 }));
  assert.ok(await bad('inspector_breakpoint', { action: 'set-local', parkId: 1, slot: 65536, value: '1' }));
  assert.ok(await bad('inspector_breakpoint', { action: 'force-return', value: '1' }));      // falta parkId
  assert.ok(await bad('inspector_breakpoint', { action: 'force-return', parkId: 1 }));        // falta value
  assert.ok(await bad('inspector_rule', { kind: 'value', action: 'clear', id: 65535 }));
  assert.ok(await bad('inspector_trace', { session: 1, include: Array(9).fill('a.b') }));
  assert.ok(await bad('inspector_trace', { session: 1, include: ['a b'] }));
  assert.ok(await bad('inspector_call', { method: 'a.B.c', args: ['x'.repeat(3600)] }));
});

// ---- inspector_device: cambiar de dispositivo en caliente ----
async function withAdb(devices, fn) {
  const prev = { ADB_PATH: process.env.ADB_PATH, FAKE_DEVICES: process.env.FAKE_DEVICES, ANDROID_SERIAL: process.env.ANDROID_SERIAL };
  const fa = makeFakeAdb(srv.port);
  process.env.ADB_PATH = fa.path;
  process.env.FAKE_DEVICES = devices;
  delete process.env.ANDROID_SERIAL;
  try { await fn(fa); } finally {
    for (const [k, v] of Object.entries(prev)) { if (v === undefined) delete process.env[k]; else process.env[k] = v; }
  }
}
const dev = (c, args) => c.callTool({ name: 'inspector_device', arguments: args });

test('inspector_device use cambia el serial de los pedidos siguientes', async () => {
  await withAdb('dva device X;dvb device Y', async (fa) => {
    const c = await connect({ serial: 'dva', verify: false });
    const r = await dev(c, { action: 'use', serial: 'dvb' });
    assert.ok(!r.isError, text(r));
    assert.equal(JSON.parse(text(r)).active, 'dvb');
    assert.ok(!(await c.callTool({ name: 'inspector_apps', arguments: {} })).isError);
    assert.ok(fa.log().some((l) => l.startsWith('-s dvb forward')), fa.log().join('\n'));
  });
});

test('inspector_device use rechaza un serial no conectado y uno unauthorized', async () => {
  await withAdb('dvc device X;dvd unauthorized', async () => {
    const c = await connect({ serial: 'dvc', verify: false });
    const r1 = await dev(c, { action: 'use', serial: 'nope' });
    assert.ok(r1.isError);
    assert.match(text(r1), /nope no está conectado/);
    const r2 = await dev(c, { action: 'use', serial: 'dvd' });
    assert.ok(r2.isError);
    assert.match(text(r2), /dvd está unauthorized/);
  });
});

test('inspector_device list marca el activo y lista los dispositivos', async () => {
  await withAdb('dve device X;dvf device Y', async () => {
    const c = await connect({ serial: 'dvf', verify: false });
    const j = JSON.parse(text(await dev(c, { action: 'list' })));
    assert.equal(j.active, 'dvf');
    assert.deepEqual(j.devices.map((d) => d.serial), ['dve', 'dvf']);
  });
});

test('sin --serial y con un solo dispositivo, el primer pedido lo autodetecta', async () => {
  await withAdb('dvsolo device Z', async (fa) => {
    const c = await connect({ serial: undefined, verify: false });
    assert.ok(!(await c.callTool({ name: 'inspector_apps', arguments: {} })).isError);
    assert.ok(fa.log().some((l) => l.startsWith('-s dvsolo forward')), fa.log().join('\n'));
  });
});

test('inspector_device list sin adb devuelve error legible', async () => {
  await withAdb('x device X', async () => {
    process.env.FAKE_NODEV = '1';
    try {
      const r = await dev(await connect({ serial: undefined, verify: false }), { action: 'list' });
      assert.ok(r.isError);
      assert.match(text(r), /^no se pudo ejecutar adb/);
    } finally { delete process.env.FAKE_NODEV; }
  });
});

test('inspector_device está también en --read-only', async () => {
  const names = (await (await connect({ readOnly: true })).listTools()).tools.map((t) => t.name);
  assert.ok(names.includes('inspector_device'));
});

test('cambiar de dispositivo no reutiliza ni cierra la sesión WebView del anterior', async () => {
  await withDevtools([T('A', 'https://ex.com/a')], async () => {
    const prev = process.env.FAKE_DEVICES;
    const c = await connect({ verify: false });
    try {
      assert.ok(!(await wv(c, { action: 'eval', expression: 'location.href' })).isError);
      process.env.FAKE_DEVICES = 'wvotro device Q';
      assert.ok(!(await dev(c, { action: 'use', serial: 'wvotro' })).isError);
      const rc = await wv(c, { action: 'close' });
      assert.equal(JSON.parse(text(rc)).closed, 0);
    } finally { if (prev === undefined) delete process.env.FAKE_DEVICES; else process.env.FAKE_DEVICES = prev; await closeWebviewSessions(); }
  });
});

// ---- ayuda para agentes ----
test('el servidor anuncia instrucciones que mencionan inspector_help e inspector_device', async () => {
  const ins = (await connect()).getInstructions();
  assert.ok(ins && ins.split('\n').length <= 30, ins);
  assert.match(ins, /inspector_help/);
  assert.match(ins, /inspector_device/);
});

test('inspector_help sin tema devuelve el índice y con tema la sección', async () => {
  const c = await connect({ verify: false });
  const idx0 = text(await c.callTool({ name: 'inspector_help', arguments: {} }));
  assert.match(idx0, /- flujo: /);            // index: los temas
  assert.match(idx0, /primerPaso/);           // el flujo / primer gesto
  assert.match(idx0, /inspector_launch/);     // herramientas: todas las tools
  assert.match(text(await c.callTool({ name: 'inspector_help', arguments: { topic: 'permisos' } })), /3\. Permisos/);
  assert.match(text(await c.callTool({ name: 'inspector_help', arguments: { topic: 'herramientas' } })), /inspector_device/);
});

test('inspector_help estado con el Inspector caído devuelve dispositivo, readOnly, verify e inspector.error', async () => {
  await withAdb('hlp device X', async () => {
    process.env.FAKE_NODEV = '1';
    try {
      const r = await (await connect({ serial: 'hlp', readOnly: true, verify: false })).callTool({ name: 'inspector_help', arguments: { topic: 'estado' } });
      assert.ok(!r.isError, text(r));
      const j = JSON.parse(text(r));
      assert.equal(j.device.active, 'hlp');
      assert.equal(j.readOnly, true);
      assert.equal(j.verify, false);
      assert.match(j.inspector.error, /adb/);
    } finally { delete process.env.FAKE_NODEV; }
  });
});

test('con varios dispositivos y sin serial, el error indica inspector_device use', async () => {
  await withAdb('mva device X;mvb device Y', async () => {
    const r = await (await connect({ serial: undefined, verify: false })).callTool({ name: 'inspector_apps', arguments: {} });
    assert.ok(r.isError);
    assert.match(text(r), /mva \(X\).*mvb \(Y\).*inspector_device use/);
  });
});

test('inspector_help estado incluye el tipo del dispositivo activo', async () => {
  await withAdb('emulator-5560 device sdk', async () => {
    const j = JSON.parse(text(await (await connect({ serial: 'emulator-5560', verify: false })).callTool({ name: 'inspector_help', arguments: { topic: 'estado' } })));
    assert.equal(j.device.kind, 'emulador');
  });
});

test('inspector_device list con varios y ninguno elegido sugiere inspector_device use', async () => {
  await withAdb('nla device X;nlb device Y', async () => {
    const j = JSON.parse(text(await dev(await connect({ serial: undefined, verify: false }), { action: 'list' })));
    assert.equal(j.active, null);
    assert.match(j.note, /inspector_device use/);
  });
});

test('inspector_launch wait=true espera la sesión nueva; waitSeconds corto da error claro', async () => {
  const c = await connect();
  const ses = (...l) => JSON.stringify(l.map(([id, e]) => ({ id, name: 'x', startedAt: 1, endedAt: e ?? null })));
  let polls = 0;
  srv.dyn = (cmd) => (cmd === 'sessions' ? (polls++ < 2 ? ses([3, 4]) : ses([3, 4], [7])) : undefined);
  try {
    const ok = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, trace: true, wait: true, waitSeconds: 5 } });
    assert.ok(!ok.isError, text(ok));
    assert.equal(JSON.parse(text(ok)).ready, true);
    assert.equal(JSON.parse(text(ok)).sessionId, 7);
    srv.dyn = (cmd) => (cmd === 'sessions' ? ses([3, 4]) : undefined);
    const bad = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, wait: true, waitSeconds: 1 } });
    assert.ok(bad.isError);
    assert.match(text(bad), /la app no quedó grabando en 1s/);
    const tools = (await c.listTools()).tools;
    assert.match(tools.find((t) => t.name === 'inspector_launch').description, /wait/);
  } finally { srv.dyn = undefined; }
});

test('inspector_launch con late:true emite late=1 (attach al vivo sin relanzar)', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, trace: true, late: true } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 late=1`);
});

test('inspector_launch preset:crypto arma Cipher/Mac/MessageDigest/Signature (depth 2) y relanza', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, preset: 'crypto', wait: false } });
  assert.ok(!r.isError, text(r));
  const caps = srv.lines.filter((l) => l.startsWith(`capture ${PKG} `));
  assert.equal(caps.length, 13); // Cipher/Mac/MessageDigest/Signature
  for (const m of ['javax.crypto.Cipher.doFinal', 'javax.crypto.Mac.doFinal', 'java.security.MessageDigest.digest', 'java.security.Signature.sign'])
    assert.ok(caps.some((l) => l === `capture ${PKG} ${m} --depth 2`), `falta ${m}: ${caps.join(' | ')}`);
  assert.ok(srv.lines.some((l) => l.startsWith(`launch ${PKG}`)), 'no relanzó');
});

test('inspector_launch preset en --read-only da isError (arma capturas)', async () => {
  const c = await connect({ readOnly: true });
  const r = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, preset: 'crypto' } });
  assert.ok(r.isError, text(r));
});

test('native_hook reconstruct tls: ignora los nhook de OTROS ganchos de la sesión (y sus descartes)', async () => {
  // Visto en el Redmi (una app): HMAC_Init_ex armado junto a SSL_* -> salían "conexiones" con claves de 32 B y sus dropped=
  // contaban como huecos de TLS.
  const c = await connect();
  const hex = (s) => Buffer.from(s).toString('hex');
  const HMAC = 'nhook#0 libcrypto.so+0xd5858 HMAC_Init_ex [x0,x1:32,x2]';
  const events = [
    { seq: 1, ts: 1, tid: 5, category: 'nhook', name: HMAC, text: `"x0=0x7b1314a2b0 x1=0x9=[${'33'.repeat(32)}] x2=0x20"` },
    { seq: 2, ts: 2, tid: 0, category: 'nhook', name: HMAC, text: '"dropped=9"' },
    { seq: 3, ts: 3, tid: 7, category: 'nhook', name: 'nhook#7 libssl.so+0x5c110 SSL_write [x0,x1:256,x2]', text: `"x0=0xaa x1=0x10=[${hex('GET / HTTP/1.1\r\n\r\n')}] x2=0x12"` },
    { seq: 4, ts: 4, tid: 7, category: 'nhook', name: 'nhook#6 libssl.so+0x5bce4 SSL_read [hw,ret]', text: `"x0=0xaa x1=0x20=[${hex('HTTP/1.1 200 OK\r\n\r\n')}] ret=0x13"` },
  ];
  srv.dyn = (cmd, t) => cmd !== 'events' ? undefined
    : JSON.stringify(Number(t[t.indexOf('--after') + 1]) === 0 ? { events, next: 4 } : { events: [], next: 4 });
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_native_hook', arguments: { pkg: PKG, action: 'reconstruct', algo: 'tls' } })));
    assert.equal(r.conns.length, 1, JSON.stringify(r.conns.map((x) => x.ssl)));
    assert.equal(r.conns[0].ssl, '0xaa');
    assert.match(r.conns[0].request.text, /GET \//);
    assert.match(r.conns[0].response.text, /200 OK/);
    assert.equal(r.incomplete, undefined, 'el dropped del gancho HMAC no es un hueco de TLS');
  } finally { srv.dyn = undefined; }
});

test('inspector_sqlite emite la línea sqlite (db+query en %XX) y pasa el JSON de filas', async () => {
  const c = await connect();
  srv.replies = { sqlite: JSON.stringify({ columns: ['name'], rows: [['AnimeEntity']], rowCount: 1, truncated: false }) };
  try {
    const r = await c.callTool({ name: 'inspector_sqlite', arguments: { pkg: PKG, db: 'databases/app.db', query: "SELECT name FROM sqlite_master WHERE type='table'", maxRows: 20 } });
    assert.ok(!r.isError, text(r));
    assert.equal(srv.lines.at(-1), `sqlite ${PKG} databases/app.db SELECT%20name%20FROM%20sqlite_master%20WHERE%20type=%27table%27 --max 20`);
    assert.deepEqual(JSON.parse(text(r)).rows, [['AnimeEntity']]);
    // respuesta sobre el tope de 24 KB: se queda con el mayor prefijo de filas que cabe y marca truncated
    srv.replies = { sqlite: JSON.stringify({ columns: ['v'], rows: Array.from({ length: 300 }, (_, i) => [`${i}:` + 'x'.repeat(200)]), rowCount: 300, truncated: false }) };
    const big = JSON.parse(text(await c.callTool({ name: 'inspector_sqlite', arguments: { pkg: PKG, db: 'databases/app.db', query: 'SELECT v FROM t' } })));
    assert.equal(big.truncated, true);
    assert.ok(big.rows.length > 50 && big.rows.length < 300, String(big.rows.length));
    assert.equal(big.rows.at(-1)[0].split(':')[0], String(big.rows.length - 1), 'prefijo contiguo');
    assert.ok(Buffer.byteLength(JSON.stringify(big)) <= 24 * 1024);
  } finally { delete srv.replies; }
});

test('inspector_state arma las líneas de cada acción', async () => {
  const c = await connect();
  const call = (arguments_) => c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, ...arguments_ } });
  await call({ action: 'current' });
  assert.equal(srv.lines.at(-1), `state ${PKG} live`);
  await call({ action: 'watch', target: 'com.x.S.*', initial: true });
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.x.S.%2A --initial`);
  await call({ action: 'watch', target: 'com.app.Repo.cargar@return' });
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.app.Repo.cargar%40return`);
  await call({ action: 'watch', target: 'com.app.Repo.leer@return', sig: '(I)Ljava/lang/String;' });
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.app.Repo.leer%40return --sig %28I%29Ljava%2Flang%2FString%3B`);
  await call({ action: 'history', target: 'com.x.S.f', obj: 3, after: 5, limit: 10 });
  assert.equal(srv.lines.at(-1), `state-history ${PKG} live com.x.S.f --obj 3 --after 5 --limit 10`);
  await call({ action: 'search', text: 'a b', ci: true });
  assert.equal(srv.lines.at(-1), `state-search ${PKG} live a%20b --ci`);
  await call({ action: 'search', text: 'tok', after: 42 });   // seguir desde scannedTo
  assert.equal(srv.lines.at(-1), `state-search ${PKG} live tok --after 42`);
  await call({ action: 'watch-native', target: 'libx.so+0x10', len: 4, hw: true });
  assert.equal(srv.lines.at(-1), `state ${PKG} watch-native libx.so+0x10 4 --hw`);
  await call({ action: 'watch-native', target: '0x7f12', len: 64, poll: 50 });
  assert.equal(srv.lines.at(-1), `state ${PKG} watch-native 0x7f12 64 --poll 50`);
  assert.equal((await call({ action: 'watch-native', target: 'libx.so+0x10', len: 4, hw: true, poll: 20 })).isError, true);
  assert.equal((await call({ action: 'watch-native', target: 'libx.so+0x10' })).isError, true);
  const bad = await call({ action: 'watch' });
  assert.equal(bad.isError, true);
  assert.match(text(bad), /state watch necesita target/);
});

test('inspector_state frameworks y owner arman sus líneas; frameworks en solo lectura da isError', async () => {
  const c = await connect();
  const call = (a) => c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, ...a } });
  await call({ action: 'frameworks', on: true });  assert.equal(srv.lines.at(-1), `state ${PKG} frameworks on`);
  await call({ action: 'frameworks', on: false }); assert.equal(srv.lines.at(-1), `state ${PKG} frameworks off`);
  await call({ action: 'owner', obj: 12 });        assert.equal(srv.lines.at(-1), `referrers ${PKG} 12`);
  assert.equal((await call({ action: 'frameworks' })).isError, true);
  assert.equal((await call({ action: 'owner' })).isError, true);
  assert.equal((await call({ action: 'owner', obj: 'abc' })).isError, true);
  assert.equal((await call({ action: 'search', text: 'x', limit: 501 })).isError, true);
  const ro = await connect({ readOnly: true });
  const before = srv.lines.length;
  assert.equal((await ro.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'frameworks', on: true } })).isError, true);
  assert.equal(srv.lines.length, before);
});

test('inspector_state watch en solo lectura da isError y no manda nada', async () => {
  const c = await connect({ readOnly: true });
  const before = srv.lines.length;
  const r = await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'watch', target: 'a.B.c' } });
  assert.equal(r.isError, true);
  assert.match(text(r), /no está disponible en modo solo lectura/);
  assert.equal(srv.lines.length, before);
});

test('inspector_state watch-native en solo lectura da isError y no manda nada', async () => {
  const c = await connect({ readOnly: true });
  const before = srv.lines.length;
  const r = await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'watch-native', target: '0x7f12', len: 4 } });
  assert.equal(r.isError, true);
  assert.equal(srv.lines.length, before);
});

test('find_value: la parte state viaja y una versión vieja la da como unavailable', async () => {
  srv.unsupported.add('state-search');
  try {
    const r = await (await connect()).callTool({ name: 'inspector_find_value', arguments: { pkg: PKG, text: 'a b', where: 'state' } });
    assert.ok(!r.isError);
    assert.match(JSON.parse(text(r)).state.unavailable, /no soporta/);
  } finally { srv.unsupported.delete('state-search'); }
});

test('inspector_panel: open da una URL 127.0.0.1 que sirve el panel, es idempotente y status la refleja; estado la informa', async () => {
  const [a, b] = InMemoryTransport.createLinkedPair();
  const server = createServer({ serial: `mcp-${n++}`, readOnly: true, verify: false });
  const c = new Client({ name: 't', version: '1' });
  await Promise.all([server.connect(a), c.connect(b)]);
  const call = async (name, args) => JSON.parse(text(await c.callTool({ name, arguments: args })));
  try {
    assert.deepEqual(await call('inspector_panel', { action: 'status' }), { open: false });
    assert.match((await call('inspector_help', { topic: 'estado' })).panel, /cerrado: ábrelo con inspector_panel/);
    const o = await call('inspector_panel', { action: 'open', port: 0 });
    assert.match(o.url, /^http:\/\/127\.0\.0\.1:\d+$/);
    assert.equal(o.readOnly, true);
    const page = await fetch(o.url + '/');
    assert.equal(page.status, 200);
    assert.match(await page.text(), /<script>/);
    assert.equal((await call('inspector_panel', { action: 'open' })).url, o.url);
    assert.equal((await call('inspector_panel', { action: 'status' })).url, o.url);
    assert.equal((await call('inspector_help', { topic: 'estado' })).panel, o.url);
  } finally { await server.panel.close(); }
});

test('inspector_capture get anota los byte[] con bytesKind/view y conserva bytes', async () => {
  const c = await connect();
  const b = Buffer.from('{"token":"abc"}');
  srv.replies = { 'capture-get': JSON.stringify({ id: 1, copies: [{ step: 'arg0', value: { bytes: b.toString('base64'), len: b.length, totalLen: b.length, truncated: false } }] }) };
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'get', id: 1 } })));
    const v = r.copies[0].value;
    assert.equal(v.bytesKind, 'json');
    assert.match(v.view, /token/);
    assert.equal(v.bytes, b.toString('base64'));
  } finally { delete srv.replies; }
});

test('inspector_capture get: tras recortar, la copia que sobrevive conserva bytes y trae bytesKind/view', async () => {
  const c = await connect();
  const b = Buffer.from('z'.repeat(12288));
  const v = { bytes: b.toString('base64'), len: b.length, totalLen: b.length, truncated: false };
  srv.replies = { 'capture-get': JSON.stringify({ id: 1, copies: [{ step: 'arg0', value: v }, { step: 'arg1', value: { ...v } }] }) };
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'get', id: 1 } })));
    assert.equal(r.copies.length, 1);
    assert.equal(r.copies[0].value.bytes, v.bytes);
    assert.equal(r.copies[0].value.bytesKind, 'utf8');
    assert.ok(r.copies[0].value.view);
  } finally { delete srv.replies; }
});

test('inspector_capture get: las vistas no desplazan las copias originales del tope de 24 KB', async () => {
  const c = await connect();
  const b = Buffer.from('a'.repeat(18200));
  srv.replies = { 'capture-get': JSON.stringify({ id: 1, copies: [{ step: 'arg0', value: { bytes: b.toString('base64'), len: b.length, totalLen: b.length, truncated: false } }] }) };
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'get', id: 1 } })));
    assert.equal(r.copies.length, 1);
    assert.equal(r.copies[0].value.bytes, b.toString('base64'));
  } finally { delete srv.replies; }
});

test('inspector_capture stack:false manda --no-stack; sin stack (o true) no lo manda', async () => {
  const c = await connect();
  const call = (a) => c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'set', method: 'A.b', ...a } });
  await call({ stack: false });
  assert.equal(srv.lines.at(-1), `capture ${PKG} A.b --no-stack`);
  await call({});
  assert.equal(srv.lines.at(-1), `capture ${PKG} A.b`);
  await call({ stack: true, off: true });
  assert.equal(srv.lines.at(-1), `capture ${PKG} A.b --off`);
  // por predicado: where + arm + stack:false se reenvía (antes se perdía y armaba con pila)
  await call({ method: undefined, where: { returns: '[B', inApp: true }, arm: true, stack: false });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --returns [B --in-app --arm --no-stack`);
  await call({ method: undefined, where: { returns: '[B', inApp: true }, arm: true });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --returns [B --in-app --arm`);
});

test('inspector_capture arma capture, captures y capture-get; set en solo lectura y combinaciones inválidas dan isError', async () => {
  const c = await connect();
  const call = (a) => c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, ...a } });
  await call({ action: 'set', method: 'com.x.S.login' });
  assert.equal(srv.lines.at(-1), `capture ${PKG} com.x.S.login`);
  await call({ action: 'set', method: 'com.x.S.login', sig: '(Ljava/lang/String;)V', depth: 5, this: false, args: false, ret: false, rate: 10 });
  assert.equal(srv.lines.at(-1), `capture ${PKG} com.x.S.login --sig %28Ljava%2Flang%2FString%3B%29V --depth 5 --no-this --no-args --no-ret --rate 10`);
  await call({ action: 'set', method: 'com.x.S.login', off: true });
  assert.equal(srv.lines.at(-1), `capture ${PKG} com.x.S.login --off`);
  await call({ action: 'list' });
  assert.equal(srv.lines.at(-1), `captures ${PKG} --session live`);
  await call({ action: 'list', session: 7, method: 'com.x.S.login', limit: 5, text: 'a b', before: 9 });
  assert.equal(srv.lines.at(-1), `captures ${PKG} --session 7 --method com.x.S.login --limit 5 --text a%20b --before 9`);
  await call({ action: 'list', after: 3 });
  assert.equal(srv.lines.at(-1), `captures ${PKG} --session live --after 3`);
  await call({ action: 'get', id: 12, session: 7 });
  assert.equal(srv.lines.at(-1), `capture-get ${PKG} 12 --session 7`);
  for (const bad of [{ action: 'set' }, { action: 'get' }, { action: 'list', before: 1 }, { action: 'list', text: 'x', after: 1 }, { action: 'list', limit: 201 }]) {
    assert.equal((await call(bad)).isError, true, JSON.stringify(bad));
  }
  await call({ action: 'set', where: { returns: '[B', inApp: true } });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --returns [B --in-app`);
  await call({ action: 'set', where: { returns: 'Ljava/lang/String;', inApp: true }, arm: true, from: 2, max: 10 });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --returns Ljava/lang/String; --in-app --arm --from 2 --max 10`);
  for (const bad of [{ where: { returns: '[B' } }, { where: { returns: '[B', inApp: false } }, { where: { returns: 'String', inApp: true } }, { method: 'a.B.c', where: { returns: '[B', inApp: true } }, { where: { inApp: true } }]) {
    assert.equal((await call({ action: 'set', ...bad })).isError, true, JSON.stringify(bad));
  }
  await call({ action: 'set', where: { declares: 'mkSumStrings', inApp: true }, arm: true });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --declares mkSumStrings --in-app --arm`);
  await call({ action: 'set', where: { declares: 'run', inApp: true } });
  assert.equal(srv.lines.at(-1), `capture ${PKG} --declares run --in-app`);
  for (const bad of [{ where: { returns: '[B', declares: 'm', inApp: true } }, { where: { declares: 'a.b', inApp: true } }, { where: { declares: 'm' } }, { method: 'a.B.c', where: { declares: 'm', inApp: true } }]) {
    assert.equal((await call({ action: 'set', ...bad })).isError, true, JSON.stringify(bad));
  }
  await call({ action: 'list', method: 'b' });  // #7: nombre ofuscado de 1 carácter
  assert.equal(srv.lines.at(-1), `captures ${PKG} --session live --method b`);
  assert.equal((await call({ action: 'set', method: 'b' })).isError, true);  // set exige Clase.método
  const ro = await connect({ readOnly: true });
  const before = srv.lines.length;
  assert.equal((await ro.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'set', method: 'a.B.c' } })).isError, true);
  assert.equal(srv.lines.length, before);
  await ro.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'list' } });
  assert.equal(srv.lines.at(-1), `captures ${PKG} --session live`);
});

test('state search sin coincidencias añade hint hacia el heap; con coincidencias o recortada no', async () => {
  const c = await connect();
  const search = async (reply) => {
    srv.dyn = (cmd) => (cmd === 'state-search' ? JSON.stringify(reply) : undefined);
    try { return JSON.parse(text(await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'search', text: 'zzz' } }))); } finally { srv.dyn = undefined; }
  };
  assert.match((await search({ matches: [], first: [], total: 0, truncated: false })).hint, /inspector_find_value where=heap/);
  assert.equal((await search({ matches: [], first: [], total: 0, truncated: true, scannedTo: 5 })).hint, undefined);
  assert.equal((await search({ matches: [{}], first: [], total: 1, truncated: false })).hint, undefined);
});

test('inspector_prefs e inspector_file arman sus líneas y son de solo lectura', async () => {
  const c = await connect({ readOnly: true });
  await c.callTool({ name: 'inspector_prefs', arguments: { pkg: PKG, name: 'p.xml' } });
  assert.equal(srv.lines.at(-1), `prefs ${PKG} p.xml`);
  await c.callTool({ name: 'inspector_file', arguments: { pkg: PKG, path: 'files/c.json', offset: 10, len: 64, enc: 'base64' } });
  assert.equal(srv.lines.at(-1), `read-file ${PKG} files/c.json --offset 10 --len 64 --enc base64`);
});

test('inspector_state from-view arma su línea; con watch en solo lectura da isError y sin watch pasa', async () => {
  const c = await connect();
  await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'from-view' } });
  assert.equal(srv.lines.at(-1), `state ${PKG} from-view`);
  await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'from-view', class: 'com.x.Lista', watch: true } });
  assert.equal(srv.lines.at(-1), `state ${PKG} from-view --class com.x.Lista --watch`);
  const ro = await connect({ readOnly: true });
  assert.equal((await ro.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'from-view', watch: true } })).isError, true);
  await ro.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'from-view' } });
  assert.equal(srv.lines.at(-1), `state ${PKG} from-view`);
});

test('inspector_help estado-en-vivo section 0 llega completa; un tema grande sin section trae sections y pista', async () => {
  const c = await connect({ serial: 'hlp-sec', verify: false });
  const sec = JSON.parse(text(await c.callTool({ name: 'inspector_help', arguments: { topic: 'estado-en-vivo', section: '0' } })));
  assert.ok(!sec.truncated, 'la sección 0 cabe');
  assert.match(sec.text, /^## 0\. Receta para agentes/);
  assert.match(sec.text, /No hay ninguna vigilancia X/); // fila del final de la sección
  assert.ok(sec.text.length > 5000);
  const byTitle = JSON.parse(text(await c.callTool({ name: 'inspector_help', arguments: { topic: 'estado-en-vivo', section: 'vigilar' } })));
  assert.match(byTitle.text, /^## 2\. Vigilar campos/);
  const big = JSON.parse(text(await c.callTool({ name: 'inspector_help', arguments: { topic: 'estado-en-vivo' } })));
  assert.equal(big.truncated, true);
  assert.ok(big.sections.some((s) => /^0\. Receta/.test(s)) && big.sections.length > 5);
  assert.match(big.hint, /section/);
  assert.ok(big.text.length > 5000, 'más que el recorte de 512');
  const bad = await c.callTool({ name: 'inspector_help', arguments: { topic: 'estado-en-vivo', section: 'zzz' } });
  assert.equal(bad.isError, true);
  assert.match(text(bad), /sección no encontrada/);
});

// Trozos al máximo permitido (peor caso de escapes) caben en 24 KB sin caer en {truncated, partial}
test('inspector_file / object read / state value: el máximo permitido por encoding cabe sin partial; pasarse da error de uso', async () => {
  const longPath = 'files/' + 'a'.repeat(290);
  const dataOf = (enc, n) => (enc === 'hex' ? 'ab'.repeat(n) : enc === 'base64' ? Buffer.alloc(n, 7).toString('base64') : '\u0001'.repeat(n)); // texto: byte de control = 6 caracteres
  srv.dyn = (cmd, t) => {
    const arg = (k) => t[t.indexOf(k) + 1];
    if (cmd === 'read-file') return JSON.stringify({ pkg: PKG, path: longPath, offset: 0, len: Number(arg('--len')), total: 99999, enc: arg('--enc'), data: dataOf(arg('--enc'), Number(arg('--len'))) });
    if (cmd === 'read') return JSON.stringify({ sessionId: 1, handle: 5, total: 99999, offset: 0, len: Number(arg('--len')), kind: 'string', encoding: arg('--enc') ?? 'text', chunk: dataOf(arg('--enc') ?? 'text', Number(arg('--len'))), more: true });
    if (cmd === 'state-value') return JSON.stringify({ sessionId: 1, seq: 3, total: 99999, offset: 0, len: Number(arg('--limit')), encoding: 'text', chunk: dataOf('text', Number(arg('--limit'))), more: true });
    return undefined;
  };
  try {
    const c = await connect();
    const fits = async (name, args, key) => {
      const r = await c.callTool({ name, arguments: args });
      assert.ok(!r.isError, text(r));
      assert.ok(Buffer.byteLength(text(r)) <= 24576, `${name} ${JSON.stringify(args)}: ${Buffer.byteLength(text(r))}`);
      const j = JSON.parse(text(r));
      assert.equal(j.partial, undefined, `${name} ${JSON.stringify(args)} cayó en partial`);
      assert.equal(j[key].length, dataOf(args.enc ?? 'text', args.len ?? args.limit).length); // el trozo llega entero
    };
    for (const [enc, len] of [['hex', 10240], ['base64', 15360], ['text', 4000]]) {
      await fits('inspector_file', { pkg: PKG, path: longPath, len, enc }, 'data');
      await fits('inspector_object', { pkg: PKG, ref: '5', action: 'read', len, enc }, 'chunk');
    }
    await fits('inspector_state', { pkg: PKG, action: 'value', seq: 3, limit: 4000 }, 'chunk');
    for (const args of [{ pkg: PKG, path: 'x', len: 10241, enc: 'hex' }, { pkg: PKG, path: 'x', len: 15361, enc: 'base64' }, { pkg: PKG, path: 'x', len: 4001, enc: 'text' }, { pkg: PKG, path: 'x', len: 4001 }]) {
      const e = await c.callTool({ name: 'inspector_file', arguments: args });
      assert.equal(e.isError, true, JSON.stringify(args)); assert.match(text(e), /máximo por trozo|<=15360/);
    }
    assert.equal((await c.callTool({ name: 'inspector_object', arguments: { pkg: PKG, ref: '5', action: 'read', len: 8000 } })).isError, true);
    assert.equal((await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'value', seq: 3, limit: 4001 } })).isError, true);
    // sin len, texto por defecto: el tope de 4000 evita el peor caso de 4096 controles
    await c.callTool({ name: 'inspector_file', arguments: { pkg: PKG, path: 'x' } });
    assert.equal(srv.lines.at(-1), `read-file ${PKG} x --len 4000`);
  } finally { srv.dyn = undefined; }
});

test('inspector_native_read: length 4096 (hex+ascii de peor caso) llega entero sin recorte a 512; 4097 se rechaza', async () => {
  srv.dyn = (cmd) => (cmd === 'native-read'
    ? JSON.stringify({ sessionId: 1, address: '0x7f00', length: 4096, module: 'libp.so+0x0', hex: Array(4096).fill('22').join(' '), ascii: '"'.repeat(4096) }) : undefined);
  try {
    const c = await connect();
    const r = await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, address: '0x7f00', length: 4096 } });
    const j = JSON.parse(text(r));
    assert.equal(j.partial, undefined);
    assert.equal(j.hex.length, 4096 * 3 - 1); assert.equal(j.ascii.length, 4096);
    assert.ok(Buffer.byteLength(text(r)) <= 24576);
    assert.equal((await c.callTool({ name: 'inspector_native_read', arguments: { pkg: PKG, address: '0x7f00', length: 4097 } })).isError, true);
  } finally { srv.dyn = undefined; }
});

test('inspector_screenshot base64: un PNG que no cabe da error claro (el archivo queda guardado)', async () => {
  const PNG = Buffer.alloc(15361, 5);
  srv.dyn = (cmd) => (cmd === 'snapshot' ? JSON.stringify({ id: 9, ts: 1, screen: 's', png: PNG.length, screenW: 1, screenH: 1, truncated: false, nodes: [] }) : cmd === 'shot' ? PNG : undefined);
  const rel = `shot-big-${process.pid}.png`;
  try {
    const c = await connect();
    const e = await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: rel, base64: true } });
    assert.equal(e.isError, true); assert.match(text(e), /no cabe en la respuesta.*guardado/);
    assert.equal(fs.statSync(rel).size, PNG.length);
    fs.rmSync(rel);
    const ok = JSON.parse(text(await c.callTool({ name: 'inspector_screenshot', arguments: { pkg: PKG, path: rel } })));
    assert.equal(ok.bytes, PNG.length); // sin base64 el tamaño no importa
  } finally { srv.dyn = undefined; fs.rmSync(rel, { force: true }); }
});

test('validación por acción: history limit <= 2000; capture sig <= 128 y method <= 200', async () => {
  const c = await connect();
  const h = await c.callTool({ name: 'inspector_state', arguments: { pkg: PKG, action: 'history', target: 'a.B.c', limit: 2001 } });
  assert.equal(h.isError, true); assert.match(text(h), /2000/);
  const before = srv.lines.length;
  assert.equal((await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'set', method: 'a.B.c', sig: 'x'.repeat(129) } })).isError, true);
  assert.equal((await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'set', method: 'a.' + 'b'.repeat(200) } })).isError, true);
  assert.equal(srv.lines.length, before); // ni llegaron al dispositivo
});

test('inspector_reconnect avisa notifications/tools/list_changed; el servidor lo declara; sin transporte no lanza', async () => {
  const { ToolListChangedNotificationSchema } = await import('@modelcontextprotocol/sdk/types.js');
  const c = await connect();
  assert.equal(c.getServerCapabilities().tools.listChanged, true);
  let got = 0;
  c.setNotificationHandler(ToolListChangedNotificationSchema, () => { got++; });
  await c.callTool({ name: 'inspector_reconnect', arguments: { pkg: PKG, pid: 1234 } });
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(got, 1);
  assert.doesNotThrow(() => createServer({ serial: 'mcp-nc' }).sendToolListChanged());
});

const goPage = (n) => ({ classes: Array.from({ length: n }, (_, i) => `go.Seq$Ref${String(i).padStart(4, '0')}${'x'.repeat(30)}`), scannedTo: 777 });

test('aviso Go: no fuerza recorte (respuesta que cabe sola no se compacta por el aviso)', async () => {
  let n = 100;
  while (Buffer.byteLength(JSON.stringify(goPage(n))) < 24 * 1024 - 300) n++;
  assert.ok(Buffer.byteLength(JSON.stringify(goPage(n))) <= 24 * 1024);
  srv.dyn = (cmd) => (cmd === 'classes' ? JSON.stringify(goPage(n)) : undefined);
  try {
    const r = JSON.parse(text(await (await connect()).callTool({ name: 'inspector_classes', arguments: { pkg: PKG, implements: 'a.B' } })));
    assert.equal(r.classes.length, n); assert.equal(r.scannedTo, 777); assert.equal(r.truncated, undefined); assert.equal(r.hint, undefined);
    srv.dyn = (cmd) => (cmd === 'classes' ? JSON.stringify(goPage(3)) : undefined);
    const s = JSON.parse(text(await (await connect()).callTool({ name: 'inspector_classes', arguments: { pkg: PKG, implements: 'a.B' } })));
    assert.match(s.hint, /inspector_call/);
  } finally { srv.dyn = undefined; }
});

test('aviso Go en --read-only: solo detección, sin receta de inspector_call', async () => {
  srv.dyn = (cmd) => (cmd === 'classes' ? JSON.stringify(goPage(3)) : undefined);
  try {
    const r = JSON.parse(text(await (await connect({ readOnly: true })).callTool({ name: 'inspector_classes', arguments: { pkg: PKG, implements: 'a.B' } })));
    assert.match(r.hint, /puede estar en Go/); assert.match(r.hint, /no está disponible/); assert.doesNotMatch(r.hint, /heap_find|relanza|--read-only|Receta/);
  } finally { srv.dyn = undefined; }
});

test('inspector_reconnect avisa list_changed también si ops.reconnect lanza síncrono', async () => {
  const { ToolListChangedNotificationSchema } = await import('@modelcontextprotocol/sdk/types.js');
  const c = await connect();
  let got = 0;
  c.setNotificationHandler(ToolListChangedNotificationSchema, () => { got++; });
  const r = await c.callTool({ name: 'inspector_reconnect', arguments: { pkg: 'paquete no válido!', pid: 1 } });
  await new Promise((x) => setTimeout(x, 30));
  assert.equal(r.isError, true); assert.match(text(r), /paquete no válido/);
  assert.equal(got, 1);
});

test('withGoHint: libgojni/libmg* o go.Seq/refnum añaden hint gomobile; sin Go o con hint previo, no', async () => {
  const { withGoHint } = await import('../lib/ops.js');
  for (const r of [{ modules: [{ name: 'libgojni.so' }] }, { modules: [{ name: 'libmgdemo.so' }] }, { classes: ['go.Seq$Ref'] }, { methods: ['incGoObjectRef'] }, { x: 'refnum' }]) {
    const h = withGoHint(r).hint;
    assert.match(h, /heap_find/); assert.match(h, /inspector_methods/); assert.match(h, /inspector_call/); assert.match(h, /Permitir llamar/);
  }
  assert.equal(withGoHint({ modules: [{ name: 'libc.so' }, { name: 'libmedia.so' }] }).hint, undefined);
  assert.equal(withGoHint({ modules: [{ name: 'libgojni.so' }], hint: 'previo' }).hint, 'previo');
  assert.equal(withGoHint('texto'), 'texto');
});

test('inspector_dex_dump: list manda dex-scan; sin outDir ni list es error; baja el dex y la sha cuadra', async () => {
  const c = await connect();
  const dex = Buffer.alloc(200, 7); dex.write('dex' + String.fromCharCode(10) + '035' + String.fromCharCode(0), 0, 'latin1'); dex.writeUInt32LE(200, 32);
  srv.dyn = (cmd, t) => cmd === 'dex-scan'
    ? JSON.stringify({ truncated: false, nextFrom: '0x0', dex: [{ address: '0x7000', size: 200, version: 35, checksumOk: true, fileBacked: false, region: '[anon:x]' }] })
    : cmd === 'native-read' ? JSON.stringify({ address: t[2], length: 200, b64: dex.toString('base64') }) : undefined;
  try {
    const l = JSON.parse(text(await c.callTool({ name: 'inspector_dex_dump', arguments: { pkg: PKG, list: true, all: true, from: '0x1000' } })));
    assert.equal(srv.lines.at(-1), `dex-scan ${PKG} --all --from 0x1000 --max 64`);
    assert.equal(l.files.length, 1);
    assert.equal((await c.callTool({ name: 'inspector_dex_dump', arguments: { pkg: PKG } })).isError, true);
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dexmcp-')); const old = process.cwd(); process.chdir(dir);
    try {
      const r = JSON.parse(text(await c.callTool({ name: 'inspector_dex_dump', arguments: { pkg: PKG, outDir: 'o' } })));
      assert.equal(r.files[0].sha256, crypto.createHash('sha256').update(dex).digest('hex'));
      assert.ok(fs.readFileSync('o/dex-7000.dex').equals(dex));
      assert.equal(srv.lines.at(-1), `native-read ${PKG} 0x7000 200 --b64`);
    } finally { process.chdir(old); fs.rmSync(dir, { recursive: true, force: true }); }
  } finally { delete srv.dyn; }
});

test('inspector_capture ops: línea capture-ops con bytes siempre, recomputed por node:crypto y bytes fuera salvo bytes:true', async () => {
  const c = await connect();
  const b64 = (s) => Buffer.from(s).toString('base64');
  const by = (s) => ({ len: s.length, totalLen: s.length, truncated: false, sha256: 'x', head: '', bytes: b64(s) });
  const hmac = crypto.createHmac('sha256', 'k').update('abc').digest();
  const mk = (out) => ({ id: 1, algorithm: 'HmacSHA256', open: false, input: by('abc'), key: by('k'), output: { len: 32, totalLen: 32, truncated: false, sha256: 'y', head: '', bytes: out.toString('base64') }, steps: [] });
  srv.replies = { 'capture-ops': JSON.stringify({ count: 2, truncated: false, next: 9, ops: [mk(hmac), mk(Buffer.alloc(32))], orphans: [] }) };
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', method: 'javax.crypto.Mac.doFinal', limit: 5, after: 3 } })));
    assert.equal(srv.lines.at(-1), `capture-ops ${PKG} --session live --method javax.crypto.Mac.doFinal --after 3 --limit 5 --bytes`);
    assert.deepEqual(r.ops.map((o) => o.recomputed), ['match', 'mismatch']);
    assert.equal(r.ops[0].input.bytes, undefined);
    const k = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', bytes: true } })));
    assert.equal(k.ops[0].input.bytes, b64('abc'));
  } finally { delete srv.replies; }
});

test('inspector_capture ops: una operación que no cabe sale marcada tooLarge y conserva el cursor', async () => {
  const c = await connect();
  srv.dyn = (cmd) => cmd !== 'capture-ops' ? undefined : JSON.stringify({ count: 1, truncated: true, next: 77, scannedTo: 77, orphans: [],
    ops: [{ id: 5, endId: 9, class: 'x.Y', open: false, steps: [], ...Object.fromEntries(Array.from({ length: 60 }, (_, i) => ['f' + i, 'y'.repeat(900)])) }] });  // sin listas que recortar: compact descartaría la op entera
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', limit: 1 } })));
    assert.equal(r.ops.length, 1); assert.equal(r.ops[0].tooLarge, true); assert.deepEqual(r.ops[0].steps, []); assert.equal(r.next, 77); assert.equal(r.truncated, true);
  } finally { delete srv.dyn; }
});

test('inspector_capture ops: una operación grande pero divisible conserva los pasos que caben y ambos cursores', async () => {
  const c = await connect();
  srv.dyn = (cmd) => cmd !== 'capture-ops' ? undefined : JSON.stringify({ count: 1, truncated: true, next: 77, scannedTo: 77, orphans: [],
    ops: [{ id: 5, endId: 9, class: 'x.Y', open: false, moreSteps: 30, steps: Array.from({ length: 50 }, (_, i) => ({ id: 5 + i, sig: 'x'.repeat(1000) })) }] });
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', limit: 1 } })));
    assert.equal(r.ops.length, 1); assert.ok(r.ops[0].steps.length > 0 && r.ops[0].steps.length < 50); assert.equal(r.ops[0].tooLarge, undefined); assert.equal(r.ops[0].moreSteps, 30 + 50 - r.ops[0].steps.length);
    assert.equal(r.next, 77); assert.equal(r.scannedTo, 77); assert.equal(r.truncated, true);
  } finally { delete srv.dyn; }
});

test('inspector_capture ops: la primera página compactada queda justo en 24 KiB y subir moreSteps no la deja sobredimensionada', async () => {
  const c = await connect();
  // 94 pasos con sig de 500 B (sobreviven al recorte de maxText=512): con recomputed:'n/a' compact() deja 47 pasos en EXACTAMENTE 24576 B con moreSteps 9;
  // moreSteps pasa a 56 (un dígito más) y sin ajustar el handler tendría que volver a compactar y perder la op
  const reply = JSON.stringify({ count: 1, truncated: true, next: 77, scannedTo: 77, orphans: [],
    ops: [{ id: 5, endId: 9, class: 'x.Y' + 'c'.repeat(25), open: false, moreSteps: 9, steps: Array.from({ length: 94 }, (_, i) => ({ id: 5 + i, sig: 'x'.repeat(500) })) }] });
  srv.dyn = (cmd) => cmd !== 'capture-ops' ? undefined : reply;
  // precondición: la fixture toca el límite exacto (si no, el test dejaría de cubrir el desborde por moreSteps)
  const first = compact(withRecompute(JSON.parse(reply), true)), len = (o) => Buffer.byteLength(JSON.stringify(o));
  assert.equal(len(first), LIMITS.maxResponseBytes);  // (a) la primera compactación cabe EXACTA
  first.ops[0].moreSteps = 9 + 94 - first.ops[0].steps.length;
  assert.equal(len(first), LIMITS.maxResponseBytes + 1);  // (b) actualizar solo moreSteps la deja una por encima
  try {
    const t = text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', limit: 1 } }));
    const r = JSON.parse(t);
    assert.ok(Buffer.byteLength(t) <= 24 * 1024, String(Buffer.byteLength(t)));
    assert.equal(r.ops.length, 1); assert.equal(r.next, 77); assert.equal(r.scannedTo, 77);
    assert.ok(r.ops[0].steps.length > 0 && r.ops[0].steps.length <= 47, String(r.ops[0].steps.length));
    assert.equal(r.ops[0].moreSteps, 9 + 94 - r.ops[0].steps.length);
  } finally { delete srv.dyn; }
});

test('inspector_capture ops: si no cabe repite con la mitad de limit y conserva el cursor del Inspector', async () => {
  const c = await connect();
  const op = (i) => ({ id: i, endId: i + 1, class: 'x.Y', open: false, steps: [{ id: i, sig: 'x'.repeat(2000) }] });
  const seen = [];
  srv.dyn = (cmd, t) => {
    if (cmd !== 'capture-ops') return undefined;
    const n = Number(t[t.indexOf('--limit') + 1]); seen.push(n);
    return JSON.stringify({ count: n, truncated: true, next: n * 10, scannedTo: n * 10, ops: Array.from({ length: n }, (_, i) => op(i + 1)), orphans: [] });
  };
  try {
    const r = JSON.parse(text(await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'ops', limit: 40 } })));
    assert.ok(seen.length > 1 && seen.at(-1) < 40, String(seen));
    assert.equal(r.next, seen.at(-1) * 10);  // el cursor es el del Inspector para ese limit, no el id de una op
    assert.equal(r.ops.length, seen.at(-1));
  } finally { delete srv.dyn; }
});

test('inspector_analysis: cada acción arma su línea del socket y valida sus parámetros', async () => {
  const c = await connect({ readOnly: true });
  const call = (arguments_) => c.callTool({ name: 'inspector_analysis', arguments: { pkg: PKG, ...arguments_ } });
  const from = srv.lines.length;
  for (const a of [
    { action: 'profile', session: 3, tid: 77, top: 5, appOnly: true }, { action: 'profile' }, { action: 'jank' }, { action: 'taps', session: 'live' },
    { action: 'tap', session: 3, n: 0 }, { action: 'follow', session: 3, hash: 1234567 },
    { action: 'follow', method: 'com.example.app.net.ApiClient.login', ret: true }, { action: 'exceptions', session: 2 },
  ]) assert.ok(!(await call(a)).isError, JSON.stringify(a));
  assert.deepEqual(srv.lines.slice(from).filter((l) => l !== "apps"), [
    `profile ${PKG} 3 --tid 77 --top 5 --app`, `profile ${PKG} live`, `jank ${PKG} live`, `taps ${PKG} live`,
    `tap ${PKG} 3 0`, `follow ${PKG} 3 1234567`, `follow ${PKG} live --method com.example.app.net.ApiClient.login --ret`, `exceptions ${PKG} 2`]);
  const bad = async (a) => { const r = await call(a).catch(() => ({ isError: true })); return r.isError === true; };
  assert.ok(await bad({ action: 'tap' }));
  assert.ok(await bad({ action: 'profile', top: 201 }));
  assert.ok(await bad({ action: 'profile', tid: 0 }));
  assert.ok(await bad({ action: 'follow' }));
  assert.ok(await bad({ action: 'follow', hash: 1, method: 'a.B.c', ret: true }));
  assert.ok(await bad({ action: 'follow', method: 'a.B.c' }));
  assert.ok(await bad({ action: 'follow', method: 'a b', ret: true }));
});

test('inspector_heap_stats: histo, statics y alloc arman su línea y validan', async () => {
  const c = await connect({ readOnly: true });
  const call = (a) => c.callTool({ name: 'inspector_heap_stats', arguments: { pkg: PKG, ...a } });
  const from = srv.lines.length;
  for (const a of [{ action: 'histo' }, { action: 'histo', top: 5000 }, { action: 'statics', class: 'com.example.app.Config', field: 2 },
    { action: 'statics', class: 'com.example.app.Config' }, { action: 'alloc', seconds: 1 }, { action: 'alloc', seconds: 60, every: 1 }]) assert.ok(!(await call(a)).isError, JSON.stringify(a));
  assert.deepEqual(srv.lines.slice(from).filter((l) => l !== "apps"), [`heap-histo ${PKG}`, `heap-histo ${PKG} --top 5000`, `statics ${PKG} com.example.app.Config --field 2`,
    `statics ${PKG} com.example.app.Config`, `alloc ${PKG} 1`, `alloc ${PKG} 60 --every 1`]);
  const bad = async (a) => { const r = await call(a).catch(() => ({ isError: true })); return r.isError === true; };
  assert.ok(await bad({ action: 'histo', top: 5001 }));
  assert.ok(await bad({ action: 'statics' }));
  assert.ok(await bad({ action: 'alloc' }));
  assert.ok(await bad({ action: 'alloc', seconds: 61 }));
  assert.ok(await bad({ action: 'alloc', seconds: 5, every: 65537 }));
});

test('inspector_stop: existe en --read-only (como inspector_launch) y rechaza un paquete no válido', async () => {
  const c = await connect({ readOnly: true });
  const t = (await c.listTools()).tools.find((x) => x.name === 'inspector_stop');
  assert.equal(t.annotations.readOnlyHint, false);
  const r = await c.callTool({ name: 'inspector_stop', arguments: { pkg: 'paquete no válido!' } }).catch(() => ({ isError: true }));
  assert.equal(r.isError, true);
});
