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
    let done = false;
    const finish = (fn, v) => { if (!done) { done = true; clearTimeout(timer); sock.destroy(); fn(v); } };
    const timer = setTimeout(() => finish(reject, new Error('tiempo de espera agotado')), timeoutMs);
    sock.on('connect', () => sock.write(`GET ${path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n`));
    sock.on('data', (d) => {
      chunks.push(d);
      // El DevTools de Android IGNORA Connection: close y deja la conexión viva: hay que resolver por Content-Length,
      // no esperar el cierre del socket (que no llega). shortcut: sin Transfer-Encoding: chunked (DevTools usa Content-Length).
      const buf = Buffer.concat(chunks);
      const h = buf.indexOf('\r\n\r\n');
      if (h < 0) return;
      const len = /content-length:\s*(\d+)/i.exec(buf.toString('latin1', 0, h))?.[1];
      if (len != null && buf.length - (h + 4) >= Number(len)) finish(resolve, buf);
    });
    sock.on('error', (e) => finish(reject, e));
    sock.on('close', () => finish(resolve, Buffer.concat(chunks)));  // respaldo si cerrara sin Content-Length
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

/**
 * Cliente CDP por WebSocket (RFC 6455 a mano, solo texto). Abre su propio adb forward; del wsUrl solo usa la ruta.
 * opts: { procName, timeoutMs (por send, 30 s), maxPayload (bytes por mensaje, 64 MiB) }.
 */
export class CdpSession {
  constructor(serial, pidOrSock, wsUrl, { procName, timeoutMs = 30_000, maxPayload = 64 * 1024 * 1024 } = {}) {
    this.serial = serial; this.pidOrSock = pidOrSock; this.procName = procName;
    this.timeoutMs = timeoutMs; this.maxPayload = maxPayload;
    this.path = new URL(wsUrl).pathname;
    this.nextId = 1; this.pending = new Map(); this.handlers = new Map();
    this.closed = false; this.buf = Buffer.alloc(0); this.frag = null; this.chunks = []; this.have = 0; this.need = 0;
  }

  async connect() {
    const socks = /^\d+$/.test(String(this.pidOrSock)) ? devtoolsSockName(this.pidOrSock, this.procName) : [String(this.pidOrSock).replace(/^@/, '')];
    let lastErr;
    for (const name of socks) {
      try { await this.#open(name); return; } catch (e) {
        lastErr = e;
        this.#dropSock(); // el intento abandonado no puede afectar al siguiente
        await this.#unforward();
      }
    }
    throw new InspectorError(`no se pudo abrir el WebSocket CDP (${lastErr?.message})`, 3);
  }

  #dropSock() {
    const s = this.sock;
    this.sock = undefined;
    if (s) { s.removeAllListeners(); s.on('error', () => {}); s.destroy(); }
  }

  async #open(name) {
    this.closed = false; this.buf = Buffer.alloc(0); this.frag = null; this.chunks = []; this.have = 0; this.need = 0;
    this.port = await forwardTo(this.serial, name);
    const key = crypto.randomBytes(16).toString('base64');
    const sock = this.sock = net.connect({ host: '127.0.0.1', port: this.port });
    await new Promise((resolve, reject) => {
      let head = Buffer.alloc(0);
      const timer = setTimeout(() => sock.destroy(new Error('tiempo de espera agotado')), 5000);
      const gone = (e) => { clearTimeout(timer); reject(e); if (this.sock === sock) this.#fail(e); };
      sock.on('error', gone);
      sock.on('close', () => gone(new Error('conexión cerrada')));
      sock.on('connect', () => sock.write(`GET ${this.path} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`));
      const onHead = (d) => {
        head = Buffer.concat([head, d]);
        const i = head.indexOf('\r\n\r\n');
        if (i < 0) { if (head.length > 16384) { clearTimeout(timer); reject(new Error('cabecera HTTP demasiado larga')); } return; }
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

  /** Error de protocolo: avisa con close 1002, marca cerrada y destruye el socket. */
  #protoError(msg) {
    try { this.#write(0x8, Buffer.from([0x03, 0xea])); } catch { /* ya caído */ }
    this.#fail(new Error(`error de protocolo WebSocket: ${msg}`));
    this.sock?.destroy();
  }

  #onData(chunk) {
    if (this.closed) return;
    // trozos pendientes + longitud: se une solo cuando el frame en curso puede estar completo (evita O(n²) con frames grandes)
    this.chunks.push(chunk); this.have += chunk.length;
    if (this.have < this.need) return;
    this.buf = Buffer.concat([this.buf, ...this.chunks]); this.chunks = [];
    this.have = this.buf.length; this.need = 0;
    while (!this.closed) {
      const b = this.buf;
      if (b.length < 2) return;
      const fin = b[0] & 0x80, op = b[0] & 0x0f; let len = b[1] & 0x7f, o = 2;
      if (b[0] & 0x70) return this.#protoError('bits RSV activos');
      if (b[1] & 0x80) return this.#protoError('frame del servidor enmascarado');
      if (len === 126) { if (b.length < 4) return; len = b.readUInt16BE(2); o = 4; }
      else if (len === 127) {
        if (b.length < 10) return;
        const big = b.readBigUInt64BE(2);
        if (big > BigInt(this.maxPayload)) return this.#protoError('payload demasiado grande');
        len = Number(big); o = 10;
      }
      if (len > this.maxPayload) return this.#protoError('payload demasiado grande');
      if (op >= 0x8 && (!fin || len > 125)) return this.#protoError('frame de control inválido');
      if (b.length < o + len) { this.need = o + len; return; }
      const payload = b.subarray(o, o + len);
      this.buf = b.subarray(o + len); this.have = this.buf.length;
      if (op === 0x8) {
        try { this.#write(0x8, payload.subarray(0, 2)); } catch { /* ya caído */ }
        this.#fail(new Error('conexión cerrada por el WebView'));
        this.sock?.destroy();
        return;
      }
      if (op === 0x9) { try { this.#write(0xA, payload); } catch { /* ya caído */ } continue; }
      if (op === 0xA) continue;
      if (op === 0x1 && this.frag === null) {
        if (!fin) { this.frag = payload; continue; }
        this.#dispatch(payload.toString('utf8'));
      } else if (op === 0x0 && this.frag !== null) {
        this.frag = Buffer.concat([this.frag, payload]);
        if (this.frag.length > this.maxPayload) return this.#protoError('mensaje fragmentado demasiado grande');
        if (fin) { const t = this.frag; this.frag = null; this.#dispatch(t.toString('utf8')); }
      } else return this.#protoError(op === 0x1 || op === 0x0 ? 'secuencia de fragmentos inválida' : `opcode no soportado ${op}`);
    }
  }

  #dispatch(text) {
    let m; try { m = JSON.parse(text); } catch { return; }
    if (m === null || typeof m !== 'object') return;
    if (m.id !== undefined) {
      const p = this.pending.get(m.id); if (!p) return;
      this.pending.delete(m.id); clearTimeout(p.timer);
      if (m.error) p.reject(new Error(m.error.message ?? JSON.stringify(m.error))); else p.resolve(m.result);
    } else if (m.method) {
      for (const cb of [...(this.handlers.get(m.method) ?? [])]) {
        try { cb(m.params); } catch (e) { process.emitWarning(`callback de ${m.method} lanzó: ${e?.message}`); }
      }
    }
  }

  #write(op, payload) {
    if (!this.sock || this.sock.destroyed) throw new Error('sesión CDP cerrada');
    const mask = crypto.randomBytes(4), n = payload.length;
    const h = n < 126 ? Buffer.from([0x80 | op, 0x80 | n]) : n < 65536 ? Buffer.from([0x80 | op, 0x80 | 126, n >> 8, n & 255])
      : (() => { const x = Buffer.alloc(10); x[0] = 0x80 | op; x[1] = 0x80 | 127; x.writeBigUInt64BE(BigInt(n), 2); return x; })();
    const d = Buffer.from(payload); for (let i = 0; i < n; i++) d[i] ^= mask[i % 4];
    this.sock.write(Buffer.concat([h, mask, d]));
  }

  #fail(err) {
    this.closed = true;
    for (const p of this.pending.values()) { clearTimeout(p.timer); p.reject(err); }
    this.pending.clear();
  }

  send(method, params = {}, { timeoutMs = this.timeoutMs } = {}) {
    if (this.closed || !this.sock) return Promise.reject(new Error('sesión CDP cerrada'));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP ${method}: sin respuesta tras ${timeoutMs} ms`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      try { this.#write(0x1, Buffer.from(JSON.stringify({ id, method, params }))); } catch (e) {
        this.pending.delete(id); clearTimeout(timer); reject(e);
      }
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
    this.#dropSock();
    await this.#unforward();
  }
}
