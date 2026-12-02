import net from 'node:net';
import { execFile } from 'node:child_process';
import { access } from 'node:fs/promises';
import path from 'node:path';

export class InspectorError extends Error {
  /** @param code 2 uso, 3 sin dispositivo/Inspector, 4 error de la app/agente */
  constructor(message, code) { super(message); this.name = 'InspectorError'; this.code = code; }
}

export const DEFAULT_SERIAL = 'emulator-5556';
const MAX_LINE = 4096;
const EOF_MSG = 'el servicio de accesibilidad del Inspector está apagado o no acepta esta conexión: actívalo en Ajustes > Accesibilidad';

export async function adbPath() {
  const exe = process.platform === 'win32' ? 'adb.exe' : 'adb';
  const cands = [process.env.ADB_PATH,
    process.env.ANDROID_HOME && path.join(process.env.ANDROID_HOME, 'platform-tools', exe),
    process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk', 'platform-tools', exe)];
  for (const c of cands) {
    if (!c) continue;
    try { await access(c); return c; } catch { /* siguiente */ }
  }
  return 'adb';
}

export async function runAdb(args) {
  const adb = await adbPath();
  // un .js (adb falso de los tests) se ejecuta con node: un .cmd no se puede lanzar sin shell
  const [file, argv] = adb.endsWith('.js') ? [process.execPath, [adb, ...args]] : [adb, args];
  return new Promise((resolve, reject) => {
    execFile(file, argv, { timeout: 30_000, windowsHide: true }, (err, stdout, stderr) => {
      if (err) reject(new InspectorError(`no se pudo ejecutar adb (${(stderr || err.message).trim()}): ¿hay un dispositivo conectado?`, 3));
      else resolve(stdout);
    });
  });
}

const ports = new Map();
export function forwardPort(serial) {
  if (!ports.has(serial)) {
    const p = runAdb(['-s', serial, 'forward', 'tcp:0', 'localabstract:inspector.app']).then((out) => {
      const port = parseInt(out.trim(), 10);
      if (!(port > 0)) throw new InspectorError(`adb no devolvió un puerto para ${serial}`, 3);
      return port;
    });
    ports.set(serial, p);
    p.catch(() => ports.delete(serial));
  }
  return ports.get(serial);
}

function once(port, line, body, timeoutMs) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let done = false;
    const finish = (fn, v) => { if (!done) { done = true; clearTimeout(timer); sock.destroy(); fn(v); } };
    const sock = net.connect({ host: '127.0.0.1', port });
    const timer = setTimeout(() => finish(reject, new InspectorError('tiempo de espera agotado esperando al Inspector', 3)), timeoutMs);
    sock.on('connect', () => {
      sock.write(line + '\n');
      if (body && typeof body.pipe === 'function') body.pipe(sock, { end: false });
      else if (body) sock.write(body);
    });
    sock.on('data', (d) => chunks.push(d));
    sock.on('error', (e) => finish(reject, new InspectorError(`no se pudo hablar con el Inspector (${e.code ?? e.message})`, 3)));
    sock.on('close', () => finish(resolve, Buffer.concat(chunks)));
  });
}

function parse(buf) {
  if (buf.length === 0) throw new InspectorError(EOF_MSG, 3);
  const nl = buf.indexOf(10);
  if (nl < 0 || nl > 300) throw new InspectorError('respuesta incompleta del Inspector', 3);
  const head = buf.subarray(0, nl).toString('utf8');
  if (head.startsWith('err ')) throw new InspectorError(head.slice(4), 4);
  const m = /^ok (\d+)$/.exec(head);
  if (!m) throw new InspectorError('respuesta no válida del Inspector', 3);
  const n = Number(m[1]);
  const payload = buf.subarray(nl + 1);
  if (payload.length < n) throw new InspectorError('respuesta incompleta del Inspector', 3);
  try { return JSON.parse(payload.subarray(0, n).toString('utf8')); }
  catch { throw new InspectorError('el Inspector devolvió un JSON no válido', 4); }
}

export async function query(line, { serial = process.env.ANDROID_SERIAL || DEFAULT_SERIAL, body, timeoutMs = 30_000, port } = {}) {
  if (Buffer.byteLength(line) >= MAX_LINE) throw new InspectorError(`el pedido es demasiado largo (máx. ${MAX_LINE - 1} bytes)`, 2);
  port ??= await forwardPort(serial);
  for (let intento = 0; ; intento++) {
    const buf = await once(port, line, body, timeoutMs);
    if (buf.subarray(0, 4).toString() === 'err ' && buf.toString('utf8').startsWith('err ocupado')) {
      if (intento < 3) { await new Promise((r) => setTimeout(r, 200)); continue; }
      throw new InspectorError(buf.toString('utf8').trim().slice(4), 3);
    }
    return parse(buf);
  }
}
