// Post-proceso PURO de los eventos `nhook` de SSL_write / SSL_read de un BoringSSL estático (localizado por 0xADDR en RX
// anónima, o por patrón): empareja por conexión el texto plano que entra a SSL_write (request) con el que sale de
// SSL_read (response). No habla con el dispositivo: recibe los eventos ya grabados. Espejo de hmacreconstruct.js.
//
// Convención de los dumps (ver help hooks-nativos / el ABI de SSL_write/SSL_read arm64):
//   write (hw ENTRADA, `dump x0,x1:N,x2`):  x0=SSL*  x1=buf=[hex]  x2=len   -> plaintext del request EN LA ENTRADA
//   read  (hw RETORNO, `dump x0,x1:N` + ret): x0=SSL*  x1=buf=[hex]  ret=len -> plaintext del response AL RETORNAR, len=w0
// Se agrupa por x0 (el SSL* = una conexión); la dirección se infiere del token de longitud (x2=write, ret=read).

// Tope de hex por dirección en la respuesta: compact() del MCP recorta a 512 cualquier texto que no sea de datos, así que
// un payload largo se devuelve capado explícitamente, con el largo real aparte (igual criterio que hmacreconstruct.js).
export const HEX_CAP = 4096;

const TOK = /^(x(\d+)|ret)=0x([0-9a-fA-F]+)(?:=\[(\?|[0-9a-fA-F]*(?:\.\.\.\+\d+)?)\])?$/;

/** Parsea una línea de volcado nhook a { regs: Map<nombre,{val:BigInt,bytes:Buffer|null,missing:number}> }.
 *  Claves: "0".."32" para xN, "ret" para el valor de retorno. `bytes` = el deref (null si no se derefeó);
 *  `missing` = bytes que el agente no pudo leer (`...+N`) o Infinity si ilegible (`[?]`). null si algún token no cuadra. */
export function parseTlsDumpLine(text) {
  if (typeof text !== 'string') return null;
  let s = text.trim();
  if (s.startsWith('"')) s = s.slice(1);   // comilla de apertura de TextFormat.value
  let cut = false;
  if (s.endsWith('…')) { s = s.slice(0, -1); cut = true; }  // marca de recorte del valor
  if (s.endsWith('"')) s = s.slice(0, -1);  // comilla de cierre
  cut = cut && !/\s$/.test(s);  // el dispositivo corta a media palabra: el último token puede ser parcial
  s = s.trim();
  if (!s) return null;
  const regs = new Map();
  const toks = s.split(/\s+/).filter(Boolean);
  if (cut) toks.pop();
  for (const tok of toks) {
    const m = TOK.exec(tok);
    if (!m) return null;
    const key = m[1] === 'ret' ? 'ret' : m[2];
    const val = BigInt('0x' + m[3]);
    let bytes = null, missing = 0;
    if (m[4] !== undefined) {
      if (m[4] === '?') { bytes = Buffer.alloc(0); missing = Infinity; }
      else {
        const mt = /\.\.\.\+(\d+)$/.exec(m[4]);
        const hex = mt ? m[4].slice(0, -mt[0].length) : m[4];
        bytes = Buffer.from(hex, 'hex');
        if (mt) missing = Number(mt[1]);
      }
    }
    regs.set(key, { val, bytes, missing });
  }
  return regs.size ? { regs } : null;
}

// Render legible de un payload HTTP: ASCII imprimible tal cual, lo demás como '.', recortado a HEX_CAP/2 caracteres.
/** Separa los avisos "dropped=N" que el agente mete en el flujo nhook cuando descarta disparos (tope de tasa / ring perdido).
 *  → { events: sin los avisos, dropped: suma de N }. Con dropped > 0 lo reconstruido tiene huecos. */
export function splitDropMarkers(events) {
  let dropped = 0;
  const rest = (Array.isArray(events) ? events : []).filter((ev) => {
    const m = typeof ev?.text === 'string' && /^"?dropped=(\d+)"?$/.exec(ev.text.trim());
    if (m) dropped += Number(m[1]);
    return !m;
  });
  return { events: rest, dropped };
}

export function preview(buf) {
  const n = Math.min(buf.length, HEX_CAP / 2);
  let out = '';
  for (let i = 0; i < n; i++) { const c = buf[i]; out += (c === 9 || c === 10 || c === 13 || (c >= 32 && c < 127)) ? String.fromCharCode(c) : '.'; }
  return out;
}

export function capHex(buf) {
  const h = buf.toString('hex');
  return h.length > HEX_CAP ? h.slice(0, HEX_CAP) : h;
}

/** Reconstruye pares request/response a partir de los eventos nhook de SSL_write/SSL_read.
 *  events: [{ts?, text}] (ts opcional; sin él, orden de llegada). Agrupa por x0 (SSL*). Por evento toma el buffer del
 *  primer registro con deref (x1 por convención) recortado al largo (x2 para write, ret para read); los write se
 *  concatenan como request y los read como response, en orden de ts.
 *  Devuelve { conns:[{ssl, request:{hex,hexTruncated,text,len,complete}, response:{...}}], eventsSeen, unparsed }.
 *  Si no se reconoce ningún evento, { conns:[], eventsSeen, unparsed, note }. */
export function reconstructTls(events) {
  const list = Array.isArray(events) ? events : [];
  const groups = new Map();  // sslHex -> { ssl:BigInt, writes:[chunk], reads:[chunk] }
  let unparsed = 0;
  list.forEach((ev, i) => {
    const line = parseTlsDumpLine(ev && ev.text);
    if (!line) { unparsed++; return; }
    const ssl = line.regs.get('0');
    if (!ssl) { unparsed++; return; }  // sin SSL* no se puede agrupar
    const x2 = line.regs.get('2'), ret = line.regs.get('ret');
    const lenReg = ret !== undefined ? ret : x2;  // read lleva ret; write lleva x2
    if (lenReg === undefined) { unparsed++; return; }  // sin longitud no se puede recortar
    const dir = ret !== undefined ? 'read' : 'write';
    // Buffer del primer registro con deref (SSL_write/read: x1); si x1 no se derefeó, no hay payload utilizable.
    const buf = line.regs.get('1');
    const bytes = buf && buf.bytes ? buf.bytes : Buffer.alloc(0);
    const missing = buf ? buf.missing : Infinity;
    const len = Number(BigInt.asIntN(32, lenReg.val));  // ret con signo: -1 (error) no es 4e9 bytes
    if (len <= 0) { unparsed++; return; }
    const key = ssl.val.toString(16);
    if (!groups.has(key)) groups.set(key, { ssl: ssl.val, writes: [], reads: [] });
    const chunk = { ts: typeof ev.ts === 'number' ? ev.ts : i, len, bytes, missing };
    (dir === 'read' ? groups.get(key).reads : groups.get(key).writes).push(chunk);
  });

  // Une los chunks de una dirección: recorta cada uno a su `len`, concatena en orden de ts, marca incomplete si a algún
  // chunk le faltan bytes del payload (deref capado/recortado/ilegible) — nunca se inventan bytes.
  const assemble = (chunks) => {
    chunks.sort((a, b) => a.ts - b.ts);
    let full = Buffer.alloc(0), complete = true;
    for (const c of chunks) {
      const take = Math.min(c.len, c.bytes.length);
      full = Buffer.concat([full, c.bytes.subarray(0, take)]);
      if (take < c.len) complete = false;  // faltaron bytes del payload de este chunk
    }
    return {
      hex: capHex(full), hexTruncated: full.toString('hex').length > HEX_CAP,
      text: preview(full), len: full.length, complete,
    };
  };

  const conns = [];
  for (const [, g] of groups) {
    conns.push({ ssl: '0x' + g.ssl.toString(16), request: assemble(g.writes), response: assemble(g.reads) });
  }
  if (conns.length === 0) {
    return { conns, eventsSeen: list.length, unparsed,
             note: 'ningún evento nhook de SSL_write/SSL_read reconocido (¿capturaste con dump x0,x1:N,x2 para write y x0,x1:N + retorno para read, category nhook?)' };
  }
  return { conns, eventsSeen: list.length, unparsed };
}
