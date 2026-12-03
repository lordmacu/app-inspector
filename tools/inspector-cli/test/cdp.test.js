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
