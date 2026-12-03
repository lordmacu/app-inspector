import crypto from 'node:crypto';
import net from 'node:net';
import { forwardTo, runAdb, InspectorError } from './transport.js';

/** Candidatos de socket abstracto DevTools, por orden: el de Android por defecto y el fallback por nombre de proceso. */
export function devtoolsSockName(pid, procName) {
  const c = [`webview_devtools_remote_${pid}`];
  if (procName) c.push(`${procName}_devtools_remote`);
  return c;
}

function httpGet(port, path, timeoutMs) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    const sock = net.connect({ host: '127.0.0.1', port });
    const timer = setTimeout(() => sock.destroy(new Error('tiempo de espera agotado')), timeoutMs);
    sock.on('connect', () => sock.write(`GET ${path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n`));
    sock.on('data', (d) => chunks.push(d));
    sock.on('error', (e) => { clearTimeout(timer); reject(e); });
    sock.on('close', () => { clearTimeout(timer); resolve(Buffer.concat(chunks)); });
  });
}

/** Targets DevTools del WebView. pidOrSock: pid numérico (prueba devtoolsSockName) o nombre de socket tal cual. */
export async function listTargets(serial, pidOrSock, { procName, timeoutMs = 5000 } = {}) {
  const socks = /^\d+$/.test(String(pidOrSock)) ? devtoolsSockName(pidOrSock, procName) : [String(pidOrSock).replace(/^@/, '')];
  let lastErr;
  for (const sock of socks) {
    let port;
    try {
      port = await forwardTo(serial, sock);
      const buf = await httpGet(port, '/json/list', timeoutMs);
      const i = buf.indexOf('\r\n\r\n');
      if (i < 0) throw new Error('respuesta HTTP incompleta');
      const status = /^HTTP\/1\.\d (\d{3})/.exec(buf.toString('latin1', 0, i))?.[1];
      if (status !== '200') throw new Error(`HTTP ${status}`);
      // shortcut: sin soporte de Transfer-Encoding: chunked (DevTools de Chromium responde con Content-Length)
      const list = JSON.parse(buf.subarray(i + 4).toString('utf8'));
      return list.map(({ id, type, url, title, webSocketDebuggerUrl }) => ({ id, type, url, title, webSocketDebuggerUrl }));
    } catch (e) { lastErr = e; }
    finally { if (port) await runAdb(['-s', serial, 'forward', '--remove', `tcp:${port}`]).catch(() => {}); }
  }
  throw new InspectorError(`no se pudo leer /json/list del WebView (${lastErr?.message}): ¿está activo el depurado del WebView?`, 3);
}

/** Cliente CDP por WebSocket (RFC 6455 a mano, solo texto). Abre su propio adb forward; del wsUrl solo usa la ruta. */
export class CdpSession {
  constructor(serial, pidOrSock, wsUrl, { procName } = {}) {
    this.serial = serial; this.pidOrSock = pidOrSock; this.procName = procName;
    this.path = new URL(wsUrl).pathname;
    this.nextId = 1; this.pending = new Map(); this.handlers = new Map();
    this.closed = false; this.buf = Buffer.alloc(0); this.frag = null;
  }

  async connect() {
    const socks = /^\d+$/.test(String(this.pidOrSock)) ? devtoolsSockName(this.pidOrSock, this.procName) : [String(this.pidOrSock).replace(/^@/, '')];
    let lastErr;
    for (const name of socks) {
      try { await this.#open(name); return; } catch (e) { lastErr = e; await this.#unforward(); }
    }
    throw new InspectorError(`no se pudo abrir el WebSocket CDP (${lastErr?.message})`, 3);
  }

  async #open(name) {
    this.port = await forwardTo(this.serial, name);
    const key = crypto.randomBytes(16).toString('base64');
    const sock = this.sock = net.connect({ host: '127.0.0.1', port: this.port });
    await new Promise((resolve, reject) => {
      let head = Buffer.alloc(0);
      const timer = setTimeout(() => sock.destroy(new Error('tiempo de espera agotado')), 5000);
      sock.on('error', (e) => { clearTimeout(timer); reject(e); this.#fail(e); });
      sock.on('close', () => { clearTimeout(timer); reject(new Error('conexión cerrada')); this.#fail(new Error('conexión cerrada')); });
      sock.on('connect', () => sock.write(`GET ${this.path} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`));
      const onHead = (d) => {
        head = Buffer.concat([head, d]);
        const i = head.indexOf('\r\n\r\n');
        if (i < 0) return;
        sock.off('data', onHead); clearTimeout(timer);
        const text = head.toString('latin1', 0, i);
        const accept = crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
        const got = text.split('\r\n').find((l) => /^sec-websocket-accept:/i.test(l))?.split(':')[1]?.trim();
        if (!/^HTTP\/1\.1 101/.test(text) || got !== accept) return reject(new Error('handshake WebSocket rechazado'));
        sock.on('data', (c) => this.#onData(c));
        resolve();
        if (head.length > i + 4) this.#onData(head.subarray(i + 4));
      };
      sock.on('data', onHead);
    });
  }

  #onData(chunk) {
    this.buf = Buffer.concat([this.buf, chunk]);
    for (;;) {
      const b = this.buf;
      if (b.length < 2) return;
      const fin = b[0] & 0x80, op = b[0] & 0x0f; let len = b[1] & 0x7f, o = 2;
      if (len === 126) { if (b.length < 4) return; len = b.readUInt16BE(2); o = 4; }
      else if (len === 127) { if (b.length < 10) return; len = Number(b.readBigUInt64BE(2)); o = 10; }
      if (b.length < o + len) return;
      const payload = b.subarray(o, o + len); // servidor -> cliente: sin máscara
      this.buf = b.subarray(o + len);
      if (op === 0x8) return this.#fail(new Error('conexión cerrada por el WebView'));
      if (op === 0x9) { this.#write(0xA, payload); continue; }
      if (op === 0xA) continue;
      this.frag = op === 0x0 ? Buffer.concat([this.frag ?? Buffer.alloc(0), payload]) : payload;
      if (fin) { const t = this.frag; this.frag = null; this.#dispatch(t.toString('utf8')); }
    }
  }

  #dispatch(text) {
    let m; try { m = JSON.parse(text); } catch { return; }
    if (m.id !== undefined) {
      const p = this.pending.get(m.id); if (!p) return;
      this.pending.delete(m.id);
      if (m.error) p.reject(new Error(m.error.message ?? JSON.stringify(m.error))); else p.resolve(m.result);
    } else if (m.method) for (const cb of [...(this.handlers.get(m.method) ?? [])]) cb(m.params);
  }

  #write(op, payload) {
    const mask = crypto.randomBytes(4), n = payload.length;
    const h = n < 126 ? Buffer.from([0x80 | op, 0x80 | n]) : n < 65536 ? Buffer.from([0x80 | op, 0x80 | 126, n >> 8, n & 255])
      : (() => { const x = Buffer.alloc(10); x[0] = 0x80 | op; x[1] = 0x80 | 127; x.writeBigUInt64BE(BigInt(n), 2); return x; })();
    const d = Buffer.from(payload); for (let i = 0; i < n; i++) d[i] ^= mask[i % 4];
    this.sock.write(Buffer.concat([h, mask, d]));
  }

  #fail(err) {
    this.closed = true;
    for (const p of this.pending.values()) p.reject(err);
    this.pending.clear();
  }

  send(method, params = {}) {
    if (this.closed || !this.sock) return Promise.reject(new Error('sesión CDP cerrada'));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.#write(0x1, Buffer.from(JSON.stringify({ id, method, params })));
    });
  }

  on(event, cb) { (this.handlers.get(event) ?? this.handlers.set(event, new Set()).get(event)).add(cb); return this; }
  off(event, cb) { this.handlers.get(event)?.delete(cb); return this; }

  async #unforward() {
    if (this.port) await runAdb(['-s', this.serial, 'forward', '--remove', `tcp:${this.port}`]).catch(() => {});
    this.port = undefined;
  }

  async close() {
    this.#fail(new Error('sesión CDP cerrada'));
    this.sock?.destroy();
    await this.#unforward();
  }
}
