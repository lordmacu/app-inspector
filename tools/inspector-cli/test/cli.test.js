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
  await run(NV, 'call', PKG, 'a.B.c(1)', '--on-main', '--observe');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [1] --on-main --observe`);
  await run(NV, 'call', PKG, 'a.B.nueva()', '--on-new');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.nueva [] --on-new`);
});

test('call pasa los arreglos literales tal cual', async () => {
  await run(NV, 'call', PKG, 'a.B.c({"hex":"0102ff"}, {"ints":[1,2]})');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c "[{\\"hex\\":\\"0102ff\\"}, {\\"ints\\":[1,2]}]"`);
});

test('call --sig llega al socket', async () => {
  await run(NV, 'call', PKG, 'a.B.c(1)', '--sig', '(I)V');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.c [1] --sig (I)V`);
});

test('methods-live arma la línea con --after y --limit', async () => {
  await run(NV, 'methods-live', PKG, '--after', '5', '--limit', '50');
  assert.equal(srv.lines.at(-1), `methods-live ${PKG} --after 5 --limit 50`);
  await run(NV, 'methods-live', PKG);
  assert.equal(srv.lines.at(-1), `methods-live ${PKG}`);
});

test('pin, unpin y call --pin arman la línea', async () => {
  await run(NV, 'pin', PKG, '12');
  assert.equal(srv.lines.at(-1), `pin ${PKG} 12`);
  await run(NV, 'unpin', PKG, '12');
  assert.equal(srv.lines.at(-1), `unpin ${PKG} 12`);
  await run(NV, 'unpin', PKG, 'all');
  assert.equal(srv.lines.at(-1), `unpin ${PKG} all`);
  assert.notEqual((await run(NV, 'pin', PKG, 'all')).code, 0);
  await run(NV, 'call', PKG, 'a.B.nueva()', '--on-new', '--pin');
  assert.equal(srv.lines.at(-1), `call ${PKG} a.B.nueva [] --on-new --pin`);
});

test('reconnect manda pkg y pid', async () => {
  await run(NV, 'reconnect', PKG, '5848');
  assert.equal(srv.lines.at(-1), `reconnect ${PKG} 5848`);
});

test('net-pin y net-capture-rule arman la línea (patrón %XX)', async () => {
  await run(NV, 'net-pin', PKG, 'live', '9');
  assert.equal(srv.lines.at(-1), `net-pin ${PKG} live 9`);
  await run(NV, 'net-pin', PKG, '2', '9', '--off');
  assert.equal(srv.lines.at(-1), `net-pin ${PKG} 2 9 --off`);
  await run(NV, 'net-capture-rule', PKG, 'api/variants');
  assert.equal(srv.lines.at(-1), `net-capture-rule ${PKG} api/variants`);
  await run(NV, 'net-capture-rule', PKG, 'a*b');       // el glob viaja con %2A
  assert.equal(srv.lines.at(-1), `net-capture-rule ${PKG} a%2Ab`);
  await run(NV, 'net-capture-rule', PKG, 'list');
  assert.equal(srv.lines.at(-1), `net-capture-rule ${PKG} list`);
  await run(NV, 'net-capture-rule', PKG, 'clear', 'api/variants');
  assert.equal(srv.lines.at(-1), `net-capture-rule ${PKG} clear api/variants`);
  assert.notEqual((await run(NV, 'net-pin', PKG, 'live', 'x')).code, 0); // id no numérico -> código 2
});

test('permission arma la línea allow-call / iv allow', async () => {
  assert.equal((await run(NV, 'permission', PKG, 'call', 'on')).code, 0);
  assert.equal(srv.lines.at(-1), `allow-call ${PKG} on`);
  assert.equal((await run(NV, 'permission', PKG, 'intervene', 'off')).code, 0);
  assert.equal(srv.lines.at(-1), `iv ${PKG} allow off`);
  assert.notEqual((await run(NV, 'permission', PKG, 'x', 'on')).code, 0);
});

test('get, methods y launch arman su línea', async () => {
  await run(NV, 'get', PKG, 'com.x.Config.MODO');
  assert.equal(srv.lines.at(-1), `get ${PKG} com.x.Config.MODO`);
  await run(NV, 'methods', PKG, 'com.x.Calc', '--inherited');
  assert.equal(srv.lines.at(-1), `methods ${PKG} com.x.Calc --inherited`);
  assert.equal((await run(NV, 'launch', PKG, '--trace')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--main')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--native-tls')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 nativetls=1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--main', '--native-tls')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 1 nativetls=1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--late')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 late=1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--native-tls', '--late')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 nativetls=1 late=1`);
  assert.equal((await run(NV, 'launch', PKG, '--memcap', 'libranger-jni.so', '--late')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 0 memcap=libranger-jni.so late=1`);
  assert.equal((await run(NV, 'launch', PKG, '--trace', '--procs', `${PKG}:catalog`, '--webview-dbg')).code, 0);
  assert.equal(srv.lines.at(-1), `launch ${PKG} 1 procs=${PKG}:catalog webviewdbg=1`);
});

test('ops.launch arma procs= tras el trace (antes de nativetls/late)', async () => {
  const { ops } = await import('../lib/ops.js');
  assert.equal(ops.launch(PKG, { trace: true }).line, `launch ${PKG} 1`);
  assert.equal(ops.launch(PKG, { trace: true, procs: `${PKG}:catalog` }).line, `launch ${PKG} 1 procs=${PKG}:catalog`);
  assert.equal(ops.launch(PKG, { trace: true, procs: [`${PKG}:a`, `${PKG}:b`] }).line, `launch ${PKG} 1 procs=${PKG}:a,${PKG}:b`);
  assert.equal(ops.launch(PKG, { trace: true, procs: `${PKG}:catalog`, nativeTls: true, late: true }).line, `launch ${PKG} 1 procs=${PKG}:catalog nativetls=1 late=1`);
});

test('raw manda el pedido tal cual, sin interpretar opciones', async () => {
  const r = await run(NV, 'raw', PKG, 'break-algo', 'set', '--x', '1');
  assert.equal(r.code, 4); // el fake no conoce ese comando → "no soporta o no acepta"
  assert.match(JSON.parse(r.out).error, /no soporta o no acepta break-algo/);
  assert.equal(srv.lines.at(-1), `break-algo ${PKG} set --x 1`);
  assert.equal((await run(NV, 'raw', PKG, 'bp', 'set', '--x', '1')).code, 0);
  assert.equal(srv.lines.at(-1), `bp ${PKG} set --x 1`);
});

test('error de uso sale con 2', async () => {
  const casos = [[], ['nada'], ['screen'], ['screen', 'no-es-paquete'], ['call', PKG, 'sinparentesis'], ['call', PKG, 'a.B.c(1,'],
    ['launch', PKG, '--include', 'x'], ['screen', PKG, '--typo'], ['call', PKG, 'a.B.c()', '--timeout', 'abc'], ['raw', PKG]];
  for (const argv of casos) {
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

test('comando que el Inspector no soporta o no acepta: mensaje claro', async () => {
  srv.unsupported.add('get');
  try {
    const r = await run(NV, 'get', PKG, 'a.B.c');
    assert.equal(r.code, 4);
    assert.equal(JSON.parse(r.out).error, 'esta versión del Inspector no soporta o no acepta get');
  } finally { srv.unsupported.delete('get'); }
});

test('find-value por defecto da origin, heap y captures; lo no soportado es unavailable', async () => {
  let r = JSON.parse((await run(NV, 'find-value', PKG, 'hola mundo')).out);
  assert.deepEqual(Object.keys(r), ['origin', 'heap', 'captures', 'state']);
  srv.unsupported.add('heap-text'); srv.unsupported.add('captures');
  try {
    r = JSON.parse((await run(NV, 'find-value', PKG, 'x')).out);
    assert.match(r.heap.unavailable, /no soporta o no acepta heap-text/);
    assert.match(r.captures.unavailable, /captures/);
    assert.ok(r.origin.matches);
  } finally { srv.unsupported.delete('heap-text'); srv.unsupported.delete('captures'); }
});

test('find-value heap: la CLI da la pista de seguir y noProgress como el MCP (M12)', async () => {
  try {
    srv.dyn = (cmd) => (cmd === 'heap-text' ? JSON.stringify({ total: 0, truncated: true, hits: [], scannedTo: 3000 }) : undefined);
    let r = JSON.parse((await run(NV, 'find-value', PKG, 'x', '--where', 'heap')).out);
    assert.match(r.heap.hint, /after=3000/);
    r = JSON.parse((await run(NV, 'find-value', PKG, 'x', '--where', 'heap', '--after', '3000')).out);
    assert.equal(r.heap.noProgress, true);
  } finally { srv.dyn = undefined; }
});

test('verificación del par: coincide; no coincide (3) sin mandar el pedido real; --no-verify-peer', async () => {
  let r = await run('apps');
  assert.equal(r.code, 0);
  assert.equal(JSON.parse(r.out).inspectorUid, 10123);
  process.env.FAKE_UID = '2000';
  try {
    const antes = srv.lines.length;
    r = await run('screen', PKG);
    assert.equal(r.code, 3);
    assert.match(JSON.parse(r.out).error, /no pertenece al Inspector/);
    assert.deepEqual(srv.lines.slice(antes), ['apps'], 'solo apps llegó al socket');
    assert.equal((await run(NV, 'screen', PKG)).code, 0);
  } finally { delete process.env.FAKE_UID; }
});

test('el uid se obtiene con cmd package y, si falla, con pm', async () => {
  process.env.FAKE_NO_CMD = '1';
  try { assert.equal((await run('screen', PKG)).code, 0); } finally { delete process.env.FAKE_NO_CMD; }
  const l = adb.log().filter((x) => x.includes('list packages'));
  assert.ok(l.some((x) => x.includes('shell cmd package list packages -U com.lordmacu.inspector')));
  assert.ok(l.some((x) => x.includes('shell pm list packages -U com.lordmacu.inspector')));
});

test('Inspector sin apps: aviso y se sigue sin verificar', async () => {
  srv.unsupported.add('apps');
  try {
    const r = await run('screen', PKG);
    assert.equal(r.code, 0);
    assert.equal(srv.lines.at(-1), `screen ${PKG}`);
  } finally { srv.unsupported.delete('apps'); }
});

test('el CLI quita su adb forward al terminar', async () => {
  const serie = 'cli-quita';
  await main(['--serial', serie, NV, 'apps'], () => {});
  const l = adb.log().filter((x) => x.startsWith(`-s ${serie} forward`));
  assert.equal(l.length, 2);
  assert.equal(l[1], `-s ${serie} forward --remove tcp:${srv.port}`);
});

test('sin dispositivo (adb falla) sale con 3', async () => {
  process.env.FAKE_NODEV = '1';
  try {
    const r = await run(NV, 'apps');
    assert.equal(r.code, 3);
  } finally { delete process.env.FAKE_NODEV; }
});

test('raw valida el comando y -- termina las opciones', async () => {
  assert.equal((await run(NV, 'raw', PKG, 'BP;x')).code, 2);
  const r = await run(NV, 'find-value', PKG, '--', '--texto');
  assert.equal(r.code, 0);
  assert.equal(srv.lines.at(-4), `find-value ${PKG} live --texto`);
});

test('exceptions y follow (fase 4): línea real y respuesta con sessionId', async () => {
  const e = await run(NV, 'raw', PKG, 'exceptions', 'live');
  assert.equal(e.code, 0);
  assert.equal(srv.lines.at(-1), `exceptions ${PKG} live`);
  const ej = JSON.parse(e.out);
  assert.equal(ej.sessionId, 7);
  assert.ok(Array.isArray(ej.exceptions));
  const f = await run(NV, 'raw', PKG, 'follow', '7', '--method', 'com.x.A.f', '--ret');
  assert.equal(f.code, 0);
  assert.equal(srv.lines.at(-1), `follow ${PKG} 7 --method com.x.A.f --ret`);
  assert.equal(JSON.parse(f.out).sessionId, 7);
  const h = await run('--human', NV, 'raw', PKG, 'exceptions', '7');
  assert.match(h.out, /sessionId: 7/);
  assert.match(h.out, /kind: throw/);
});

test('find-value manda la gramática del servidor: sesión y texto %XX en las cuatro partes', async () => {
  await run(NV, 'find-value', PKG, 'hola mundo@x');
  const l = srv.lines.slice(-4);
  assert.deepEqual(l, [
    `find-value ${PKG} live hola%20mundo%40x`,
    `heap-text ${PKG} hola%20mundo%40x --max 50`,
    `captures ${PKG} --session live --text hola%20mundo%40x --limit 20`,
    `state-search ${PKG} live hola%20mundo%40x --limit 20`,
  ]);
});

test('inspector devices devuelve la lista sin verificar el par', async () => {
  const prev = process.env.FAKE_DEVICES;
  process.env.FAKE_DEVICES = 'a device X;b offline';
  try {
    const before = adb.log().length;
    const out = [];
    const code = await main(['devices'], (s) => out.push(s));
    assert.equal(code, 0);
    assert.deepEqual(JSON.parse(out.join('')).devices.map((d) => [d.serial, d.state]), [['a', 'device'], ['b', 'offline']]);
    assert.ok(!adb.log().slice(before).some((l) => l.includes('packages')));
  } finally { if (prev === undefined) delete process.env.FAKE_DEVICES; else process.env.FAKE_DEVICES = prev; }
});

test('inspector help: índice sin tema, sección con tema, error con tema desconocido', async () => {
  const run1 = async (...argv) => { const out = []; const code = await main(argv, (s) => out.push(s)); return { code, out: out.join('\n') }; };
  const idx = await run1('help');
  assert.equal(idx.code, 0);
  assert.match(JSON.parse(idx.out).index, /- flujo: /);
  assert.match(JSON.parse((await run1('help', 'permisos')).out).text, /^## 3\. Permisos/);
  const bad = await run1('help', 'nada');
  assert.equal(bad.code, 2);
  assert.match(JSON.parse(bad.out).error, /tema desconocido/);
});

// --wait: tras el launch espera una sesión viva NUEVA (id mayor que las previas, endedAt null)
const ses = (...l) => JSON.stringify(l.map(([id, endedAt]) => ({ id, name: `x pid=${id}`, startedAt: 1, endedAt: endedAt ?? null })));
test('launch --wait devuelve ready con la sesión nueva', async () => {
  let polls = 0;
  srv.dyn = (cmd) => (cmd === 'sessions' ? (polls++ < 3 ? ses([5, 9]) : ses([5, 9], [6])) : undefined);
  try {
    const r = await run(NV, 'launch', PKG, '--trace', '--wait', '5');
    assert.equal(r.code, 0);
    const j = JSON.parse(r.out);
    assert.equal(j.started, true);
    assert.equal(j.ready, true);
    assert.equal(j.sessionId, 6);
    assert.equal(srv.lines.at(-1), `sessions ${PKG}`);
    assert.ok(srv.lines.includes(`launch ${PKG} 1`));
  } finally { srv.dyn = undefined; }
});

test('launch --wait sin valor usa 30 s y no consume el paquete', async () => {
  let polls = 0;
  srv.dyn = (cmd) => (cmd === 'sessions' ? (polls++ < 1 ? ses([1]) : ses([1], [2])) : undefined);
  try {
    const r = await run(NV, 'launch', '--wait', PKG);
    assert.equal(JSON.parse(r.out).ready, true);
  } finally { srv.dyn = undefined; }
});

test('launch --wait falla con mensaje claro si no queda grabando', async () => {
  srv.dyn = (cmd) => (cmd === 'sessions' ? ses([5, 9]) : undefined);
  try {
    const r = await run(NV, 'launch', PKG, '--wait', '1');
    assert.notEqual(r.code, 0);
    assert.match(JSON.parse(r.out).error, /la app no quedó grabando en 1s/);
  } finally { srv.dyn = undefined; }
});

test('launch sin --wait no consulta sesiones', async () => {
  await run(NV, 'launch', PKG);
  assert.notEqual(srv.lines.at(-1), `sessions ${PKG}`);
});

test('state arma las líneas de cada subcomando', async () => {
  await run(NV, 'state', PKG, 'watch', 'com.x.Sesion.*', '--initial');
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.x.Sesion.%2A --initial`);
  await run(NV, 'state', PKG, 'watch', 'com.app.Repo.cargar@return');
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.app.Repo.cargar%40return`);
  await run(NV, 'state', PKG, 'watch', 'com.app.Repo.leer@return', '--sig', '(I)Ljava/lang/String;');
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.app.Repo.leer%40return --sig %28I%29Ljava%2Flang%2FString%3B`);
  await run(NV, 'state', PKG, 'watch', 'com.x.Sesion.token', '--full');
  assert.equal(srv.lines.at(-1), `state ${PKG} watch com.x.Sesion.token --full`);
  await run(NV, 'state', PKG, 'unwatch', 'com.x.Sesion.token');  assert.equal(srv.lines.at(-1), `state ${PKG} unwatch com.x.Sesion.token`);
  await run(NV, 'state', PKG, 'watch-native', 'libx.so+0x10', '4', '--hw'); assert.equal(srv.lines.at(-1), `state ${PKG} watch-native libx.so+0x10 4 --hw`);
  await run(NV, 'state', PKG, 'watch-native', '0x7f12', '64', '--poll', '50'); assert.equal(srv.lines.at(-1), `state ${PKG} watch-native 0x7f12 64 --poll 50`);
  assert.equal((await run(NV, 'state', PKG, 'watch-native', 'libx.so+0x10', '4', '--hw', '--poll', '20')).code, 2);
  assert.equal((await run(NV, 'state', PKG, 'watch-native', 'libx.so+0x10')).code, 2);
  await run(NV, 'state', PKG, 'from-view', '--class', 'RecyclerView', '--watch'); assert.equal(srv.lines.at(-1), `state ${PKG} from-view --class RecyclerView --watch`);
  await run(NV, 'state', PKG, 'list');                           assert.equal(srv.lines.at(-1), `state ${PKG} list`);
  await run(NV, 'state', PKG, 'current', '--session', '7');      assert.equal(srv.lines.at(-1), `state ${PKG} 7`);
  await run(NV, 'state', PKG, 'history', 'com.x.S.t', '--obj', '12', '--limit', '5');
  assert.equal(srv.lines.at(-1), `state-history ${PKG} live com.x.S.t --obj 12 --limit 5`);
  await run(NV, 'state', PKG, 'search', 'a b', '--ci');           assert.equal(srv.lines.at(-1), `state-search ${PKG} live a%20b --ci`);
  // seguir una búsqueda recortada: --after = scannedTo de la respuesta anterior
  await run(NV, 'state', PKG, 'search', 'tok', '--after', '42');  assert.equal(srv.lines.at(-1), `state-search ${PKG} live tok --after 42`);
});
test('state value arma la línea state-value y devuelve el trozo', async () => {
  srv.dyn = (cmd) => (cmd === 'state-value' ? '{"sessionId":7,"seq":42,"total":10,"offset":0,"len":4,"encoding":"text","chunk":"hola","more":true}' : undefined);
  try {
    const r = await run(NV, 'state', PKG, 'value', '42', '--session', '7', '--offset', '0', '--limit', '4');
    assert.equal(srv.lines.at(-1), `state-value ${PKG} 7 42 --offset 0 --limit 4`);
    assert.equal(JSON.parse(r.out).chunk, 'hola');
    assert.equal((await run(NV, 'state', PKG, 'value', 'abc')).code, 2);  // seq no numérico
  } finally { srv.dyn = undefined; }
});
test('state frameworks y owner arman su línea; frameworks con valor raro da código 2', async () => {
  await run(NV, 'state', PKG, 'frameworks', 'on');  assert.equal(srv.lines.at(-1), `state ${PKG} frameworks on`);
  await run(NV, 'state', PKG, 'frameworks', 'off'); assert.equal(srv.lines.at(-1), `state ${PKG} frameworks off`);
  await run(NV, 'state', PKG, 'owner', '12');       assert.equal(srv.lines.at(-1), `referrers ${PKG} 12`);
  for (const args of [['frameworks', 'quizá'], ['frameworks'], ['owner'], ['owner', 'abc'], ['search', 'x', '--limit', '501']]) assert.equal((await run(NV, 'state', PKG, ...args)).code, 2, args.join(' '));
});
test('state sin subcomando, desconocido o texto largo: uso y código 2', async () => {
  for (const args of [[], ['nada'], ['search', 'é'.repeat(100)]]) {
    const r = await run(NV, 'state', PKG, ...args); assert.equal(r.code, 2, args.join(' '));
  }
  assert.match((await run(NV, 'state', PKG)).out, /uso: inspector state/);
});
test('find-value incluye la parte state y una versión vieja la da como unavailable', async () => {
  srv.unsupported.add('state-search');
  try { const j = JSON.parse((await run(NV, 'find-value', PKG, 'tok')).out); assert.match(j.state.unavailable, /no soporta/); assert.ok(j.origin && j.heap); }
  finally { srv.unsupported.delete('state-search'); }
  await run(NV, 'find-value', PKG, 'tok', '--where', 'state'); assert.equal(srv.lines.at(-1), `state-search ${PKG} live tok --limit 20`);
});

test('unavailableOf: solo el rechazo del Inspector, no cualquier mensaje con "no soporta"', async () => {
  const { unavailableOf } = await import('../lib/ops.js');
  const { InspectorError } = await import('../lib/transport.js');
  assert.match(unavailableOf(new InspectorError('pedido no válido', 4), 'state-search x').unavailable, /no acepta state-search/);
  assert.equal(unavailableOf(new InspectorError('el dispositivo no soporta TLS', 4)), null);
  assert.equal(unavailableOf(new Error('pedido no válido')), null);
});

test('state search sin coincidencias añade hint en la CLI', async () => {
  srv.dyn = (cmd) => (cmd === 'state-search' ? '{"matches":[],"first":[],"total":0,"truncated":false}' : undefined);
  try {
    const r = await run(NV, 'state', PKG, 'search', 'zzz');
    assert.match(JSON.parse(r.out).hint, /inspector_find_value where=heap/);
  } finally { srv.dyn = undefined; }
});

test('prefs y read-file arman sus líneas', async () => {
  await run(NV, 'prefs', PKG); assert.equal(srv.lines.at(-1), `prefs ${PKG}`);
  await run(NV, 'prefs', PKG, 'main_prefs'); assert.equal(srv.lines.at(-1), `prefs ${PKG} main_prefs`);
  await run(NV, 'read-file', PKG, 'files/a b.txt', '--offset', '5', '--len', '100', '--enc', 'hex');
  assert.equal(srv.lines.at(-1), `read-file ${PKG} files/a%20b.txt --offset 5 --len 100 --enc hex`);
});

test('read arma la línea con offset/len/enc', async () => {
  srv.dyn = (cmd) => (cmd === 'read' ? '{"total":4,"offset":2,"len":2,"kind":"bytes","encoding":"hex","chunk":"0304","more":false}' : undefined);
  try {
    await run(NV, 'read', PKG, '5', '--offset', '2', '--len', '100', '--enc', 'hex');
    assert.equal(srv.lines.at(-1), `read ${PKG} 5 --offset 2 --len 100 --enc hex`);
    const r = await run(NV, 'read', PKG, '5');
    assert.equal(srv.lines.at(-1), `read ${PKG} 5`);
    assert.equal(JSON.parse(r.out).chunk, '0304');
    assert.notEqual((await run(NV, 'read', PKG, 'abc')).code, 0);  // handle no numérico
  } finally { srv.dyn = undefined; }
});

test('read --out vuelca por trozos y devuelve path/total/sha256 sin bytes', async () => {
  const { createHash } = await import('node:crypto');
  const { readFileSync, rmSync } = await import('node:fs');
  const path = await import('node:path');
  const bytes = Buffer.from([1, 2, 3, 4, 5, 6]);
  srv.dyn = (cmd) => {
    if (cmd !== 'read') return undefined;
    const line = srv.lines.at(-1);
    const off = Number(/--offset (\d+)/.exec(line)?.[1] ?? 0);
    const slice = bytes.subarray(off, Math.min(off + 4, bytes.length));  // el servidor trocea de a 4, menos que el len pedido
    return JSON.stringify({ sessionId: 7, handle: 5, total: bytes.length, offset: off, len: slice.length, kind: 'bytes', encoding: 'base64', chunk: slice.toString('base64'), more: off + slice.length < bytes.length });
  };
  const rel = `read-out-${Date.now()}.bin`;  // ruta relativa al cwd (el volcado rechaza absolutas y ..)
  try {
    const r = await run(NV, 'read', PKG, '5', '--out', rel);
    const out = JSON.parse(r.out);
    assert.equal(out.total, 6);
    assert.equal(out.sha256, createHash('sha256').update(bytes).digest('hex'));
    assert.equal(out.chunk, undefined);  // sin bytes en la respuesta
    assert.equal(out.path, path.resolve(process.cwd(), rel));
    assert.deepEqual([...readFileSync(path.resolve(process.cwd(), rel))], [1, 2, 3, 4, 5, 6]);
    assert.ok(srv.lines.filter((l) => l.startsWith(`read ${PKG} 5`)).length >= 2);  // varios trozos
  } finally { srv.dyn = undefined; rmSync(path.resolve(process.cwd(), rel), { force: true }); }
});

test('read --out rechaza rutas absolutas y escapes con ..', async () => {
  const abs = process.platform === 'win32' ? 'C:\\tmp\\x.bin' : '/tmp/x.bin';
  assert.equal((await run(NV, 'read', PKG, '5', '--out', abs)).code, 2);
  assert.equal((await run(NV, 'read', PKG, '5', '--out', '../fuera.bin')).code, 2);
  assert.equal((await run(NV, 'read', PKG, '5', '--out', 'sub/../../fuera.bin')).code, 2);
});

test('inspector help <tema> <sección> devuelve solo esa sección', async () => {
  const out = []; const code = await main(['help', 'estado-en-vivo', '0'], (s) => out.push(s));
  assert.equal(code, 0);
  const t = JSON.parse(out.join('')).text;
  assert.match(t, /^## 0\. Receta/); assert.ok(!/\n## 1\./.test(t));
});

test('screenshot verifica el par antes de mandar snapshot (solo apps llega al socket)', async () => {
  process.env.FAKE_UID = '2000';
  try {
    const antes = srv.lines.length;
    const r = await run('screenshot', PKG);
    assert.equal(r.code, 3);
    assert.match(JSON.parse(r.out).error, /no pertenece al Inspector/);
    assert.deepEqual(srv.lines.slice(antes), ['apps']);
  } finally { delete process.env.FAKE_UID; }
});

test('find-value --session llega a las partes que usan sesión', async () => {
  await run(NV, 'find-value', PKG, 'hola', '--session', '7');
  const l = srv.lines.slice(-4);
  assert.ok(l.includes(`find-value ${PKG} 7 hola`), l.join('|'));
  assert.ok(l.includes(`captures ${PKG} --session 7 --text hola --limit 20`), l.join('|'));
  assert.ok(l.includes(`state-search ${PKG} 7 hola --limit 20`), l.join('|'));
});
