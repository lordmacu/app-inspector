// Post-proceso PURO de los eventos `nhook` de crypto/sha256.block (localizado con --insn sha256 o por simbolo Go):
// reconstruye el mensaje hasheado por cada contexto `dig` y, si es un HMAC-SHA256, recupera la clave. No habla con el
// dispositivo: recibe los eventos ya grabados. El agente vuelca x0 = dig (puntero del contexto, para agrupar), x1 = p.ptr
// (con deref de sus bytes) y x2 = p.len; `block` consume len & ~63 bytes por llamada y deja el resto en dig.

const RE = /^x(\d+)=0x([0-9a-fA-F]+)(?:=\[(\?|[0-9a-fA-F]*(?:\.\.\.\+\d+)?)\])?$/;

/** Parsea una linea de volcado nhook a { regs: Map<numero, {val:BigInt, bytes:Buffer|null, missing:number}> }.
 *  bytes = el deref (null si el registro no se derefeo); missing = bytes que el agente no pudo leer (marca `...+N` o `[?]`). */
export function parseDumpLine(text) {
  if (typeof text !== 'string') return null;
  const regs = new Map();
  for (const tok of text.trim().split(/\s+/)) {
    if (!tok) continue;
    const m = RE.exec(tok);
    if (!m) return null;
    const reg = Number(m[1]);
    const val = BigInt('0x' + m[2]);
    let bytes = null, missing = 0;
    if (m[3] !== undefined) {
      if (m[3] === '?') { bytes = Buffer.alloc(0); missing = Infinity; }  // deref ilegible: faltan todos
      else {
        const mt = /\.\.\.\+(\d+)$/.exec(m[3]);
        const hex = mt ? m[3].slice(0, -mt[0].length) : m[3];
        bytes = Buffer.from(hex, 'hex');
        if (mt) missing = Number(mt[1]);  // recorte por tope de evento: faltan N bytes del final
      }
    }
    regs.set(reg, { val, bytes, missing });
  }
  return { regs };
}

const xorByte = (buf, b) => { const o = Buffer.allocUnsafe(buf.length); for (let i = 0; i < buf.length; i++) o[i] = buf[i] ^ b; return o; };
const trimRightZeros = (buf) => { let e = buf.length; while (e > 0 && buf[e - 1] === 0) e--; return buf.subarray(0, e); };

/** Reconstruye mensaje(s) y clave HMAC a partir de los eventos nhook de crypto/sha256.block.
 *  events: [{ts?, text}] (ts opcional; sin el, se respeta el orden de llegada).
 *  Devuelve { digests:[{dig, messageHex, messageLen, verifiedLen}], hmac?:{keyHex, ipadDig, opadDig, crosschecked} }. */
export function reconstructHmacSha256(events) {
  const groups = new Map();  // digHex -> { dig:BigInt, calls:[{ts, len, bytes, missing}] }
  events.forEach((ev, i) => {
    const line = parseDumpLine(ev && ev.text);
    if (!line) return;
    const x0 = line.regs.get(0), x1 = line.regs.get(1), x2 = line.regs.get(2);
    if (!x0 || !x2) return;  // sin dig o sin len no se puede agrupar/recortar
    const key = x0.val.toString(16);
    if (!groups.has(key)) groups.set(key, { dig: x0.val, calls: [] });
    groups.get(key).calls.push({
      ts: typeof (ev.ts) === 'number' ? ev.ts : i,
      len: Number(x2.val),
      bytes: x1 && x1.bytes ? x1.bytes : Buffer.alloc(0),
      missing: x1 ? x1.missing : Infinity,
    });
  });

  const res = [];
  for (const [, g] of groups) {
    g.calls.sort((a, b) => (a.ts - b.ts));
    let full = Buffer.alloc(0), incomplete = false;
    for (const c of g.calls) {
      const blockLen = c.len - (c.len % 64);  // block procesa solo bloques completos
      const take = Math.min(blockLen, c.bytes.length);
      full = Buffer.concat([full, c.bytes.subarray(0, take)]);
      if (take < blockLen) incomplete = true;  // faltaron bytes (deref capado/recortado o ilegible): no inventar
    }
    // Padding de Sum: 0x80, ceros y los 8 bytes finales = longitud del mensaje en BITS big-endian.
    let verifiedLen = false, messageLen = null, message = null;
    if (!incomplete && full.length >= 64 && full.length % 64 === 0) {
      const bitLen = full.readBigUInt64BE(full.length - 8);
      if (bitLen % 8n === 0n) {
        const ml = Number(bitLen / 8n);
        if (ml >= 0 && ml < full.length - 8 && full[ml] === 0x80) {
          let zeros = true;
          for (let k = ml + 1; k < full.length - 8; k++) if (full[k] !== 0) { zeros = false; break; }
          if (zeros) { verifiedLen = true; messageLen = ml; message = full.subarray(0, ml); }
        }
      }
    }
    res.push({
      dig: g.dig,
      full,
      firstBlock: full.length >= 64 ? full.subarray(0, 64) : null,
      out: {
        dig: '0x' + g.dig.toString(16),
        messageHex: verifiedLen ? message.toString('hex') : full.toString('hex'),
        messageLen: verifiedLen ? messageLen : null,  // sin verificar: null, nunca una longitud falsa
        verifiedLen,
      },
    });
  }

  const digests = res.map((r) => r.out);
  let hmac;
  // HMAC = H(key^opad ‖ H(key^ipad ‖ msg)); ipad=0x36·64, opad=0x5c·64. El primer bloque de cada dig es key_padded^byte;
  // el par interno/externo cumple fb_i XOR fb_o == 0x36^0x5c == 0x6a en los 64 bytes. El relleno (clave < 64 B) delata
  // cual es ipad (acaba en 0x36) y cual opad (0x5c).
  for (let i = 0; i < res.length && !hmac; i++) {
    for (let j = i + 1; j < res.length; j++) {
      const a = res[i].firstBlock, b = res[j].firstBlock;
      if (!a || !b) continue;
      let ok = true;
      for (let k = 0; k < 64 && ok; k++) if ((a[k] ^ b[k]) !== 0x6a) ok = false;
      if (!ok) continue;
      let ipad, opad;
      if (a[63] === 0x36 || b[63] === 0x5c) { ipad = res[i]; opad = res[j]; }
      else if (b[63] === 0x36 || a[63] === 0x5c) { ipad = res[j]; opad = res[i]; }
      else { ipad = res[i]; opad = res[j]; }  // clave de 64 B exactos: el XOR no basta para orientar, se reporta igual
      const key = trimRightZeros(xorByte(ipad.firstBlock, 0x36));
      const crosschecked = Buffer.compare(xorByte(ipad.firstBlock, 0x36), xorByte(opad.firstBlock, 0x5c)) === 0;
      hmac = { keyHex: key.toString('hex'), ipadDig: '0x' + ipad.dig.toString(16), opadDig: '0x' + opad.dig.toString(16), crosschecked };
      break;
    }
  }
  return hmac ? { digests, hmac } : { digests };
}
