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
