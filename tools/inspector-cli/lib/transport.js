import net from 'node:net';
import { execFile } from 'node:child_process';
import { access, copyFile, rm } from 'node:fs/promises';
import { constants } from 'node:fs';
import { randomBytes } from 'node:crypto';
import os from 'node:os';
import path from 'node:path';

export class InspectorError extends Error {
  /** @param code 2 uso, 3 sin dispositivo/Inspector, 4 error de la app/agente */
  constructor(message, code) { super(message); this.name = 'InspectorError'; this.code = code; }
}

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

// SOLO PARA TESTS: un ADB_PATH acabado en .js (adb falso) se ejecuta con node: un .cmd no se puede lanzar sin shell
async function execAdb(args, opts) {
  const adb = await adbPath();
  const [file, argv] = adb.endsWith('.js') ? [process.execPath, [adb, ...args]] : [adb, args];
  return new Promise((resolve, reject) => execFile(file, argv, { windowsHide: true, ...opts }, (err, stdout, stderr) => (err ? reject(Object.assign(err, { stderr })) : resolve(stdout))));
}

export async function runAdb(args) {
  try { return await execAdb(args, { timeout: 30_000 }); }
  catch (err) { throw new InspectorError(`no se pudo ejecutar adb (${(err.stderr || err.message).trim()}): ¿hay un dispositivo conectado?`, 3); }
}

/** Baja un archivo world-readable del device a `dest` (ruta ya validada con safeOutPath) sin cargarlo en memoria:
 *  `adb pull` a un temporal y copia con COPYFILE_EXCL (no pisa un destino existente). */
export async function pullDeviceFile(serial, devicePath, dest) {
  const tmp = path.join(os.tmpdir(), `inspector-pull-${randomBytes(6).toString('hex')}`);
  try {
    try { await execAdb(['-s', serial, 'pull', devicePath, tmp], { timeout: 600_000 }); }
    catch (err) { throw new InspectorError(`no se pudo bajar ${devicePath} (${(err.stderr?.toString() || err.message).trim()})`, 3); }
    try { await copyFile(tmp, dest, constants.COPYFILE_EXCL); }
    catch (e) { if (e?.code === 'EEXIST') throw new InspectorError(`ya existe ${dest}: elige otra ruta (no se pisa)`, 2); throw e; }
  } finally { await rm(tmp, { force: true }); }
}

/** Dispositivos de `adb devices -l`: serial, estado (device/unauthorized/offline…), modelo y tipo. */
export async function listDevices() {
  const out = await runAdb(['devices', '-l']);
  return out.split(/\r?\n/).slice(1).map((l) => l.trim()).filter(Boolean).map((l) => {
    const [serial, state] = l.split(/\s+/);
    const model = /\bmodel:(\S+)/.exec(l)?.[1] ?? null;
    return { serial, state, model, kind: serial.startsWith('emulator-') ? 'emulador' : 'físico' };
  });
}

/** Serial a usar: el explícito, ANDROID_SERIAL o el único dispositivo listo; si no hay o hay varios, error que los nombra. */
export async function resolveSerial(explicit, hint = '--serial o ANDROID_SERIAL') {
  if (explicit) return explicit;
  if (process.env.ANDROID_SERIAL) return process.env.ANDROID_SERIAL;
  const ready = (await listDevices()).filter((d) => d.state === 'device');
  if (ready.length === 1) return ready[0].serial;
  if (ready.length === 0) throw new InspectorError('no hay ningún dispositivo conectado (adb devices)', 3);
  throw new InspectorError(`hay varios dispositivos conectados: ${ready.map((d) => `${d.serial} (${d.model ?? '?'})`).join(', ')}; elige uno con ${hint}`, 2);
}

// ---- forward por serie: cacheado; el CLI lo quita al salir, un proceso largo (MCP) al cerrar ----
const ports = new Map();
const verified = new Map();

export function forwardPort(serial) {
  if (!ports.has(serial)) {
    const p = forwardTo(serial, 'inspector.app');
    ports.set(serial, p);
    p.catch(() => ports.delete(serial));
  }
  return ports.get(serial);
}

/** Forward efímero a un socket abstracto arbitrario (sin caché; quien lo pide lo quita con `forward --remove`). */
export async function forwardTo(serial, localName) {
  const out = await runAdb(['-s', serial, 'forward', 'tcp:0', `localabstract:${localName}`]);
  const last = out.split('\n').map((l) => l.trim()).filter(Boolean).at(-1);
  const port = /^\d+$/.test(last ?? '') ? Number(last) : 0;
  if (!(port > 0)) throw new InspectorError(`adb no devolvió un puerto para ${serial}`, 3);
  return port;
}

async function dropForward(serial) {
  const p = ports.get(serial);
  ports.delete(serial);
  if (!p) return;
  try { await runAdb(['-s', serial, 'forward', '--remove', `tcp:${await p}`]); } catch { /* mejor esfuerzo */ }
}

/** Quita todos los forward creados por este proceso y olvida las verificaciones. */
export async function close() {
  verified.clear();
  await Promise.all([...ports.keys()].map(dropForward));
}

function once(port, line, body, timeoutMs) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let done = false;
    const finish = (fn, v) => { if (!done) { done = true; clearTimeout(timer); sock.destroy(); fn(v); } };
    const sock = net.connect({ host: '127.0.0.1', port });
    const timer = setTimeout(() => finish(reject, new InspectorError('tiempo de espera agotado esperando al Inspector', 3)), timeoutMs);
    sock.on('connect', () => { sock.write(line + '\n'); if (body) sock.write(body); });
    sock.on('data', (d) => chunks.push(d));
    sock.on('error', (e) => {
      // el servidor pudo contestar y cerrar mientras aún escribíamos el cuerpo: lo recibido vale
      if (chunks.length) return finish(resolve, Buffer.concat(chunks));
      const err = new InspectorError(`no se pudo hablar con el Inspector (${e.code ?? e.message})`, 3);
      err.stale = e.code === 'ECONNREFUSED'; // nunca se reenvía tras un reset: un comando que modifica podría ejecutarse dos veces
      err.reset = e.code === 'ECONNRESET';
      finish(reject, err);
    });
    sock.on('close', () => finish(resolve, Buffer.concat(chunks)));
  });
}

function parse(buf, raw = false) {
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
  if (raw) return payload.subarray(0, n); // bytes crudos (p. ej. PNG de `shot`): no se parsea JSON
  try { return JSON.parse(payload.subarray(0, n).toString('utf8')); }
  catch { throw new InspectorError('el Inspector devolvió un JSON no válido', 4); }
}

async function toBuffer(body) {
  if (!body || Buffer.isBuffer(body)) return body;
  const parts = [];
  for await (const c of body) parts.push(Buffer.from(c));
  return Buffer.concat(parts); // un stream se lee entero: así el reintento por "ocupado" puede reenviarlo
}

/** timeoutMs es el plazo TOTAL (incluye reintentos y esperas). */
export async function query(line, { serial = process.env.ANDROID_SERIAL, body, timeoutMs = 30_000, port, raw = false } = {}) {
  if (Buffer.byteLength(line) >= MAX_LINE) throw new InspectorError(`el pedido es demasiado largo (máx. ${MAX_LINE - 1} bytes)`, 2);
  const deadline = Date.now() + timeoutMs;
  const left = () => {
    const ms = deadline - Date.now();
    if (ms <= 0) throw new InspectorError('tiempo de espera agotado esperando al Inspector', 3);
    return ms;
  };
  body = await toBuffer(body); // el cuerpo (mapping, hasta 200 MB) se carga entero en memoria
  const cached = port === undefined;
  if (cached && !serial) throw new InspectorError('falta el serial del dispositivo', 2);
  let fresh = false, busy = 0;
  for (;;) {
    const p = cached ? await forwardPort(serial) : port;
    let buf;
    try { buf = await once(p, line, body, left()); }
    catch (e) {
      // puerto cacheado muerto (adb reiniciado): se descarta y se reintenta una vez con un forward nuevo
      if (e.stale && cached && !fresh) { fresh = true; await dropForward(serial); continue; }
      // reset sin bytes: el servidor cierra sin responder (uid no admitido, accesibilidad apagada)
      if (e.reset) throw new InspectorError(EOF_MSG, 3);
      throw e;
    }
    if (buf.toString('utf8', 0, 12) === 'err ocupado:') {
      if (busy++ < 3) { await new Promise((r) => setTimeout(r, Math.min(200, left()))); continue; }
      throw new InspectorError(buf.toString('utf8').trim().slice(4), 3);
    }
    return parse(buf, raw);
  }
}

/** uid de un paquete como lo ve `adb shell` (sirve sin root, a diferencia de stat en /data/data). */
export async function packageUid(serial, pkg) {
  let lastErr;
  for (const cmd of [['cmd', 'package'], ['pm']]) {
    try {
      const out = await runAdb(['-s', serial, 'shell', ...cmd, 'list', 'packages', '-U', pkg]);
      const m = out.split('\n').map((l) => l.trim()).find((l) => l.startsWith(`package:${pkg} `))?.match(/uid:(\d+)/);
      if (m) return m[1];
    } catch (e) { lastErr = e; }
  }
  throw lastErr ?? new InspectorError(`no se pudo averiguar el uid de ${pkg}`, 3);
}

/**
 * Pide `apps` y compara su `inspectorUid` con el del paquete instalado ANTES de mandar nada más. Una vez por serie y proceso.
 * Riesgo residual: un impostor en @inspector.app que conteste `apps` con el uid real pasa la comprobación.
 * Devuelve el JSON de `apps` (o null si el Inspector no soporta `apps`: se avisa por stderr y no se verifica).
 */
export function verifyPeer(serial, warn = (m) => process.stderr.write(m + '\n')) {
  if (!verified.has(serial)) {
    const p = (async () => {
      let apps;
      try { apps = await query('apps', { serial }); }
      catch (e) {
        if (e.code === 4 && e.message === 'pedido no válido') { warn('aviso: este Inspector no soporta apps; no se verifica el uid del socket'); return null; }
        throw e;
      }
      if (apps.inspectorUid === undefined) return apps; // anterior a Task 5a: no declara su uid
      const real = await packageUid(serial, 'com.lordmacu.inspector');
      if (String(apps.inspectorUid) !== real) {
        throw new InspectorError(`el socket inspector.app no pertenece al Inspector (uid ${apps.inspectorUid}, esperado ${real}); usa --no-verify-peer para omitir la comprobación`, 3);
      }
      return apps;
    })();
    verified.set(serial, p);
    p.catch(() => verified.delete(serial));
  }
  return verified.get(serial);
}
