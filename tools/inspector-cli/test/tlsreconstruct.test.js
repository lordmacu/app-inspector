import test from 'node:test';
import assert from 'node:assert/strict';
import { parseTlsDumpLine, reconstructTls, splitDropMarkers } from '../lib/tlsreconstruct.js';

// Un evento nhook de write (hw ENTRADA): x0=SSL*, x1=buf con deref, x2=len. `quoted`/`cut` imitan la forma real del
// dispositivo (TextFormat.value envuelve en comillas y añade … si se recortó).
function wr(ssl, buf, len, ts, { missing = 0, unreadable = false, quoted = false, cut = false } = {}) {
  const hex = buf.toString('hex');
  const d = unreadable ? '=[?]' : `=[${hex}${missing ? `...+${missing}` : ''}]`;
  let text = `x0=0x${ssl.toString(16)} x1=0x7000${d} x2=0x${len.toString(16)}`;
  if (quoted) text = `"${text}"${cut ? '…' : ''}`;
  return { ts, text };
}
// Un evento nhook de read (hw RETORNO): x0=SSL*, x1=buf con deref, ret=len (el w0 devuelto).
function rd(ssl, buf, len, ts, { missing = 0 } = {}) {
  const hex = buf.toString('hex');
  const d = `=[${hex}${missing ? `...+${missing}` : ''}]`;
  return { ts, text: `x0=0x${ssl.toString(16)} x1=0x8000${d} ret=0x${len.toString(16)}` };
}

test('parseTlsDumpLine: xN, ret, deref, recorte ...+N, [?], comillas', () => {
  const a = parseTlsDumpLine('x0=0x1111 x1=0x7000=[414243] x2=0x3').regs;
  assert.equal(a.get('0').val, 0x1111n);
  assert.deepEqual(a.get('1').bytes, Buffer.from('ABC'));
  assert.equal(a.get('2').val, 3n);
  const b = parseTlsDumpLine('"x0=0x1 x1=0x8000=[4849] ret=0x2"').regs;  // forma con comillas
  assert.equal(b.get('ret').val, 2n);
  assert.deepEqual(b.get('1').bytes, Buffer.from('HI'));
  const c = parseTlsDumpLine('x0=0x1 x1=0x7000=[41...+5] x2=0x6').regs;  // recorte: 1 byte + faltan 5
  assert.equal(c.get('1').missing, 5);
  const d = parseTlsDumpLine('x0=0x1 x1=0x7000=[?] x2=0x6').regs;  // ilegible
  assert.equal(d.get('1').missing, Infinity);
  assert.equal(parseTlsDumpLine('basura sin tokens'), null);
  assert.equal(parseTlsDumpLine(''), null);
});

test('parseTlsDumpLine: línea recortada a media palabra descarta el último token (x2=0x1f4 cortado a 0x1)', () => {
  assert.equal(parseTlsDumpLine('"x0=0x10 x1=0x20=[474554202f…0d0a] x2=0x1"…'), null);  // línea del brief: el … interno no casa
  const line = '"x0=0x10 x1=0x20=[474554202f0d0a] x2=0x1"…';
  const l = parseTlsDumpLine(line);
  assert.equal(l.regs.has('2'), false);
  assert.equal(l.regs.get('0').val, 0x10n);
  const r = reconstructTls([{ ts: 1, text: line }]);
  assert.equal(r.conns.length, 0);  // sin longitud fiable: no se inventa request {len:1, complete:true}
  assert.equal(r.unparsed, 1);
});

test('reconstructTls: empareja request (write) y response (read) por SSL*', () => {
  const ssl = 0xabcdn;
  const req = Buffer.from('POST /api/apiCore/v3/getData HTTP/1.1\r\nHost: dcs.example.com\r\nCookie: d=X; s=Y\r\n\r\n');
  const res = Buffer.from('HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"ok":1}');
  const r = reconstructTls([wr(ssl, req, req.length, 1), rd(ssl, res, res.length, 2)]);
  assert.equal(r.conns.length, 1);
  const c = r.conns[0];
  assert.equal(c.ssl, '0xabcd');
  assert.equal(c.request.len, req.length);
  assert.equal(c.request.complete, true);
  assert.equal(c.request.hex, req.toString('hex'));
  assert.match(c.request.text, /POST \/api\/apiCore\/v3\/getData/);
  assert.match(c.request.text, /Host: dcs\.example\.com/);
  assert.equal(c.response.len, res.length);
  assert.match(c.response.text, /HTTP\/1\.1 200 OK/);
});

test('reconstructTls: varias llamadas de la misma dirección se concatenan en orden de ts', () => {
  const ssl = 1n;
  const p1 = Buffer.from('GET / HTTP/1.1\r\n'), p2 = Buffer.from('Host: x\r\n\r\n');
  // Llegan desordenadas por ts: deben quedar p1 luego p2.
  const r = reconstructTls([wr(ssl, p2, p2.length, 5), wr(ssl, p1, p1.length, 2)]);
  assert.equal(r.conns[0].request.text, 'GET / HTTP/1.1\r\nHost: x\r\n\r\n');
});

test('reconstructTls: dos conexiones (dos SSL*) salen separadas', () => {
  const a = Buffer.from('REQ-A'), b = Buffer.from('REQ-B');
  const r = reconstructTls([wr(0xa1n, a, a.length, 1), wr(0xb2n, b, b.length, 2)]);
  assert.equal(r.conns.length, 2);
  const byS = Object.fromEntries(r.conns.map((c) => [c.ssl, c.request.text]));
  assert.equal(byS['0xa1'], 'REQ-A');
  assert.equal(byS['0xb2'], 'REQ-B');
});

test('reconstructTls: deref recortado -> complete:false, sin inventar bytes', () => {
  const ssl = 7n;
  const seen = Buffer.from('POST /x HTTP/1.1');  // se vieron 16 B
  const r = reconstructTls([wr(ssl, seen, seen.length + 100, 1, { missing: 100 })]);  // el buffer real medía 116
  assert.equal(r.conns[0].request.complete, false);
  assert.equal(r.conns[0].request.len, seen.length);  // solo los bytes efectivamente vistos
  assert.equal(r.conns[0].request.text, 'POST /x HTTP/1.1');
});

test('reconstructTls: read ilegible al retorno -> response incompleto, no basura', () => {
  const r = reconstructTls([{ ts: 1, text: 'x0=0x9 x1=0x8000=[?] ret=0x80' }]);
  assert.equal(r.conns[0].response.complete, false);
  assert.equal(r.conns[0].response.len, 0);
});

test('reconstructTls: sin eventos reconocidos devuelve note, no éxito vacío', () => {
  const r = reconstructTls([{ ts: 1, text: 'basura' }, { ts: 2, text: 'x9=0x1' }]);
  assert.equal(r.conns.length, 0);
  assert.equal(r.eventsSeen, 2);
  assert.equal(r.unparsed, 2);
  assert.match(r.note, /SSL_write\/SSL_read/);
});

test('reconstructTls: ignora un evento sin SSL* o sin longitud', () => {
  const r = reconstructTls([
    { ts: 1, text: 'x1=0x7000=[4142] x2=0x2' },       // sin x0
    { ts: 2, text: 'x0=0x5 x1=0x7000=[4142]' },         // sin x2 ni ret
  ]);
  assert.equal(r.conns.length, 0);
  assert.equal(r.unparsed, 2);
});

test('reconstructTls: ret=-1 (SSL_read fallido) se descarta, no se anexan bytes viejos', () => {
  for (const ret of ['0xffffffffffffffff', '0xffffffff']) {
    const r = reconstructTls([{ ts: 1, text: `x0=0x5 x1=0x8000=[41424344] ret=${ret}` }]);
    assert.equal(r.conns.length, 0);
    assert.equal(r.unparsed, 1);
  }
});

test('splitDropMarkers: saca los avisos "dropped=N" (con o sin comillas) y suma N', () => {
  const evs = [{ text: 'x0=0x10 x1=0x20=[48] x2=0x1' }, { text: 'dropped=3' }, { text: '"dropped=2"' }, { text: 'x0=0x10' }];
  const r = splitDropMarkers(evs);
  assert.equal(r.dropped, 5);
  assert.equal(r.events.length, 2);
  assert.deepEqual(splitDropMarkers([{ text: 'x0=0x1' }]).dropped, 0);
});
