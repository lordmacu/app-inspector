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
