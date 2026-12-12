import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { recompute, withRecompute } from '../lib/cryptoops.js';
import { compact } from '../lib/compact.js';

const by = (b) => ({ len: b.length, totalLen: b.length, truncated: false, bytes: Buffer.from(b).toString('base64') });
const op = (alg, input, out, key) => ({ algorithm: alg, open: false, input: by(Buffer.from(input)), output: by(out), ...(key ? { key: by(Buffer.from(key)) } : {}) });

test('recompute: HMAC y digest estándar coinciden, un byte cambiado no', () => {
  const h = crypto.createHmac('sha256', 'k').update('msg').digest();
  assert.equal(recompute(op('HmacSHA256', 'msg', h, 'k')), 'match');
  assert.equal(recompute(op('HmacSHA256', 'msg', h, 'otra')), 'mismatch');
  assert.equal(recompute(op('SHA-256', 'msg', crypto.createHash('sha256').update('msg').digest())), 'match');
  assert.equal(recompute(op('MD5', 'msg', crypto.createHash('md5').update('msg').digest())), 'match');
});

test('recompute: n/a si falta clave, está abierta, parcial, recortada o el algoritmo es raro', () => {
  const h = crypto.createHmac('sha256', 'k').update('msg').digest();
  assert.equal(recompute(op('HmacSHA256', 'msg', h)), 'n/a');
  assert.equal(recompute({ ...op('HmacSHA256', 'msg', h, 'k'), open: true }), 'n/a');
  assert.equal(recompute({ ...op('HmacSHA256', 'msg', h, 'k'), partial: true }), 'n/a');
  const t = op('HmacSHA256', 'msg', h, 'k'); t.input.truncated = true;
  assert.equal(recompute(t), 'n/a');
  assert.equal(recompute(op('FirmaX', 'msg', h)), 'n/a');
});

test('withRecompute sin keepBytes quita bytes de los objetos con sha256', () => {
  const o = op('SHA-1', 'a', crypto.createHash('sha1').update('a').digest());
  o.input.sha256 = 'z'; o.output.sha256 = 'z';
  const r = withRecompute({ ops: [o] }, false);
  assert.equal(r.ops[0].recomputed, 'match');
  assert.equal(r.ops[0].input.bytes, undefined);
});

test('compact parte la lista ops y deja next en el id de la última operación que queda', () => {
  const ops = Array.from({ length: 100 }, (_, i) => ({ id: i + 1, endId: i + 2, class: 'javax.crypto.Mac', steps: [{ id: i + 1, sig: 'x'.repeat(300) }] }));
  const r = compact({ count: 100, truncated: false, next: 41, scannedTo: 41, ops, orphans: [] });
  assert.ok(Buffer.byteLength(JSON.stringify(r)) <= 24576 && r.ops.length < 100);
  assert.equal(r.next, r.ops.at(-1).id);
  assert.equal(r.truncated, true);
});

test('recompute: inputIncomplete da n/a, no mismatch', () => {
  const h = crypto.createHmac('sha256', 'k').update('msg').digest();
  assert.equal(recompute({ ...op('HmacSHA256', 'msg', h, 'k'), inputIncomplete: true }), 'n/a');
});

test('recompute: AES-CBC/ECB coincide con key+IV, cambia la key y no', () => {
  const key = crypto.randomBytes(32), iv = crypto.randomBytes(16), pt = Buffer.from('mensaje de 16+ bytes para cbc');
  const opIv = (alg, input, out, k, ivb) => ({ ...op(alg, input, out, k), ...(ivb ? { iv: by(Buffer.from(ivb)) } : {}) });
  // CBC: op captura un cifrado (input=claro, output=cifrado) -> match en el sentido cifrar
  const enc = crypto.createCipheriv('aes-256-cbc', key, iv); const full = Buffer.concat([enc.update(pt), enc.final()]);
  assert.equal(recompute(opIv('AES/CBC/PKCS5Padding', pt, full, key, iv)), 'match');
  // op captura un descifrado (input=cifrado, output=claro) -> match en el sentido descifrar
  assert.equal(recompute(opIv('AES/CBC/PKCS5Padding', full, pt, key, iv)), 'match');
  // key equivocada -> mismatch; sin IV en CBC -> n/a
  assert.equal(recompute(opIv('AES/CBC/PKCS5Padding', pt, full, crypto.randomBytes(32), iv)), 'mismatch');
  assert.equal(recompute(opIv('AES/CBC/PKCS5Padding', pt, full, key)), 'n/a');
  // ECB (sin IV)
  const ecb = crypto.createCipheriv('aes-256-ecb', key, null); const ectp = Buffer.concat([ecb.update(pt), ecb.final()]);
  assert.equal(recompute(op('AES/ECB/PKCS5Padding', pt, ectp, key)), 'match');
});
