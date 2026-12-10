import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { compact, LIMITS, MARK } from '../lib/compact.js';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { createServer } from '../bin/mcp.js';
import { close } from '../lib/transport.js';

const bytes = (v) => Buffer.byteLength(JSON.stringify(v));

test('Review Focus 4: respuesta de 1 MB recortada a ≤ 24 KB', () => {
  const events = Array.from({ length: 50_000 }, (_, i) => ({ seq: i + 1, method: 'a.B.c', args: 'x'.repeat(20) }));
  const r = compact({ events, next: 50_001, body: 'z'.repeat(1 << 20) });
  assert.equal(r.truncated, true);
  assert.ok(bytes(r) <= 24576, String(bytes(r)));
  assert.ok(r.events.length > 0 && r.events.length < 50_000);
  assert.equal(r.next, r.events.at(-1).seq); // sigue por donde se cortó
});

test('native-find: al recortar hits, scannedTo = dirección del primer hit omitido (after inclusivo)', () => {
  const hits = Array.from({ length: 400 }, (_, i) => ({ module: null, address: '0x' + (0x7000 + i * 0x10).toString(16), patternOffset: 16, hex: 'ab '.repeat(40), ascii: 'x'.repeat(40) }));
  const r = compact({ sessionId: 1, truncated: true, scannedBytes: 99, scannedTo: '0xffff', hits });
  assert.equal(r.truncated, true);
  assert.ok(r.hits.length > 0 && r.hits.length < 400);
  assert.equal(r.scannedTo, '0x' + (0x7000 + r.hits.length * 0x10).toString(16));
  assert.ok(!r.hint);
});

test('native-find: con scannedTo null (agente sin rango) el recorte no inventa cursor', () => {
  const hits = Array.from({ length: 400 }, (_, i) => ({ module: null, address: '0x' + (0x7000 + i * 0x10).toString(16), patternOffset: 16, hex: 'ab '.repeat(40), ascii: 'x'.repeat(40) }));
  const r = compact({ sessionId: 1, truncated: false, scannedBytes: 99, scannedTo: null, hits });
  assert.equal(r.truncated, true);
  assert.equal(r.scannedTo, null);
  assert.match(r.hint, /max menor/);
});

test('textos recortados a 512 con marca; los cuerpos a 8 KB', () => {
  const r = compact({ a: 'x'.repeat(2000), requestBody: 'y'.repeat(20_000), corto: 'ok' });
  assert.equal(r.a, 'x'.repeat(512) + MARK);
  assert.equal(r.requestBody.length, LIMITS.maxBody + MARK.length);
  assert.equal(r.corto, 'ok');
  assert.equal(r.truncated, true);
});

test('volcado nhook: el escalar tras un deref de 256 B no se recorta a 512 (x0:256,x24)', () => {
  const text = 'x0=0x7f00=[' + 'ab'.repeat(256) + '] x24=0x1f4';
  const r = compact({ events: [{ seq: 1, category: 'nhook', name: 'nhook#0', text }], next: 2 });
  assert.equal(r.events[0].text, text);
  assert.equal(r.truncated, undefined);
});

test('lo pequeño pasa intacto, sin truncated', () => {
  assert.deepEqual(compact({ events: [{ seq: 1 }], next: 2 }), { events: [{ seq: 1 }], next: 2 });
});

let srv;
before(async () => { srv = await startFakeServer(); process.env.ADB_PATH = makeFakeAdb(srv.port).path; });
after(async () => { await close(); await srv.close(); });

test('Review Focus 4: next pide la página siguiente', async () => {
  const [a, b] = InMemoryTransport.createLinkedPair();
  const client = new Client({ name: 't', version: '1' });
  await Promise.all([createServer({ serial: 'compact-1' }).connect(a), client.connect(b)]);
  const r1 = JSON.parse((await client.callTool({ name: 'inspector_trace', arguments: { pkg: 'com.lordmacu.fixture' } })).content[0].text);
  assert.equal(srv.lines.at(-1), 'trace com.lordmacu.fixture live --limit 200');
  await client.callTool({ name: 'inspector_trace', arguments: { pkg: 'com.lordmacu.fixture', after: r1.next } });
  assert.equal(srv.lines.at(-1), `trace com.lordmacu.fixture live --after ${r1.next} --limit 200`);
});

test('sin listas: comillas y multibyte caben en 24 KB medidos en bytes, con truncated dentro', () => {
  const quotes = {}; const multi = {};
  for (let i = 0; i < 100; i++) { quotes['k' + i] = '"'.repeat(500); multi['k' + i] = 'ñ€😀'.repeat(150); }
  for (const o of [quotes, multi, { a: quotes, b: multi }]) {
    const r = compact(o);
    assert.equal(r.truncated, true);
    assert.ok(bytes(r) <= 24576, String(bytes(r)));
  }
});

test('una lista de un solo elemento enorme también se recorta', () => {
  const big = {}; for (let i = 0; i < 100; i++) big['k' + i] = 'y'.repeat(500);
  const r = compact({ items: [big] });
  assert.ok(bytes(r) <= 24576);
  assert.equal(r.truncated, true);
});

test('I1: chunk/data/base64 no se recortan por maxText; si el total no cabe se marca truncated sin chunk cortado', () => {
  for (const k of ['chunk', 'data', 'base64']) {
    const r = compact({ total: 9000, more: true, [k]: 'A'.repeat(4096) });
    assert.equal(r[k].length, 4096, k);
    assert.equal(r.truncated, undefined, k);
  }
  const big = compact({ more: true, chunk: 'A'.repeat(40_000) });
  assert.equal(big.truncated, true);
  assert.equal(big.chunk, undefined); // no queda un chunk cortado que se pagine como completo
});

test('capturas: next sigue en el id de la última fila conservada (filas con id, sin seq)', () => {
  const captures = Array.from({ length: 200 }, (_, i) => ({ id: i + 1, method: 'a.B.c', summary: 'x'.repeat(400) }));
  const r = compact({ count: 200, truncated: true, next: 200, captures });
  assert.ok(bytes(r) <= 24576 && r.captures.length < 200);
  assert.equal(r.next, r.captures.at(-1).id);
  assert.equal(r.count, r.captures.length);
  assert.equal(r.truncated, true);
});

test('red: requests son las últimas N (takeLast) y net no pagina: se conservan las más nuevas y next queda', () => {
  const requests = Array.from({ length: 300 }, (_, i) => ({ id: i + 1, method: 'GET', url: 'https://x/' + 'p'.repeat(200) }));
  const r = compact({ requests, next: 300 });
  assert.ok(bytes(r) <= 24576 && r.requests.length < 300);
  assert.equal(r.requests.at(-1).id, 300);
  assert.equal(r.next, 300);
  assert.equal(r.truncated, true);
  const one = compact({ requests: [{ id: 1, headers: Array.from({ length: 2000 }, () => 'h'.repeat(100)) }], next: 1 });  // un solo elemento enorme: termina
  assert.ok(bytes(one) <= 24576);
});

test('state search: scannedTo retrocede al seq de la última coincidencia conservada y truncated queda true', () => {
  const matches = Array.from({ length: 200 }, (_, i) => ({ seq: (i + 1) * 10, value: 'v'.repeat(300) }));
  const r = compact({ matches, first: [{ id: 'a', seq: 10 }, { id: 'b', seq: 2000 }], total: 200, truncated: false, scannedTo: 5000 });
  assert.ok(r.matches.length < 200);
  assert.equal(r.truncated, true);
  assert.equal(r.scannedTo, r.matches.at(-1).seq);
  assert.equal(r.total, r.matches.length);  // total y first del tramo devuelto
  assert.deepEqual(r.first.map((f) => f.id), ['a']);
});

test('heap hits recortados: scannedTo (objetos del heap, no ligado a los hits) se quita y la pista dice que no se reanuda', () => {
  const hits = Array.from({ length: 50 }, (_, i) => ({ handle: i + 1, offset: i, excerpt: 'e'.repeat(500), retainers: ['r'.repeat(500), 'r'.repeat(500)] }));
  const r = compact({ origin: {}, heap: { total: 50, truncated: true, scannedTo: 123456, hits, hint: 'sigue con after=123456' } });
  assert.ok(r.heap.hits.length < 50);
  assert.equal(r.heap.scannedTo, undefined);
  assert.match(r.heap.hint, /recortada|no se puede reanudar/);
  assert.ok(!/after=123456/.test(r.heap.hint));
});

test('bytes (byte[] de capture-get) no se recorta a 512: el base64 sigue entero', () => {
  const b64 = 'QUJD'.repeat(400);
  assert.equal(compact({ value: { bytes: b64 } }).value.bytes, b64);
});

test('classes recortadas: scannedTo se quita y la pista manda repetir con un max menor', () => {
  const classes = Array.from({ length: 100 }, (_, i) => ({ class: `a.B${i}`, super: 'java.lang.Object', interfaces: [], methods: [{ name: 'm', sig: 'x'.repeat(400) }] }));
  const r = compact({ total: 100, truncated: false, scannedTo: 100, classes });
  assert.ok(r.classes.length < 100);
  assert.equal(r.scannedTo, undefined);
  assert.match(r.hint, /max menor/);
});

test('methods-live: al recortar una página de métodos, next retrocede al id del último conservado', () => {
  const methods = Array.from({ length: 400 }, (_, i) => ({ id: i + 1, class: `La/B${i};`, name: 'm', sig: '(' + 'I'.repeat(60) + ')V' }));
  const r = compact({ sessionId: 1, live: true, next: 400, methods });
  assert.ok(bytes(r) <= LIMITS.maxResponseBytes);
  assert.equal(r.truncated, true);
  assert.ok(r.methods.length < 400);
  assert.equal(r.next, r.methods.at(-1).id);
  assert.ok(r.next < 400);
});
