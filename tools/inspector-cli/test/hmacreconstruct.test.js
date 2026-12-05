import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { parseDumpLine, reconstructHmacSha256 } from '../lib/hmacreconstruct.js';

// Relleno SHA-256: 0x80, ceros y la longitud en BITS big-endian; total multiplo de 64.
function pad(buf) {
  const bitLen = BigInt(buf.length) * 8n;
  let padLen = (64 - ((buf.length + 9) % 64)) % 64;
  const out = Buffer.concat([buf, Buffer.from([0x80]), Buffer.alloc(padLen), Buffer.alloc(8)]);
  out.writeBigUInt64BE(bitLen, out.length - 8);
  return out;
}
// Un evento nhook: x0=dig, x1=ptr con deref de `derefBytes`, x2=fullLen (lo que recibe block).
function ev(dig, ptr, fullLen, derefBytes, ts, { missing = 0, unreadable = false } = {}) {
  const d = unreadable ? '=[?]' : `=[${derefBytes.toString('hex')}${missing ? `...+${missing}` : ''}]`;
  return { ts, text: `x0=0x${dig.toString(16)} x1=0x${ptr.toString(16)}${d} x2=0x${fullLen.toString(16)}` };
}
// Bloques ipad/opad de una clave (la clave > 64 B se hashea primero; luego cero-padding a 64).
function keyPadded(key) {
  const k = key.length > 64 ? crypto.createHash('sha256').update(key).digest() : key;
  return Buffer.concat([k, Buffer.alloc(64 - k.length)]);
}
const xorAll = (buf, b) => Buffer.from(buf.map((x) => x ^ b));
// Eventos de un HMAC-SHA256(key, msg): contexto interno (dig i) y externo (dig o).
function hmacEvents(key, msg, digIn = 0x1111n, digOut = 0x2222n) {
  const kp = keyPadded(key);
  const inner = Buffer.concat([xorAll(kp, 0x36), msg]);
  const innerDigest = crypto.createHash('sha256').update(inner).digest();
  const outer = Buffer.concat([xorAll(kp, 0x5c), innerDigest]);
  const pi = pad(inner), po = pad(outer);
  return [ev(digIn, 0x7000n, pi.length, pi, 1), ev(digOut, 0x8000n, po.length, po, 2)];
}

test('parseDumpLine: registros, deref, recorte ...+N y [?]', () => {
  const r = parseDumpLine('x0=0x1111 x1=0x7000=[aabbcc] x2=0x80').regs;
  assert.equal(r.get(0).val, 0x1111n);
  assert.equal(r.get(0).bytes, null);
  assert.deepEqual(r.get(1).bytes, Buffer.from('aabbcc', 'hex'));
  assert.equal(r.get(2).val, 0x80n);
  const t = parseDumpLine('x1=0x7000=[aabb...+16]').regs.get(1);
  assert.deepEqual(t.bytes, Buffer.from('aabb', 'hex'));
  assert.equal(t.missing, 16);
  const q = parseDumpLine('x1=0x7000=[?]').regs.get(1);
  assert.equal(q.missing, Infinity);
  assert.equal(parseDumpLine('basura no-token'), null);
});

test('reconstruct: mensaje SHA-256 simple, longitud verificada', () => {
  const msg = Buffer.from('hola mundo cripto nativo');
  const p = pad(msg);
  const { digests, hmac } = reconstructHmacSha256([ev(0x5000n, 0x9000n, p.length, p, 1)]);
  assert.equal(hmac, undefined);
  assert.equal(digests.length, 1);
  assert.equal(digests[0].verifiedLen, true);
  assert.equal(digests[0].messageLen, msg.length);
  assert.equal(digests[0].messageHex, msg.toString('hex'));
});

test('reconstruct: concatena varias llamadas en orden de ts', () => {
  const msg = crypto.randomBytes(200);
  const p = pad(msg);  // 256 B (4 bloques); se parte en dos llamadas de 128 B
  const c1 = p.subarray(0, 128), c2 = p.subarray(128);
  const events = [ev(0x5000n, 0x9000n, c2.length, c2, 2), ev(0x5000n, 0x9000n, c1.length, c1, 1)];
  const { digests } = reconstructHmacSha256(events);
  assert.equal(digests[0].verifiedLen, true);
  assert.equal(digests[0].messageLen, msg.length);
  assert.equal(digests[0].messageHex, msg.toString('hex'));
});

test('reconstruct: recupera la clave HMAC-SHA256 y cruza ipad/opad', () => {
  const key = Buffer.from('clave-secreta-de-firma');
  const msg = Buffer.from('payload a firmar');
  // La simulacion es un HMAC valido (node:crypto lo confirma).
  const inner = Buffer.concat([xorAll(keyPadded(key), 0x36), msg]);
  const outer = Buffer.concat([xorAll(keyPadded(key), 0x5c), crypto.createHash('sha256').update(inner).digest()]);
  assert.equal(crypto.createHash('sha256').update(outer).digest('hex'),
    crypto.createHmac('sha256', key).update(msg).digest('hex'));
  const { hmac } = reconstructHmacSha256(hmacEvents(key, msg));
  assert.ok(hmac);
  assert.equal(hmac.keyHex, key.toString('hex'));
  assert.equal(hmac.crosschecked, true);
  assert.equal(hmac.ipadDig, '0x1111');
  assert.equal(hmac.opadDig, '0x2222');
});

test('reconstruct: el orden de los dig no altera la recuperacion de clave', () => {
  const key = Buffer.from('otra-clave');
  const evs = hmacEvents(key, Buffer.from('x')).reverse();
  assert.equal(reconstructHmacSha256(evs).hmac.keyHex, key.toString('hex'));
});

test('reconstruct: clave > 64 B se recupera como H(key)', () => {
  const key = crypto.randomBytes(100);
  const { hmac } = reconstructHmacSha256(hmacEvents(key, Buffer.from('m')));
  assert.equal(hmac.keyHex, crypto.createHash('sha256').update(key).digest('hex'));
});

test('reconstruct: mensaje > 8 KiB completo en varias llamadas', () => {
  const msg = crypto.randomBytes(20000);
  const p = pad(msg);  // ~20 KiB; se trocea en bloques de 8192 (multiplo de 64)
  const events = [];
  for (let off = 0, ts = 1; off < p.length; off += 8192, ts++) {
    const c = p.subarray(off, off + 8192);
    events.push(ev(0x6000n, 0xA000n, c.length, c, ts));
  }
  const { digests } = reconstructHmacSha256(events);
  assert.equal(digests[0].verifiedLen, true);
  assert.equal(digests[0].messageLen, msg.length);
  assert.equal(digests[0].messageHex, msg.toString('hex'));
});

test('reconstruct: llamada > 8 KiB con deref capado -> verifiedLen false, sin mensaje falso', () => {
  const msg = crypto.randomBytes(10000);
  const p = pad(msg);  // > 8192; una sola llamada pero el deref solo trae 8192 B
  const got = p.subarray(0, 8192);
  const { digests } = reconstructHmacSha256([ev(0x6000n, 0xA000n, p.length, got, 1, { missing: p.length - 8192 })]);
  assert.equal(digests[0].verifiedLen, false);
  assert.equal(digests[0].messageLen, null);  // nunca una longitud inventada
});

test('reconstruct: deref ilegible [?] -> verifiedLen false', () => {
  const p = pad(Buffer.from('abc'));
  const { digests } = reconstructHmacSha256([ev(0x7000n, 0xB000n, p.length, Buffer.alloc(0), 1, { unreadable: true })]);
  assert.equal(digests[0].verifiedLen, false);
});
