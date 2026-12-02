import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { main } from '../bin/inspector.js';

let srv, adb;
before(async () => {
  srv = await startFakeServer();
  adb = makeFakeAdb(srv.port);
  process.env.ADB_PATH = adb.path;
  delete process.env.ANDROID_SERIAL;
});
after(() => srv.close());

let n = 0;
// serie distinta por corrida: forwardPort cachea por serie
async function run(...argv) {
  const out = [];
  const code = await main(['--serial', `cli-${n++}`, ...argv], (s) => out.push(s));
  return { code, out: out.join('\n') };
}
const NV = '--no-verify-peer';
const PKG = 'com.lordmacu.fixture';

test('call separa nombre y argumentos JSON', async () => {
  const r = await run(NV, 'call', PKG, 'com.lordmacu.fixture.api.Calculadora.sumar(2,3)');
  assert.equal(r.code, 0);
  assert.equal(JSON.parse(r.out).value, 5);
  assert.equal(srv.lines.at(-1), `call ${PKG} com.lordmacu.fixture.api.Calculadora.sumar [2,3]`);
  await run(NV, 'call', PKG, 'a.B.c("x y", 1)', '--on', '#12', '--on-main', '--timeout', '3');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c "[\\"x y\\", 1]" --on #12 --on-main --timeout 3`);
});

test('break set arma la línea bp', async () => {
  const r = await run(NV, 'break', PKG, 'set', 'com.lordmacu.fixture.Main.onCreate');
  assert.equal(r.code, 0);
  assert.equal(srv.lines.at(-1), `bp ${PKG} set com.lordmacu.fixture.Main.onCreate`);
});

test('error de uso sale con 2', async () => {
  for (const argv of [[], ['nada'], ['screen'], ['screen', 'no-es-paquete'], ['call', PKG, 'sinparentesis'], ['call', PKG, 'a.B.c(1,']]) {
    const r = await run(NV, ...argv);
    assert.equal(r.code, 2, argv.join(' '));
    assert.ok(JSON.parse(r.out).error);
  }
});

test('error de la app sale con 4 y JSON {error}', async () => {
  const r = await run(NV, 'screen', 'com.lordmacu.ausente');
  assert.equal(r.code, 4);
  assert.deepEqual(JSON.parse(r.out), { error: 'no hay sesiones de com.lordmacu.ausente' });
});

test('--human imprime texto', async () => {
  const r = await run(NV, '--human', 'screen', PKG);
  assert.equal(r.code, 0);
  assert.match(r.out, /^pkg: com\.lordmacu\.fixture$/m);
  assert.match(r.out, /^current:\n {2}0:\n {4}kind: activity$/m);
});

test('comando que el Inspector aún no soporta: mensaje claro', async () => {
  srv.unsupported.add('summary');
  try {
    const r = await run(NV, 'summary', PKG);
    assert.equal(r.code, 4);
    assert.equal(JSON.parse(r.out).error, 'esta versión del Inspector no soporta summary');
  } finally { srv.unsupported.delete('summary'); }
});

test('find-value por defecto busca en origen, heap y capturas', async () => {
  const r = await run(NV, 'find-value', PKG, 'hola mundo');
  assert.deepEqual(Object.keys(JSON.parse(r.out)), ['origin', 'heap', 'captures']);
  assert.deepEqual(srv.lines.slice(-3), [`find-value ${PKG} "hola mundo"`, `heap-text ${PKG} "hola mundo"`, `captures ${PKG} --text "hola mundo"`]);
  srv.unsupported.add('heap-text');
  try {
    const u = JSON.parse((await run(NV, 'find-value', PKG, 'x')).out);
    assert.match(u.heap.unavailable, /no soporta heap-text/);
    assert.ok(u.origin.matches);
  } finally { srv.unsupported.delete('heap-text'); }
});

test('trace, launch y net arman sus líneas', async () => {
  await run(NV, 'trace', PKG, '--limit', '5', '--after', '9', '--include', 'com.a', '--since', '2');
  assert.equal(srv.lines.at(-1), `trace ${PKG} live --after 9 --limit 5 --since-ms 2000 --include com.a`);
  await run(NV, 'launch', PKG, '--trace');
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1`);
  await run(NV, 'net', PKG, '--url', '/hello');
  assert.equal(srv.lines.at(-1), `net ${PKG} live --url /hello`);
});

test('verificación del par: coincide, no coincide (3) y --no-verify-peer', async () => {
  let r = await run('apps');
  assert.equal(r.code, 0);
  assert.equal(JSON.parse(r.out).inspectorUid, 10123);
  process.env.FAKE_UID = '2000';
  try {
    r = await run('screen', PKG);
    assert.equal(r.code, 3);
    assert.match(JSON.parse(r.out).error, /no pertenece al Inspector/);
    r = await run(NV, 'screen', PKG);
    assert.equal(r.code, 0);
  } finally { delete process.env.FAKE_UID; }
});

test('sin dispositivo (adb falla) sale con 3', async () => {
  process.env.FAKE_NODEV = "1";
  try {
    const r = await run(NV, 'apps');
    assert.equal(r.code, 3);
  } finally { delete process.env.FAKE_NODEV; }
});
