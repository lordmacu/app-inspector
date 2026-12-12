import test from 'node:test';
import assert from 'node:assert/strict';
import { toPostman, fromOps } from '../lib/postman.js';

const ev = (dir, text, tid = 1) => ({ category: 'memcap', name: 'copy', tid, dir, text });
const b64 = (s) => Buffer.from(s).toString('base64');

test('toPostman: request + response del mismo hilo quedan emparejados', () => {
  const { collection, stats } = toPostman([
    ev('req', 'GET /v3/client?a=1&b=2 HTTP/1.1\r\nHost: dcs.example.com\r\nX-Sign: zzz\r\n\r\n'),
    ev('resp', 'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"returnCode":"0"}'),
  ], { name: 'tele' });
  assert.equal(collection.info.name, 'tele');
  assert.equal(stats.requests, 1);
  assert.equal(stats.withResponse, 1);
  const it = collection.item[0];
  assert.equal(it.request.method, 'GET');
  assert.equal(it.request.url.raw, 'https://dcs.example.com/v3/client?a=1&b=2');
  assert.deepEqual(it.request.url.host, ['dcs', 'example', 'com']);
  assert.deepEqual(it.request.url.path, ['v3', 'client']);
  assert.deepEqual(it.request.url.query, [{ key: 'a', value: '1' }, { key: 'b', value: '2' }]);
  assert.ok(it.request.header.some((h) => h.key === 'X-Sign' && h.value === 'zzz'));
  assert.equal(it.response.length, 1);
  assert.equal(it.response[0].code, 200);
  assert.equal(it.response[0]._postman_previewlanguage, 'json');
});

test('toPostman: POST con cuerpo JSON -> body raw con language json', () => {
  const { collection } = toPostman([
    ev('req', 'POST /login HTTP/1.1\r\nHost: api.x.com\r\nContent-Type: application/json\r\n\r\n{"u":"a","p":"b"}'),
  ]);
  const b = collection.item[0].request.body;
  assert.equal(b.mode, 'raw');
  assert.equal(b.raw, '{"u":"a","p":"b"}');
  assert.equal(b.options.raw.language, 'json');
});

test('toPostman: filtra analitica, salta JSON suelto y response sin request', () => {
  const { collection, stats } = toPostman([
    ev('req', 'POST /track HTTP/1.1\r\nHost: analytics.umeng.com\r\n\r\n{}'),  // analitica
    ev('req', '{"movieId":123}'),                                            // cuerpo HTTP/2 suelto, sin linea de peticion
    ev('resp', 'HTTP/1.1 404 Not Found\r\n\r\n', 9),                          // response sin request del tid 9
  ]);
  assert.equal(collection.item.length, 0);
  assert.equal(stats.skipped.analytics, 1);
  assert.equal(stats.skipped.body, 1);
  assert.equal(stats.skipped.respNoReq, 1);
});

test('toPostman: requests concurrentes se anclan por tid, no por orden global', () => {
  const { collection } = toPostman([
    ev('req', 'GET /a HTTP/1.1\r\nHost: h\r\n\r\n', 1),
    ev('req', 'GET /b HTTP/1.1\r\nHost: h\r\n\r\n', 2),
    ev('resp', 'HTTP/1.1 201 Created\r\n\r\n', 2),   // response del tid 2 -> va a /b, no a /a
  ]);
  const a = collection.item.find((i) => i.name.endsWith('/a'));
  const b = collection.item.find((i) => i.name.endsWith('/b'));
  assert.equal(a.response.length, 0);
  assert.equal(b.response.length, 1);
  assert.equal(b.response[0].code, 201);
});

// Patrones medidos en una captura real de una app (memcap, sesión 18).
const at = (text, tid, ms) => ({ category: 'memcap', tid, ts: Math.round(ms * 1e6), text });

test('toPostman: varias requests seguidas y luego sus responses en orden -> FIFO por hilo, ninguna huerfana', () => {
  const { collection, stats } = toPostman([
    at('GET /a HTTP/1.1\r\nHost: h\r\n\r\n', 1, 0), at('GET /b HTTP/1.1\r\nHost: h\r\n\r\n', 1, 1), at('GET /c HTTP/1.1\r\nHost: h\r\n\r\n', 1, 2),
    at('HTTP/1.1 201 A\r\n\r\n', 1, 50), at('HTTP/1.1 202 B\r\n\r\n', 1, 60), at('HTTP/1.1 203 C\r\n\r\n', 1, 70),
  ]);
  assert.equal(stats.skipped.respNoReq, 0);
  assert.deepEqual(collection.item.map((i) => `${i.name.slice(-2)}=${i.response[0]?.code}`), ['/a=201', '/b=202', '/c=203']);
});

test('toPostman: copias del mismo memcpy (< 1 ms, mismo u otro hilo) cuentan una vez; repeticiones legitimas no', () => {
  const req = 'POST /v1/status HTTP/1.1\r\nHost: h\r\n\r\n{}', ok = 'HTTP/1.1 200 OK\r\n\r\n';
  const { stats } = toPostman([
    at(req, 1, 0), at(req, 1, 0.1), at(req, 2, 0.3),   // una request, copiada 3 veces (0.3 ms en otro hilo)
    at(req, 1, 10),                                     // otra request identica, 10 ms despues: legitima
    at(ok, 1, 40), at(ok, 1, 40.2),                     // una response + su copia
    at(ok, 1, 45),                                      // la response de la 2a request (identica, 5 ms despues)
  ]);
  assert.equal(stats.skipped.dup, 3);
  assert.equal(stats.requests, 2);
  assert.equal(stats.withResponse, 2);
});

test('toPostman: la misma bajada del portal en envelope y como cuerpo suelto se adjunta una vez; req y resp en hilos distintos', () => {
  const body = '{"returnCode":"0","errorMessage":"ok","data":{"x":1}}';
  const env = JSON.stringify({ body, headers: 'content-type: application/json', status: '200' });
  const { collection, stats } = toPostman([
    at(REQ_ENV, 7, 0),                // request armada en un hilo...
    at(env, 9, 30), at(body, 9, 30.1), // ...response en otro, primero en envelope y enseguida el cuerpo suelto
    at(REQ_ENV.replace('getColumnList', 'getAuthInfo'), 7, 100),
    at('{"returnCode":"304","errorMessage":"cache"}', 9, 130),  // cuerpo suelto sin envelope: tambien es la response
  ]);
  assert.equal(stats.requests, 2);
  assert.equal(stats.withResponse, 2);
  assert.equal(stats.skipped.dup, 1);
  assert.deepEqual(collection.item.map((i) => i.response.length), [1, 1]);
  assert.equal(collection.item[0].response[0].body, body);
  assert.equal(collection.item[1].response[0].status, 'returnCode 304');
  assert.equal(collection.item[1].response[0].code, 0, 'sin envelope no hay codigo HTTP: 0 = desconocido, no se inventa 200');
});

test('toPostman: sin campo dir se clasifica por forma (HTTP/1)', () => {
  const { stats } = toPostman([
    { category: 'memcap', tid: 1, text: 'GET /x HTTP/1.1\r\nHost: h\r\n\r\n' },
    { category: 'memcap', tid: 1, text: 'HTTP/1.1 200 OK\r\n\r\nok' },
  ]);
  assert.equal(stats.requests, 1);
  assert.equal(stats.withResponse, 1);
});

const REQ_ENV = '{"apkVersion":"54605","appId":"com.example.app4b","portalCode":"exampleod","method":"getColumnList"}';
const RESP_ENV = '{"body":"{\\"tdc\\":false}","data":"{}","err":"0","headers":"content-type: application/json\\r\\ncontent-length: 13\\r\\nserver: cloudflare","session":"AnYGVnfa3hk9","status":"200"}';

test('E1 v2: request-envelope + response-envelope del portal se reconocen y emparejan (dir equivocado da igual)', () => {
  // El agente marca el response-envelope como "req" (JSON suelto); la clasificacion por forma lo corrige.
  const { collection, stats } = toPostman([ev('req', REQ_ENV, 7), ev('req', RESP_ENV, 7)]);
  assert.equal(stats.requests, 1);
  assert.equal(stats.withResponse, 1);
  const it = collection.item[0];
  assert.equal(it.request.method, 'POST');
  assert.equal(it.name, 'POST exampleod');
  assert.equal(it.request.body.raw, REQ_ENV);           // el cuerpo del request = el envelope entero
  const resp = it.response[0];
  assert.equal(resp.code, 200);
  assert.equal(resp.body, '{"tdc":false}');             // body real extraido del envelope
  assert.ok(resp.header.some((h) => h.key.toLowerCase() === 'content-type' && h.value === 'application/json'));
});

test('E1 v2: response-envelope sin request no se pierde (item solo-respuesta)', () => {
  const { collection, stats } = toPostman([ev('req', RESP_ENV, 3)]);
  assert.equal(collection.item.length, 1);
  assert.equal(stats.withResponse, 1);
  assert.equal(collection.item[0].response[0].code, 200);
});

test('E1 v2: envelope cortado por el tope de 16KB se cuenta en skipped.truncated', () => {
  const { stats } = toPostman([ev('req', '{"status":"200","headers":"content-type: application/json","body":"{\\"x\\":1', 1)]);
  assert.equal(stats.skipped.truncated, 1);
  assert.equal(stats.requests, 0);
});

test('fromOps: ops crypto descifrados alimentan toPostman igual que memcap', () => {
  // op 10 = cifrado del request (input=claro), op 11 = descifrado del response (output=claro); mismo tid -> se emparejan.
  const ops = [
    { id: 11, tid: 7, input: { bytes: b64('BINARIO-CIFRADO') }, output: { bytes: b64(RESP_ENV) } },
    { id: 10, tid: 7, input: { bytes: b64(REQ_ENV) }, output: { bytes: b64('BINARIO-CIFRADO') } },
  ];
  const events = fromOps(ops);
  const { collection, stats } = toPostman(events);
  assert.equal(stats.requests, 1);
  assert.equal(stats.withResponse, 1);
  assert.equal(collection.item[0].response[0].body, '{"tdc":false}');
});
