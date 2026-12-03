import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { makeFakeAdb } from './fake-server.js';
import { devtoolsSockName, listTargets } from '../lib/cdp.js';

test('devtoolsSockName: candidatos por pid y por nombre de proceso', () => {
  assert.deepEqual(devtoolsSockName(1234), ['webview_devtools_remote_1234']);
  assert.deepEqual(devtoolsSockName(1234, ''), ['webview_devtools_remote_1234']);
  assert.deepEqual(devtoolsSockName(1234, 'com.x.app'), ['webview_devtools_remote_1234', 'com.x.app_devtools_remote']);
});

const T = { id: 'A1', type: 'page', url: 'https://ex.com/', title: 'Ex', webSocketDebuggerUrl: 'ws://localhost/devtools/page/A1', extra: 'x' };
let srv, adb;
before(async () => {
  srv = http.createServer((req, res) => {
    if (req.url !== '/json/list') { res.statusCode = 404; return res.end(); }
    res.setHeader('Content-Type', 'application/json; charset=UTF-8');
    res.end(JSON.stringify([T]));
  });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  adb = makeFakeAdb(srv.address().port);
  process.env.ADB_PATH = adb.path;
});
after(() => { srv.close(); srv.closeAllConnections?.(); });

test('listTargets: forward al socket del pid y devuelve los targets mapeados', async () => {
  const r = await listTargets('cdp-1', 4321);
  assert.deepEqual(r, [{ id: 'A1', type: 'page', url: 'https://ex.com/', title: 'Ex', webSocketDebuggerUrl: 'ws://localhost/devtools/page/A1' }]);
  assert.ok(adb.log().some((l) => l.includes('forward tcp:0 localabstract:webview_devtools_remote_4321')));
});

test('listTargets: un string de socket se usa tal cual', async () => {
  await listTargets('cdp-2', 'mi_sock');
  assert.ok(adb.log().some((l) => l.includes('localabstract:mi_sock')));
});

import net from 'node:net';
test('listTargets: resuelve por Content-Length aunque el servidor NO cierre (DevTools de Android ignora Connection: close)', async () => {
  // Servidor crudo que responde con Content-Length y deja la conexión ABIERTA, como el DevTools real de Android.
  const keep = net.createServer((s) => {
    s.on('data', () => {
      const body = JSON.stringify([T]);
      s.write(`HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${Buffer.byteLength(body)}\r\n\r\n${body}`);
      // a propósito NO se cierra el socket
    });
  });
  await new Promise((r) => keep.listen(0, '127.0.0.1', r));
  const prev = process.env.ADB_PATH;
  process.env.ADB_PATH = makeFakeAdb(keep.address().port).path;
  try {
    const r = await listTargets('cdp-keepalive', 4321, { timeoutMs: 2000 });  // si esperara el cierre, vencería
    assert.equal(r[0].id, 'A1');
  } finally { process.env.ADB_PATH = prev; keep.close(); keep.closeAllConnections?.(); }
});

// --- CdpSession contra un WebSocket falso ---
import crypto from 'node:crypto';
import { CdpSession } from '../lib/cdp.js';

function wsFrame(obj) {
  const p = Buffer.from(JSON.stringify(obj));
  const h = p.length < 126 ? Buffer.from([0x81, p.length]) : Buffer.from([0x81, 126, p.length >> 8, p.length & 255]);
  return Buffer.concat([h, p]);
}
function wsUnmask(buf) { // un solo frame de cliente, longitud < 126 o 16-bit
  let len = buf[1] & 0x7f, o = 2;
  if (len === 126) { len = buf.readUInt16BE(2); o = 4; }
  assert.ok(buf[1] & 0x80, 'el cliente debe enmascarar');
  const key = buf.subarray(o, o + 4), d = Buffer.from(buf.subarray(o + 4, o + 4 + len));
  for (let i = 0; i < d.length; i++) d[i] ^= key[i % 4];
  return JSON.parse(d.toString());
}

test('CdpSession: send correlaciona por id, rechaza errores y despacha eventos', async () => {
  let path;
  const ws = http.createServer();
  ws.on('upgrade', (req, sock) => {
    path = req.url;
    const acc = crypto.createHash('sha1').update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
    sock.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acc}\r\n\r\n`);
    sock.on('data', (b) => {
      const m = wsUnmask(b);
      if (m.method === 'Boom') return sock.write(wsFrame({ id: m.id, error: { message: 'kaput' } }));
      // el frame se parte en dos escrituras para probar el reensamblado
      const f = wsFrame({ id: m.id, result: { result: { value: 2 } } });
      sock.write(f.subarray(0, 3));
      setTimeout(() => { sock.write(f.subarray(3)); sock.write(wsFrame({ method: 'Network.responseReceived', params: { requestId: 'R1' } })); }, 5);
    });
  });
  await new Promise((r) => ws.listen(0, '127.0.0.1', r));
  process.env.ADB_PATH = makeFakeAdb(ws.address().port).path;
  const s = new CdpSession('cdp-ws', 'mi_sock', 'ws://localhost:9/devtools/page/ABCD');
  await s.connect();
  const ev = new Promise((r) => s.on('Network.responseReceived', r));
  assert.deepEqual(await s.send('Runtime.evaluate', { expression: '1+1' }), { result: { value: 2 } });
  assert.deepEqual(await ev, { requestId: 'R1' });
  await assert.rejects(s.send('Boom'), /kaput/);
  assert.equal(path, '/devtools/page/ABCD');
  await s.close();
  await assert.rejects(s.send('X'), /cerrada/);
  ws.close(); ws.closeAllConnections?.();
});

// --- robustez de CdpSession ---
const sfr = (op, payload, fin = true, maskBit = 0) => {
  const p = Buffer.from(payload);
  return Buffer.concat([Buffer.from([(fin ? 0x80 : 0) | op, maskBit | p.length]), p]);
};
function rawUnmask(buf) { // un frame de cliente < 126 bytes -> { op, payload }
  const len = buf[1] & 0x7f, key = buf.subarray(2, 6), d = Buffer.from(buf.subarray(6, 6 + len));
  for (let i = 0; i < d.length; i++) d[i] ^= key[i % 4];
  return { op: buf[0] & 0x0f, masked: !!(buf[1] & 0x80), payload: d };
}
/** WS falso; onConn(sock, req, n) se llama tras el upgrade (n = nº de conexión). reject(n) => responde 403 en vez de 101. */
async function startWs({ onConn, reject403 = () => false, badAccept = false, dropFirst = false }) {
  let n = 0;
  const srv = http.createServer();
  srv.on('upgrade', (req, sock) => {
    n++;
    sock.on('error', () => {});
    if (dropFirst && n === 1) return sock.destroy();
    if (reject403(n)) { sock.end('HTTP/1.1 403 Forbidden\r\n\r\n'); return; }
    const acc = badAccept ? 'AAAA' : crypto.createHash('sha1').update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
    sock.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acc}\r\n\r\n`);
    onConn?.(sock, req, n);
  });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  const stop = () => { srv.close(); srv.closeAllConnections?.(); };
  return { srv, stop, port: srv.address().port };
}
const useWs = (w) => { process.env.ADB_PATH = makeFakeAdb(w.port).path; };
const URL_ = 'ws://localhost:9/devtools/page/Z';
const answer = (sock) => sock.on('data', (b) => { const m = wsUnmask(b); sock.write(wsFrame({ id: m.id, result: { ok: m.method } })); });

test('CdpSession: fallback de socket (1º cae, 2º conecta) deja la sesión usable', async () => {
  const w = await startWs({ dropFirst: true, onConn: answer }); useWs(w);
  const s = new CdpSession('cdp-fb', 4321, URL_, { procName: 'com.x.app' });
  await s.connect();
  await new Promise((r) => setTimeout(r, 50)); // deja llegar cierres tardíos del intento fallido
  assert.deepEqual(await s.send('A'), { ok: 'A' });
  await s.close(); w.stop();
});

test('CdpSession: handshake con 403 o Accept inválido rechaza y no deja el socket abierto', async () => {
  for (const opts of [{ reject403: () => true }, { badAccept: true }]) {
    const w = await startWs(opts); useWs(w);
    const s = new CdpSession('cdp-hs', 'mi_sock', URL_);
    await assert.rejects(s.connect(), /handshake WebSocket rechazado/);
    assert.equal(s.sock, undefined);
    await assert.rejects(s.send('X'), /cerrada/);
    w.stop();
  }
});

test('CdpSession: fragmentación real (0x1 FIN=0 + 0x0 FIN=1)', async () => {
  const w = await startWs({ onConn: (sock) => sock.on('data', (b) => {
    if ((b[0] & 0x0f) !== 1) return; // ignora el pong del cliente
    const m = wsUnmask(b), t = JSON.stringify({ id: m.id, result: { v: 'ñandú' } }), mid = 10;
    sock.write(sfr(0x1, t.slice(0, mid), false)); sock.write(sfr(0x9, '')); sock.write(sfr(0x0, t.slice(mid)));
  }) }); useWs(w);
  const s = new CdpSession('cdp-fr', 'mi_sock', URL_); await s.connect();
  assert.deepEqual(await s.send('A'), { v: 'ñandú' });
  await s.close(); w.stop();
});

test('CdpSession: ping del servidor recibe pong enmascarado con el mismo payload', async () => {
  let got; const seen = new Promise((r) => { got = r; });
  const w = await startWs({ onConn: (sock) => { sock.on('data', (b) => got(rawUnmask(b))); sock.write(sfr(0x9, 'hola')); } }); useWs(w);
  const s = new CdpSession('cdp-pp', 'mi_sock', URL_); await s.connect();
  const f = await seen;
  assert.equal(f.op, 0xA); assert.ok(f.masked); assert.equal(f.payload.toString(), 'hola');
  await s.close(); w.stop();
});

test('CdpSession: close del servidor rechaza pendientes y los send posteriores', async () => {
  const w = await startWs({ onConn: (sock) => sock.on('data', () => sock.write(sfr(0x8, Buffer.from([0x03, 0xe8])))) }); useWs(w);
  const s = new CdpSession('cdp-cl', 'mi_sock', URL_); await s.connect();
  await assert.rejects(s.send('A'), /cerrada por el WebView/);
  await assert.rejects(s.send('B'), /cerrada/);
  await s.close(); w.stop();
});

test('CdpSession: un callback que lanza no tumba ni bloquea los demás mensajes', async () => {
  const w = await startWs({ onConn: (sock) => sock.on('data', (b) => {
    const m = wsUnmask(b);
    sock.write(Buffer.concat([wsFrame({ method: 'E', params: {} }), wsFrame({ id: m.id, result: 1 })]));
  }) }); useWs(w);
  const s = new CdpSession('cdp-cb', 'mi_sock', URL_); await s.connect();
  s.on('E', () => { throw new Error('boom'); });
  assert.equal(await s.send('A'), 1);
  await s.close(); w.stop();
});

test('CdpSession: send vence por timeout y limpia el mapa de pendientes', async () => {
  const w = await startWs({ onConn: () => {} }); useWs(w);
  const s = new CdpSession('cdp-to', 'mi_sock', URL_, { timeoutMs: 50 }); await s.connect();
  await assert.rejects(s.send('A'), /sin respuesta/);
  assert.equal(s.pending.size, 0);
  await s.close(); w.stop();
});

test('CdpSession: errores de protocolo (frame enmascarado, 64-bit enorme, fragmento colado, binario) cierran la sesión', async () => {
  const bad = [
    sfr(0x1, '{}', true, 0x80),
    Buffer.concat([Buffer.from([0x81, 127]), Buffer.from([0x7f, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff])]),
    Buffer.concat([sfr(0x1, '{"a"', false), sfr(0x1, '{}')]),
    sfr(0x2, 'bin'),
  ];
  for (const frame of bad) {
    const w = await startWs({ onConn: (sock) => sock.on('data', () => sock.write(frame)) }); useWs(w);
    const s = new CdpSession('cdp-pe', 'mi_sock', URL_); await s.connect();
    await assert.rejects(s.send('A'), /protocolo/);
    await assert.rejects(s.send('B'), /cerrada/);
    await s.close(); w.stop();
  }
});
