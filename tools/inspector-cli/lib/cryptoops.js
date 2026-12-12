import { createHash, createHmac, createCipheriv, createDecipheriv } from 'node:crypto';

const DIGESTS = { md5: 'md5', sha1: 'sha1', 'sha-1': 'sha1', sha224: 'sha224', 'sha-224': 'sha224', sha256: 'sha256', 'sha-256': 'sha256', sha384: 'sha384', 'sha-384': 'sha384', sha512: 'sha512', 'sha-512': 'sha512' };

/** 'match' | 'mismatch' | 'n/a' para una operación de `capture-ops` (con bytes). Solo HMAC-<hash> y digests estándar con la operación completa. */
export function recompute(op) {
  const b64 = (x) => (x && !x.truncated && typeof x.bytes === 'string' ? Buffer.from(x.bytes, 'base64') : null);
  const input = b64(op.input), output = b64(op.output);
  if (op.open || op.partial || op.inputIncomplete || !input || !output || typeof op.algorithm !== 'string') return 'n/a';
  const alg = op.algorithm.toLowerCase();
  const hm = /^hmac-?(.+)$/.exec(alg);
  let calc;
  if (hm) {
    const key = b64(op.key), h = DIGESTS[hm[1]];
    if (!key || !h) return 'n/a';
    calc = createHmac(h, key).update(input).digest();
  } else if (DIGESTS[alg]) calc = createHash(DIGESTS[alg]).update(input).digest();
  else {
    // AES-CBC/ECB: con la key (y el IV en CBC) se confirma que lo capturado descifra/cifra de verdad. GCM y demás: n/a.
    const aes = /^aes(?:\/(cbc|ecb)(?:\/(pkcs5padding|pkcs7padding|nopadding))?)?$/.exec(alg);
    if (!aes) return 'n/a';
    const key = b64(op.key);
    if (!key || ![16, 24, 32].includes(key.length)) return 'n/a';
    const mode = aes[1] || 'ecb', pad = (aes[2] || 'pkcs5padding') !== 'nopadding';
    const iv = mode === 'cbc' ? b64(op.iv) : null;
    if (mode === 'cbc' && (!iv || iv.length !== 16)) return 'n/a';
    const name = `aes-${key.length * 8}-${mode}`;
    // El sentido (cifrar/descifrar) no está en la op: se prueban ambos; input→output que cuadre en cualquiera = key+IV correctos.
    for (const make of [createCipheriv, createDecipheriv]) {
      try { const c = make(name, key, iv); c.setAutoPadding(pad); if (Buffer.concat([c.update(input), c.final()]).equals(output)) return 'match'; }
      catch { /* padding/longitud invalidos en ese sentido: prueba el otro */ }
    }
    return 'mismatch';
  }
  return calc.equals(output) ? 'match' : 'mismatch';
}

/** Marca `recomputed` en cada operación; sin keepBytes quita los `bytes` (b64) que solo se pidieron para recalcular. */
export function withRecompute(res, keepBytes) {
  for (const op of res.ops ?? []) op.recomputed = recompute(op);
  if (!keepBytes) (function strip(v) {
    if (Array.isArray(v)) v.forEach(strip);
    else if (v && typeof v === 'object') { if (typeof v.sha256 === 'string') delete v.bytes; Object.values(v).forEach(strip); }
  })(res);
  return res;
}
