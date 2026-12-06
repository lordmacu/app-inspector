// Post-proceso PURO de los eventos `nhook` de crypto/sha256.block (localizado con --insn sha256 o por simbolo Go):
// reconstruye el mensaje hasheado por cada contexto `dig` y, si es un HMAC-SHA256, recupera la clave. No habla con el
// dispositivo: recibe los eventos ya grabados. El agente vuelca x0 = dig (puntero del contexto, para agrupar), x1 = p.ptr
// (con deref de sus bytes) y x2 = p.len; `block` consume len & ~63 bytes por llamada y deja el resto en dig.

import { createHash } from 'node:crypto';

const RE = /^x(\d+)=0x([0-9a-fA-F]+)(?:=\[(\?|[0-9a-fA-F]*(?:\.\.\.\+\d+)?)\])?$/;

// Tope de hex del mensaje en la respuesta: compact() del MCP recorta a 512 cualquier campo de texto que no sea de datos
// (hex/base64 de paginacion), asi que un mensaje largo se devuelve capado explicitamente, con el largo real aparte.
const MSG_HEX_CAP = 512;

/** Parsea una linea de volcado nhook a { regs: Map<numero, {val:BigInt, bytes:Buffer|null, missing:number}> }.
 *  El `text` de un evento llega del dispositivo como un WireValue.Str: TextFormat.value lo envuelve en comillas literales
 *  ("…") y, si el valor venia recortado, anade … al final. Se quitan antes de tokenizar. bytes = el deref (null si el
 *  registro no se derefeo); missing = bytes que el agente no pudo leer (marca `...+N` o `[?]`). null si algun token no cuadra. */
export function parseDumpLine(text) {
  if (typeof text !== 'string') return null;
  let s = text.trim();
  if (s.startsWith('"')) s = s.slice(1);          // comilla de apertura de TextFormat.value
  if (s.endsWith('…')) s = s.slice(0, -1);         // marca de recorte del valor (tras la comilla de cierre)
  if (s.endsWith('"')) s = s.slice(0, -1);         // comilla de cierre
  s = s.trim();
  if (!s) return null;
  const regs = new Map();
  for (const tok of s.split(/\s+/)) {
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
  return regs.size ? { regs } : null;
}

const xorByte = (buf, b) => { const o = Buffer.allocUnsafe(buf.length); for (let i = 0; i < buf.length; i++) o[i] = buf[i] ^ b; return o; };
const trimRightZeros = (buf) => { let e = buf.length; while (e > 0 && buf[e - 1] === 0) e--; return buf.subarray(0, e); };
const xorIsConst = (a, b, c) => { for (let k = 0; k < 64; k++) if ((a[k] ^ b[k]) !== c) return false; return true; };

/** Reconstruye mensaje(s) y clave HMAC a partir de los eventos nhook de crypto/sha256.block.
 *  events: [{ts?, text}] (ts opcional; sin el, se respeta el orden de llegada).
 *  Devuelve { digests:[{dig, messageHex, messageHexTruncated, messageLen, rawLen, verifiedLen}], hmac?:{...} }.
 *  Si no se reconoce ningun evento, devuelve { digests:[], eventsSeen, unparsed, note } (no un exito vacio). */
export function reconstructHmacSha256(events) {
  const list = Array.isArray(events) ? events : [];
  const groups = new Map();  // digHex -> { dig:BigInt, calls:[{ts, len, bytes, missing}] }
  let unparsed = 0;
  list.forEach((ev, i) => {
    const line = parseDumpLine(ev && ev.text);
    if (!line) { unparsed++; return; }
    const x0 = line.regs.get(0), x1 = line.regs.get(1), x2 = line.regs.get(2);
    if (!x0 || !x2) { unparsed++; return; }  // sin dig o sin len no se puede agrupar/recortar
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
    const body = verifiedLen ? message : full;  // sin verificar: los bytes en crudo, marcados como no fiables
    const fullHex = body.toString('hex');
    res.push({
      dig: g.dig,
      full,
      firstBlock: full.length >= 64 ? full.subarray(0, 64) : null,
      out: {
        dig: '0x' + g.dig.toString(16),
        messageHex: fullHex.length > MSG_HEX_CAP ? fullHex.slice(0, MSG_HEX_CAP) : fullHex,  // capado: compact no lo recorta en silencio
        messageHexTruncated: fullHex.length > MSG_HEX_CAP,
        messageLen: verifiedLen ? messageLen : null,  // sin verificar: null, nunca una longitud falsa
        rawLen: body.length,                          // bytes efectivamente reensamblados (el largo real)
        verifiedLen,
      },
    });
  }

  const digests = res.map((r) => r.out);
  if (digests.length === 0) {
    return { digests, eventsSeen: list.length, unparsed, note: 'ningun evento nhook de crypto/sha256.block reconocido (¿capturaste con dump x0,x1:8192,x2 y category nhook?)' };
  }

  // HMAC = H(key^opad ‖ H(key^ipad ‖ msg)); ipad=0x36·64, opad=0x5c·64. El primer bloque de cada dig es key_padded^byte;
  // el par interno/externo cumple fb_i XOR fb_o == 0x36^0x5c == 0x6a en los 64 bytes. Una sesion puede tener varios HMAC:
  // si el primer par casa pero es ambiguo, se guarda como reserva y se sigue buscando un par orientable.
  let hmac, orientedFallback, ambiguousFallback;
  const m96 = (r) => r.out.verifiedLen && r.out.messageLen === 96;
  // Enlace de digest: el externo real hashea key^opad(64) ‖ H(mensaje interno), asi que su cola (bytes 64..96) == H(mensaje
  // interno). Fija deterministicamente interno/externo (y por tanto la clave) sin depender del relleno, que se invierte con
  // una clave de 64 B que acaba en 0x6a. Exige ambos mensajes completos y el externo de 96 B exactos.
  const links = (inner, outer) =>
    inner.out.verifiedLen && outer.out.verifiedLen && outer.out.messageLen === 96 &&
    outer.full.subarray(64, 96).equals(createHash('sha256').update(inner.full.subarray(0, inner.out.messageLen)).digest());
  outer:
  for (let i = 0; i < res.length; i++) {
    for (let j = i + 1; j < res.length; j++) {
      const a = res[i].firstBlock, b = res[j].firstBlock;
      if (!a || !b || !xorIsConst(a, b, 0x6a)) continue;
      const accept = (ip, op) => {
        const key = trimRightZeros(xorByte(ip.firstBlock, 0x36));
        hmac = { keyHex: key.toString('hex'), ipadDig: ip.out.dig, opadDig: op.out.dig, crosschecked: true };
      };
      const bothVerified = res[i].out.verifiedLen && res[j].out.verifiedLen;
      const i96 = m96(res[i]), j96 = m96(res[j]);
      if (bothVerified) {
        // La longitud verificada manda sobre el relleno. (a) EXACTAMENTE una mide 96 -> esa es la externa; se EXIGE el
        // enlace de digest (si no enlaza, es un par espurio entre operaciones distintas: se sigue buscando). (b) EMPATE
        // (ambas 96) -> se prueba el enlace en AMBAS direcciones y se toma la que casa.
        if (i96 && j96) {                                                       // (b) empate
          const ab = links(res[i], res[j]), ba = links(res[j], res[i]);
          if (ab && !ba) { accept(res[i], res[j]); break outer; }
          if (ba && !ab) { accept(res[j], res[i]); break outer; }
          if (!ab && !ba) continue;  // ningun enlace: par espurio (inner de una HMAC, outer de OTRA con misma clave) -> rechazar
          // ab && ba (colision, no deberia): no se puede fijar la direccion -> ambiguo (cae al fallback de abajo)
        } else if (j96 && !i96) {                                               // (a) el externo es res[j]
          if (links(res[i], res[j])) { accept(res[i], res[j]); break outer; }
          continue;
        } else if (i96 && !j96) {                                               // (a) el externo es res[i]
          if (links(res[j], res[i])) { accept(res[j], res[i]); break outer; }
          continue;
        } else {
          continue;  // ambas verificadas, ninguna 96: no hay externo real de 96 B -> rechazar el par
        }
      } else {
        // (c) longitudes no verificadas -> solo el relleno (sin poder cruzar el digest): clave sin confirmar (crosschecked:false).
        let ip, op;
        if (a[63] === 0x36 && b[63] === 0x5c) { ip = res[i]; op = res[j]; }
        else if (b[63] === 0x36 && a[63] === 0x5c) { ip = res[j]; op = res[i]; }
        if (ip) {
          if (op.out.verifiedLen && op.out.messageLen !== 96) continue;  // externo verificado que no mide 96: no es real
          if (!orientedFallback) {
            const key = trimRightZeros(xorByte(ip.firstBlock, 0x36));
            orientedFallback = { keyHex: key.toString('hex'), ipadDig: ip.out.dig, opadDig: op.out.dig, crosschecked: false,
                                 note: 'par orientado por relleno pero sin mensaje externo completo para verificar el enlace del digest: clave no confirmada' };
          }
          continue;
        }
        // el relleno no orienta -> ambiguo (cae al fallback de abajo)
      }
      // Solo se llega aqui cuando la CAPTURA no puede resolver el par (externo incompleto sin relleno que oriente, o la
      // colision pathologica de enlace en ambas direcciones): se reserva como ambiguo y se sigue (otro par puede resolver).
      // Un empate completo cuyo enlace no casa en ninguna direccion NO llega aqui: se rechazo con continue (par espurio).
      if (!ambiguousFallback)
        ambiguousFallback = { keyHex: null, crosschecked: false, ambiguous: true, digs: [res[i].out.dig, res[j].out.dig],
                              note: 'no se puede orientar ipad/opad (captura sin modo de resolver el par): clave no determinada' };
    }
  }
  hmac = hmac || orientedFallback || ambiguousFallback;
  return hmac ? { digests, hmac } : { digests };
}
