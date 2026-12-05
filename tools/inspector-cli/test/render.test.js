import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { annotateBytes } from '../lib/render.js';

const mk = (buf, extra = {}) => ({ bytes: Buffer.from(buf).toString('base64'), len: buf.length, totalLen: buf.length, truncated: false, ...extra });
const one = (buf, extra) => annotateBytes({ copies: [{ value: mk(buf, extra) }] }).copies[0].value;

test('JSON, UTF-8, hex y base64 en texto', () => {
  const j = one(Buffer.from('{"a":1,"b":[true]}'));
  assert.equal(j.bytesKind, 'json'); assert.match(j.view, /"a"/);
  assert.equal(one(Buffer.from('hola mundo ñandú, esto es texto')).bytesKind, 'utf8');
  assert.equal(one(Buffer.from('e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855')).bytesKind, 'hex');
  const b = one(Buffer.from(Buffer.from('secreto largo para base64!').toString('base64')));
  assert.equal(b.bytesKind, 'base64'); assert.match(b.view, /secreto/);
});

test('certificado X.509 real (CN); truncado no es x509', () => {
  const pem = readFileSync(new URL('./fixtures/cert.pem', import.meta.url), 'utf8');
  const der = Buffer.from(pem.replace(/-----[^-]+-----|\s/g, ''), 'base64');
  const v = one(der);
  assert.equal(v.bytesKind, 'x509'); assert.match(v.view, /test\.example/);
  const t = one(der.subarray(0, 100), { truncated: true, totalLen: der.length });
  assert.notEqual(t.bytesKind, 'x509');
});

test('protobuf conservador, binario, base64 inválido, truncado', () => {
  const pb = Buffer.from([0x08, 0x96, 0x01, 0x12, 0x03, 0x61, 0x62, 0x63, 0x1a, 0x02, 0x08, 0x01]);
  assert.equal(one(pb).bytesKind, 'protobuf');
  assert.notEqual(one(Buffer.from('abc')).bytesKind, 'protobuf');
  assert.equal(one(Buffer.from([0xff, 0xfe, 0x00, 0x80, 0x99, 0xc3, 0x28, 0x01, 0x02])).bytesKind, 'binary');
  const bad = annotateBytes({ x: { bytes: '!!!no es b64@@', len: 3 } }).x;
  assert.ok(['binary', 'unknown'].includes(bad.bytesKind));
  const tj = one(Buffer.from('{"a":1,"b":'), { truncated: true });
  assert.notEqual(tj.bytesKind, 'json');
});

test('emoji cuentan como imprimibles (JSON y utf8)', () => {
  assert.equal(one(Buffer.from('😀😀😀😀😀😀')).bytesKind, 'utf8');
  assert.equal(one(Buffer.from('{"e":"😀😀😀😀😀😀"}')).bytesKind, 'json');
});

test('texto normal de 16 letras no es base64; hex muestra lo decodificado y la vista total <= 512', () => {
  const t = one(Buffer.from('HelloWorldSample'));
  assert.equal(t.bytesKind, 'utf8'); assert.equal(t.view, 'HelloWorldSample');
  const h = one(Buffer.from('68656c6c6f20776f726c64'));
  assert.equal(h.bytesKind, 'hex'); assert.equal(h.view, '11 bytes: hello world');
  const long = one(Buffer.from('ab'.repeat(2000)));
  assert.equal(long.bytesKind, 'hex'); assert.ok(long.view.length <= 512);
});

test('clip no parte un par sustituto', () => {
  const v = one(Buffer.from('😀'.repeat(300))).view;
  assert.ok(v.length <= 512);
  assert.doesNotMatch(v, /[\ud800-\udbff](?![\udc00-\udfff])|(?<![\ud800-\udbff])[\udc00-\udfff]/);
});

test('no lanza, conserva bytes, view acotado y claves nuevas fuera de DATA_KEYS', () => {
  assert.equal(annotateBytes(null), null);
  assert.deepEqual(annotateBytes({ bytes: 5 }), { bytes: 5 });
  const big = one(Buffer.from(JSON.stringify({ s: 'x'.repeat(5000) })));
  assert.ok(big.view.length <= 512); assert.ok(big.bytes.length > 0);
  for (const k of Object.keys(big)) if (!['bytes', 'len', 'totalLen', 'truncated'].includes(k)) assert.ok(!/^(chunk|data|base64|hex|ascii)$/.test(k));
});
