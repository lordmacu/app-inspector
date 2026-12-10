import test from 'node:test';
import assert from 'node:assert/strict';
import { decodeSockaddr, reconstructUdp } from '../lib/udpreconstruct.js';

// sockaddr_in de ip:port (16 B): familia=2 host-endian (LE), puerto orden de red (BE), 4 B de IP, 8 B de relleno.
function sin(ip, port) {
  const b = Buffer.alloc(16);
  b.writeUInt16LE(2, 0);
  b.writeUInt16BE(port, 2);
  ip.split('.').forEach((o, i) => { b[4 + i] = Number(o); });
  return b;
}
// Evento nhook de sendto (hw ENTRADA): x0=fd x1=buf x2=len x4=sockaddr.
function st(fd, buf, peer, ts) {
  return { ts, text: `x0=0x${fd.toString(16)} x1=0x7000=[${buf.toString('hex')}] x2=0x${buf.length.toString(16)} x4=0x9000=[${peer.toString('hex')}]` };
}
// Evento nhook de recvfrom (hw RETORNO): x0=fd x1=buf x4=sockaddr ret=len. `missing` = bytes que el deref no leyó.
function rf(fd, buf, peer, len, ts, { missing = 0 } = {}) {
  const d = `${buf.toString('hex')}${missing ? `...+${missing}` : ''}`;
  return { ts, text: `x0=0x${fd.toString(16)} x1=0x8000=[${d}] x4=0x9000=[${peer.toString('hex')}] ret=0x${len.toString(16)}` };
}

test('decodeSockaddr: AF_INET -> ip:port; AF_INET6 -> [ip]:port; familia/longitud inválida -> null', () => {
  assert.equal(decodeSockaddr(sin('192.168.1.10', 18084)), '192.168.1.10:18084');
  const v6 = Buffer.alloc(28);
  v6.writeUInt16LE(10, 0);        // AF_INET6
  v6.writeUInt16BE(443, 2);
  v6.writeUInt16BE(0x2001, 8); v6.writeUInt16BE(0xdb8, 10); v6[23] = 1;  // 2001:db8::1
  assert.equal(decodeSockaddr(v6), '[2001:db8:0:0:0:0:0:1]:443');
  assert.equal(decodeSockaddr(Buffer.from([2, 0])), null);               // familia AF_INET pero faltan bytes
  assert.equal(decodeSockaddr(sin('1.2.3.4', 1).subarray(0, 0)), null);  // vacío
  const unix = Buffer.alloc(16); unix.writeUInt16LE(1, 0);               // AF_UNIX: no se reconoce
  assert.equal(decodeSockaddr(unix), null);
});

test('reconstructUdp: agrupa por fd; send/recv con peer y payload', () => {
  const peer = sin('10.0.0.5', 18084);
  const r = reconstructUdp([
    st(7, Buffer.from('ping'), peer, 1),
    rf(7, Buffer.from('pong'), peer, 4, 2),
  ]);
  assert.equal(r.flows.length, 1);
  assert.equal(r.flows[0].fd, '0x7');
  assert.deepEqual(r.flows[0].messages.map((m) => m.dir), ['send', 'recv']);
  assert.equal(r.flows[0].messages[0].peer, '10.0.0.5:18084');
  assert.equal(r.flows[0].messages[0].text, 'ping');
  assert.equal(r.flows[0].messages[1].text, 'pong');
  assert.ok(r.flows[0].messages.every((m) => m.complete));
});

test('reconstructUdp: dos fd salen separados; orden por ts', () => {
  const p = sin('1.1.1.1', 100);
  const r = reconstructUdp([
    st(9, Buffer.from('b'), p, 2),
    st(8, Buffer.from('a'), p, 1),
    st(9, Buffer.from('c'), p, 3),
  ]);
  assert.equal(r.flows.length, 2);
  const f9 = r.flows.find((f) => f.fd === '0x9');
  assert.deepEqual(f9.messages.map((m) => m.text), ['b', 'c']);
});

test('reconstructUdp: deref recortado -> complete:false, sin inventar bytes', () => {
  const r = reconstructUdp([rf(7, Buffer.from('ab'), sin('1.2.3.4', 1), 10, 1, { missing: 8 })]);
  const m = r.flows[0].messages[0];
  assert.equal(m.len, 10);
  assert.equal(m.complete, false);
  assert.equal(Buffer.from(m.hex, 'hex').length, 2);  // solo los 2 bytes leídos
});

test('reconstructUdp: sin sockaddr derefeado -> peer null (no se inventa)', () => {
  const ev = { ts: 1, text: 'x0=0x7 x1=0x7000=[4142] x2=0x2' };  // sin x4
  const r = reconstructUdp([ev]);
  assert.equal(r.flows[0].messages[0].peer, null);
});

test('reconstructUdp: sin eventos reconocidos -> note; ignora evento sin fd o sin longitud', () => {
  const none = reconstructUdp([{ text: 'basura' }, { text: 'x1=0x7000=[41] x2=0x1' }]);
  assert.equal(none.flows.length, 0);
  assert.ok(none.note);
  assert.equal(none.unparsed, 2);
  const noLen = reconstructUdp([{ text: 'x0=0x7 x1=0x7000=[41]' }]);  // ni x2 ni ret
  assert.equal(noLen.flows.length, 0);
  assert.equal(noLen.unparsed, 1);
});

test('reconstructUdp: ret=-1 (recvfrom fallido) se descarta, no se anexan bytes viejos', () => {
  const r = reconstructUdp([{ ts: 1, text: 'x0=0x7 x1=0x8000=[41424344] x4=0x9000=[] ret=0xffffffffffffffff' }]);
  assert.equal(r.flows.length, 0);
  assert.equal(r.unparsed, 1);
});
