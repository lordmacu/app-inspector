// Post-proceso PURO de los eventos `nhook` de sendto / recvfrom (p. ej. el live P2P de Ranger, UDP puro): agrupa por fd los
// datagramas y, con el sockaddr volcado, mapea cada paquete a su peer (host:port). No habla con el dispositivo: recibe los
// eventos ya grabados. Espejo de tlsreconstruct.js, pero UDP es por-datagrama (no se concatena un stream).
//
// Convención de los dumps (ABI arm64 AAPCS64; ver help hooks-nativos):
//   sendto(fd, buf, len, flags, dest, addrlen):  x0=fd x1=buf x2=len x4=dest    -> payload EN LA ENTRADA
//       dump x0,x1:N,x2,x4:28   (payload en x1 recortado a x2; peer = sockaddr en x4)
//   recvfrom(fd, buf, len, flags, src, addrlen): x0=fd x1=buf ret=len x4=src    -> payload AL RETORNAR (token `ret`, solo hw)
//       dump x0,x1:N,x4:28,ret  (payload en x1 recortado a ret=w0; peer = sockaddr en x4, lleno al volver)
// Dirección: ret presente -> recv; si no, x2 -> send (igual criterio que tlsreconstruct). Se agrupa por fd (x0).

import { parseTlsDumpLine, preview, capHex, HEX_CAP } from './tlsreconstruct.js';  // parseTlsDumpLine: parser de línea nhook, genérico

/** Decodifica los bytes crudos de un sockaddr (volcado de x4) a "ip:port" legible (#2). Linux arm64: sa_family es host-endian
 *  (little-endian); el puerto va en orden de red (big-endian). AF_INET=2 (sockaddr_in, 16 B), AF_INET6=10 (sockaddr_in6, 28 B).
 *  Devuelve null si no hay bytes, la familia no se reconoce o faltan bytes para esa familia (no se inventa un peer). */
export function decodeSockaddr(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 4) return null;
  const family = buf.readUInt16LE(0);
  if (family === 2 && buf.length >= 8) {            // AF_INET
    const port = buf.readUInt16BE(2);
    return `${buf[4]}.${buf[5]}.${buf[6]}.${buf[7]}:${port}`;
  }
  if (family === 10 && buf.length >= 24) {          // AF_INET6 (addr en +8, 16 bytes)
    const port = buf.readUInt16BE(2);
    const groups = [];
    for (let i = 8; i < 24; i += 2) groups.push(buf.readUInt16BE(i).toString(16));
    return `[${groups.join(':')}]:${port}`;
  }
  return null;
}

/** Reconstruye los flujos UDP a partir de los eventos nhook de sendto/recvfrom. events: [{ts?, text}].
 *  Agrupa por fd (x0); cada evento es un datagrama {dir, peer, len, hex, hexTruncated, text, complete}. El buffer es el primer
 *  registro con deref que no sea el sockaddr (x1 por convención), recortado a su largo (x2 para send, ret para recv).
 *  Devuelve { flows:[{fd, messages:[...]}], eventsSeen, unparsed } o, si nada se reconoce, { flows:[], ..., note }. */
export function reconstructUdp(events) {
  const list = Array.isArray(events) ? events : [];
  const flows = new Map();  // fdHex -> { fd:BigInt, messages:[] }
  let unparsed = 0;
  list.forEach((ev, i) => {
    const line = parseTlsDumpLine(ev && ev.text);
    if (!line) { unparsed++; return; }
    const fd = line.regs.get('0');
    if (!fd) { unparsed++; return; }  // sin fd (x0) no se puede agrupar
    const x2 = line.regs.get('2'), ret = line.regs.get('ret');
    const lenReg = ret !== undefined ? ret : x2;
    if (lenReg === undefined) { unparsed++; return; }  // sin longitud no se puede recortar
    const dir = ret !== undefined ? 'recv' : 'send';
    const payload = line.regs.get('1');               // sendto/recvfrom: buf = x1
    const bytes = payload && payload.bytes ? payload.bytes : Buffer.alloc(0);
    const missing = payload ? payload.missing : Infinity;
    const sock = line.regs.get('4');                  // peer = sockaddr volcado en x4
    const peer = sock && sock.bytes ? decodeSockaddr(sock.bytes) : null;
    const len = Number(BigInt.asIntN(64, lenReg.val));  // ret con signo: recvfrom -1 no es 1.8e19 bytes
    if (len <= 0) { unparsed++; return; }
    const take = Math.min(len, bytes.length);
    const used = bytes.subarray(0, take);
    const key = fd.val.toString(16);
    if (!flows.has(key)) flows.set(key, { fd: fd.val, messages: [] });
    flows.get(key).messages.push({
      ts: typeof ev.ts === 'number' ? ev.ts : i,
      dir, peer, len,
      hex: capHex(used), hexTruncated: used.toString('hex').length > HEX_CAP,
      text: preview(used),
      complete: take >= len && missing === 0,  // faltaron bytes del datagrama (deref capado/recortado/ilegible)
    });
  });

  const out = [];
  for (const [, f] of flows) {
    f.messages.sort((a, b) => a.ts - b.ts);
    out.push({ fd: '0x' + f.fd.toString(16), messages: f.messages });
  }
  if (out.length === 0) {
    return { flows: out, eventsSeen: list.length, unparsed,
             note: 'ningún evento nhook de sendto/recvfrom reconocido (¿capturaste sendto con dump x0,x1:N,x2,x4:28 y recvfrom con x0,x1:N,x4:28,ret, category nhook?)' };
  }
  return { flows: out, eventsSeen: list.length, unparsed };
}
