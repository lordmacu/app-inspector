import { X509Certificate } from 'node:crypto';

// Anota los byte[] capturados ({bytes:b64,len,totalLen,truncated}) con bytesKind y view. `bytes` no se toca (hay que poder reconstruir HMAC).
// Los campos nuevos NO se llaman chunk/data/base64/hex/ascii/bytes: compact.js no los recorta; por eso view se acota aquí.
const VIEW_MAX = 512, MAX_ANNOTATED = 8;
const clip = (s) => {
  if (s.length <= VIEW_MAX) return s;
  let n = VIEW_MAX - 1;
  const c = s.charCodeAt(n - 1);
  if (c >= 0xd800 && c <= 0xdbff) n--; // no partir un par sustituto
  return s.slice(0, n) + '…';
};
const utf8 = (buf) => { try { return new TextDecoder('utf-8', { fatal: true }).decode(buf); } catch { return null; } };
// por unidades UTF-16 (como s.length): los pares sustitutos de los emoji no cuentan como no imprimibles
const printable = (s) => { let bad = 0; for (let i = 0; i < s.length; i++) { const c = s.charCodeAt(i); if ((c < 32 && c !== 10 && c !== 13 && c !== 9) || c === 127) bad++; } return s.length > 0 && bad <= s.length * 0.1; };

function protobufFields(buf) {
  const out = [];
  let i = 0;
  const varint = () => {
    let v = 0, shift = 0;
    for (let n = 0; n < 10; n++) {
      if (i >= buf.length) return null;
      const b = buf[i++];
      v += (b & 0x7f) * 2 ** shift; shift += 7;
      if (!(b & 0x80)) return v;
    }
    return null;
  };
  while (i < buf.length) {
    const tag = varint();
    if (tag === null) return null;
    const n = Math.floor(tag / 8), wt = tag % 8;
    if (n < 1 || n >= 65536 || ![0, 1, 2, 5].includes(wt)) return null;
    if (wt === 0) { if (varint() === null) return null; }
    else if (wt === 1 || wt === 5) { i += wt === 1 ? 8 : 4; if (i > buf.length) return null; }
    else { const l = varint(); if (l === null || i + l > buf.length) return null; i += l; }
    out.push({ n, wt });
  }
  return out;
}

function classify(buf, truncated) {
  if (!truncated && buf[0] === 0x30 && buf.length > 4) {
    try { const c = new X509Certificate(buf); return ['x509', clip(`CN/subject: ${c.subject.replace(/\n/g, ', ')}; issuer: ${c.issuer.replace(/\n/g, ', ')}; notAfter: ${c.validTo}`)]; } catch { /* no es un cert */ }
  }
  const t = utf8(buf);
  if (t !== null && printable(t)) {
    if (!truncated && /^\s*[[{]/.test(t)) { try { JSON.parse(t); return ['json', clip(t)]; } catch { /* texto */ } }
    const s = t.trim();
    if (s.length >= 16 && s.length % 2 === 0 && /^[0-9a-fA-F]+$/.test(s)) { const d = Buffer.from(s, 'hex'), dt = utf8(d); return ['hex', clip(`${d.length} bytes: ${dt !== null && printable(dt) ? dt : s}`)]; }
    if (s.length >= 16 && s.length % 4 === 0 && /^[A-Za-z0-9+/]+={0,2}$/.test(s) && (/[0-9+/=]/.test(s) || (/[A-Z]/.test(s) && /[a-z]/.test(s)))) {
      const d = Buffer.from(s, 'base64'), dt = utf8(d);
      if (dt !== null && printable(dt)) return ['base64', clip(dt)]; // sin vista legible: es texto normal
    }
    return ['utf8', clip(t)];
  }
  if (!truncated) {
    const f = protobufFields(buf);
    if (f && f.length >= 2) return ['protobuf', clip(f.slice(0, 8).map((x) => `#${x.n}/wt${x.wt}`).join(' '))];
  }
  return ['binary', `${buf.length} bytes`];
}

function annotate(o) {
  const b = o.bytes;
  if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(b)) { o.bytesKind = 'unknown'; o.view = 'base64 inválido'; return; }
  [o.bytesKind, o.view] = classify(Buffer.from(b, 'base64'), o.truncated === true);
}

/** Recorre el resultado y anota (en sitio, máx. 8 por respuesta) los objetos con `bytes` en base64. Nunca lanza. */
export function annotateBytes(r) {
  let left = MAX_ANNOTATED;
  const walk = (v, depth) => {
    if (!v || typeof v !== 'object' || depth > 12) return;
    if (!Array.isArray(v) && typeof v.bytes === 'string' && typeof v.len === 'number') {
      if (left-- > 0) { try { annotate(v); } catch { /* sin anotación */ } }
      return;
    }
    for (const x of Object.values(v)) walk(x, depth + 1);
  };
  try { walk(r, 0); } catch { /* sin anotación */ }
  return r;
}
