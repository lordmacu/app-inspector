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
// Un evento nhook: x0=dig, x1=ptr con deref de `derefBytes`, x2=fullLen (lo que recibe block). `quoted` imita la forma
// REAL del dispositivo: TextFormat.value envuelve el WireValue.Str en comillas literales (y … si el valor venia recortado).
function ev(dig, ptr, fullLen, derefBytes, ts, { missing = 0, unreadable = false, quoted = false, cut = false } = {}) {
  const d = unreadable ? '=[?]' : `=[${derefBytes.toString('hex')}${missing ? `...+${missing}` : ''}]`;
  let text = `x0=0x${dig.toString(16)} x1=0x${ptr.toString(16)}${d} x2=0x${fullLen.toString(16)}`;
  if (quoted) text = `"${text}"${cut ? '…' : ''}`;
  return { ts, text };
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
// Dos contextos cuyos primeros bloques XOR 0x6a (parecen ipad/opad) pero con mensajes de 96 B cuyas colas son aleatorias:
// NO enlazan por digest en ninguna direccion -> empate genuinamente ambiguo (no es un HMAC real).
function ambiguousTie(digA = 0x1111n, digB = 0x2222n) {
  const p = crypto.randomBytes(64);
  const q = Buffer.from(p.map((x) => x ^ 0x6a));
  const mi = Buffer.concat([p, crypto.randomBytes(32)]);  // 96 B
  const mj = Buffer.concat([q, crypto.randomBytes(32)]);  // 96 B; colas aleatorias -> sin enlace de digest
  return [ev(digA, 0x7000n, pad(mi).length, pad(mi), 1), ev(digB, 0x8000n, pad(mj).length, pad(mj), 2)];
}
// HMAC real pero con el externo INCOMPLETO (deref capado): la captura no puede resolver el par (ni longitud ni enlace ni
// relleno con clave de 64 B) -> ambiguo genuino. Es el único caso que debe quedar como hmac.ambiguous.
function ambiguousIncomplete(digIn = 0x1111n, digOut = 0x2222n) {
  const key = Buffer.alloc(64, 0x41);  // 64 B: el relleno no orienta
  const inner = Buffer.concat([xorAll(key, 0x36), crypto.randomBytes(32)]);  // 96 B, completo
  const outer = Buffer.concat([xorAll(key, 0x5c), crypto.createHash('sha256').update(inner).digest()]);  // 96 B
  const pi = pad(inner), po = pad(outer);
  return [ev(digIn, 0x7000n, pi.length, pi, 1),
          ev(digOut, 0x8000n, po.length, po.subarray(0, 64), 2, { missing: po.length - 64 })];  // externo incompleto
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

test('parseDumpLine: acepta la forma REAL del dispositivo (comillas de TextFormat.value y … de recorte)', () => {
  const real = '"x0=0x1111 x1=0x7000=[aabbcc] x2=0x80"';  // como llega event.text tras parsear el JSON del Inspector
  const r = parseDumpLine(real).regs;
  assert.equal(r.get(0).val, 0x1111n);
  assert.deepEqual(r.get(1).bytes, Buffer.from('aabbcc', 'hex'));
  assert.equal(r.get(2).val, 0x80n);
  const cut = parseDumpLine('"x0=0x1 x1=0x2=[aa...+8] x2=0x40"…').regs;  // valor recortado por el tope del evento
  assert.deepEqual(cut.get(1).bytes, Buffer.from('aa', 'hex'));
  assert.equal(cut.get(1).missing, 8);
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

test('reconstruct: un mismo dig reusado en dos ops se parte por hueco temporal (y cada op concatena sus bloques)', () => {
  // Go reusa el mismo contexto (dig x0) entre operaciones. Sin partir por tiempo, los bloques de dos mensajes distintos
  // caidos en la misma direccion se concatenarian en uno corrupto. ts en ns: < 2 ms = misma op; >= 2 ms = op nueva.
  const dig = 0x5000n;
  const mA = crypto.randomBytes(200), mB = Buffer.from('otro mensaje de otra operacion');
  const pA = pad(mA);  // 256 B, se parte en dos llamadas DENTRO de la op (gap 500 ns)
  const events = [
    ev(dig, 0x9000n, 128, pA.subarray(0, 128), 1_000),
    ev(dig, 0x9000n, pA.length - 128, pA.subarray(128), 1_500),   // misma op A: concatena
    ev(dig, 0x9000n, pad(mB).length, pad(mB), 10_000_000),        // 10 ms despues: op B
  ];
  const { digests } = reconstructHmacSha256(events);
  assert.equal(digests.length, 2);                               // dos ops, no un blob mezclado
  assert.equal(digests[0].messageHex, mA.toString('hex'));       // op A completa pese a venir en dos llamadas
  assert.equal(digests[1].messageHex, mB.toString('hex'));
  assert.ok(digests[0].verifiedLen && digests[1].verifiedLen);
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

test('reconstruct: mensaje > 8 KiB completo en varias llamadas (hex capado, largo real aparte)', () => {
  const msg = crypto.randomBytes(20000);
  const p = pad(msg);  // ~20 KiB; se trocea en bloques de 8192 (multiplo de 64)
  const events = [];
  for (let off = 0, ts = 1; off < p.length; off += 8192, ts++) {
    const c = p.subarray(off, off + 8192);
    events.push(ev(0x6000n, 0xA000n, c.length, c, ts));
  }
  const d = reconstructHmacSha256(events).digests[0];
  assert.equal(d.verifiedLen, true);
  assert.equal(d.messageLen, msg.length);   // el largo real, verificado
  assert.equal(d.rawLen, msg.length);
  assert.equal(d.messageHexTruncated, true);  // el hex se capa, NO se recorta en silencio
  assert.equal(d.messageHex.length, 512);
  assert.equal(d.messageHex, msg.toString('hex').slice(0, 512));  // prefijo correcto, no basura clipada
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
  assert.equal(digests[0].messageLen, null);
});

test('CONTRATO: con eventos en la forma REAL del Inspector (comillas) recupera la clave, no un exito vacio', () => {
  const key = Buffer.from('clave-real-firma');
  const msg = Buffer.from('cuerpo a firmar');
  // Como los devuelve inspector_events: event.text lleva las comillas de TextFormat.value.
  const kp = keyPadded(key);
  const inner = Buffer.concat([xorAll(kp, 0x36), msg]);
  const outer = Buffer.concat([xorAll(kp, 0x5c), crypto.createHash('sha256').update(inner).digest()]);
  const pi = pad(inner), po = pad(outer);
  const events = [ev(0x1111n, 0x7000n, pi.length, pi, 1, { quoted: true }), ev(0x2222n, 0x8000n, po.length, po, 2, { quoted: true })];
  const out = reconstructHmacSha256(events);
  assert.ok(out.hmac, 'debe reconstruir con eventos reales (no digests vacios)');
  assert.equal(out.hmac.keyHex, key.toString('hex'));
  assert.equal(out.hmac.crosschecked, true);
});

test('reconstruct: entrada no reconocida se REPORTA (no exito vacio)', () => {
  const r = reconstructHmacSha256([{ ts: 1, text: 'esto no es un volcado' }, { ts: 2, text: 'x9=mal' }]);
  assert.deepEqual(r.digests, []);
  assert.equal(r.eventsSeen, 2);
  assert.equal(r.unparsed, 2);
  assert.ok(r.note && r.note.length > 0);
  assert.equal(r.hmac, undefined);
});

test('reconstruct: clave 64 B + externo INCOMPLETO -> ambiguo (no orientar por 96 cuando un largo no está verificado)', () => {
  const key = Buffer.alloc(64, 0x41);       // ancho completo: el relleno no orienta
  const msg = crypto.randomBytes(32);        // interno hashea 96 B (verificado)
  const kp = keyPadded(key);
  const inner = Buffer.concat([xorAll(kp, 0x36), msg]);        // 96 B
  const innerDigest = crypto.createHash('sha256').update(inner).digest();
  const outer = Buffer.concat([xorAll(kp, 0x5c), innerDigest]); // 96 B
  const pi = pad(inner), po = pad(outer);
  // El externo llega INCOMPLETO (deref capado): su primer bloque está, pero su longitud no se verifica.
  const events = [ev(0x1111n, 0x7000n, pi.length, pi, 1),
                  ev(0x2222n, 0x8000n, po.length, po.subarray(0, 64), 2, { missing: po.length - 64 })];
  const { hmac } = reconstructHmacSha256(events);
  assert.ok(hmac);
  assert.equal(hmac.ambiguous, true);   // antes: is96(interno) && !is96(externo) orientaba al revés y daba clave falsa
  assert.equal(hmac.keyHex, null);
  assert.equal(hmac.crosschecked, false);
});

test('reconstruct: un par ambiguo no detiene la búsqueda; devuelve el par determinable de la sesión', () => {
  const ambig = ambiguousIncomplete(0x1111n, 0x2222n);  // ambiguo genuino (externo incompleto): se reserva pero no corta
  const key = Buffer.from('clave-corta-determinable');
  const det = hmacEvents(key, Buffer.from('hola'), 0x3333n, 0x4444n);  // HMAC real: resoluble
  const { hmac } = reconstructHmacSha256([...ambig, ...det]);  // el ambiguo va primero
  assert.ok(hmac);
  assert.equal(hmac.ambiguous, undefined);     // antes: el ambiguo se asignaba y cortaba ambos bucles
  assert.equal(hmac.keyHex, key.toString('hex'));
  assert.equal(hmac.crosschecked, true);
});

test('reconstruct: mensaje de 32 B y clave corta (interno y externo ambos 96 B) -> empate resuelto por enlace de digest', () => {
  const key = Buffer.from('clave-corta');
  const events = hmacEvents(key, Buffer.alloc(32, 0xdd));  // msg 32 B -> interno 96 B y externo 96 B (empate de longitud)
  const { hmac } = reconstructHmacSha256(events);
  assert.ok(hmac);
  assert.equal(hmac.crosschecked, true);  // empate resuelto por el enlace de digest bidireccional (no por relleno)
  assert.equal(hmac.keyHex, key.toString('hex'));
  assert.equal(hmac.ipadDig, '0x1111');
  assert.equal(hmac.opadDig, '0x2222');
});

test('reconstruct: empate 96 B con clave de 64 B que acaba en 0x6a -> enlace bidireccional, no relleno (determinista)', () => {
  const key = Buffer.alloc(64, 0x41);
  key[63] = 0x6a;  // el relleno se invierte (ipad.fb acaba en 0x5c, opad.fb en 0x36): la heuristica del ultimo byte fallaria
  const events = hmacEvents(key, Buffer.alloc(32, 0xcc));  // msg 32 B -> interno y externo ambos 96 B (empate)
  const { hmac } = reconstructHmacSha256(events);
  assert.ok(hmac);                        // antes (r5): el relleno invertia y el digest rechazaba la unica orientacion -> sin HMAC
  assert.equal(hmac.crosschecked, true);
  assert.equal(hmac.keyHex, key.toString('hex'));
  assert.equal(hmac.ipadDig, '0x1111');
  assert.equal(hmac.opadDig, '0x2222');
});

test('reconstruct: captura completa, clave de 64 B que acaba en 0x6a -> la longitud manda sobre el relleno (clave correcta)', () => {
  const key = Buffer.alloc(64, 0x41);
  key[63] = 0x6a;  // invierte el ultimo byte del relleno: ipad.fb acaba en 0x5c y opad.fb en 0x36 (al reves de la heuristica)
  const events = hmacEvents(key, Buffer.alloc(16, 0xcc));  // msg 16 B: interno 80 B, externo 96 B (unico de 96)
  const { hmac } = reconstructHmacSha256(events);
  assert.ok(hmac);
  assert.equal(hmac.crosschecked, true);
  assert.equal(hmac.keyHex, key.toString('hex'));  // antes: devolvia key^0x6a como reserva no verificada
  assert.equal(hmac.ipadDig, '0x1111');
  assert.equal(hmac.opadDig, '0x2222');
});

test('reconstruct: la búsqueda SIGUE tras un mismatch de enlace hasta el par válido (externo de A entre interno y externo de B)', () => {
  const key = Buffer.alloc(64, 0x41);  // clave reusada: el interno de B casa el XOR 0x6a con el externo de A (par espurio)
  const [innerB, outerB] = hmacEvents(key, Buffer.alloc(64, 0xbb), 0x3333n, 0x4444n);  // interno 128 B, externo 96 B
  const [, outerA] = hmacEvents(key, Buffer.alloc(32, 0xaa), 0x1111n, 0x2222n);         // externo 96 B de OTRA op
  // outerA va ENTRE interno y externo de B: el par (innerB, outerA) se prueba PRIMERO, su enlace de digest no casa -> continue;
  // la búsqueda sigue hasta (innerB, outerB), que sí enlaza. Ejercita la ruta "mismatch primero, luego el par válido".
  const { hmac } = reconstructHmacSha256([innerB, outerA, outerB]);
  assert.ok(hmac);
  assert.equal(hmac.crosschecked, true);
  assert.equal(hmac.ipadDig, '0x3333');  // interno de B
  assert.equal(hmac.opadDig, '0x4444');  // externo de B (nunca 0x2222, externo de A: el enlace lo descarto y la busqueda siguio)
  assert.equal(hmac.keyHex, key.toString('hex'));
});

test('reconstruct: externo de una op con interno de otra (solo el par espurio) -> sin HMAC (no crosscheck falso)', () => {
  const key = Buffer.alloc(64, 0x41);  // clave reusada: innerB y outerA casan el XOR 0x6a pese a ser de ops distintas
  const [innerB] = hmacEvents(key, Buffer.alloc(64, 0xbb), 0x3333n, 0x4444n);  // interno 128 B
  const [, outerA] = hmacEvents(key, Buffer.alloc(32, 0xaa), 0x1111n, 0x2222n);  // externo 96 B (de OTRA op)
  const out = reconstructHmacSha256([innerB, outerA]);
  assert.equal(out.hmac, undefined);  // orienta por longitud pero el digest no enlaza -> se descarta, no se inventa clave
});

test('reconstruct: empate 96 B con el enlace fallando en AMBAS direcciones -> SIN hmac (ni ambiguo), no cruce falso', () => {
  // Captura completa con dos contextos de 96 B que casan el XOR 0x6a (p. ej. inner de una HMAC de 32 B y outer de OTRA con la
  // misma clave): el enlace de digest no casa en ninguna direccion -> par espurio, se RECHAZA (no se reserva como ambiguo).
  const out = reconstructHmacSha256(ambiguousTie(0x1111n, 0x2222n));
  assert.equal(out.hmac, undefined);
  assert.equal(out.digests.length, 2);
});
