import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { createServer } from '../bin/mcp.js';
import { close } from '../lib/transport.js';
import { armAndLaunch } from '../lib/ops.js';

const PKG = 'com.lordmacu.fixture';
let srv, n = 0;
before(async () => {
  srv = await startFakeServer();
  process.env.ADB_PATH = makeFakeAdb(srv.port).path;
});
after(async () => { await close(); await srv.close(); });

async function connect(opts = {}) {
  const [a, b] = InMemoryTransport.createLinkedPair();
  const server = createServer({ serial: `arm-${n++}`, ...opts });
  const client = new Client({ name: 't', version: '1' });
  await Promise.all([server.connect(a), client.connect(b)]);
  return client;
}
const text = (r) => r.content[0].text;

test('armAndLaunch se para al primer error sin relanzar', async () => {
  const lines = [];
  const ask = async (r) => {
    lines.push(r.line);
    if (r.line.includes('a.B.bad')) throw new Error('clase inválida');
    return { cleared: 1, applied: 'relaunch', state: 'guardada' };
  };
  const out = await armAndLaunch(ask, 'com.x.y', { captures: [{ method: 'a.B.ok' }, { method: 'a.B.bad' }, { method: 'a.B.never' }], resetCaptures: true, launch: {}, waitSeconds: 5 });
  assert.equal(out.launched, false);
  assert.equal(out.cleared, 1);
  assert.deepEqual(out.steps.map((s) => s.error ?? s.state), ['guardada', 'clase inválida']);
  assert.ok(!lines.some((l) => l.startsWith('launch') || l.includes('never')));
});

test('armAndLaunch trata outOfLimit>0 y reason como fallo de paso y no relanza', async () => {
  for (const reply of [{ outOfLimit: 2, applied: 'relaunch' }, { reason: 'La clase no tiene ese método', applied: 'relaunch' }]) {
    const lines = [];
    const out = await armAndLaunch(async (r) => { lines.push(r.line); return reply; }, 'com.x.y', { captures: [{ method: 'a.B.c' }, { method: 'a.B.d' }], launch: {}, waitSeconds: 5 });
    assert.equal(out.launched, false);
    assert.ok(out.steps[0].error);
    assert.equal(out.steps.length, 1);
    assert.ok(!lines.some((l) => l.startsWith('launch') || l.includes('a.B.d')));
  }
});

test('inspector_launch con captures: clear -> set xN -> sessions/launch -> set otra vez; --read-only lo rechaza', async () => {
  const c = await connect();
  const ses = (...l) => JSON.stringify(l.map(([id, e]) => ({ id, name: 'x', startedAt: 1, endedAt: e ?? null })));
  let polls = 0;
  srv.dyn = (cmd, t) => (cmd === 'sessions' ? (polls++ < 1 ? ses([3, 4]) : ses([3, 4], [7]))
    : cmd === 'capture' ? JSON.stringify(t.includes('--clear') ? { cleared: 2, applied: 'relaunch' } : { applied: 'relaunch', state: 'guardada', reason: '' }) : undefined);
  const from = srv.lines.length;
  try {
    const r = await c.callTool({ name: 'inspector_launch', arguments: { pkg: PKG, trace: true, resetCaptures: true, waitSeconds: 5,
      captures: [{ method: 'a.B.c' }, { method: 'a.B.d', depth: 2, args: false }] } });
    assert.ok(!r.isError, text(r));
    const j = JSON.parse(text(r));
    assert.equal(j.cleared, 2); assert.equal(j.launched, true); assert.equal(j.launch.sessionId, 7); assert.equal(j.steps.length, 2);
    const ls = srv.lines.slice(from).filter((l) => !l.startsWith('apps'));  // `apps` = sondeo previo del primer pedido
    assert.deepEqual(ls.slice(0, 4), [`capture ${PKG} --clear`, `capture ${PKG} a.B.c`, `capture ${PKG} a.B.d --depth 2 --no-args`, `sessions ${PKG}`]);
    assert.ok(ls.some((l) => l.startsWith(`launch ${PKG} 1`)));
    assert.deepEqual(ls.slice(-2), [`capture ${PKG} a.B.c`, `capture ${PKG} a.B.d --depth 2 --no-args`]);
    const ro = await (await connect({ readOnly: true })).callTool({ name: 'inspector_launch', arguments: { pkg: PKG, captures: [{ method: 'a.B.c' }] } });
    assert.equal(ro.isError, true);
    assert.match(text(ro), /solo lectura/);
  } finally { srv.dyn = undefined; }
});

test('inspector_capture clear y diff: líneas y solo lectura', async () => {
  const c = await connect();
  const r = await c.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'clear' } });
  assert.ok(!r.isError, text(r));
  assert.equal(srv.lines.at(-1), `capture ${PKG} --clear`);
  const ro = await connect({ readOnly: true });
  assert.equal((await ro.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'clear' } })).isError, true);
  srv.dyn = (cmd) => (cmd === 'captures' ? JSON.stringify({ captures: [], next: null }) : undefined);
  try {
    const d = await ro.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'diff', method: 'a.B.c' } });
    assert.ok(!d.isError, text(d));
    assert.equal(JSON.parse(text(d)).calls, 0);
    assert.equal(srv.lines.at(-1), `captures ${PKG} --session live --method a.B.c --limit 200 --after 0`);
    assert.equal((await ro.callTool({ name: 'inspector_capture', arguments: { pkg: PKG, action: 'diff', method: 'a.B.c', limit: 1 } })).isError, true);
  } finally { srv.dyn = undefined; }
});

test('inspector_analyze con apkPath en --read-only: rechazado sin tocar el dispositivo', async () => {
  const from = srv.lines.length;
  const r = await (await connect({ readOnly: true })).callTool({ name: 'inspector_analyze', arguments: { apkPath: '/x/a.apk' } });
  assert.equal(r.isError, true);
  assert.match(text(r), /--read-only/);
  assert.ok(!srv.lines.slice(from).some((l) => l.startsWith('launch')));
});
