import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { Readable } from 'node:stream';
import { query, forwardPort, close, InspectorError } from '../lib/transport.js';

let srv, adb;
before(async () => {
  srv = await startFakeServer({ readTimeoutMs: 400 });
  adb = makeFakeAdb(srv.port);
  process.env.ADB_PATH = adb.path;
});
after(() => srv.close());
const q = (line, o = {}) => query(line, { port: srv.port, ...o });
const fails = async (p, code, re) => assert.rejects(p, (e) => e instanceof InspectorError && e.code === code && (!re || re.test(e.message)));

test('ok con cuerpo JSON', async () => {
  const r = await q('screen com.lordmacu.fixture');
  assert.equal(r.pkg, 'com.lordmacu.fixture');
  assert.equal(srv.lines.at(-1), 'screen com.lordmacu.fixture');
});

test('err da InspectorError con el mensaje (código 4)', async () => {
  await fails(q('screen no-es-paquete'), 4, /^pedido no válido$/);
});

test('cuerpo de largo declarado (mapping) llega entero', async () => {
  const body = Buffer.from('a.B -> x.y:\n'.repeat(500));
  const r = await q(`mapping com.lordmacu.fixture 1.0 ${body.length}`, { body });
  assert.equal(r.version, '1.0');
  assert.deepEqual(srv.bodies.at(-1), body);
});

test('EOF sin bytes da código 3 con el mensaje de accesibilidad', async () => {
  srv.mode = 'eof';
  try { await fails(q('ui com.lordmacu.fixture'), 3, /accesibilidad/); } finally { srv.mode = 'normal'; }
});

test('quinta conexión: ocupado se reintenta y luego código 3', async () => {
  for (let i = 0; i < 100 && srv.active !== 0; i++) await new Promise((r) => setTimeout(r, 20));
  const held = await Promise.all([1, 2, 3, 4].map(() => new Promise((res) => { const s = net.connect(srv.port, '127.0.0.1', () => res(s)); })));
  await new Promise((r) => setTimeout(r, 50));
  const before = srv.conns;
  try {
    await fails(q('apps'), 3, /ocupado/);
    assert.equal(srv.conns - before, 4, '1 intento + 3 reintentos');
  } finally { held.forEach((s) => s.destroy()); await new Promise((r) => setTimeout(r, 50)); }
});

test('línea de 4096 bytes da código 2 sin conectar', async () => {
  const n = srv.conns;
  await fails(q('x'.repeat(4096)), 2);
  assert.equal(srv.conns, n);
});

test('respuesta parcial da código 3', async () => {
  srv.mode = 'partial';
  try { await fails(q('screen com.lordmacu.fixture'), 3, /incompleta/); } finally { srv.mode = 'normal'; }
});

test('tiempo máximo cierra y da código 3', async () => {
  srv.mode = 'slow'; srv.ms = 2000;
  try { await fails(q('screen com.lordmacu.fixture', { timeoutMs: 150 }), 3, /tiempo/); } finally { srv.mode = 'normal'; }
});

test('forwardPort cachea por serie', async () => {
  const antes = adb.log().filter((l) => l.includes('forward') && !l.includes('--remove')).length;
  assert.equal(await forwardPort('serie-a'), srv.port);
  assert.equal(await forwardPort('serie-a'), srv.port);
  await forwardPort('serie-b');
  const l = adb.log().filter((x) => x.includes('forward') && !x.includes('--remove'));
  assert.equal(l.length - antes, 2);
  assert.ok(l.includes('-s serie-a forward tcp:0 localabstract:inspector.app'));
});

test('puerto cacheado muerto: se descarta y se reintenta una vez con un forward nuevo', async () => {
  const viejo = await startFakeServer();
  const adbViejo = makeFakeAdb(viejo.port);
  const prev = process.env.ADB_PATH;
  process.env.ADB_PATH = adbViejo.path;
  assert.equal(await forwardPort('stale'), viejo.port);
  await viejo.close();
  process.env.ADB_PATH = prev;
  const r = await query('screen com.lordmacu.fixture', { serial: 'stale' });
  assert.equal(r.pkg, 'com.lordmacu.fixture');
  assert.equal(await forwardPort('stale'), srv.port);
});

test('adb que escribe ruido antes del puerto: vale la última línea', async () => {
  process.env.FAKE_NOISE = '1';
  try { assert.equal(await forwardPort('ruido'), srv.port); } finally { delete process.env.FAKE_NOISE; }
});

test('close() quita los forward de este proceso', async () => {
  await forwardPort('para-cerrar');
  await close();
  assert.ok(adb.log().includes(`-s para-cerrar forward --remove tcp:${srv.port}`));
});

test('uid no admitido: cierre sin bytes (código 3)', async () => {
  srv.peerUid = 10999;
  try { await fails(q('apps'), 3, /accesibilidad/); } finally { srv.peerUid = 2000; }
});

test('línea de 600 bytes: hoy el servidor la cierra sin responder (código 3)', async () => {
  const n = srv.lines.length;
  await fails(q('screen ' + 'a'.repeat(600)), 3, /accesibilidad/);
  assert.equal(srv.lines.length, n);
});

test('timeoutMs es un plazo total, también con reintentos por ocupado', async () => {
  for (let i = 0; i < 100 && srv.active !== 0; i++) await new Promise((r) => setTimeout(r, 20));
  const held = await Promise.all([1, 2, 3, 4].map(() => new Promise((res) => { const s = net.connect(srv.port, '127.0.0.1', () => res(s)); })));
  for (let i = 0; i < 50 && srv.active < 4; i++) await new Promise((r) => setTimeout(r, 20));
  const t0 = Date.now();
  try { await fails(q('apps', { timeoutMs: 350 }), 3, /tiempo/); assert.ok(Date.now() - t0 < 560); }
  finally { held.forEach((s) => s.destroy()); await new Promise((r) => setTimeout(r, 50)); }
});

test('cuerpo como stream se lee entero y llega completo', async () => {
  const body = Buffer.from('x'.repeat(3000));
  const r = await q(`mapping com.lordmacu.fixture 1.0%2B2 ${body.length}`, { body: Readable.from([body.subarray(0, 1000), body.subarray(1000)]) });
  assert.equal(r.version, '1.0');
  assert.deepEqual(srv.bodies.at(-1), body);
});

// ---- dispositivos: listDevices / resolveSerial (adb falso con FAKE_DEVICES) ----
async function withEnv(vars, fn) {
  const prev = Object.fromEntries(Object.keys(vars).map((k) => [k, process.env[k]]));
  for (const [k, v] of Object.entries(vars)) { if (v === undefined) delete process.env[k]; else process.env[k] = v; }
  try { return await fn(); } finally { for (const [k, v] of Object.entries(prev)) { if (v === undefined) delete process.env[k]; else process.env[k] = v; } }
}

test('listDevices parsea adb devices -l', async () => {
  const { listDevices } = await import('../lib/transport.js');
  const d = await withEnv({ FAKE_DEVICES: 'SERIAL device M2101K7AG;emulator-5556 device sdk_gphone64' }, () => listDevices());
  assert.deepEqual(d, [
    { serial: 'SERIAL', state: 'device', model: 'M2101K7AG', kind: 'físico' },
    { serial: 'emulator-5556', state: 'device', model: 'sdk_gphone64', kind: 'emulador' },
  ]);
});

test('resolveSerial usa el explícito sin llamar a adb', async () => {
  const { resolveSerial } = await import('../lib/transport.js');
  const before = adb.log().length;
  assert.equal(await withEnv({ FAKE_DEVICES: 'a device X;b device Y' }, () => resolveSerial('zz')), 'zz');
  assert.equal(adb.log().length, before);
});

test('resolveSerial usa ANDROID_SERIAL', async () => {
  const { resolveSerial } = await import('../lib/transport.js');
  assert.equal(await withEnv({ ANDROID_SERIAL: 'env-1', FAKE_DEVICES: 'a device X;b device Y' }, () => resolveSerial()), 'env-1');
});

test('resolveSerial elige el único conectado (ignora unauthorized)', async () => {
  const { resolveSerial } = await import('../lib/transport.js');
  assert.equal(await withEnv({ ANDROID_SERIAL: undefined, FAKE_DEVICES: 'a device X;b unauthorized' }, () => resolveSerial()), 'a');
});

test('resolveSerial con varios lanza código 2 nombrando ambos', async () => {
  const { resolveSerial } = await import('../lib/transport.js');
  await withEnv({ ANDROID_SERIAL: undefined, FAKE_DEVICES: 'a device X;b device Y' },
    () => fails(resolveSerial(), 2, /a \(X\).*b \(Y\)/));
});

test('resolveSerial sin dispositivos lanza código 3', async () => {
  const { resolveSerial } = await import('../lib/transport.js');
  await withEnv({ ANDROID_SERIAL: undefined, FAKE_DEVICES: '' }, () => fails(resolveSerial(), 3, /no hay ningún dispositivo/));
});
