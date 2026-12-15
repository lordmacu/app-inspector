import { z } from 'zod';

z.config(z.locales.es()); // mensajes de validación en español
// Gramática de native-hook --dump (la fuente es parseDumpSpec del agente; aquí solo la forma, los topes finos los valida el agente).
const NHOOK_REG = '(?:x(?:[0-9]|[12][0-9]|30)|sp|pc)';
const NHOOK_OFF = '[+](?:0[xX][0-9a-fA-F]{1,16}|[0-9]{1,19})';
// REG | REG:bytes | REG[+OFF][(->|=>)+OFF...]:bytes (offset base opcional antes de la primera flecha; :bytes > 0 con base o flechas)
// `ret` (solo con hw): marca captura-EN-RETORNO — los REG se leen a la ENTRADA y `ret` es el valor devuelto (w0) al salir.
// `max=N` (1..7 dígitos): opción por hook que sube el presupuesto de eventos y el ritmo de ESE gancho (cripto en ruido).
const NHOOK_ITEM = `(?:${NHOOK_REG}(?::[0-9]{1,4})?|${NHOOK_REG}(?:${NHOOK_OFF})?(?:(?:->|=>)${NHOOK_OFF}){1,4}:[1-9][0-9]{0,3}|${NHOOK_REG}${NHOOK_OFF}:[1-9][0-9]{0,3}|ret|max=[1-9][0-9]{0,6})`;
const NHOOK_DUMP = new RegExp(`^${NHOOK_ITEM}(?:,${NHOOK_ITEM})*$`);
import path from 'node:path';
import { annotateBytes } from './render.js';
import { withRecompute } from './cryptoops.js';
import os from 'node:os';
import { stat, readFile, mkdir } from 'node:fs/promises';
import { safeOutPath, writeNew, ops, enc, encText, encIv, unavailableOf, withSearchHint, withHeapHint, launchAndWait, armAndLaunch, readToFile, dexDump } from './ops.js';
import { InspectorError, listDevices, query, verifyPeer, pullDeviceFile } from './transport.js';
import { prepareDevice, stopApp } from './prepare.js';
import { TOPICS, readTopic, helpIndex, toolsCatalog, toolsIndex, pickSection, sectionTitles } from './help.js';
import { listTargets, CdpSession } from './cdp.js';
import { LIMITS, compact } from './compact.js';
import { applyDecoder } from './decoders.js';
import { reconstructHmacSha256 } from './hmacreconstruct.js';
import { reconstructTls, splitDropMarkers } from './tlsreconstruct.js';
import { reconstructUdp } from './udpreconstruct.js';
import { diffCaptures } from './diff.js';
import { toPostman, fromOps } from './postman.js';
import { provisionHelperAgent } from './helperagent.js';
import { decompile } from './decompile.js';
import { pkgOfApk, ensureInstalled, ensureEnabled, launchRetrying } from './apkinstall.js';

const HEX_ADDR = /^0x[0-9a-fA-F]{1,16}$/;
const pkg = z.string().describe('Paquete de la app, p. ej. com.lordmacu.fixture');
const session = z.union([z.literal('live'), z.number().int().positive(), z.string().regex(/^[1-9][0-9]{0,17}$/, 'id de sesión no válido')]).optional()
  .describe('Sesión: un id numérico o "live" (por defecto, la viva o la última guardada)');
const sess = (s) => String(s ?? 'live');
const usage = (m) => new InspectorError(m, 2);

// Texto libre y clases viajan con %XX en los comandos de memoria : los bytes UTF-8 fuera de `keep` se codifican.
const encClass = (s) => enc(s, /[A-Za-z0-9_.$-]/);
const encRef = (r) => (r.includes('@') ? `${encClass(r.slice(0, r.lastIndexOf('@')))}@${r.slice(r.lastIndexOf('@') + 1)}` : r);
const MAXI = 2147483647;
const MAX_MAPPING = 200 * 1024 * 1024;
// Tope de un trozo para que la respuesta quepa en 24 KB: hex = 2 caracteres por byte, base64 = 4/3, texto hasta 6 (un byte de control sale \u00XX).
const CHUNK_CAP = { hex: 10240, base64: 15360, text: 4000 };
function chunkLen(what, enc, len, dflt = 4096) {
  const cap = CHUNK_CAP[enc ?? 'text'];
  if (len !== undefined && len > cap) throw usage(`${what}: el máximo por trozo es ${cap}${enc ? ` con enc ${enc}` : ' (sin enc va como texto)'} para que la respuesta quepa en 24 KB (hex ${CHUNK_CAP.hex}, base64 ${CHUNK_CAP.base64}, texto ${CHUNK_CAP.text}); pide el resto con offset`);
  return len ?? Math.min(dflt, cap);
}
const flag = (name, v) => (v ? [`--${name}`] : []);
const val = (name, v) => (v === undefined || v === null ? [] : [`--${name}`, v]);

const RO = { readOnlyHint: true, destructiveHint: false, openWorldHint: false };
const DEST = { readOnlyHint: false, destructiveHint: true, idempotentHint: false, openWorldHint: false };
const ACT = { readOnlyHint: false, destructiveHint: false, openWorldHint: false };
const def = (name, title, description, inputSchema, annotations, run) => ({ name, title, description, inputSchema, annotations, run });
// ctx.ask(r) devuelve el JSON del Inspector o lanza InspectorError (un comando que esta versión no conoce: unavailableOf lo reconoce)
const send = (ctx, r) => ctx.ask(r);
// spec = reg:off:len, con chase opcional @off2:len2 (en reg+off hay un puntero; lee len2 bytes desde *ptr+off2)
const DEREF_SPEC = '(?:x(?:[0-9]|[12][0-9]|30)|sp|pc):-?(?:0x)?[0-9a-fA-F]{1,8}:\\d{1,3}(?:@-?(?:0x)?[0-9a-fA-F]{1,8}:\\d{1,3})?';
const DEREF = z.string().regex(new RegExp(`^${DEREF_SPEC}(?:,${DEREF_SPEC}){0,15}$`));
const TOKEN = z.string().regex(/^\d+:hwbp-\d+\.ndjson$/).describe('token de inspector_native_hwbp_watch');
const armTool = (a, ctx) => {
  if (ctx.readOnly) throw usage('inspector_launch con captures no está disponible en modo solo lectura');
  return armAndLaunch((r) => send(ctx, r), a.pkg, { captures: a.captures, resetCaptures: a.resetCaptures, launch: { trace: a.trace, main: a.main, nativeTls: a.nativeTls, webviewDbg: a.webviewDbg, memcap: a.memcap, late: a.late, procs: a.procs }, waitSeconds: a.wait === false ? undefined : (a.waitSeconds ?? 30) });
};
// Preset de capturas (#1 crypto): arma las primitivas JCA de un tiro para leerlas con inspector_capture action:"ops".
// depth 2 alcanza SecretKeySpec.key / (GCM|Iv)ParameterSpec.iv en el arg de init; this da el algoritmo, ret la salida; el stack (default) da el llamador.
const CAPTURE_PRESETS = {
  crypto: ['javax.crypto.Cipher.init', 'javax.crypto.Cipher.update', 'javax.crypto.Cipher.doFinal',
    'javax.crypto.Mac.init', 'javax.crypto.Mac.update', 'javax.crypto.Mac.doFinal',
    'java.security.MessageDigest.update', 'java.security.MessageDigest.digest',
    'java.security.Signature.initSign', 'java.security.Signature.initVerify', 'java.security.Signature.update',
    'java.security.Signature.sign', 'java.security.Signature.verify'].map((method) => ({ method, depth: 2 })),
};
// Constantes tell-tale de primitivas cripto para localizarlas en memoria (incluso software, sin sha256h, y en .so stripped).
// Palabras de 32 bits en LE (como las guarda el compilador) y en BE (byte-array); la S-box/Rcon son byte-arrays (sin endianness).
// Verificado en vivo: la K de SHA-256 (LE) y el Rcon de AES están en libprotection.so (cripto software ofuscada).
const CRYPTO_SIGS = [
  { algo: 'SHA-256 K-table', hex: ['982f8a4291443771cffbc0b5a5dbb5e9', '428a2f9871374491b5c0fbcfe9b5dba5'] },
  { algo: 'SHA-256 init', hex: ['67e6096a85ae67bb72f36e3c3af54fa5', '6a09e667bb67ae853c6ef372a54ff53a'] },
  { algo: 'SHA-1 init', hex: ['0123456789abcdeffedcba9876543210f0e1d2c3', '67452301efcdab8998badcfe10325476c3d2e1f0'] },
  { algo: 'SHA-512 init', hex: ['08c9bcf367e6096a3ba7ca8485ae67bb', '6a09e667f3bcc908bb67ae8584caa73b'] },
  { algo: 'MD5 T-table', hex: ['78a46ad756b7c7e8db702024eecebdc1', 'd76aa478e8c7b756242070dbc1bdceee'] },
  { algo: 'AES S-box', hex: ['637c777bf26b6fc53001672bfed7ab76'] },
  { algo: 'AES Rcon', hex: ['01020408102040801b36'] },
];
// las vistas solo se añaden si la respuesta sigue cabiendo en el tope: compact() descartaría copias originales por culpa de ellas
// se compacta primero (compact es idempotente) y se anota lo que sobrevivió; sin sitio, quedan las copias sin vistas
// capture-ops: si la respuesta pasa del tope, se repite con la mitad de limit (el Inspector corta en el arranque de la primera operación
// sobrante y next/scannedTo siguen siendo un cursor válido); compact() genérico partiría ops y dejaría el cursor mal. Con limit 1 y aun así grande, compact recorta pasos.
async function opsFitted(ctx, a) {
  let limit = a.limit ?? 20;
  for (;;) {
    const r = withRecompute(await send(ctx, ops.captureOps(a.pkg, { session: sess(a.session), method: a.method, after: a.after, limit, bytes: true })), a.bytes === true);
    if (Buffer.byteLength(JSON.stringify(r)) <= LIMITS.maxResponseBytes) return compact(r);
    if (limit <= 1) {
      const c = compact(structuredClone(r));  // primero se recortan los pasos que no caben; solo si la op se perdería entera o se movió un cursor se cae al stub
      if (c.ops?.length === r.ops?.length && c.next === r.next && c.scannedTo === r.scannedTo) {
        // los pasos que MCP quitó se suman a los que el Inspector ya omitía: la página siguiente no los traerá
        c.ops.forEach((o, i) => { const lost = (r.ops[i].steps?.length ?? 0) - (o.steps?.length ?? 0); if (lost > 0) o.moreSteps = (r.ops[i].moreSteps ?? 0) + lost; });
        // subir moreSteps puede pasar el tope y el handler vuelve a compactar (descartaría la op): se quitan pasos hasta que quepa con el conteo final
        const fits = () => Buffer.byteLength(JSON.stringify(c)) <= LIMITS.maxResponseBytes;
        while (!fits() && c.ops.some((o) => o.steps?.length)) c.ops.forEach((o) => { if (o.steps?.length) { o.steps.pop(); o.moreSteps = (o.moreSteps ?? 0) + 1; } });
        if (fits()) return c;
      }
      // una sola op que no cabe: compact() descartaría la op entera y next la saltaría. Se conserva la op sin pasos ni bytes, marcada, y el cursor del Inspector.
      r.ops = (r.ops ?? []).map((o) => ({ ...Object.fromEntries(Object.entries(o).filter(([, v]) => v === null || (typeof v !== 'object' && String(v).length <= 200))), steps: [], moreSteps: (o.moreSteps ?? 0) + (o.steps?.length ?? 0), tooLarge: true }));
      r.truncated = true; r.hint = 'una operación no cabe en la respuesta: salió sin pasos ni bytes (tooLarge); el cursor next sigue siendo válido';
      return compact(r);
    }
    limit = Math.max(1, limit >> 1);
  }
}
const annotateWithinBudget = (r) => { const c = compact(r), a = annotateBytes(structuredClone(c)); return Buffer.byteLength(JSON.stringify(a)) <= LIMITS.maxResponseBytes ? a : c; };

/** Deja el mayor prefijo de nodos cuyo JSON cabe en el tope de respuesta (el compactador genérico partiría la lista por la mitad). */
function fitUiNodes(r) {
  const all = r.nodes;
  const fits = (k) => Buffer.byteLength(JSON.stringify({ ...r, nodes: all.slice(0, k), truncated: k < all.length ? true : r.truncated })) <= LIMITS.maxResponseBytes;
  if (fits(all.length)) return r;
  let lo = 0, hi = all.length;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (fits(mid)) lo = mid; else hi = mid - 1; }
  r.nodes = all.slice(0, lo);
  r.truncated = true;
  return r;
}

/** snapshot (árbol + PNG en la sesión) y luego shot (bytes del PNG por el socket); los bytes no pasan por ctx.ask (es JSON). */
export async function captureScreenshot(pkg, { ask, serial, verify }) {
  if (verify) await verifyPeer(serial); // antes de la primera petición, como el resto del CLI
  const snap = await ask({ ...ops.raw(pkg, 'snapshot'), timeoutMs: 60_000 });
  const png = await query(ops.raw(pkg, 'shot', String(snap.id)).line, { serial, timeoutMs: 20_000, raw: true });
  return { png, snap };
}

async function screenshotTool(a, ctx) {
  const serial = await ctx.getSerial();
  const { png, snap } = await captureScreenshot(a.pkg, { ask: ctx.ask, serial, verify: ctx.verify });
  const file = a.path ? safeOutPath(a.path, 'inspector_screenshot path') : path.join(os.tmpdir(), `inspector-${a.pkg}-${Date.now()}.png`);
  await writeNew(file, png);
  const out = { path: file, bytes: png.length, screenW: snap.screenW ?? 0, screenH: snap.screenH ?? 0 };
  if (snap.note) out.note = snap.note;
  if (a.base64) {
    if (png.length > CHUNK_CAP.base64) throw usage(`inspector_screenshot base64: el PNG pesa ${png.length} bytes y no cabe en la respuesta (máx. ${CHUNK_CAP.base64}); quedó guardado en ${file}, léelo de ahí`);
    out.base64 = png.toString('base64');
  }
  return out;
}

// --- WebView por CDP: sesiones cacheadas por (serial, pid, target) en el proceso MCP ---
const cdpSessions = new Map();
const cdpErr = (m) => new InspectorError(m, 3);

/** Cierra una entrada de la caché y la quita del Map (solo si sigue siendo la vigente). */
async function evict(entry) {
  if (cdpSessions.get(entry.key) === entry) cdpSessions.delete(entry.key);
  await entry.s.close().catch(() => {});
}

/** Cierra todas las sesiones CDP cacheadas (al apagar el MCP o en tests). */
export async function closeWebviewSessions() {
  const all = [...cdpSessions.values()]; cdpSessions.clear();
  await Promise.all(all.map((e) => e.s.close().catch(() => {})));
}

async function webviewPid(a, ctx) {
  if (a.pid) return a.pid;
  const r = await send(ctx, ops.apps());
  const pid = (r.apps ?? []).find((x) => x.pkg === a.pkg)?.pid;
  if (!pid) throw cdpErr(`${a.pkg} no tiene proceso vivo: pasa pid (el del proceso del WebView) o lanza la app`);
  return pid;
}

/** Elige la página: por id/url si se da target; si no, la primera de /json/list (DevTools lista la más reciente primero). */
function pickTarget(list, want) {
  const pages = list.filter((t) => t.type === 'page' && t.webSocketDebuggerUrl);
  if (!pages.length) throw cdpErr('el WebView no tiene páginas abiertas (¿cerrado o sin depuración habilitada? prueba action=enable y recarga la página)');
  if (!want) return pages[0];
  const t = pages.findLast((x) => x.id === want || x.url === want) ?? pages.findLast((x) => x.url?.includes(want));
  if (!t) throw cdpErr(`no hay ninguna página con id o url "${want}"; páginas: ${pages.map((x) => x.url).join(', ')}`);
  return t;
}

async function webviewSession(a, ctx) {
  const pid = await webviewPid(a, ctx);
  const opts = { procName: a.pkg };
  const serial = await ctx.getSerial();
  const list = await listTargets(serial, pid, opts); // lanza InspectorError claro si no hay depurado
  const t = pickTarget(list, a.target);
  const key = `${serial}|${pid}|${t.id}`;
  let entry = cdpSessions.get(key);
  if (entry && (entry.s.closed || entry.s.sock?.destroyed)) { await evict(entry); entry = undefined; }
  if (!entry) {
    // se guarda ya, con la promesa de conexión: las llamadas concurrentes esperan la misma y no abren una 2ª sesión
    entry = { key, pkg: a.pkg, pid, s: new CdpSession(serial, pid, t.webSocketDebuggerUrl, opts), netRefs: 0 };
    const e = entry;
    e.ready = e.s.connect().catch(async (err) => { await evict(e); throw err; });
    cdpSessions.set(key, e);
  }
  await entry.ready;
  return { entry, target: t };
}

/** Un fallo o vencimiento del send, o un socket caído, evicciona la sesión: el próximo intento reconecta de una. */
async function cdpSend(sess, method, params) {
  const { entry } = sess;
  try { return await entry.s.send(method, params); } catch (e) {
    if (entry.s.closed || /sin respuesta/.test(e.message)) {
      await evict(entry);
      throw cdpErr(`sesión CDP perdida (${e.message}): ¿se cerró el WebView? reintenta`);
    }
    throw cdpErr(e.message);
  }
}

async function collectNetwork(sess, seconds) {
  const ex = new Map();
  const get = (id) => ex.get(id) ?? ex.set(id, { requestId: id }).get(id);
  const hs = {
    'Network.requestWillBeSent': (p) => Object.assign(get(p.requestId), { url: p.request?.url, method: p.request?.method, type: p.type, timestamp: p.timestamp }),
    'Network.responseReceived': (p) => Object.assign(get(p.requestId), { url: get(p.requestId).url ?? p.response?.url, status: p.response?.status, mimeType: p.response?.mimeType }),
    'Network.loadingFinished': (p) => Object.assign(get(p.requestId), { finished: true, encodedDataLength: p.encodedDataLength }),
  };
  const { entry } = sess;
  for (const [e, h] of Object.entries(hs)) entry.s.on(e, h);
  // ref-count: Network.enable al pasar 0→1 y Network.disable solo al volver a 0 (varias ventanas pueden solaparse)
  if (entry.netRefs++ === 0) entry.netOn = cdpSend(sess, 'Network.enable');
  try {
    await entry.netOn;
    await new Promise((r) => setTimeout(r, seconds * 1000));
  } finally {
    for (const [e, h] of Object.entries(hs)) entry.s.off(e, h);
    if (--entry.netRefs === 0 && !entry.s.closed) await entry.s.send('Network.disable').catch(() => {});
  }
  return { target: sess.target.url, count: ex.size, exchanges: [...ex.values()] };
}

/** Enciende Debugger y junta los scriptParsed durante `seconds` (enable re-emite los scripts ya cargados). */
async function collectScripts(sess, seconds) {
  const scripts = new Map();
  const h = (p) => { if (p?.scriptId) scripts.set(p.scriptId, { scriptId: p.scriptId, url: p.url || '', length: p.length }); };
  sess.entry.s.on('Debugger.scriptParsed', h);
  try {
    await cdpSend(sess, 'Debugger.enable');
    // con el Debugger activo un `debugger;` del JS (anti-devtools típico de reproductores) pausaría la página sin fin
    await cdpSend(sess, 'Debugger.setSkipAllPauses', { skip: true });
    await new Promise((r) => setTimeout(r, seconds * 1000));
  } finally {
    sess.entry.s.off('Debugger.scriptParsed', h);
  }
  return [...scripts.values()];
}

async function webviewRun(a, ctx) {
  // onMain: setWebContentsDebuggingEnabled DEBE correr en el hilo UI ("Toggling ... must be done on the UI thread")
  if (a.action === 'enable') return send(ctx, ops.call(a.pkg, 'android.webkit.WebView.setWebContentsDebuggingEnabled', JSON.stringify([true]), { onMain: true }));
  if (a.action === 'close') {
    const prefix = `${await ctx.getSerial()}|`;
    const mine = [...cdpSessions.values()].filter((e) => e.key.startsWith(prefix) && e.pkg === a.pkg && (!a.pid || e.pid === a.pid));
    for (const e of mine) await evict(e);
    return { closed: mine.length };
  }
  if (a.action === 'targets') return { targets: await listTargets(await ctx.getSerial(), await webviewPid(a, ctx), { procName: a.pkg }) };
  const need = (k) => { if (a[k] === undefined || a[k] === '') throw usage(`webview ${a.action} necesita ${k}`); return a[k]; };
  if (a.action === 'eval') need('expression'); else if (a.action === 'navigate') need('url');
  const sess = await webviewSession(a, ctx);
  if (a.action === 'eval') {
    const r = await cdpSend(sess, 'Runtime.evaluate', { expression: a.expression, returnByValue: true });
    if (r.exceptionDetails) throw cdpErr(`la expresión lanzó: ${r.exceptionDetails.exception?.description ?? r.exceptionDetails.text}`);
    return r.result;
  }
  if (a.action === 'network') return collectNetwork(sess, a.seconds ?? 3);
  if (a.action === 'source') {
    let src, t, scripts;
    try {
      scripts = await collectScripts(sess, a.seconds ?? 2);
      if (!a.script) return { target: sess.target.url, scripts: scripts.map((s) => ({ scriptId: s.scriptId, url: s.url, length: s.length })) };
      t = scripts.find((s) => s.scriptId === a.script) ?? scripts.find((s) => s.url?.includes(a.script));
      if (!t) throw cdpErr(`no hay script con id o url "${a.script}" (${scripts.length} scripts; usa source sin script para listarlos)`);
      src = (await cdpSend(sess, 'Debugger.getScriptSource', { scriptId: t.scriptId })).scriptSource ?? '';
    } finally {
      // la sesión CDP se reutiliza: no dejar el Debugger encendido en la página (best-effort si la sesión ya cayó)
      await cdpSend(sess, 'Debugger.disable').catch(() => {});
    }
    if (a.out) { const file = safeOutPath(a.out, 'inspector_webview source out'); await writeNew(file, Buffer.from(src, 'utf8')); return { scriptId: t.scriptId, url: t.url, bytes: Buffer.byteLength(src), path: file }; }
    const cap = CHUNK_CAP.text;
    return { scriptId: t.scriptId, url: t.url, bytes: Buffer.byteLength(src), source: src.length > cap ? src.slice(0, cap) : src,
      ...(src.length > cap ? { truncated: true, hint: 'fuente recortada: pasa out=<archivo.js> para volcarla entera' } : {}) };
  }
  if (a.action === 'navigate') return { target: sess.target.url, ...(await cdpSend(sess, 'Page.navigate', { url: a.url })) };
  return { target: sess.target.url, ...(await cdpSend(sess, 'Page.reload')) }; // reload
}

async function deviceRun(a, ctx) {
  if (a.action === 'prepare') return prepareDevice(await ctx.getSerial());
  const devices = await listDevices();
  if (a.action === 'list') {
    let active = ctx.device.serial, note;
    if (!active) { try { active = await ctx.getSerial(); } catch (e) { active = null; note = e.message; } }  // con uno solo, queda elegido
    return { active, devices, ...(note ? { note } : {}) };
  }
  if (!a.serial) throw usage('inspector_device use necesita serial');
  const d = devices.find((x) => x.serial === a.serial);
  if (!d) throw usage(`el dispositivo ${a.serial} no está conectado (adb devices)`);
  if (d.state !== 'device') throw usage(`el dispositivo ${a.serial} está ${d.state}`);
  ctx.device.serial = a.serial;
  return { active: a.serial };
}

/** Situación actual; cada parte que falla sale como {error} en vez de tumbar la respuesta entera. */
async function stateReport(ctx) {
  const tryOr = async (f) => { try { return await f(); } catch (e) { return { error: e.message }; } };
  const devices = await tryOr(listDevices);
  const resolved = ctx.device.serial ?? await tryOr(ctx.getSerial);
  const active = typeof resolved === 'string' ? resolved : null;
  const kind = Array.isArray(devices) ? devices.find((d) => d.serial === active)?.kind ?? null : null;
  return { device: { active, kind, devices }, readOnly: ctx.readOnly, verify: ctx.verify, panel: ctx.panel?.url() ?? 'cerrado: ábrelo con inspector_panel', inspector: await tryOr(() => send(ctx, ops.apps())) };
}

/** {topic, text} con el texto recortado al mayor prefijo que cabe en el tope de respuesta; si recorta añade sections (títulos `## `) y la pista de pedir section. */
function fitHelp(topic, full, section) {
  const sections = section === undefined ? sectionTitles(full) : [];
  const mk = (n) => ({ topic, text: full.slice(0, n), truncated: true, ...(sections.length > 1 ? { sections } : {}),
    hint: sections.length > 1 ? 'texto recortado: pide una sección con inspector_help {topic, section} (número inicial o prefijo del título, de `sections`)' : 'texto recortado al tope de respuesta' });
  const fits = (n) => Buffer.byteLength(JSON.stringify(mk(n))) <= LIMITS.maxResponseBytes;
  if (Buffer.byteLength(JSON.stringify({ topic, text: full })) <= LIMITS.maxResponseBytes) return { topic, text: full };
  let lo = 0, hi = full.length;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (fits(mid)) lo = mid; else hi = mid - 1; }
  return mk(lo);
}

async function helpRun(a, ctx) {
  if (!a.topic) return {
    primerPaso: 'Índice completo de App Inspector. Flujo típico: inspector_apps (elige un pkg habilitado) → inspector_launch {trace:true} → observar → (con permiso: inspector_permission) intervenir → inspector_undo_all al terminar. Para la invocación exacta de una tool mirá su esquema; para una tarea concreta, inspector_help <tema>.',
    herramientas: toolsIndex(toolDefinitions({ readOnly: ctx.readOnly })),
    index: helpIndex(),
  };
  if (a.section !== undefined && (a.topic === 'estado' || a.topic === 'herramientas')) throw usage(`inspector_help ${a.topic} no tiene secciones`);
  if (a.topic === 'estado') return stateReport(ctx);
  const full = a.topic === 'herramientas' ? toolsCatalog(toolDefinitions({ readOnly: ctx.readOnly })) : await readTopic(a.topic);
  return fitHelp(a.topic, a.section === undefined ? full : pickSection(full, a.section), a.section);
}

/** Por defecto incluye las herramientas de acción (annotations honestas: Claude Code pide permiso en cada llamada); readOnly las quita. */
export function toolDefinitions({ readOnly = false } = {}) {
  const read = [
    def('inspector_device', 'Dispositivo activo',
      'Lista los dispositivos de adb (serial, estado, modelo, emulador/físico) y cuál usa esta sesión (list), cambia de dispositivo en caliente (use + serial), o deja listo el activo (prepare): arranca inspectord como root si no responde y enciende el servicio de accesibilidad del Inspector si falta @inspector.app; devuelve {daemon, accessibility}: "ya estaba", "lanzado"/"relanzado" o "encendida". Este MCP ya lo hace solo antes del primer pedido y de cada launch/reconnect, y tras un fallo de conexión. No toca ninguna app inspeccionada.',
      { action: z.enum(['list', 'use', 'prepare']), serial: z.string().regex(/^[A-Za-z0-9._:-]{1,64}$/, 'serial no válido').optional().describe('Serial de adb (de action=list), para use') },
      { readOnlyHint: false, destructiveHint: false, openWorldHint: false }, (a, ctx) => deviceRun(a, ctx)),
    def('inspector_help', 'Ayuda de App Inspector',
      `Qué puede y qué no puede hacer App Inspector. Sin topic: índice completo (primerPaso con el flujo, herramientas = TODAS las tools con su título, index = los temas) — el primer gesto si no sabés por dónde empezar. section: solo una sección "## " del tema (número o prefijo del título; los temas largos llegan recortados con la lista sections). topic "estado": situación actual (dispositivo, solo lectura, apps y permisos). Temas: ${Object.keys(TOPICS).join(', ')}.`,
      { topic: z.string().optional().describe('Tema de la ayuda (sin él, el índice)'),
        section: z.string().min(1).max(100).optional().describe('Solo esa sección `## ` del tema: su número inicial ("0" casa "## 0. Receta…") o el principio de su título. Un tema largo sin section trae `sections` (los títulos) y el comienzo') }, RO, (a, ctx) => helpRun(a, ctx)),
    def('inspector_panel', 'Panel web',
      'Abre (open) o consulta (status) el panel web de App Inspector en este proceso: solo http://127.0.0.1:<puerto> (solo esta máquina). Devuelve {open, url, readOnly, serial}; open es idempotente. El panel sigue al dispositivo de inspector_device, y en --read-only no puede llamar ni intervenir. Detalle: inspector_help panel.',
      { action: z.enum(['open', 'status']), port: z.number().int().min(0).max(65535).optional().describe('Puerto para open (por defecto uno libre)') },
      ACT, async (a, ctx) => (a.action === 'open' ? ctx.panel.open(a.port) : ctx.panel.status())),
    def('inspector_apps', 'Apps inspeccionables',
      'Lista las apps que el Inspector conoce: paquete, si está activa/viva, pid, versión y permisos de intervenir/llamar. Sin parámetros.',
      {}, RO, (a, ctx) => send(ctx, ops.apps())),
    def('inspector_mapping', 'Subir mapping.txt (desofuscar)',
      'Sube el mapping.txt de R8/ProGuard de una app al Inspector para que traza, heap y estado muestren los nombres reales. path = ruta del mapping.txt en el PC (archivo de 1 byte a 200 MiB); version = versionName al que pertenece (por defecto la instalada, de inspector_apps; el servidor guarda un mapping por versión; 1..64 caracteres). No toca la app: solo guarda el mapping en el Inspector. Devuelve {pkg, version, classes}.',
      { pkg, path: z.string().min(1).describe('ruta del mapping.txt en el PC'), version: z.string().min(1).max(64).optional().describe('versionName de la app a la que pertenece el mapping; por defecto la instalada') },
      ACT, async (a, ctx) => {
        const st = await stat(a.path).catch(() => null);
        if (!st?.isFile()) throw usage(`inspector_mapping: ${a.path} no existe o no es un archivo`);
        if (st.size < 1 || st.size > MAX_MAPPING) throw usage(`inspector_mapping: el mapping debe pesar entre 1 byte y 200 MiB (pesa ${st.size})`);
        let version = a.version;
        if (version === undefined) {
          version = ((await send(ctx, ops.apps())).apps ?? []).find((x) => x.pkg === a.pkg)?.versionName;
          if (!version) throw usage(`inspector_mapping: no pude obtener la versionName instalada de ${a.pkg}; pásala en version`);
        }
        if ([...version].length > 64 || /[\x00-\x1f\x7f]/.test(version)) throw usage('inspector_mapping: version no válida (1..64 caracteres, sin control)');
        const r = ops.raw(a.pkg, 'mapping', encText(version), st.size);
        r.timeoutMs = 120_000;
        r.body = await readFile(a.path);
        return send(ctx, r);
      }),
    def('inspector_intervention', 'Estado y registro de intervenciones',
      'Solo lectura. action=status: estado de intervención de la app (permisos, reglas y paradas activas). action=log: registro de intervenciones (quién cambió qué y cuándo, incluido el origen PC/teléfono); session (por defecto la viva), after (seq: pagina con el next de la respuesta), limit (1..1000, por defecto 200). Para quitar lo activo: inspector_undo_all; para los permisos: inspector_permission.',
      { pkg, action: z.enum(['status', 'log']), session, after: z.number().int().min(0).max(Number.MAX_SAFE_INTEGER).optional().describe('log: devuelve entradas con seq posterior'),
        limit: z.number().int().min(1).max(1000).optional().describe('log: entradas por página (por defecto 200)') }, RO,
      (a, ctx) => send(ctx, a.action === 'status' ? ops.raw(a.pkg, 'iv', 'status')
        : ops.raw(a.pkg, 'iv', 'log', ...(a.session === undefined ? [] : val('session', sess(a.session))), ...val('after', a.after), ...val('limit', a.limit)))),
    def('inspector_sessions', 'Sesiones de una app',
      'Lista las sesiones de captura de una app (la viva y las guardadas) con su id. Úsalo para obtener el parámetro session de otras herramientas.',
      { pkg }, RO, (a, ctx) => send(ctx, ops.raw(a.pkg, 'sessions'))),
    def('inspector_trace', 'Traza de métodos',
      `Devuelve eventos de la traza de métodos (seq, ts, hilo, kind, profundidad, método, args, ret, threw) más next y truncated. Límite por defecto ${LIMITS.traceDefault}, máximo ${LIMITS.traceMax}; la respuesta se recorta a ${LIMITS.maxResponseBytes / 1024} KB: pide la página siguiente con after = next. Requiere un Inspector con consulta de traza.`,
      {
        pkg, session,
        limit: z.number().int().min(1).max(LIMITS.traceMax).optional().describe(`Eventos por página (por defecto ${LIMITS.traceDefault})`),
        after: z.number().int().min(0).max(MAXI).optional().describe('Devuelve eventos con seq posterior (usa el next de la respuesta anterior)'),
        include: z.array(z.string().regex(/^[A-Za-z0-9_.$]{1,200}$/)).max(8).optional().describe('Prefijos de paquete/clase a incluir (máx. 8)'),
        sinceSeconds: z.number().int().min(0).max(86400).optional().describe('Solo los últimos N segundos'),
        method: z.string().min(1).max(512).optional().describe('Busca métodos por texto (subcadena, sin distinguir mayúsculas) en clase.método, real u ofuscado: la respuesta añade methods:[{method,sig}] (firma completa, distingue sobrecargas; con mapping cargado después de grabar la firma sale ofuscada) y las filas llevan sig. Pagina con after = next y el mismo method'),
        regex: z.boolean().optional().describe('method es una expresión regular (sin anclar: pon ^/$), no una subcadena'),
      }, RO, (a, ctx) => send(ctx, ops.raw(a.pkg, 'trace', sess(a.session), ...val('after', a.after),
        ...val('limit', a.limit ?? LIMITS.traceDefault),
        ...(a.method === undefined ? [] : [a.regex ? '--match-re' : '--match', encText(a.method)]),
        ...val('since-ms', a.sinceSeconds === undefined ? undefined : Math.round(a.sinceSeconds * 1000)),
        ...(a.include ?? []).flatMap((p) => ['--include', p])))),
    def('inspector_events', 'Eventos por categoría',
      `Devuelve eventos de sistema (red, UI, logs…) con seq, ts, categoría, nombre y texto, más next. Límite por defecto ${LIMITS.traceDefault}; pagina con after = next.`,
      {
        pkg, session, category: z.string().optional().describe('Categoría, p. ej. net'),
        limit: z.number().int().min(1).max(LIMITS.traceMax).optional(), after: z.number().int().min(0).max(MAXI).optional(),
      }, RO, (a, ctx) => send(ctx, ops.raw(a.pkg, 'events', sess(a.session), ...val('category', a.category),
        ...val('after', a.after), ...val('limit', a.limit ?? LIMITS.traceDefault)))),
    def('inspector_export_postman', 'Exportar a Postman',
      'Arma una colección Postman v2.1 con las vistas del portal y la escribe en el PC, emparejando cada response con su request (HTTP/1: cola FIFO por hilo; envelopes del portal: FIFO global, porque req y resp viajan por hilos distintos) y descartando las copias del mismo memcpy (mismo claro a < 1 ms; stats.skipped.dup). Reconoce HTTP/1 y los envelopes JSON del portal (request con portalCode/apkVersion; response con status+headers+body dentro del JSON). Filtra analítica. Post-proceso puro, no toca el dispositivo. source="memcap" (claro de memcpy, por defecto) o "crypto" (ops de capture-ops descifrados por el propio Cipher: entero, sin el truncado de memcap; requiere tener capturado javax.crypto.Cipher). out = ruta .json relativa del PC (no se pisa). scheme http|https (el claro no lo dice; por defecto https). Devuelve {pcFile, stats:{requests, withResponse, skipped}}.',
      { pkg, session, out: z.string().min(1).describe('archivo .postman_collection.json del PC (relativo al directorio actual)'),
        name: z.string().min(1).max(120).optional().describe('nombre de la colección (por defecto el pkg)'),
        source: z.enum(['memcap', 'crypto']).optional(), scheme: z.enum(['http', 'https']).optional() }, RO,
      async (a, ctx) => {
        const file = safeOutPath(a.out, 'inspector_export_postman out');
        let events;
        if (a.source === 'crypto') {
          const allOps = [];
          for (let after = 0; ;) {
            const r = await send(ctx, { ...ops.captureOps(a.pkg, { session: sess(a.session), after, limit: 200, bytes: true }), timeoutMs: 30_000 });
            allOps.push(...(r.ops ?? []));
            const next = r.next ?? r.scannedTo;
            if (!r.truncated || next === undefined || next === null || next === after) break;
            after = next;
          }
          events = fromOps(allOps);
        } else {
          events = [];
          for (let after = 0; ;) {
            const r = await send(ctx, ops.raw(a.pkg, 'events', sess(a.session), '--category', 'memcap', '--after', String(after), '--limit', String(LIMITS.traceMax)));
            const batch = r.events ?? [];
            events.push(...batch);
            if (batch.length === 0 || r.next === undefined || r.next === null || r.next === after) break;
            after = r.next;
          }
        }
        const { collection, stats } = toPostman(events, { name: a.name ?? a.pkg, scheme: a.scheme ?? 'https' });
        await writeNew(file, Buffer.from(JSON.stringify(collection, null, 2)));
        return { pcFile: file, stats };
      }),
    def('inspector_find_value', 'Buscar un valor',
      'Busca un texto y devuelve { origin, heap, captures, state }: origin = de dónde sale en la traza/red, heap = coincidencias en el heap vivo (máx. 50), captures = capturas guardadas que lo contienen, state = campos de estado en vivo que lo contienen. origin trae cryptoArg:true si el valor apareció como ENTRADA (arg/clave) de una op crypto hookeada (evento crypto o captura Cipher/Mac/MessageDigest/Signature) = pista de que es clave/dato de cifrado, no la salida. Una parte que esta versión del Inspector aún no ofrece sale como {"unavailable": motivo}, no como error. where limita a una parte.',
      { pkg, text: z.string().min(1).max(128).describe('Texto a buscar (máx. 128 caracteres)'), session, where: z.enum(['all', 'trace', 'heap', 'captures', 'state']).optional(),
        after: z.number().int().min(0).max(MAXI).optional().describe('Si heap vino truncated con scannedTo, repite con after = scannedTo para seguir el recorrido del heap') },
      RO, async (a, ctx) => {
        const { parts } = ops.findValue(a.pkg, a.text, a.where ?? 'all', { session: sess(a.session), heapMax: LIMITS.heapObjects, heapAfter: a.after });
        const keys = Object.keys(parts);
        const out = {};
        for (const k of keys) {
          try { out[k] = await send(ctx, parts[k]); if (k === 'heap') out[k] = withHeapHint(out[k], a.after); } catch (e) {
            if (!(e instanceof InspectorError)) throw e;
            out[k] = unavailableOf(e, parts[k].line) ?? { error: e.message };
          }
        }
        // está en el heap pero la traza no le atribuye productor (total 0 o outsideTrace: el método que lo produce no está instrumentado): decláralo, no dejes origin en blanco
        if (out.heap?.total > 0 && typeof out.origin?.total === 'number' && out.origin.origin == null)
          out.origin = { ...out.origin, hint: 'en heap, sin productor trazado — amplía el include de inspector_launch (p. ej. interceptores OkHttp/Retrofit o la clase que firma el valor) para ver de dónde sale' };
        return out;
      }),
    def('inspector_state', 'Estado en vivo',
      'Estado en vivo de la app (campos vigilados). Con mapping, un escritor «(ambiguo)» es una lista de candidatos que incluye el real. action: current (valores actuales de la sesión), list (vigilancias), watch (target = Clase.campo o Clase.*, initial=true emite el valor inicial; o target = Clase.método@return para vigilar el valor que devuelve un método, con sig = firma JNI opcional para desambiguar sobrecargas y el escritor = el llamador real), unwatch (target = id de la vigilancia), history (target = id; filtra con obj/after/limit 1..2000), search (text; ci = sin distinguir mayúsculas; limit 1..500; si truncated, sigue con after = scannedTo de la respuesta), watch-native (target = módulo+0xOFFSET o 0xDIRECCIÓN, len bytes, hw=true watchpoint de hardware o poll=ms sondeo; vigila memoria nativa; el módulo puede ser el nombre del .so o una ruta parcial con "/" para desambiguar dos con el mismo nombre), frameworks (on = true|false: vigila los contenedores estándar de la app), owner (obj = número del objeto; quién lo retiene, bajo demanda), value (lee por trozos el valor completo guardado de un evento: seq = su número, offset = byte inicial, limit = bytes 1..4000, por defecto 4000; devuelve {total, offset, len, chunk, encoding, more}; sigue con offset = offset + len: en text un trozo no parte caracteres y len puede ser algo menor que limit), from-view (qué vigilar desde una lista en pantalla: busca los RecyclerView vivos (class = otro nombre de clase) y devuelve candidatos {recycler, adapter, field Clase.campo, tipo, size, elemento} = colecciones de su adapter, solo leyendo campos; watch=true los vigila ya y, si es un ListAdapter, enciende frameworks). watch acepta full=true para que ese campo emita el valor completo (hasta 64 KiB, no 4096) y luego leerlo con action value. watch/watch-native/unwatch/frameworks cambian qué se vigila: no están en modo solo lectura.',
      { pkg, action: z.enum(['current', 'list', 'watch', 'unwatch', 'frameworks', 'owner', 'history', 'search', 'watch-native', 'from-view', 'value']),
        full: z.boolean().optional().describe('watch: emite el valor completo (hasta 64 KiB, no 4096); léelo por trozos con action value'),
        seq: z.number().int().positive().max(MAXI).optional().describe('value: número (seq) del evento cuyo valor completo se lee por trozos'),
        offset: z.number().int().min(0).max(MAXI).optional().describe('value: byte inicial del trozo'),
        len: z.number().int().min(1).max(4096).optional().describe('watch-native: bytes a vigilar (1..4096; con hw solo 1/2/4/8 alineado)'),
        hw: z.boolean().optional().describe('watch-native: watchpoint de hardware (con escritor); excluyente con poll'),
        poll: z.number().int().min(20).max(60000).optional().describe('watch-native: sondeo cada N ms (por defecto 100)'),
        on: z.boolean().optional().describe('frameworks: true activa los contenedores estándar (StateFlow/LiveData/Compose) de la app, false los apaga'),
        target: z.string().min(1).max(300).optional().describe('watch: Clase.campo, Clase.* o Clase.método@return; unwatch/history: id de la vigilancia (el de list/current)'),
        sig: z.string().min(1).max(300).optional().describe('watch Clase.método@return: firma JNI para desambiguar sobrecargas, p. ej. (I)Ljava/lang/String;'),
        class: z.string().min(1).max(300).optional().describe('from-view: clase de la vista (por defecto androidx.recyclerview.widget.RecyclerView)'),
        watch: z.boolean().optional().describe('from-view: true vigila de inmediato los campos candidatos (no está en solo lectura)'),

        initial: z.boolean().optional(), session, obj: z.number().int().positive().optional(),
        after: z.number().int().min(0).max(MAXI).optional(),
        limit: z.number().int().min(1).max(CHUNK_CAP.text).optional().describe('history: 1..2000; search: 1..500; value: bytes por trozo 1..4000'),
        text: z.string().min(1).max(128).optional(), ci: z.boolean().optional() }, ACT,
      async (a, ctx) => {
        if (ctx.readOnly && (a.action === 'watch' || a.action === 'watch-native' || a.action === 'unwatch' || a.action === 'frameworks' || (a.action === 'from-view' && a.watch))) throw usage(`inspector_state ${a.action} no está disponible en modo solo lectura`);
        const need = (v, what) => { if (v === undefined) throw usage(`state ${a.action} necesita ${what}`); return v; };
        const s = sess(a.session);
        switch (a.action) {
          case 'current': return send(ctx, ops.stateCurrent(a.pkg, s));
          case 'list': return send(ctx, ops.stateList(a.pkg));
          case 'watch': return send(ctx, ops.stateWatch(a.pkg, need(a.target, 'target'), { initial: a.initial, sig: a.sig, full: a.full }));
          case 'value': return send(ctx, ops.stateValue(a.pkg, need(a.seq, 'seq'), { session: s, offset: a.offset, limit: chunkLen('inspector_state value', undefined, a.limit, CHUNK_CAP.text) }));
          case 'watch-native': return send(ctx, ops.stateWatchNative(a.pkg, need(a.target, 'target'), need(a.len, 'len'), { hw: a.hw, poll: a.poll }));
          case 'unwatch': return send(ctx, ops.stateUnwatch(a.pkg, need(a.target, 'target')));
          case 'frameworks': return send(ctx, ops.stateFrameworks(a.pkg, need(a.on, 'on')));
          case 'owner': return send(ctx, ops.stateOwner(a.pkg, need(a.obj, 'obj')));
          case 'from-view': return send(ctx, ops.stateFromView(a.pkg, { cls: a.class, watch: a.watch }));
          case 'history': if (a.limit > 2000) throw usage('inspector_state history: limit máximo 2000'); return send(ctx, ops.stateHistory(a.pkg, need(a.target, 'target'), { session: s, obj: a.obj, after: a.after, limit: a.limit }));
          default: {
            const req = ops.stateSearch(a.pkg, need(a.text, 'text'), { session: s, ci: a.ci, after: a.after, limit: a.limit });
            return withSearchHint(req, await send(ctx, req));
          }
        }
      }),
    def('inspector_capture', 'Capturas de objetos de un método',
      'Guarda copia de this, argumentos y retorno cada vez que se llama un método (sirve para ver lo que devuelve). No exige "Permitir intervenir" (solo observa); un método NUEVO se arma al instante con la app viva, un cambio u off se aplica al relanzarla. action: set (method = Clase.método; sig = firma si hay sobrecargas; depth 1..8, por defecto 3; this/args/ret = false no copia esa parte; rate 1..1000 capturas/s; off = apaga; stack = false no graba la pila de llamadores), list (session; method; limit 1..200; text busca dentro y pagina de nuevas a viejas con before = next; sin text pagina con after = next), get (id; session: una captura completa con "stack": los 16 llamadores (Clase.método(firma):línea, nombres reales si hay mapping; marco 0 = quien llamó al método); un byte[] de una copia sale ENTERO en base64 con {bytes, len, totalLen, truncated}, sin el recorte de 32 B — p. ej. para reconstruir un HMAC/firma que la app calcula en Java: engancha javax.crypto.Mac.init (clave en args), update (datos) y doFinal (salida en ret), o java.security.MessageDigest.digest, y correlaciona por el hash de la instancia). set reemplaza la configuración de ese método y no está en --read-only; list y get sí. clear vacía TODAS las capturas guardadas (también las de predicado; los ganchos vivos siguen hasta relanzar; no en --read-only). diff (solo lectura; method obligatorio; session; after; limit 2..16, por defecto 8; ids opcional, máx. 32): compara N llamadas que la propia app hizo a ese método (empareja entry/return por hilo): tabla {entryId, returnId, args, ret} con {type,len,view,sha8}, columnas constantes/variables, prefijo/sufijo común del retorno, y `matches` con las hipótesis que aciertan en todas (hex/base64 de md5/sha1/sha256/sha512 de un arg o de la concatenación, HMAC-sha1/256 con otro arg como clave); si nada acierta, `hint`. No promete derivar firmas con clave secreta fuera de los args. Para armar y relanzar en un paso usa inspector_launch con captures. set POR PREDICADO (sin method): where {returns = descriptor JNI del retorno, p. ej. "[B" o "Ljava/lang/String;"; inApp:true obligatorio} engancha todos los métodos de la app con ese retorno (útil con código ofuscado). Flujo: 1) set con where sin arm = dry-run, solo lista {matched, methods:[{class,method,sig}]} sin enganchar nada; 2) revisa y repite con arm:true para armarlos ({matched, armed, applied}); arm recorre TODAS las páginas de clases (ignora from/max; solo el dry-run pagina con from/max) y se rechaza, sin armar nada, si hay más de 64 métodos (acota con otro retorno); arm REEMPLAZA el conjunto de predicado anterior ({matched, armed, applied, replaced}; applied=relaunch si una captura ya guardada cambió, p. ej. tras off). Exige sesión viva y es excluyente con method. ops (solo lectura; session, method = Clase.método o varios separados por coma, after = next, limit 1..50, bytes): agrupa por instancia cada operación crypto (init → update* → doFinal) en un registro { id, class, hashHex, tid, algorithm, open, steps, input, output, key, recomputed } en vez de N gets; un byte[] sale como {len, sha256, head} (bytes:true añade el base64). Arma antes Mac.init/update/doFinal o MessageDigest.digest con depth 2. recomputed = match|mismatch|n/a: el PC recalcula el HMAC-<hash>/digest con la clave e input capturados (n/a si la operación está abierta/parcial, recortada o el algoritmo no es estándar). where.declares = nombre de método exacto (sin clase, p. ej. "mkSumStrings") en vez de returns: arma ese método en TODAS las clases de la app que lo declaran (hasta 64, firma exacta, mismo conjunto de predicado: armar uno reemplaza al otro); los nativos no se arman por breakpoint y se cuentan en nativeSkipped (usa native_hook). Si un set normal queda "no disponible" (clase equivocada: R8 repite nombres cortos), la respuesta trae candidates:[{class,sig}] y hint con la forma declares. list con method casa también el nombre de gancho de las filas (cap.Foo.m_ab12cd), un gancho de predicado (capp.…) o solo el método; sin coincidencia da 0 filas.',
      { pkg, action: z.enum(['set', 'list', 'get', 'ops', 'clear', 'diff']), session,
        method: z.string().min(1).max(200).optional().describe('set: Clase.método; list: filtra por Clase.método, solo el método (incluso de 1 carácter), o el nombre de gancho de una fila (cap.Foo.m_ab12cd / capp.…)'),
        sig: z.string().min(1).max(128).optional().describe('set: firma JNI para desambiguar sobrecargas (máx. 128 caracteres)'),
        depth: z.number().int().min(1).max(8).optional(), rate: z.number().int().min(1).max(1000).optional(),
        this: z.boolean().optional(), args: z.boolean().optional(), ret: z.boolean().optional(), off: z.boolean().optional(),
        stack: z.boolean().optional().describe('set: false = no graba la pila Java de los llamadores (por defecto true)'),
        limit: z.number().int().min(1).max(200).optional(), text: z.string().min(1).max(128).optional().describe('list: texto a buscar dentro de las capturas'),
        before: z.number().int().positive().max(MAXI).optional(), after: z.number().int().min(0).max(MAXI).optional(),
        id: z.number().int().positive().max(MAXI).optional(), bytes: z.boolean().optional().describe('ops: incluir bytes en base64'),
        ids: z.array(z.number().int().positive().max(MAXI)).min(2).max(32).optional().describe('diff: ids de capturas explícitos (máx. 32 filas) en vez de paginar'),
        where: z.object({ returns: z.string().max(200).optional().describe('descriptor JNI del retorno, p. ej. "[B"'), declares: z.string().max(128).optional().describe('nombre de método exacto, sin clase (p. ej. "mkSumStrings"): todas las clases de la app que lo declaran'), inApp: z.boolean().describe('debe ser true') }).optional().describe('set por predicado: uno solo de returns/declares (excluyente con method)'),
        arm: z.boolean().optional().describe('set por predicado: true arma los métodos (máx. 64); por defecto false = dry-run'),
        from: z.number().int().min(0).max(MAXI).optional().describe('set por predicado: desde la clase n'), max: z.number().int().min(1).max(500).optional().describe('set por predicado: máx. clases a examinar') }, ACT,
      (a, ctx) => {
        const need = (v, what) => { if (v === undefined) throw usage(`capture ${a.action} necesita ${what}`); return v; };
        if (a.action === 'set') {
          if (ctx.readOnly) throw usage('inspector_capture set no está disponible en modo solo lectura');
          if (a.where !== undefined) {
            if (a.method !== undefined) throw usage('capture set: method y where son excluyentes');
            if ((a.where.returns != null) === (a.where.declares != null)) throw usage('capture set: where lleva exactamente uno de returns o declares');
            if (a.where.inApp !== true) throw usage('capture set: where exige inApp:true');
            if (a.where.declares != null) {
              if (!/^[A-Za-z0-9_$]{1,128}$/.test(a.where.declares)) throw usage('capture set: where.declares es un nombre de método exacto (letras, dígitos, _ y $; sin ".", ";" ni <init>)');
              return send(ctx, ops.capturePredicate(a.pkg, { declares: a.where.declares, arm: a.arm, from: a.from, max: a.max }));
            }
            if (!/^\[*([BCDFIJSZ]|L[^;\s]+;)$/.test(a.where.returns)) throw usage('capture set: where.returns debe ser un descriptor JNI (p. ej. "[B", "Ljava/lang/String;")');
            return send(ctx, ops.capturePredicate(a.pkg, { returns: a.where.returns, arm: a.arm, from: a.from, max: a.max, stack: a.stack }));
          }
          if (!need(a.method, 'method').includes('.')) throw usage('capture set: method es Clase.método (con el punto)');
          return send(ctx, ops.captureSet(a.pkg, need(a.method, 'method'), { sig: a.sig, depth: a.depth, this: a.this, args: a.args, ret: a.ret, rate: a.rate, off: a.off, stack: a.stack }));
        }
        if (a.action === 'ops') {
          // se piden los bytes SIEMPRE: el PC recalcula el HMAC/digest (node:crypto) y marca recomputed; sin bytes:true se quitan antes de responder
          return opsFitted(ctx, a);
        }
        if (a.action === 'clear') {
          if (ctx.readOnly) throw usage('inspector_capture clear no está disponible en modo solo lectura');
          return send(ctx, ops.captureClear(a.pkg));
        }
        if (a.action === 'diff') {
          const n = a.limit ?? 8;
          if (n < 2 || n > 16) throw usage('capture diff: limit debe estar entre 2 y 16');
          const m = need(a.method, 'method');
          // `live` se resuelve UNA vez: si la app abre otra grabación a mitad, todo el diff sigue en la sesión de la primera respuesta
          let fixed = a.session === undefined || a.session === 'live' ? undefined : a.session;
          const pin = (r) => { fixed ??= r?.sessionId; return r; };
          return diffCaptures({ after: a.after ?? 0, limit: n, ids: a.ids, method: m,
            list: ({ after, limit }) => send(ctx, ops.captureList(a.pkg, { session: sess(fixed), method: m, limit: limit ?? 200, after })).then(pin),
            get: (id) => send(ctx, ops.captureGet(a.pkg, id, sess(fixed))).then(pin) });
        }
        if (a.action === 'get') return send(ctx, ops.captureGet(a.pkg, need(a.id, 'id'), sess(a.session))).then(annotateWithinBudget);
        return send(ctx, ops.captureList(a.pkg, { session: sess(a.session), method: a.method, limit: a.limit, text: a.text, before: a.before, after: a.after }));
      }),
    def('inspector_screen', 'Pantalla actual',
      'Devuelve la pantalla/actividad actual de la app, los spans recientes y los toques.', { pkg }, RO, (a, ctx) => send(ctx, ops.screen(a.pkg))),
    def('inspector_ui_tree', 'Árbol de vistas',
      `Devuelve el árbol de vistas accesible de la app (nodos con cls, viewId, text, bounds, clickable) y el tamaño de pantalla (screenW/screenH). Trae tantos nodos como quepan en la respuesta (~${LIMITS.maxResponseBytes / 1024} KB), en orden del árbol (los menos profundos primero); maxNodes baja el tope; truncated=true si se recortó. Los bounds y screenW/H sirven para inspector_tap.`,
      { pkg, maxNodes: z.number().int().min(1).max(5000).optional() }, RO, async (a, ctx) => {
        const r = await send(ctx, ops.ui(a.pkg));
        if (Array.isArray(r.nodes)) {
          if (a.maxNodes && r.nodes.length > a.maxNodes) { r.nodes = r.nodes.slice(0, a.maxNodes); r.truncated = true; }
          fitUiNodes(r); // deja el mayor prefijo que cabe: el compactador genérico partiría la lista por la mitad (pierde de más)
        }
        return r;
      }),
    def('inspector_screenshot', 'Captura de pantalla (PNG)',
      `Toma una captura PNG de la app en pantalla y la GUARDA en un archivo del PC (no manda los bytes por el chat salvo base64=true). Devuelve {path, bytes, screenW, screenH}. base64=true solo sirve si el PNG pesa ${CHUNK_CAP.base64} bytes o menos (la respuesta se recorta a 24 KB); si pesa más da error y el archivo queda guardado. Reutiliza la captura del panel (necesita una sesión grabando, como inspector_launch {trace:true}).`,
      { pkg, path: z.string().min(1).max(500).optional().describe('Ruta RELATIVA al directorio actual donde guardar el PNG (no pisa archivos existentes); por defecto un temporal'),
        base64: z.boolean().optional().describe('además, incluye el PNG en base64 en la respuesta (bytes por el chat)') },
      RO, (a, ctx) => screenshotTool(a, ctx)),
    def('inspector_network', 'Red',
      `Sin id ni action: lista las peticiones de red (id, método, URL, estado, ms, modified), filtrables por url. Con id: detalle con headers y cuerpos (este MCP corta cada cuerpo a ${LIMITS.maxBody / 1024} KB; el dispositivo ya los recorta igual, salvo las fijadas o que casan una regla, que salen sin ese recorte pero siguen cortadas a ${LIMITS.maxBody / 1024} KB aquí: la respuesta entera se recorta a ${LIMITS.maxResponseBytes / 1024} KB). action = retención: 'pin'/'unpin' (con id) evita que esa petición se evicte y el dispositivo la da sin su recorte (este MCP sigue cortando a ${LIMITS.maxBody / 1024} KB por cuerpo); 'rule-add'/'rule-clear' (con pattern) o 'rule-list' guardan en el dispositivo req+resp completos de las URLs que casen. Si hay decodificadores (--decoders o ~/.inspector/decoders.json) y uno casa la URL, el detalle añade decoded, decoder y, si un paso falla, error.`,
      { pkg, session, url: z.string().optional().describe('Patrón de URL'), id: z.number().int().positive().optional(),
        action: z.enum(['pin', 'unpin', 'rule-add', 'rule-clear', 'rule-list']).optional().describe('Retención de red (pin/regla)'),
        pattern: z.string().optional().describe('Patrón de URL para rule-add/rule-clear') }, RO,
      async (a, ctx) => {
        if (a.action) {
          if (ctx.readOnly && a.action !== 'rule-list') throw usage(`inspector_network ${a.action} no está disponible en modo solo lectura`);
          if (a.action === 'pin' || a.action === 'unpin') {
            if (a.id === undefined) throw usage(`inspector_network ${a.action} necesita id`);
            return send(ctx, ops.netPin(a.pkg, a.id, { session: sess(a.session), off: a.action === 'unpin' }));
          }
          if (a.action === 'rule-list') return send(ctx, ops.netCaptureRule(a.pkg, { action: 'list' }));
          if (a.action === 'rule-add' && a.pattern === undefined) throw usage('inspector_network rule-add necesita pattern');
          return send(ctx, ops.netCaptureRule(a.pkg, { action: a.action === 'rule-add' ? 'add' : 'clear', pattern: a.pattern }));
        }
        if (a.id === undefined) return send(ctx, ops.raw(a.pkg, 'net', sess(a.session), ...val('url', a.url)));
        const recipes = ctx.recipes; // con receta pedimos el cuerpo completo (64 KB) para no romper descompresión/descifrado
        const maxBody = recipes?.length ? 65536 : LIMITS.maxBody;
        const r = await send(ctx, ops.raw(a.pkg, 'net-get', sess(a.session), a.id, '--max-body', maxBody));
        return recipes?.length ? applyDecoder(r, recipes) : r;
      }),
    def('inspector_heap_find', 'Instancias en el heap',
      `Busca instancias vivas de una clase en el heap: devuelve handles y resumen, hasta max (por defecto ${LIMITS.heapObjects}, tope 1000).`,
      { pkg, class: z.string().min(1).describe('Nombre completo de la clase'), max: z.number().int().min(1).max(1000).optional() }, RO,
      (a, ctx) => send(ctx, ops.raw(a.pkg, 'heap', encClass(a.class), '--max', a.max ?? LIMITS.heapObjects))),
    def('inspector_object', 'Inspeccionar un objeto',
      'action fields (por defecto): muestra los campos de un objeto del heap por handle numérico o Clase@hash; field = índice de un campo. Un handle sin fijar puede dejar de existir tras un GC ("ya no existe (GC)"): fíjalo con inspector_pin. ' +
      'action read: lee el valor grande de un handle numérico (String, byte[], char[] o arreglo primitivo) por rangos, SIN recorte, devolviendo {total, offset, len, kind, encoding, chunk, more}: offset byte inicial (sigue con offset + len: en text, con len >= 4, un trozo no parte caracteres y len puede ser algo menor), len por defecto 4096 (máx. 10240 con hex, 15360 con base64, 4000 con text o sin enc, para que la respuesta quepa en 24 KB), enc text|hex|base64 (por defecto text para String/char[], hex para bytes/arreglos). Con out se vuelca TODO el valor a ese archivo del PC y se devuelve {path, total, sha256} sin los bytes (para payloads grandes: ciphertext/plaintext). Solo lectura.',
      { pkg, ref: z.string().min(1).describe('Handle (n o #n) o Clase@hash'), field: z.number().int().min(0).optional(),
        action: z.enum(['fields', 'read']).optional().describe('fields (campos, por defecto) o read (valor grande por rangos)'),
        offset: z.number().int().min(0).max(MAXI).optional().describe('read: byte inicial'),
        len: z.number().int().min(1).max(CHUNK_CAP.base64).optional().describe('read: bytes por trozo (por defecto 4096; máx. 10240 hex, 15360 base64, 4000 text)'),
        enc: z.enum(['text', 'hex', 'base64']).optional().describe('read: cómo rendir el trozo'),
        out: z.string().min(1).optional().describe('read: ruta de un archivo del PC donde volcar TODO el valor (no devuelve los bytes)') }, RO,
      (a, ctx) => {
        if (a.action !== 'read') return send(ctx, ops.raw(a.pkg, 'object', encRef(a.ref.replace(/^#/, '')), ...val('field', a.field)));
        const handle = a.ref.replace(/^#/, '');
        if (!/^\d+$/.test(handle)) throw usage('inspector_object read necesita un handle numérico (ref = número o #número)');
        if (a.out !== undefined) return readToFile((r) => send(ctx, r), a.pkg, handle, a.out, {});
        return send(ctx, ops.read(a.pkg, handle, { offset: a.offset, len: chunkLen('inspector_object read', a.enc, a.len), enc: a.enc }));
      }),
    def('inspector_get', 'Leer un valor',
      'Lee un valor (campo estático, handle…) y devuelve {type, value, handle}. Solo lectura: no ejecuta código de la app.',
      { pkg, target: z.string().min(1).describe('Objetivo, p. ej. Clase.campo') }, RO, (a, ctx) => send(ctx, ops.get(a.pkg, a.target))),
    def('inspector_methods', 'Métodos de una clase',
      'Lista los métodos de una clase ({name, sig, static, real}); inherited=true incluye los heredados.',
      { pkg, class: z.string().min(1), inherited: z.boolean().optional() }, RO, (a, ctx) => send(ctx, ops.methods(a.pkg, a.class, { inherited: a.inherited }))),
    def('inspector_methods_live', 'Métodos vistos en vivo',
      'Feed dedupeado de los métodos distintos que se han ejecutado en la sesión viva (nombres crudos del agente: en apps ofuscadas son los reales), sin nombrar clase ni argumentos: útil para descubrir el firmante ofuscado tocando algo en la app y viendo qué se dispara. Necesita la traza encendida (lanza con inspector_launch {trace:true}, o app-launch --late --trace en anti-tamper). Devuelve {sessionId, live, next, methods:[{class, name, sig}]}; pagina pasando next como after para ver solo lo nuevo. Si la sesión viva no tiene métodos aún, trae un hint.',
      { pkg, after: z.number().int().min(0).optional().describe('Cursor: el next de la llamada anterior; 0 o ausente = desde el principio'), limit: z.number().int().min(1).max(500).optional() }, RO,
      (a, ctx) => send(ctx, ops.methodsLive(a.pkg, { after: a.after, limit: a.limit }))),
    def('inspector_trace_set', 'Traza on/off + filtros en vivo',
      'Controla la traza de una sesión VIVA sin relanzar. on:true enciende METHOD_ENTRY (time-box: enciende, toca algo, apaga), on:false la apaga — clave en apps packeadas/anti-tamper, donde dejar la traza prendida deoptimiza ART y colapsa la app. include/exclude fijan filtros por prefijo de clase ("io.appmetrica.", "io.reactivex.") para cortar ruido y enfocar las clases propias. Al menos uno de on/include/exclude. Fire-and-forget: devuelve lo enviado ({pkg, on?, include, exclude, sent}), no confirma que el agente lo aplicó. Los métodos vistos se leen con inspector_methods_live.',
      { pkg, on: z.boolean().optional().describe('true enciende la traza, false la apaga; ausente no toca el on/off'), include: z.array(z.string()).max(32).optional().describe('prefijos de clase a INCLUIR (p. ej. com.miapp.)'), exclude: z.array(z.string()).max(32).optional().describe('prefijos de clase a EXCLUIR (p. ej. io.appmetrica.)') }, ACT,
      (a, ctx) => {
        if (ctx.readOnly && (a.on === true || a.include?.length || a.exclude?.length)) throw usage('inspector_trace_set: encender la traza o fijar filtros no está disponible en modo solo lectura (sí puedes apagarla con on:false)');
        return send(ctx, ops.traceSet(a.pkg, { on: a.on, include: a.include, exclude: a.exclude }));
      }),
    def('inspector_prefs', 'SharedPreferences de la app',
      'Solo lectura. Sin name lista los XML de shared_prefs/ de la app; con name devuelve {name, values:{clave: valor}} ya parseado (string, número, boolean, o arreglo para sets). Si el archivo no es XML (p. ej. un blob cifrado con nombre .xml, como EncryptedSharedPreferences), devuelve {name, kind:"binario", bytes, hexPreview} (primeros 64 B en hex); léelo entero con inspector_file. Lee el data dir con root (la app debe estar habilitada en el Inspector).',
      { pkg, name: z.string().regex(/^[A-Za-z0-9_.-]{1,200}$/).optional().describe('Archivo de shared_prefs, con o sin .xml') }, RO,
      (a, ctx) => send(ctx, ops.prefs(a.pkg, a.name))),
    def('inspector_file', 'Leer un archivo del data dir de la app',
      'Solo lectura. Lee bytes de un archivo DENTRO del data dir de la app (files/, databases/, shared_prefs/…; ruta relativa a él, sin ..). Por rango: offset (por defecto 0) y len (por defecto 4096; máx. 10240 con hex, 15360 con base64, 4000 con text, para que la respuesta quepa en 24 KB); la respuesta trae total (tamaño del archivo) y len para seguir leyendo desde offset + len (en text, con len >= 4, un trozo no parte caracteres UTF-8). enc: text (UTF-8), hex o base64. Pide solo el rango que necesitas: puede contener secretos.',
      { pkg, path: z.string().min(1).max(300).describe('Ruta relativa al data dir, p. ej. files/config.json'),
        offset: z.number().int().min(0).max(MAXI).optional(), len: z.number().int().min(1).max(CHUNK_CAP.base64).optional(),
        enc: z.enum(['text', 'hex', 'base64']).optional() }, RO,
      (a, ctx) => send(ctx, ops.readFile(a.pkg, a.path, { offset: a.offset, len: chunkLen('inspector_file', a.enc, a.len), enc: a.enc }))),
    def('inspector_sqlite', 'Consultar una BD SQLite de la app',
      'Solo lectura. Corre SQL sobre una BD SQLite del data dir de la app (databases/…) EN EL DISPOSITIVO, con el motor SQLite de Android (NO se baja al PC): el daemon copia la BD y su -wal a un temporal privado y consulta la copia, así la BD del app no se toca y se ven también las escrituras aún en el WAL; una escritura en query da error (query_only). Tope 256 MiB. db = ruta relativa al data dir (p. ej. databases/app.db). query = SQL (≤1000 car.): el schema con "SELECT name,sql FROM sqlite_master WHERE type=\'table\'", o filas con "SELECT * FROM T LIMIT 20". Devuelve {columns, rows (máx. maxRows), rowCount, truncated}; el texto largo se recorta y los BLOB salen como {blob:len, hex:primeros16B}. Lee el data dir con root (la app debe estar habilitada).',
      { pkg, db: z.string().min(1).max(300).describe('Ruta relativa al data dir, p. ej. databases/app.db'),
        query: z.string().min(1).max(1000).describe('SQL de solo lectura (corre read-only en el dispositivo; el archivo no cambia)'),
        maxRows: z.number().int().min(1).max(1000).optional().describe('máx. filas (por defecto 100)') }, RO,
      async (a, ctx) => {
        const r = await send(ctx, ops.sqlite(a.pkg, a.db, a.query, a.maxRows));
        const fits = () => Buffer.byteLength(JSON.stringify(r)) <= LIMITS.maxResponseBytes;
        if (Array.isArray(r?.rows) && !fits()) {
          // mayor prefijo de filas que cabe, por bisección (~10 serializaciones, no una por fila)
          const all = r.rows; let lo = 0, hi = all.length - 1;
          r.truncated = true;
          while (lo < hi) { const k = (lo + hi + 1) >> 1; r.rows = all.slice(0, k); if (fits()) lo = k; else hi = k - 1; }
          r.rows = all.slice(0, lo);
        }
        return r;
      }),
    def('inspector_modules', 'Módulos nativos cargados',
      'Lista los módulos nativos (.so) cargados en el proceso: {name, base, size, path}. Solo lectura. Sirve para resolver módulo+offset de inspector_native_read. Con pid lista los módulos de otro proceso de la app (p. ej. un fork hijo) vía root, sin agente ni sesión; procs:true lista los procesos de la app ({pid, ppid, name, main}) para obtener ese pid (excluyente con pid). Con pid + regions:true lista las regiones de memoria del proceso {address,size,perms,label} (incl. heap anónimo) para apuntar native_read/native_find con from/to; por defecto solo las escribibles, all:true incluye todas; si truncated, reanuda con from=nextFrom.',
      { pkg, pid: z.number().int().min(1).max(4194304).optional().describe('Pid de otro proceso de la app (p. ej. un fork hijo); léelo vía root sin agente ni sesión. Obtenlo con inspector_modules procs:true'), procs: z.boolean().optional().describe('Lista los procesos de la app en vez de módulos'),
        regions: z.boolean().optional().describe('Con pid: lista las regiones de memoria {address,size,perms,label} (incl. heap anónimo) para apuntar native_read/native_find con from/to. Por defecto solo las escribibles'),
        all: z.boolean().optional().describe('Con regions: incluye todas las regiones, no solo las escribibles'),
        from: z.string().regex(HEX_ADDR).optional().describe('Con regions: dirección inicial 0xADDR (reanuda con el nextFrom de la respuesta)'),
        to: z.string().regex(HEX_ADDR).optional().describe('Con regions: dirección final (exclusiva) 0xADDR') }, RO, (a, ctx) => {
        if (a.pid !== undefined && a.procs) throw usage('pid y procs son excluyentes');
        if (a.regions && a.procs) throw usage('regions y procs son excluyentes');
        if (a.regions && a.pid === undefined) throw usage('regions exige pid');
        if (!a.regions && (a.all || a.from !== undefined || a.to !== undefined)) throw usage('all/from/to solo valen con regions');
        return send(ctx, ops.modules(a.pkg, { pid: a.pid, procs: a.procs, regions: a.regions, all: a.all, from: a.from, to: a.to }));
      }),
    def('inspector_native_read', 'Leer memoria nativa',
      'Lee bytes crudos (solo lectura, 1..4096: hex y ascii deben caber en la respuesta de 24 KB) de la memoria nativa del proceso, por address (0xADDR) o por module + offset (hex, p. ej. "0x1a2c"). Devuelve {address, module, hex, ascii}. El agente solo lee si todo el rango está en una región mapeada legible; si no, error. Con pid lee otro proceso de la app (p. ej. un fork hijo) vía root sin necesitar agente ni sesión; inspector_modules procs:true lista los procesos para obtener el pid.',
      {
        pkg, address: z.string().regex(/^0x[0-9a-fA-F]{1,16}$/).optional().describe('Dirección absoluta, p. ej. 0x7f12345000'),
        module: z.string().regex(/^[A-Za-z0-9_.+/-]{1,128}$/).optional().describe('Nombre de archivo del módulo (libfoo.so) o una ruta parcial con "/" para desambiguar dos con el mismo nombre (conscrypt/lib64/libcrypto.so)'),
        offset: z.string().regex(/^0x[0-9a-fA-F]{1,16}$/).optional().describe('Offset hex dentro del módulo'),
        length: z.number().int().min(1).max(4096),
        pid: z.number().int().min(1).max(4194304).optional().describe('Pid de otro proceso de la app (p. ej. un fork hijo); léelo vía root sin agente ni sesión. Obtenlo con inspector_modules procs:true'),
      }, RO, (a, ctx) => {
        if (a.address ? (a.module || a.offset) : !(a.module && a.offset)) throw usage('indica address, o bien module y offset');
        return send(ctx, ops.nativeRead(a.pkg, a.address ?? `${a.module}+${a.offset}`, a.length, { pid: a.pid }));
      }),
    def('inspector_native_find', 'Buscar bytes/texto en memoria nativa',
      'Busca un patrón (hex, p. ej. "deadbeef", o texto con text=true) en las regiones legibles de la memoria nativa. Acota con module (nombre del .so; mucho más rápido). Devuelve {truncated, scannedBytes, scannedTo, hits:[{module, address, patternOffset, hex, ascii}]} con ~16 B de contexto. Solo lectura; límites: patrón 1..256 B, 512 MiB escaneados, 15 s, max hits 1..200 (truncated=true si se alcanza alguno). Para seguir tras un truncado (o llegar a memoria anónima alta) repite con after=scannedTo; from/to acotan a un rango 0xADDR (mira modules/maps). Con pid busca en otro proceso de la app (p. ej. un fork hijo) vía root sin necesitar agente ni sesión; inspector_modules procs:true lista los procesos para obtener el pid.',
      {
        pkg, pattern: z.string().min(1).max(600).describe('Hex (con o sin 0x) o, con text=true, texto'),
        text: z.boolean().optional().describe('el patrón es texto UTF-8 (máx. 128 caracteres)'),
        module: z.string().regex(/^[A-Za-z0-9_.+/-]{1,128}$/).optional().describe('Nombre de archivo del módulo (libfoo.so) o una ruta parcial con "/" para desambiguar dos con el mismo nombre (conscrypt/lib64/libcrypto.so)'),
        max: z.number().int().min(1).max(200).optional(),
        from: z.string().regex(HEX_ADDR).optional().describe('Dirección inicial 0xADDR: escanea solo [from,to)'),
        to: z.string().regex(HEX_ADDR).optional().describe('Dirección final (exclusiva) 0xADDR'),
        after: z.string().regex(HEX_ADDR).optional().describe('Reanuda: pasa el scannedTo de la respuesta anterior'),
        pid: z.number().int().min(1).max(4194304).optional().describe('Pid de otro proceso de la app (p. ej. un fork hijo); léelo vía root sin agente ni sesión. Obtenlo con inspector_modules procs:true'),
      }, RO, (a, ctx) => {
        if (a.text && encText(a.pattern).length > 300) throw usage('el texto es demasiado largo una vez codificado');
        return send(ctx, { ...ops.nativeFind(a.pkg, a.text ? encText(a.pattern) : a.pattern.replace(/\s+/g, ''), { text: a.text, module: a.module, max: a.max, from: a.from, to: a.to, after: a.after, pid: a.pid }), timeoutMs: 40_000 });
      }),
    def('inspector_native_crypto_scan', 'Localizar cripto por sus constantes',
      'Busca en la memoria nativa las CONSTANTES tell-tale de las primitivas cripto (tabla K y estado inicial de SHA-256/SHA-1/SHA-512, tabla T de MD5, S-box y Rcon de AES) para LOCALIZAR la cripto que no se ve por símbolos: software (sin sha256h/aese) y en .so stripped u ofuscado. Devuelve {found:[{algo, module, address, patternOffset}]}. Acota con module (mucho más rápido; sin él escanea toda la memoria, 512 MiB por patrón, puede truncar). Tope total ~45 s: si no alcanza, devuelve lo hallado + incomplete:[algos sin escanear]. Compone inspector_native_find; mismo acceso root (con pid lee otro proceso). Una vez localizada la tabla, la función que la usa está cerca: engánchala con inspector_native_hook o inspector_native_hwbp. Con watch:true además TAPEA en un paso: arma un watchpoint rw+follow sobre la 1ª tabla, que dispara en la LECTURA de la constante DENTRO de la función de compresión (el pc del sample = la función cripto; los registros = el contexto); necesita pid. Consulta con inspector_native_hwbp_poll {token} mientras EJERCITAS la app (la cripto debe ejecutarse en la ventana).',
      {
        pkg,
        module: z.string().regex(/^[A-Za-z0-9_.+/-]{1,128}$/).optional().describe('Nombre del .so para acotar (recomendado; mucho más rápido)'),
        pid: z.number().int().min(1).max(4194304).optional().describe('Pid de otro proceso de la app; léelo vía root. Obtenlo con inspector_modules procs:true. Obligatorio con watch'),
        max: z.number().int().min(1).max(50).optional().describe('Máx. hits por patrón (def. 4)'),
        watch: z.boolean().optional().describe('tras localizar, arma un watchpoint rw+follow sobre la 1ª tabla hallada (tap): sus hits salen con el pc DENTRO de la función cripto. Necesita pid; devuelve armed:{algo,address,token}'),
        count: z.number().int().min(1).max(64).optional().describe('con watch: accesos a juntar (def. 8)'),
        timeoutMs: z.number().int().min(1).max(600000).optional().describe('con watch: espera máxima en ms (def. 60000)'),
      }, RO, async (a, ctx) => {
        const found = [], incomplete = [];
        // presupuesto total < el corte ~60 s del cliente MCP: sin module son 13 escaneos de hasta 512 MiB; mejor parcial que perderlo todo
        const deadline = Date.now() + 45_000;
        for (const sig of CRYPTO_SIGS) {
          for (const hex of sig.hex) {
            const left = deadline - Date.now();
            if (left < 2_000) { incomplete.push(sig.algo); continue; }
            let r;
            try { r = await send(ctx, { ...ops.nativeFind(a.pkg, hex, { module: a.module, max: a.max ?? 4, pid: a.pid }), timeoutMs: Math.min(40_000, left) }); }
            catch (e) { if (Date.now() < deadline - 1_000) throw e; incomplete.push(sig.algo); continue; }  // solo se traga el corte por presupuesto
            for (const h of (r.hits || [])) found.push({ algo: sig.algo, module: h.module, address: h.address, patternOffset: h.patternOffset });
          }
        }
        const part = incomplete.length ? { incomplete: [...new Set(incomplete)], hint: 'se agotó el tiempo: acota con module (o pid) y repite' } : {};
        if (!found.length) return { found, ...part, note: 'sin constantes cripto conocidas (¿cripto por hardware, no estándar, o fuera del rango escaneado? prueba module/pid)' };
        if (!a.watch) return { found, ...part, note: 'cripto localizada; la función que usa la tabla está cerca — engánchala con inspector_native_hook/hwbp, o repite con watch:true (y pid) para taparla' };
        if (!a.pid) throw usage('watch:true necesita pid (el watchpoint es por proceso)');
        const t = found[0];
        const w = await send(ctx, { ...ops.nativeHwbpWatch(a.pkg, t.address, { pid: a.pid, type: 'rw', len: 8, count: a.count ?? 8, timeoutMs: a.timeoutMs ?? 60_000, follow: true }), timeoutMs: 20_000 });
        return { found, ...part, armed: { algo: t.algo, address: t.address, token: w.token },
          note: 'watch armado en la 1ª tabla; EJERCITA la app (login/sync/abrir detalle) y consulta con inspector_native_hwbp_poll {token}: el pc de cada sample = la función de compresión que lee la tabla (la cripto), los registros = el contexto. Luego engánchala con inspector_native_hook y reconstruye.' };
      }),
    def('inspector_native_hwbp', 'HW breakpoint en otro proceso (sin agente)',
      'Pone un HW breakpoint (ejecución x, o dato w/rw) en una dirección absoluta de otro proceso de la app vía root, SIN agente ni sesión: no dispara anti-tamper tipo ptrace (no toca TracerPid). Vuelca x0..x30/sp/pc de cada hit (hasta count, o hasta timeoutMs). Devuelve {pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31], ret?, deref?:[{at, hex}]}], hits, timedout, alive}; opened=0 = no se pudo poner (errno dice por qué). Para sacar claves: bp en la función KDF y lee los punteros de los argumentos (x0..x7) con inspector_native_read pid. Solo lee registros; no escribe. deref (reg:off:len,… p. ej. "x0:0:32,sp:0:16") lee len bytes en reg+off de cada hit (best-effort: perf no detiene el hilo); ret:true añade un sample al RETORNO de la función (x[] = regs de retorno, x0 = valor devuelto) cuyo deref usa los regs de la ENTRADA → vuelca el buffer de SALIDA ya relleno (p. ej. SSL_read/AES-decrypt: deref x1 = el claro al retornar). Bloquea hasta timeoutMs (máx. 30 s); para esperas largas usa inspector_native_hwbp_watch.',
      {
        pkg, pid: z.number().int().min(1).max(4194304).describe('Pid de otro proceso de la app (inspector_modules procs:true lo lista)'),
        address: z.string().regex(HEX_ADDR).describe('Dirección absoluta 0xADDR (módulo base + offset, de inspector_modules)'),
        type: z.enum(['x', 'w', 'rw']).optional().describe('x = ejecución (por defecto), w = escritura, rw = lectura/escritura'),
        count: z.number().int().min(1).max(64).optional().describe('Hits a juntar (por defecto 1)'),
        timeoutMs: z.number().int().min(1).max(30000).optional().describe('Espera máxima en ms (por defecto 5000)'),
        deref: DEREF.optional().describe('reg:off:len[,…] (reg x0..x30/sp/pc, off hex con signo, len 1..256): vuelca esa memoria en cada hit. Chase: reg:off:8@off2:len2 = en reg+off hay un PUNTERO; lee len2 bytes desde *ptr+off2 (p. ej. std::string larga en x0: "x0:0x10:8@0:64")'),
        ret: z.boolean().optional().describe('también un sample al retornar la función: x[] trae los registros de RETORNO (x0 = valor devuelto) pero el deref usa los registros de la ENTRADA guardados, así vuelca el buffer de SALIDA ya relleno (p. ej. SSL_read/decrypt: deref x1 = el claro al retornar, largo = x0). OJO: arma un bp HW por cada dirección de retorno distinta (call-site); una función con muchos call-sites llena el banco de breakpoints HW y faltan samples — la respuesta (o el poll del watch, al terminar) lo avisa con "retBankFull":true (reduce el alcance o engancha un punto con menos sitios)'),
        len: z.union([z.literal(1), z.literal(2), z.literal(4), z.literal(8)]).optional().describe('Largo vigilado en bytes (por defecto 4; usa 4 para x)'),
        stack: z.number().int().min(1).max(64).optional().describe('desenrolla la PILA NATIVA best-effort por frame-pointer (arm64) en cada hit: añade "stack":["0x..",…] con las direcciones de retorno (los llamadores). Resuélvelas a módulo+offset con inspector_modules. Mejor en un bp_x en la ENTRADA de una función; con código sin frame pointer puede quedar corta'),
      }, RO, (a, ctx) =>
        send(ctx, { ...ops.nativeHwbp(a.pkg, a.address, { pid: a.pid, type: a.type, count: a.count, timeoutMs: a.timeoutMs, len: a.len, deref: a.deref, ret: a.ret, stack: a.stack }), timeoutMs: (a.timeoutMs ?? 5000) + 5000 })),
    def('inspector_native_hwbp_watch', 'HW breakpoint persistente (watch)',
      'Como inspector_native_hwbp pero DESATENDIDO: lanza el breakpoint en segundo plano en el daemon (hasta count hits o timeoutMs, máx. 600000 = 10 min) y devuelve enseguida {token}. Consulta los hits con inspector_native_hwbp_poll {pkg, token} y detén/limpia con inspector_native_hwbp_stop. Mismos params deref/ret. followThreads:true re-arma el bp sobre threads que nazcan tras armar (perf es por-tid): imprescindible para crypto que corre en un thread creado al conectar (ECDH del handshake). stop:true CONGELA el proceso (SIGSTOP) en el primer hit contado, para inspeccionar heap/estado estable sin que siga corriendo; reanúdalo con inspector_native_hwbp_resume (SIGCONT). SIGSTOP != ptrace: no toca TracerPid (anti-tamper tipo ranger no lo ve). Best-effort: congela µs-ms tras el hit (perf no detiene el hilo en el instante), bueno para estado persistente, no para un buffer efímero de stack. filter filtra los hits por registro/deref (sirve para hookear funciones calientes y quedarte con el contexto buscado). chain arma un watchpoint en una dirección calculada al pegar el bp base, para hallar QUIÉN escribe un buffer cuya dirección solo se conoce en runtime. Limitación de chain: perf es asíncrono, el watchpoint se arma ms después del hit; no sirve si la escritura ocurre µs después del ancla (cripto inline).',
      {
        pkg, pid: z.number().int().min(1).max(4194304).describe('Pid de otro proceso de la app (inspector_modules procs:true lo lista)'),
        address: z.string().regex(HEX_ADDR).describe('Dirección absoluta 0xADDR (módulo base + offset, de inspector_modules)'),
        type: z.enum(['x', 'w', 'rw']).optional().describe('x = ejecución (por defecto), w = escritura, rw = lectura/escritura'),
        count: z.number().int().min(1).max(64).optional().describe('Hits a juntar (por defecto 1)'),
        timeoutMs: z.number().int().min(1).max(600000).optional().describe('Espera máxima en ms (por defecto 5000)'),
        deref: DEREF.optional().describe('reg:off:len[,…] (reg x0..x30/sp/pc, off hex con signo, len 1..256): vuelca esa memoria en cada hit. Chase: reg:off:8@off2:len2 = en reg+off hay un PUNTERO; lee len2 bytes desde *ptr+off2 (p. ej. std::string larga en x0: "x0:0x10:8@0:64" vuelca sus 64 bytes de datos en un tiro)'),
        ret: z.boolean().optional().describe('también un sample al retornar la función: x[] trae los registros de RETORNO (x0 = valor devuelto) pero el deref usa los registros de la ENTRADA guardados, así vuelca el buffer de SALIDA ya relleno (p. ej. SSL_read/decrypt: deref x1 = el claro al retornar, largo = x0). OJO: arma un bp HW por cada dirección de retorno distinta (call-site); una función con muchos call-sites llena el banco de breakpoints HW y faltan samples — la respuesta (o el poll del watch, al terminar) lo avisa con "retBankFull":true (reduce el alcance o engancha un punto con menos sitios)'),
        followThreads: z.boolean().optional().describe('re-arma el bp sobre tids nuevos cada ~40ms (caza threads que nacen tras armar, p. ej. el del ECDH al conectar)'),
        stop: z.boolean().optional().describe('congela el proceso (SIGSTOP) en el primer hit contado para inspección estable; reanuda con inspector_native_hwbp_resume (inspector_native_hwbp_stop también lo reanuda). No usa ptrace (no toca TracerPid)'),
        len: z.union([z.literal(1), z.literal(2), z.literal(4), z.literal(8)]).optional().describe('Largo vigilado en bytes (por defecto 4; usa 4 para x)'),
        filter: z.string().optional().describe('src:cmp:hexval[,src:cmp:hexval] (AND). src = x0..x30/sp/pc (registro) o dK (bytes del K-ésimo deref). cmp de registro: eq ne lt le gt ge mask; de deref: pre (prefijo) has (contiene). hexval en hex. Solo cuenta/emite el hit si TODAS pasan (p. ej. x2:eq:20 = len==32; d0:pre:<hex> = el deref0 empieza con esos bytes)'),
        chain: z.string().optional().describe('reg:off:chase:off2:wtype:wlen:oneshot. Al primer hit base que pasa el filtro calcula target = chase ? *(reg+off)+off2 : reg+off y arma ahí un watchpoint (wtype w|rw|x, wlen 1|2|4|8); sus hits (PC que escribe) salen con "chain":true,"watch":"0x..". oneshot=1 desarma los bp base'),
        stack: z.number().int().min(1).max(64).optional().describe('desenrolla la PILA NATIVA best-effort por frame-pointer (arm64) en cada hit: añade "stack":["0x..",…] con las direcciones de retorno (los llamadores). Resuélvelas a módulo+offset con inspector_modules. Mejor en un bp_x en la ENTRADA de una función; con código sin frame pointer puede quedar corta'),
      }, RO, (a, ctx) =>
        send(ctx, { ...ops.nativeHwbpWatch(a.pkg, a.address, { pid: a.pid, type: a.type, count: a.count, timeoutMs: a.timeoutMs, len: a.len, deref: a.deref, ret: a.ret, follow: a.followThreads, stop: a.stop, filter: a.filter, chain: a.chain, stack: a.stack }), timeoutMs: 20_000 })),
    def('inspector_native_hwbp_resume', 'Reanudar un proceso congelado (freeze-on-hit)',
      'Reanuda (SIGCONT) el proceso que inspector_native_hwbp_watch congeló con stop:true. Devuelve {resumed:true}. Úsalo tras leer el heap/estado estable mientras estaba parado.',
      { pkg, pid: z.number().int().min(1).max(4194304).describe('Pid del proceso congelado') }, RO,
      (a, ctx) => send(ctx, { ...ops.nativeHwbpResume(a.pkg, { pid: a.pid }), timeoutMs: 20_000 })),
    def('inspector_native_trace_value', 'Rastrear quién lee/escribe un valor en memoria',
      'Dataflow: localiza un valor en la memoria nativa de otro proceso (value = bytes hex, o address directa) y arma un watchpoint rw con followThreads encima para capturar QUIÉN lo lee/escribe (el pc de cada sample = el sitio que lo toca). Compone inspector_native_find + inspector_native_hwbp_watch(type:rw) en un tiro; devuelve {address, token, matches}. Luego consulta con inspector_native_hwbp_poll {token} los samples (su pc apunta al consumidor, p. ej. el KDF inline que lee un shared). stop:true congela el proceso en el primer acceso para inspeccionarlo estable (reanuda con inspector_native_hwbp_resume). Con value toma el PRIMER match (matches dice cuántos hubo; acota con module si es ambiguo). Solo lectura. OJO: el watchpoint hay que armarlo ANTES de que el valor se lea; para datos que nacen y se consumen en µs (p. ej. salida de X25519 consumida al instante) puede llegar tarde.',
      {
        pkg, pid: z.number().int().min(1).max(4194304).describe('Pid del proceso (inspector_modules procs:true lo lista)'),
        value: z.string().regex(/^(?:[0-9a-fA-F]{2})+$/).max(256).optional().describe('Bytes a localizar, hex (p. ej. "a869c8b4…"); se busca con native-find'),
        address: z.string().regex(HEX_ADDR).optional().describe('Dirección absoluta 0xADDR del valor (en vez de buscarlo)'),
        module: z.string().regex(/^[A-Za-z0-9_.+/-]{1,128}$/).optional().describe('Acota la búsqueda de value a este módulo (basename o ruta parcial)'),
        len: z.union([z.literal(1), z.literal(2), z.literal(4), z.literal(8)]).optional().describe('Ancho vigilado en bytes (por defecto 8)'),
        count: z.number().int().min(1).max(64).optional().describe('Accesos a juntar (por defecto 4)'),
        timeoutMs: z.number().int().min(1).max(600000).optional().describe('Espera máxima en ms (por defecto 60000)'),
        stop: z.boolean().optional().describe('congela el proceso (SIGSTOP) en el primer acceso; reanuda con inspector_native_hwbp_resume'),
        stack: z.number().int().min(1).max(64).optional().describe('añade la PILA NATIVA (frame-pointer, best-effort) de cada acceso: "stack":["0x..",…] con los llamadores del sitio que lee/escribe el valor; resuélvelos con inspector_modules'),
      }, RO, async (a, ctx) => {
        let address = a.address, matches = null;
        if (!address) {
          if (!a.value) throw usage('inspector_native_trace_value necesita value o address');
          const found = await send(ctx, { ...ops.nativeFind(a.pkg, a.value, { pid: a.pid, module: a.module, max: 8 }), timeoutMs: 30_000 });
          matches = found.hits?.length ?? 0;
          if (!matches) return { address: null, token: null, matches: 0, note: 'value no encontrado: amplía el rango o revisa que el proceso lo tenga en memoria ahora' };
          address = found.hits[0].address;
        }
        const r = await send(ctx, { ...ops.nativeHwbpWatch(a.pkg, address, { pid: a.pid, type: 'rw', count: a.count ?? 4, timeoutMs: a.timeoutMs ?? 60_000, len: a.len ?? 8, follow: true, stop: a.stop, stack: a.stack }), timeoutMs: 20_000 });
        return { address, token: r.token, matches, note: 'consulta los samples con inspector_native_hwbp_poll; el pc de cada uno es quien tocó el valor' };
      }),
    def('inspector_native_hwbp_poll', 'Consultar un hwbp persistente',
      'Lee lo capturado hasta ahora por un inspector_native_hwbp_watch. Devuelve {done, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], retBankFull?}; done=true cuando terminó (count hits o timeout); retBankFull:true = con ret faltaron samples porque el banco de breakpoints HW se llenó. Puede repetirse; samples es acumulado.',
      { pkg, token: TOKEN }, RO, (a, ctx) => send(ctx, { ...ops.nativeHwbpPoll(a.pkg, a.token), timeoutMs: 20_000 })),
    def('inspector_native_hwbp_stop', 'Detener un hwbp persistente',
      'Detiene el breakpoint persistente y borra su archivo en el device. Devuelve {stopped:true}. OJO: si el watch congeló el proceso (stop:true), detenerlo también lo REANUDA (SIGCONT, para no dejar la app colgada hasta un ANR): lee el heap/estado ANTES de llamar a stop; para dejarlo congelado no llames a stop, usa inspector_native_hwbp_resume cuando termines.',
      { pkg, token: TOKEN }, RO, (a, ctx) => send(ctx, { ...ops.nativeHwbpStop(a.pkg, a.token), timeoutMs: 20_000 })),
    def('inspector_pcap', 'Captura de red a .pcap',
      'Captura tráfico de red del dispositivo (root) filtrado por puerto (y host IPv4 opcional) durante seconds (1..120, por defecto 20) o hasta maxPkts (1..4000, por defecto 2000) y baja el .pcap al PC (como inspector_screenshot con el PNG). No filtra por pid: filtra con port/host. out = ruta relativa del PC (no se pisa). Devuelve {pcFile, packets}. Bloquea hasta seconds.',
      { pkg, port: z.number().int().min(1).max(65535), host: z.string().regex(/^(\d{1,3}\.){3}\d{1,3}$/).optional().describe('IPv4 a.b.c.d'),
        iface: z.string().regex(/^[A-Za-z0-9_.-]{1,16}$/).optional().describe('interfaz (por defecto any)'),
        seconds: z.number().int().min(1).max(120).optional(), maxPkts: z.number().int().min(1).max(4000).optional(),
        out: z.string().min(1).describe('archivo .pcap del PC (relativo al directorio actual)') }, RO,
      async (a, ctx) => {
        const file = safeOutPath(a.out, 'inspector_pcap out');
        const serial = await ctx.getSerial();
        const r = await send(ctx, { ...ops.pcap(a.pkg, { port: a.port, host: a.host, iface: a.iface, seconds: a.seconds ?? 20, maxPkts: a.maxPkts }), serial, timeoutMs: ((a.seconds ?? 20) + 15) * 1000 });
        await pullDeviceFile(serial, r.devicePath, file);
        return { pcFile: file, packets: r.packets };
      }),
    def('inspector_native_dump', 'Volcar una región de memoria nativa al PC',
      'Vuelca length bytes crudos desde address de otro proceso de la app (vía root, sin agente ni sesión) a un archivo del PC y lo baja (como inspector_pcap con el .pcap). Para alimentar emulación/análisis offline de una región grande (un módulo .so mapeado, el stack de un hilo, un heap anónimo) de una sola vez, en vez de muchos inspector_native_read de 64 KiB. Volcado best-effort: si el rango cruza una zona no mapeada, corta ahí (bytes < length). Tope 512 MiB. out = ruta relativa del PC (no se pisa). Devuelve {pcFile, bytes}. Solo lectura; puede tardar en regiones grandes. Apunta la región con inspector_modules (base/size) o regions:true (address/size).',
      { pkg, pid: z.number().int().min(1).max(4194304).describe('Pid del proceso (inspector_modules procs:true lo lista)'),
        address: z.string().regex(HEX_ADDR).describe('Dirección absoluta 0xADDR (base del módulo + offset, de inspector_modules)'),
        length: z.number().int().min(1).max(512 * 1024 * 1024).describe('Bytes a volcar (1..536870912)'),
        out: z.string().min(1).describe('archivo .bin del PC (relativo al directorio actual)') }, RO,
      async (a, ctx) => {
        const file = safeOutPath(a.out, 'inspector_native_dump out');
        const serial = await ctx.getSerial();
        const r = await send(ctx, { ...ops.pdump(a.pkg, a.address, a.length, { pid: a.pid }), serial, timeoutMs: 180_000 });
        await pullDeviceFile(serial, r.devicePath, file);
        return { pcFile: file, bytes: r.bytes };
      }),
    def('inspector_dex_dump', 'Volcar dex en memoria al PC',
      'Busca en la memoria de la app archivos dex descifrados por un packer (magic dex + cabecera válida; también anónimos/InMemoryDexClassLoader) y baja cada uno a outDir/dex-<dirección>.dex en el PC para abrirlo con jadx. Devuelve {files:[{path, address, size, version, checksumOk, sha256, region}], skipped, truncated} SIN los bytes. No pisa archivos (los existentes van a skipped); si la memoria cambió entre el escaneo y la lectura el archivo se borra (skipped con changed:true); los cdex se informan sin bajarse. Topes por llamada: 64 dex y 256 MiB (truncated:true). list=true solo lista (sin outDir). all=true incluye lo respaldado por archivos del sistema/APK (duplicados del disco, por defecto no). from/to acotan el rango 0xADDR. outDir es relativo al directorio actual. AVISO: un dex puede contener secretos (claves, URLs, tokens). Solo lectura; lento en procesos grandes (corta a 512 MiB / 15 s por página).',
      { pkg, outDir: z.string().min(1).optional().describe('Directorio del PC (relativo, sin ..) donde guardar los dex; obligatorio salvo list'),
        list: z.boolean().optional().describe('solo listar los dex hallados, sin descargarlos'),
        all: z.boolean().optional().describe('incluir regiones file-backed de /system, /apex, *.apk, *.oat…'),
        from: z.string().regex(HEX_ADDR).optional().describe('Dirección inicial 0xADDR'),
        to: z.string().regex(HEX_ADDR).optional().describe('Dirección final (exclusiva) 0xADDR') }, RO,
      async (a, ctx) => {
        if (!a.list && !a.outDir) throw usage('inspector_dex_dump necesita outDir (o list:true)');
        const serial = await ctx.getSerial(); // una vez: si otra petición cambia de dispositivo, el dump sigue en este
        return dexDump((r) => send(ctx, { ...r, serial, timeoutMs: 120_000 }), a.pkg, a.outDir, { all: a.all, from: a.from, to: a.to, list: a.list });
      }),
    def('inspector_class_dump', 'Volcar UNA clase viva al PC',
      'Baja al PC los bytes de UNA clase Java cargada, por nombre, aunque esté ofuscada o venga de un dex descifrado en memoria (complementa inspector_dex_dump, que baja dex enteros: esto da una sola clase al instante). Usa JVMTI (RetransformClasses + ClassFileLoadHook) sin modificar la clase. IMPORTANTE: la salida es la REPRESENTACIÓN DEX de la clase (abrible con jadx/baksmali), NO un .class de JVM. Requiere la clase YA cargada en la app (si no, error), un dispositivo con root y un agente que conceda can_retransform_classes (si el JVMTI del attach no la concede, responde error de capacidad); las clases no modificables fallan cerrado. Guarda outDir/<Clase>.dex (no pisa archivos existentes). Devuelve {path, total, sha256} SIN los bytes. AVISO: puede contener secretos (claves, URLs). format:"listing" = volcado de texto legible (estructura: super/interfaces/campos/métodos+firmas + bytecode dalvik desensamblado por método) usando GetBytecodes; funciona en teléfono físico de producción (a diferencia de format:dex, que exige runtime debuggable); sin constant pool los const-string salen como índice; guarda outDir/<Clase>.txt. Solo lectura (no exige permiso).',
      { pkg,
        class: z.string().regex(/^[A-Za-z0-9_$.\-]{1,300}$/).describe('Nombre de la clase con puntos, p. ej. com.foo.Bar (o a.b.c para ofuscadas; los internos con $)'),
        format: z.enum(['dex', 'listing']).optional().describe('dex (por defecto): representación dex vía RetransformClasses; listing: texto legible vía GetBytecodes (funciona en físico de producción)'),
        outDir: z.string().min(1).describe('Directorio del PC (relativo, sin ..) donde guardar <Clase>.dex') }, RO,
      async (a, ctx) => {
        const serial = await ctx.getSerial();
        const ask = (r) => send(ctx, { ...r, serial, timeoutMs: 60_000 });
        const file = path.join(a.outDir, `${a.class.split('.').pop().replace(/[^A-Za-z0-9_$-]/g, '_') || 'class'}.${a.format === 'listing' ? 'txt' : 'dex'}`);
        safeOutPath(file, 'inspector_class_dump outDir');
        await mkdir(path.dirname(file), { recursive: true });
        const { handle } = await ask(ops.classDump(a.pkg, a.class, a.format));
        try {
          const r = await readToFile(ask, a.pkg, handle, file);
          return { path: r.path, total: r.total, sha256: r.sha256 };
        } finally {
          await ask(ops.pin(a.pkg, handle, false)).catch(() => {}); // suelta el byte[] fijado
        }
      }),
    def('inspector_decompile', 'Decompilar un .dex ya bajado (baksmali/jadx)',
      'Corre un decompilador externo sobre un .dex YA bajado al PC (el de inspector_dex_dump o inspector_class_dump format:dex) y escribe la salida en outDir. baksmali (por defecto) da smali con nombres resueltos y no crashea; jadx da Java best-effort. Busca la herramienta en INSPECTOR_BAKSMALI / INSPECTOR_JADX (un .jar se ejecuta con java -jar) o en PATH; si no está, error claro. Devuelve {outDir, tool, ok, files}. dex y outDir son rutas relativas al directorio actual (sin ..). Si baksmali no está en env/PATH/caché, se auto-extrae el fat-jar bundleado del APK del inspector instalado (vía adb) la primera vez. Timeout 120 s. No modifica el dispositivo.',
      { dex: z.string().min(1).describe('Ruta relativa (sin ..) del .dex en el PC, p. ej. dumps/dex-0x7f000000.dex'),
        outDir: z.string().min(1).describe('Directorio relativo del PC donde escribir la salida, p. ej. dumps/smali'),
        tool: z.enum(['baksmali', 'jadx']).optional().describe('baksmali (por defecto) o jadx') }, RO,
      (a, ctx) => decompile({ dex: a.dex, outDir: a.outDir, tool: a.tool }, process.env, undefined, undefined, () => ctx.getSerial().catch(() => null))),
    def('inspector_classes', 'Listar clases por interfaz o forma',
      'Enumera clases CARGADAS (incl. ofuscadas) que implementan una interfaz (implements, p. ej. "okhttp3.Interceptor") o que declaran un método armable con un retorno JNI dado (returns, p. ej. "[B" = byte[], "Ljava/lang/String;"). Da EXACTAMENTE uno de implements/returns/assignableTo/declares/annotated/all (all: vuelca TODAS las clases del classloader de la app con sus métodos, sin filtro, forzando inApp; para apps packeadas donde las clases reales solo existen tras descifrar) (assignableTo: subclases de una clase o interfaz, p. ej. "android.app.Activity"; declares: nombre de método exacto, sin clase, p. ej. "mkSumStrings": qué clases de la app lo declaran, útil porque R8 repite nombres cortos entre paquetes; incluye métodos sin argumentos, excluye <init> y nativos y, si hay nativos con ese nombre, la respuesta trae nativeSkipped: no se arman por breakpoint, usa native_hook; annotated: filtro por subcadena del tipo de anotación, p. ej. "retrofit2.http." o "SerializedName", o "*"; exige inApp; mira clase, método, campo y parámetro por reflexión (solo anotaciones de retención RUNTIME; OJO, no es lectura pura: ART resuelve los valores de las anotaciones de TODAS las clases de la app al leerlas, así que un valor enum o Class inicializa ese tipo y corre su <clinit>, código de la app; la respuesta lo avisa en note) y devuelve por clase annotations:[{member, kind (class|method|field|parameter), text}] y en methods los métodos anotados, que se pueden pasar a capture; las entradas kind omitted/incomplete/error NO son coincidencias sino avisos: omitted = se recortó por tamaño, incomplete = el escaneo de esa clase no terminó por plazo, error = la reflexión falló en esa clase (p. ej. dependencia ausente) y no se pudo inspeccionar; no cuentan en total). inApp limita al classloader de la app (excluye el framework, incluye código reubicado por shading). Devuelve {total, truncated, scannedTo, classes:[{class, super, interfaces, methods:[{name, sig}]}]} con la firma JNI real y el descriptor completo de cada método (para fijar sobrecargas al capturar). Solo lectura; pagina con from (máx. 500 por página). Sirve para NOMBRAR al firmador ofuscado y luego capturarlo.',
      {
        pkg,
        implements: z.string().min(1).max(200).optional().describe('Nombre de interfaz con puntos (okhttp3.Interceptor); resuelve también por sufijo si el shading la reubicó'),
        returns: z.string().min(1).max(64).optional().describe('Retorno JNI del método: "[B" (byte[]), "Ljava/lang/String;", etc.'),
        annotated: z.string().min(1).max(200).optional().describe('Subcadena del nombre del TIPO de anotación (retrofit2.http., SerializedName) o * para cualquiera; requiere inApp'),
        assignableTo: z.string().min(1).max(200).optional().describe('Clase O interfaz con puntos (android.app.Activity): lista las cargadas asignables a ella (subclases transitivas), sin la propia; resuelve por sufijo si el shading la reubicó'),
        declares: z.string().min(1).max(128).optional().describe('Nombre de método exacto (sin clase ni "."): clases de la app que lo declaran'),
        nameContains: z.string().min(1).max(200).optional().describe('Subcadena del nombre de clase con puntos (p. ej. "Result", "com.module.net"): lista las clases cargadas cuyo nombre la contiene. VM-wide, NO exige inApp: así ve las clases de classloaders hijos (dex descifrados en memoria) que inApp descartaría. Sirve para hallar la superficie de endpoints/modelos (*Result, *Req) en apps packeadas sin navegar. Auto-recorta el ruido excluyendo prefijos de framework y librerías grandes (java., android., androidx., com.google., kotlin., anet., com.alibaba., miui., org.…). En apps con anti-tamper de arranque (p. ej. ranger), córrelo con la app ya ASENTADA (abierta un rato), no recién lanzada: durante el arranque el anti-tamper puede cortar la conexión del agente'),
        all: z.boolean().optional().describe('vuelca TODAS las clases del classloader de la app con sus métodos, sin filtro (fuerza inApp): útil en apps packeadas donde las clases reales solo existen tras descifrar. Pagina con from = scannedTo hasta truncated:false (en este modo total solo cuenta hasta el corte de la página). Las páginas NO son una instantánea: justo tras arrancar puede salir vacío; mientras la app aún carga clases, deduplica por clase y repite la pasada completa hasta que no aparezcan clases nuevas'),
        inApp: z.boolean().optional().describe('limitar al classloader de la app (recomendado en apps ofuscadas)'),
        from: z.number().int().min(0).max(1_000_000).optional().describe('índice de clase desde donde paginar (usa el scannedTo de la respuesta anterior)'),
        max: z.number().int().min(1).max(500).optional(),
      }, RO, (a, ctx) => {
        if ([a.implements, a.returns, a.assignableTo, a.declares, a.annotated, a.nameContains].filter((x) => x != null).length + (a.all ? 1 : 0) !== 1) throw usage('da exactamente uno: implements (interfaz), returns (retorno JNI, p. ej. [B), assignableTo (clase o interfaz), declares (nombre de método), annotated (tipo de anotación), nameContains (subcadena del nombre) o all (todas las clases de la app)');
        if (a.declares != null && !/^[A-Za-z0-9_$]{1,128}$/.test(a.declares)) throw usage('declares es un nombre de método exacto (letras, dígitos, _ y $; sin ".", ";" ni <init>)');
        if (a.annotated != null && !a.inApp) throw usage('annotated exige inApp: true');
        return send(ctx, { ...ops.classes(a.pkg, { implements: a.implements, returns: a.returns, assignableTo: a.assignableTo, declares: a.declares, annotated: a.annotated, nameContains: a.nameContains, all: a.all, inApp: a.inApp || a.all, from: a.from, max: a.max ?? 100 }), timeoutMs: 40_000 });
      }),
    def('inspector_summary', 'Resumen de la sesión',
      'Devuelve el resumen de una sesión: qué pasó, hilos, red y excepciones.',
      { pkg, session }, RO, (a, ctx) => send(ctx, ops.raw(a.pkg, 'summary', sess(a.session)))),
    def('inspector_launch', 'Relanzar la app',
      'RELANZA la app (la cierra y la abre de nuevo); con trace=true arranca con la traza activada. Devuelve {pkg, trace, started, state}. El launch es ASÍNCRONO (responde state "starting" y la app tarda ~10 s en quedar grabando): usa wait=true para que la llamada espere a una sesión viva nueva y devuelva además {ready:true, sessionId, pid}; si no queda grabando en waitSeconds, da error.',
      { pkg, trace: z.boolean().optional(),
        wait: z.boolean().optional().describe('esperar a que la app quede grabando (sesión viva nueva) antes de responder; por defecto false'),
        waitSeconds: z.number().int().min(1).max(120).optional().describe('plazo de wait en segundos (por defecto 30, máx. 120)'), main: z.boolean().optional().describe('incluir el hilo principal (UI) en la traza; por defecto no, para no saturar la app'), nativeTls: z.boolean().optional().describe('captura TLS nativo/BoringSSL de la app; por defecto no, usa inline-hook'),
        webviewDbg: z.boolean().optional().describe('activa la depuración del WebView (setWebContentsDebuggingEnabled) DESDE EL ARRANQUE, sin "Permitir llamar"; luego inspector_webview targets/eval/network'),
        memcap: z.string().regex(/^[A-Za-z0-9_.+-]{1,128}$/).optional().describe('captura el claro HTTP de un cliente nativo que cifra en SU propia lib (BoringSSL estático sin símbolos, donde nativeTls no llega): engancha memcpy/memmove por GOT de ESE módulo (p. ej. "libranger-jni.so") y emite eventos de categoría memcap (inspector_events category:"memcap", inspector_find_value, inspector_export_postman). Ver inspector_help memcap'),
        late: z.boolean().optional().describe('adjunta a la app YA abierta y asentada SIN relanzarla (evita el crash del splash en apps anti-tamper, packer tipo SecNeo/DexHelper); automático si se detecta un packer. Abre la app y déjala quieta (p. ej. en el login) ANTES de llamar; con captures no graba el arranque'),
        procs: z.string().regex(/^[A-Za-z0-9_.:]+(,[A-Za-z0-9_.:]+){0,7}$/, 'procs: nombres completos separados por coma, hasta 8').optional().describe('además del principal, adjunta la traza a estos procesos hijo de la app (nombre COMPLETO, p. ej. "com.fylmotv2:catalog"), separados por coma, hasta 8. El daemon les inyecta el agente cuando spawnean (incluso al dar Play, hasta 180 s) y cada hijo se graba como OTRA sesión de la app, con el proceso en su nombre ("Sesión … · pid N · com.x:catalog"): búscala con inspector_sessions y pasa su id como session a inspector_trace/events/network. live sigue siendo el principal. Si el hijo no aparece, queda un aviso en la sesión principal. No lo atiende late=true ni una app con packer autodetectado (p. ej. libranger/libdexhelper): entonces solo se graba el principal y la sesión lo avisa'),
        captures: z.array(z.object({ method: z.string().min(3).max(200), sig: z.string().min(1).max(128).optional(), depth: z.number().int().min(1).max(8).optional(),
          this: z.boolean().optional(), args: z.boolean().optional(), ret: z.boolean().optional(), rate: z.number().int().min(1).max(1000).optional() })).min(1).max(16).optional()
          .describe('arma estas capturas (como inspector_capture set) ANTES de relanzar, para capturar el arranque; wait pasa a true por defecto; se para al primer error sin relanzar; no en --read-only. Devuelve {steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}'),
        preset: z.enum(['crypto']).optional().describe('arma de un tiro toda la cripto Java (Cipher/Mac/MessageDigest/Signature: init+update+doFinal/digest/sign/verify, depth 2) para no adivinar qué clase hookear; captura clave/iv/entrada/salida + stack del llamador. Léelas con inspector_capture action:"ops" (agrupa y recalcula HMAC/digest; GCM/asimétrico salen con la clave+claro pero recomputed:n/a). Se combina con captures; relanza (wait por defecto); no en --read-only'),
        resetCaptures: z.boolean().optional().describe('con captures: vacía ANTES todas las capturas guardadas (también las de predicado). Solo capturas armadas: nunca borra datos de la app') }, ACT,
      (a, ctx) => {
        const caps = [...(a.preset ? CAPTURE_PRESETS[a.preset] : []), ...(a.captures ?? [])];
        return caps.length ? armTool({ ...a, captures: caps }, ctx)
          : launchAndWait((r) => send(ctx, r), a.pkg, { trace: a.trace, main: a.main, nativeTls: a.nativeTls, webviewDbg: a.webviewDbg, memcap: a.memcap, late: a.late, procs: a.procs }, a.wait ? (a.waitSeconds ?? 30) : undefined);
      }),
    def('inspector_analyze', 'Analizar la app (instalar + habilitar + lanzar + experto)',
      'Empieza a analizar una app: la relanza con traza (como inspector_launch) y PROVISIONA el subagente `inspector-experto` (lo copia a .claude/agents/ si falta) para que guíe qué herramientas del inspector usar. Con apkPath, ANTES de lanzar lee el paquete del APK (aapt2), lo instala si falta (adb install -r) y lo habilita en el Inspector (requiere root; reintenta el launch si la allowlist se pisa). Da apkPath o pkg. Devuelve {pkg, justInstalled (true solo si se instaló en esta llamada), enabled, started, ready, sessionId, pid, helper, directive}. No corre una batería (aún).',
      { pkg: pkg.optional(), apkPath: z.string().min(1).optional().describe('ruta local al APK; si se pasa, instala si falta y habilita antes de lanzar'),
        reinstall: z.boolean().default(false).describe('con apkPath: reinstala (install -r) aunque ya esté instalado; por defecto usa el que está'),
        main: z.boolean().optional().describe('trazar también el hilo principal (UI); por defecto no, para no saturar'),
        nativeTls: z.boolean().optional().describe('capturar TLS nativo/BoringSSL (Cronet) desde el arranque'),
        trace: z.boolean().default(true).describe('arrancar con la traza activada; por defecto true'),
        wait: z.boolean().default(true).describe('esperar a que la app quede grabando; por defecto true'),
        waitSeconds: z.number().int().min(1).max(120).optional().describe('plazo de wait en segundos (por defecto 30, máx. 120)') }, ACT,
      async (a, ctx) => {
        if (ctx.readOnly && a.apkPath) throw usage('apkPath no está disponible en --read-only');
        if (!a.pkg && !a.apkPath) throw usage('da apkPath o pkg');
        const go = (p) => launchAndWait((req) => send(ctx, req), p, { trace: a.trace !== false, main: a.main, nativeTls: a.nativeTls }, a.wait === false ? undefined : (a.waitSeconds ?? 30));
        const directive = 'Delega en el subagente inspector-experto (SendMessage) para decidir qué herramienta del inspector usar; no tiene contexto del app, solo del inspector.';
        if (!a.apkPath) return { ...await go(a.pkg), helper: provisionHelperAgent(), directive };
        const serial = await ctx.getSerial();
        const apkPkg = await pkgOfApk(a.apkPath);
        if (a.pkg && a.pkg !== apkPkg) throw usage(`pkg ${a.pkg} no coincide con el del APK (${apkPkg})`);
        const installed = await ensureInstalled(serial, apkPkg, a.apkPath, a.reinstall);
        await ensureEnabled(serial, apkPkg);
        const { r, enabled } = await launchRetrying(serial, apkPkg, () => go(apkPkg));
        return { pkg: apkPkg, justInstalled: installed, enabled, ...r, helper: provisionHelperAgent(), directive };
      }),
    def('inspector_reconnect', 'Reconectar a la app',
      'RECONECTA a un agente ya inyectado en <pid> SIN relanzar la app: recupera una sesión que se cayó (la app sigue viva). Devuelve {pkg, pid, started}.',
      { pkg, pid: z.number().int().positive().describe('pid de la app ya inyectada (de inspector_sessions/inspector_apps)') }, ACT,
      (a, ctx) => send(ctx, ops.reconnect(a.pkg, a.pid))),
    def('inspector_analysis', 'Análisis de una sesión grabada',
      'Analiza una sesión grabada (o la viva). action: profile (dónde gasta tiempo la app: tid = un hilo, top 1-200 por defecto 20, appOnly = solo código de la app); jank (árbol de llamadas, tiempos y tirones del hilo principal); taps (toques y cambios de pantalla); tap (n = qué corrió tras el toque n, empezando en 0); follow (sigue un objeto por la sesión: hash decimal, o method + ret:true para el objeto que devuelve ese método); exceptions (excepciones capturadas). session = id o "live" (por defecto). Solo lectura; los cálculos pueden tardar (hasta 120 s).',
      { pkg, action: z.enum(['profile', 'jank', 'taps', 'tap', 'follow', 'exceptions']), session,
        tid: z.number().int().min(1).max(MAXI).optional().describe('profile: solo ese hilo (tid > 0)'),
        top: z.number().int().min(1).max(200).optional().describe('profile: cuántas entradas (1-200, por defecto 20)'),
        appOnly: z.boolean().optional().describe('profile: solo código de la app (--app)'),
        n: z.number().int().min(0).max(MAXI).optional().describe('tap: índice del toque (>= 0, el que da action taps)'),
        hash: z.number().int().min(-2147483648).max(MAXI).optional().describe('follow: hash del objeto, entero decimal'),
        method: z.string().regex(/^[A-Za-z0-9_.$]{1,200}$/, 'method: Clase.método con A-Za-z0-9_.$ (máx. 200)').optional().describe('follow: método cuyo objeto devuelto se sigue; exige ret:true'),
        ret: z.boolean().optional().describe('follow con method: debe ser true') }, RO,
      (a, ctx) => {
        const s = sess(a.session);
        let args;
        if (a.action === 'profile') args = [...val('tid', a.tid), ...val('top', a.top), ...flag('app', a.appOnly)];
        else if (a.action === 'tap') {
          if (a.n === undefined) throw usage('inspector_analysis tap necesita n');
          args = [a.n];
        } else if (a.action === 'follow') {
          if ((a.hash === undefined) === (a.method === undefined)) throw usage('inspector_analysis follow necesita hash, o method con ret:true (no los dos)');
          if (a.method !== undefined && a.ret !== true) throw usage('inspector_analysis follow con method exige ret:true');
          args = a.hash !== undefined ? [a.hash] : ['--method', a.method, '--ret'];
        } else args = [];
        return send(ctx, { ...ops.raw(a.pkg, a.action, s, ...args), timeoutMs: 120_000 });
      }),
    def('inspector_heap_stats', 'Estadísticas del heap (histograma, estáticos, asignaciones)',
      'action histo: histograma de clases del heap (top 1-5000, por defecto 100); statics: campos estáticos de una clase (class; field = índice de uno); alloc: graba asignaciones durante seconds (1-60) con la app ~3 veces más lenta mientras graba (every = 1 de cada N, 1-65536, por defecto 64); no cambia el estado de la app. Solo lectura.',
      { pkg, action: z.enum(['histo', 'statics', 'alloc']),
        top: z.number().int().min(1).max(5000).optional().describe('histo: cuántas clases (1-5000, por defecto 100)'),
        class: z.string().min(1).optional().describe('statics: nombre completo de la clase'),
        field: z.number().int().min(0).max(MAXI).optional().describe('statics: índice de un campo (>= 0) para verlo entero'),
        seconds: z.number().int().min(1).max(60).optional().describe('alloc: segundos a grabar (1-60); obligatorio'),
        every: z.number().int().min(1).max(65536).optional().describe('alloc: muestrea 1 de cada N asignaciones (1-65536, por defecto 64)') }, RO,
      (a, ctx) => {
        if (a.action === 'histo') return send(ctx, ops.raw(a.pkg, 'heap-histo', ...val('top', a.top)));
        if (a.action === 'statics') {
          if (!a.class) throw usage('inspector_heap_stats statics necesita class');
          return send(ctx, ops.raw(a.pkg, 'statics', encClass(a.class), ...val('field', a.field)));
        }
        if (a.seconds === undefined) throw usage('inspector_heap_stats alloc necesita seconds (1-60)');
        return send(ctx, { ...ops.raw(a.pkg, 'alloc', a.seconds, ...val('every', a.every)), timeoutMs: 90_000 + a.seconds * 1000 });
      }),
    def('inspector_stop', 'Detener la app',
      'DETIENE la app inspeccionada como `ctl stop`: el daemon (root) limpia el wrap del agente y la cierra (force-stop). La sesión viva termina. Devuelve {pkg, stopped}. Para volver a verla, inspector_launch.',
      { pkg }, ACT, async (a, ctx) => stopApp(await ctx.getSerial(), a.pkg)),
  ];
  if (readOnly) return read;

  const actions = [
    def('inspector_call', 'Llamar a un método',
      'EJECUTA un método de la app (requiere "Permitir llamar" en el Inspector) y devuelve {status, value, handle, exception, ms}. args es un arreglo JSON (objeto vivo: {ref:"#n"}; arreglos: {bytes:"<base64>"} | {hex:"…"} → byte[], {ints:[…]} → int[], {longs:[…]} → long[], {strings:[…]} → String[]); on = #n o Clase@hash para instancia; onNew crea una instancia temporal con el constructor sin argumentos (alternativa a on para métodos de instancia).',
      {
        pkg, method: z.string().min(1).describe('Clase.método'), args: z.array(z.any()).refine((x) => JSON.stringify(x).length <= 3500, 'args: máx. 3500 caracteres en JSON').optional(), on: z.string().optional(),
        onNew: z.boolean().optional().describe('crea una instancia nueva de la clase (constructor sin args) y llama el método sobre ella; si el método no devuelve objeto, handle = la instancia nueva (pin:true para reusarla)'),
        construct: z.boolean().optional().describe('instancia la clase llamando a su <init>; method = clase, sig = descriptor del ctor p. ej. ()V, args = args del ctor; devuelve el handle de la instancia nueva (pineala con pin:true para reusarla)'),
        onMain: z.boolean().optional(), timeoutSeconds: z.number().int().min(1).max(60).optional(),
        sig: z.string().max(600).optional().describe('firma JNI para elegir una sobrecarga, p. ej. ([BII)[B; si hay varias y no se da, el error lista las candidatas'),
        observe: z.boolean().optional().describe('dispara las capturas armadas DENTRO de la llamada (nunca breakpoints ni reglas); la respuesta suma captures (≤50: id, method, phase, summary), ops (agrupadas como inspector_capture ops), filtered (solo las del hilo de la llamada) y capturesComplete. Arma antes con inspector_capture set; una captura de predicado puede auto-apagarse si el método es muy caliente'),
        pin: z.boolean().optional().describe('fija el objeto devuelto (su handle) para que el GC no lo recolecte entre llamadas; se suelta con inspector_pin unpin'),
      }, DEST, (a, ctx) => send(ctx, ops.call(a.pkg, a.method, JSON.stringify(a.args ?? []), { on: a.on, onNew: a.onNew, construct: a.construct, onMain: a.onMain, pin: a.pin, observe: a.observe, timeout: a.timeoutSeconds, sig: a.sig }))),
    def('inspector_webview', 'WebView: depuración, red y JS',
      'Opera sobre el WebView de CUALQUIER app (por pkg, o por pid si el WebView corre en otro proceso); requiere el depurado del WebView habilitado. action: enable (activa WebView.setWebContentsDebuggingEnabled(true) vía call; requiere "Permitir llamar"); targets (lista las páginas); eval (expression: JS evaluado en la página, devuelve el valor; EJECUTA código); network (seconds 1-50, por defecto 3; tope 50 porque el cliente MCP suele cortar ~60 s: captura los intercambios {requestId, url, method, type, timestamp, status, mimeType, finished, encodedDataLength} de la página); source (lista los scripts JS de la página {scriptId, url, length}; con script=scriptId o subcadena de url vuelca su fuente con Debugger.getScriptSource —útil para leer el JS minificado del reproductor—, y con out=<archivo.js> la escribe en el PC en vez de recortarla); navigate (url); reload; close (cierra las sesiones CDP cacheadas de ese pkg, y de ese pid si se da). target = id o url (parcial) de la página; sin él, la más reciente (la primera de /json/list). Sesión CDP reutilizada entre llamadas. Límite de concurrencia: un eval que vence (~30 s) evicciona la sesión compartida y puede truncar una captura network concurrente sobre la misma página (datos parciales, sin crash ni fuga).',
      {
        pkg, action: z.enum(['enable', 'targets', 'eval', 'network', 'source', 'navigate', 'reload', 'close']),
        pid: z.number().int().positive().optional().describe('pid del proceso del WebView; por defecto el pid vivo de pkg'),
        target: z.string().optional().describe('id o url de la página; por defecto la última'),
        expression: z.string().optional(), seconds: z.number().min(1).max(50).optional(), url: z.string().optional(),
        script: z.string().optional().describe('source: scriptId o subcadena de url del script a volcar; sin él, lista los scripts'),
        out: z.string().min(1).optional().describe('source: ruta .js relativa del PC donde volcar la fuente entera (no se pisa)'),
      },
      DEST, webviewRun),
    def('inspector_breakpoint', 'Puntos de parada',
      'Gestiona puntos de parada (requiere "Permitir intervenir"). action: set (method, sig?, line?, once?, main?, timeoutSeconds?, condition?), clear (id, o all:true para quitar todos), list, wait (timeoutSeconds?), resume (parkId o "all", step?), hold (parkId o "all": renueva el plazo de un hilo detenido), frame (parkId, depth), set-local (parkId, depth?, slot, value: cambia un local/argumento del marco detenido), force-return (parkId, value: fuerza el retorno del marco 0 y reanuda el hilo). Pausa hilos de la app: el plazo (timeoutSeconds del set) cuenta desde que el hilo se detiene, no desde el set; wait, frame y hold lo renuevan (tope duro 5 min); si no, se reanudan solos al agotarse. Un breakpoint once desaparece al dispararse.',
      {
        pkg, action: z.enum(['set', 'clear', 'list', 'wait', 'resume', 'hold', 'frame', 'set-local', 'force-return']), all: z.boolean().optional(), method: z.string().optional(), sig: z.string().optional(),
        line: z.number().int().positive().max(MAXI).optional(), once: z.boolean().optional(), main: z.boolean().optional(),
        timeoutSeconds: z.number().int().min(1).max(60).optional(), condition: z.string().optional().describe('UNA comparación <origen> (==|!=) <literal>; origen = argN (parámetro N desde 0) | this.campo:Descriptor | argN.campo:Descriptor (1-3 saltos, descriptor JNI obligatorio, p. ej. this.token:Ljava/lang/String;); literal = entero | true | false | null | "texto". Ilegible = no se cumple. Sin && ni <. Va sin codificar.'),
        id: z.number().int().min(1).max(65535).optional(), parkId: z.union([z.number().int().positive(), z.literal('all')]).optional(),
        step: z.enum(['over', 'into', 'out']).optional(), depth: z.number().int().min(0).max(255).optional(),
        slot: z.number().int().min(0).max(65535).optional(), value: z.string().optional().describe('set-local: 99 | true | false | null | "texto" | #handle (igual que inspector_rule)'),
        bpAction: z.string().optional().describe('set: acción automática al dispararse (sin pausar): "set-local:<slot>:<valor>" o "force-return:<valor>", valor = 99 | true | false | null | "texto" | #handle'),
      }, DEST, (a, ctx) => {
        const need = (k) => { if (a[k] === undefined) throw usage(`bp ${a.action} necesita ${k}`); return a[k]; };
        const bpAct = (s) => {
          if (s === undefined || s === null) return [];
          let m;
          if ((m = /^force-return:([\s\S]+)$/.exec(s))) return ['--action', `force-return:${encIv(m[1])}`];
          if ((m = /^set-local:(\d+):([\s\S]+)$/.exec(s))) return ['--action', `set-local:${m[1]}:${encIv(m[2])}`];
          throw usage('bp set bpAction: usa "set-local:<slot>:<valor>" o "force-return:<valor>"');
        };
        const rest = {
          set: () => ['set', need('method'), ...val('sig', encIv(a.sig)), ...val('line', a.line), ...flag('once', a.once), ...flag('main', a.main), ...val('timeout', a.timeoutSeconds), ...val('if', encIv(a.condition)), ...bpAct(a.bpAction)],
          clear: () => ['clear', a.all ? 'all' : need('id')], hold: () => ['hold', need('parkId')], list: () => ['list'], wait: () => ['wait', ...val('timeout', a.timeoutSeconds)],
          resume: () => ['resume', need('parkId'), ...(a.step ? [a.step] : [])], frame: () => ['frame', need('parkId'), need('depth')],
          'set-local': () => ['set-local', need('parkId'), a.depth ?? 0, need('slot'), encIv(need('value'))],
          'force-return': () => ['force-return', need('parkId'), encIv(need('value'))],
        }[a.action]();
        const r = ops.raw(a.pkg, 'bp', ...rest);
        if (a.action === 'wait') r.timeoutMs = ((a.timeoutSeconds ?? 60) + 10) * 1000;
        return send(ctx, r);
      }),
    def('inspector_rule', 'Reglas de valores y de red',
      'Gestiona reglas de intervención. kind=value: add con valueKind return (method, value) o arg (method, argIndex, value), opcionales sig, condition, once; kind=net: add con httpMethod (o *), pattern, body, status?, headers?, once?. clear (id) y list para ambos. Cambian el comportamiento de la app hasta inspector_undo_all.',
      {
        pkg, kind: z.enum(['value', 'net']), action: z.enum(['add', 'clear', 'list']),
        valueKind: z.enum(['return', 'arg']).optional(), method: z.string().optional(), argIndex: z.number().int().min(0).max(255).optional(), value: z.string().optional(),
        sig: z.string().optional(), condition: z.string().optional().describe('UNA comparación <origen> (==|!=) <literal>; origen = argN (parámetro N desde 0) | this.campo:Descriptor | argN.campo:Descriptor (1-3 saltos, descriptor JNI obligatorio, p. ej. this.token:Ljava/lang/String;); literal = entero | true | false | null | "texto". Ilegible = no se cumple. Sin && ni <. Va sin codificar.'), once: z.boolean().optional(), id: z.number().int().min(1).max(65534).optional(),
        httpMethod: z.string().optional(), pattern: z.string().optional(), status: z.number().int().min(100).max(599).optional(),
        headers: z.array(z.string()).optional(), body: z.string().optional(),
      }, DEST, (a, ctx) => {
        const need = (k) => { if (a[k] === undefined) throw usage(`rule ${a.kind} ${a.action} necesita ${k}`); return a[k]; };
        const cmd = a.kind === 'net' ? 'net-rule' : 'rule';
        let rest;
        // el token --body del servidor topa en 300 caracteres codificados: más largo va crudo tras la línea (--body-len)
        const bigBody = a.kind === 'net' && a.body !== undefined && encIv(a.body).length > 300;
        if (a.action === 'list') rest = ['list'];
        else if (a.action === 'clear') rest = ['clear', need('id')];
        else if (a.kind === 'net') rest = [need('httpMethod'), encIv(need('pattern')), ...val('status', a.status), ...(a.headers ?? []).flatMap((h) => ['--header', encIv(h)]), ...(need('body') === '' ? [] : bigBody ? ['--body-len', Buffer.byteLength(a.body)] : ['--body', encIv(a.body)]), ...flag('once', a.once)];
        else if (need('valueKind') === 'return') rest = ['return', need('method'), encIv(need('value')), ...val('sig', encIv(a.sig)), ...val('if', encIv(a.condition)), ...flag('once', a.once)];
        else rest = ['arg', need('method'), need('argIndex'), encIv(need('value')), ...val('sig', encIv(a.sig)), ...val('if', encIv(a.condition)), ...flag('once', a.once)];
        const req = ops.raw(a.pkg, cmd, ...rest);
        if (bigBody) req.body = Buffer.from(a.body, 'utf8');
        return send(ctx, req);
      }),
    def('inspector_native_hook', 'Ganchos nativos arbitrarios',
      'Engancha CUALQUIER función nativa de un .so (inline-hook; requiere "Permitir intervenir" en el Inspector) y, en cada llamada, vuelca registros (por defecto x0..x7; con dump hasta x0..x30/sp/pc) y la memoria que apuntan. Los disparos salen por inspector_events con category="nhook". action: set (module + pattern|insn, dump?, maxHits?), list, clear (id), reconstruct (algo:"hmac-sha256": lee los eventos nhook de la sesión y, sin tocar el dispositivo, reconstruye el mensaje hasheado por cada contexto y recupera la clave HMAC — agrupa por x0, concatena p[0:len&~63] por llamada, recorta el padding verificando la longitud (verifiedLen:false si falta algún tramo, nunca basura) y XOR-ea el primer bloque; devuelve {digests:[{dig,messageHex,messageLen,verifiedLen}], hmac?:{keyHex,ipadDig,opadDig,crosschecked}}; algo:"tls" empareja por conexión (x0=SSL*) el claro de SSL_write (request, dump x0,x1:N,x2) y SSL_read (response, dump x0,x1:N con token ret) → {conns:[{ssl,request,response}]}; algo:"udp" agrupa por fd (x0) los datagramas de sendto (dump x0,x1:N,x2,x4:28) y recvfrom (dump x0,x1:N,x4:28,ret) y mapea cada paquete a su peer host:port desde el sockaddr volcado en x4, p. ej. el live P2P → {flows:[{fd,messages:[{dir,peer,len,text}]}]}). Token `ret` en dump (solo hw): captura-EN-RETORNO para funciones cuyo buffer de salida solo tiene el claro al retornar (SSL_read). insn:"sha256" localiza crypto/sha256.block de un .so Go/gomobile por su patrón de instrucciones ARMv8 cuando no hay símbolo (X-Sign nativo); para ese modo usa dump x0,x1:8192,x2 (x0=dig, x1=p.ptr, x2=p.len). Caso fácil BoringSSL: set con pattern HMAC_Init_ex y dump "x1:64,x2" da la clave directa (x1=key, x2=keylen). pattern = el nombre de una función exportada por el módulo (p. ej. SHA256_Init en libcrypto.so; sin nm ni offsets), un patrón de bytes hex (p. ej. una secuencia AESE/AESMC de BoringSSL para capturar la clave AES), una dirección 0xADDR o un offset del módulo +0xOFF. hw:true usa breakpoint de hardware (no toca .text); máx. 8 ganchos a la vez. Si hay dos módulos con el mismo nombre (p. ej. la libcrypto.so de conscrypt y la del APK), desambigua con una ruta parcial en module (ver module), o engancha en todos con allModules.',
      {
        pkg, action: z.enum(['set', 'list', 'clear', 'reconstruct']),
        session,
        module: z.string().regex(/^[A-Za-z0-9_.+/-]{1,128}$/).optional().describe('nombre de archivo del .so (libcrypto.so: casa cualquier módulo con ese nombre) o una ruta PARCIAL con "/" para desambiguar (conscrypt/lib64/libcrypto.so casa /apex/com.android.conscrypt/lib64/libcrypto.so; la ruta es estable entre arranques, sirve pre-armada). Mira las rutas con inspector_modules'),
        pattern: z.string().optional().describe('nombre de una función exportada por el módulo (SHA256_Init; sym:NOMBRE si el nombre es solo hex, p. ej. sym:face; las internas sin exportar van con +0xOFF de nm), patrón de bytes hex (p. ej. 0400001e), dirección 0xADDR, u offset +0xOFF'),
        insn: z.enum(['sha256']).optional().describe('en vez de pattern: localiza la rutina por su patrón de instrucciones ARMv8 (sha256 = bloque crypto/sha256.block de gomobile/Go, SHA256H/H2/SU0/SU1) y retrocede al prólogo. Para firmas X-Sign nativas sin símbolo. Vuelve a enganchar por entrada, no a mitad'),
        algo: z.enum(['hmac-sha256', 'tls', 'udp']).optional().describe('solo action reconstruct: algoritmo a reconstruir. "tls": empareja por conexión (x0=SSL*) el texto plano de SSL_write (request, dump x0,x1:N,x2) con el de SSL_read (response, dump x0,x1:N + retorno). "udp": agrupa por fd (x0) los datagramas de sendto/recvfrom y mapea cada paquete a su peer host:port desde el sockaddr (dump x4:28), p. ej. el live P2P. Sin tocar el dispositivo'),
        dump: z.string().regex(NHOOK_DUMP).optional().describe('registros a volcar, separados por coma: REG (solo valor), REG:bytes (deref directo), REG+OFF:bytes (lee en REG+OFF) o REG[+OFF](->|=>)+OFF[(->|=>)+OFF...]:bytes (deref encadenado, máx. 4 saltos, :bytes obligatorio y > 0). El +OFF opcional pegado al registro es un offset base: el valor arranca en REG+OFF y luego se aplican los saltos. Cada salto LEE el valor actual y suma OFF al puntero leído: -> lee 8 bytes (puntero nativo de 64 bits), => lee 4 bytes (referencia comprimida de ART, cero-extendida; las refs de heap, handles JNI, campos y elementos de arreglo son de 32 bits). Se pueden mezclar. Ej.: x2=>+12:256 = x2 apunta a un slot con la ref al objeto y +12 son los datos de un byte[] (verifícalo en el dispositivo); x0+0xc10->+0:256 = campo puntero en x0+0xc10: vuelca 256 bytes en *(u64*)(x0+0xc10); x0->+0x10->+0:64 = p=*(u64*)x0+0x10, q=*(u64*)p, vuelca 64 bytes en q. bytes 1..8192 por deref (el agente valida el tope); el evento total ≤ 16 KiB con recorte marcado ...+N. Inline, el deref se resuelve dentro del gancho, antes de que el GC mueva nada; con hw:true lo lee el hilo lector de perf después de que el hilo siga y puede ver memoria ya cambiada (para datos efímeros usa inline). Por defecto x0..x7 sin deref; con dump también x8..x30/sp/pc. Token `ret` (SOLO hw): captura-EN-RETORNO — los registros se leen a la ENTRADA y `ret` es el valor devuelto (w0) al salir; para SSL_read y cía., cuyo buffer de salida (x1) solo tiene el claro al retornar y el largo real es w0. Ej.: SSL_write `x0,x1:4096,x2` (claro en la entrada); SSL_read `x0,x1:4096,ret` (claro al retornar). Luego reconstruct algo:"tls" empareja request/response por x0=SSL*. Token `max=N` (presupuesto/ritmo a medida): por defecto cada gancho emite como mucho 32 eventos a 5/s (evita inundar); si el símbolo es cripto muy llamada y buscas tu operación entre MILES de otras (p. ej. el HMAC del X-Sign entre las firmas del SDK de stream), con 32 el evento que buscas se descarta. `max=4096` sube el tope y el ritmo de ESE hook para que no se pierda (acotado a ~1M). Ej.: `max=4096,x0,x1:8192,x2`'),
        maxHits: z.number().int().min(1).max(65535).optional().describe('si el patrón casa en más de maxHits sitios, NO engancha (por defecto 1)'),
        hw: z.boolean().optional().describe('solo set: usa breakpoint de hardware (perf) en vez de inline-hook; no modifica .text, para libs anti-tamper; captura x0–x30'),
        allModules: z.boolean().optional().describe('solo set: si el símbolo/patrón/offset casa en VARIOS módulos cargados (mismo nombre en apex y en el APK), engancha en TODOS (una ranura de las 8 por módulo) en vez de rechazar por ambiguo. El "where" de cada disparo dice en qué .so cayó (libcrypto.so+0xOFF)'),
        id: z.union([z.number().int().min(0).max(7), z.literal('all')]).optional().describe('ranura a quitar (clear): 0..7 o "all"'),
      }, DEST, async (a, ctx) => {
        if (a.action === 'set') {
          if (!a.module) throw usage('native-hook set necesita module');
          if (!a.pattern === !a.insn) throw usage('native-hook set necesita pattern O insn (no ambos)');
          const loc = a.insn ? `insn:${a.insn}` : a.pattern;  // insn:sha256 viaja como la localización; el agente la reconoce
          return send(ctx, ops.nativeHookSet(a.pkg, a.module, loc, { maxHits: a.maxHits, dump: a.dump, hw: a.hw, allModules: a.allModules }));
        }
        if (a.action === 'clear') {
          if (a.id === undefined) throw usage('native-hook clear necesita id (0..7 o "all")');
          return send(ctx, ops.nativeHookClear(a.pkg, a.id));
        }
        if (a.action === 'reconstruct') {
          if (!['hmac-sha256', 'tls', 'udp'].includes(a.algo)) throw usage('native-hook reconstruct necesita algo:"hmac-sha256", "tls" o "udp"');
          const events = [];
          for (let after = 0; ;) {  // junta todos los eventos nhook de la sesión (post-proceso puro, sin tocar el dispositivo)
            const r = await send(ctx, ops.raw(a.pkg, 'events', sess(a.session), '--category', 'nhook', '--after', String(after), '--limit', String(LIMITS.traceMax)));
            const batch = r.events ?? [];
            events.push(...batch);
            if (batch.length === 0 || r.next === undefined || r.next === null || r.next === after) break;
            after = r.next;
          }
          // La sesión junta los nhook de TODOS los ganchos armados (p. ej. HMAC/SHA256 a la vez que SSL_*): visto en el Redmi,
          // tls los convertía en "conexiones" falsas y contaba sus descartes como huecos propios. Si algún evento nombra la
          // función del algoritmo, se queda con esos (incluidos sus avisos dropped=); enganchados por +0xOFF no traen nombre:
          // sin ninguno nombrado se usan todos, como antes.
          const named = { tls: /\bSSL_(read|write)\b/, udp: /\b(sendto|recvfrom)\b/ }[a.algo];
          const mine = named ? events.filter((e) => named.test(e.name ?? '')) : [];
          const { events: evs, dropped } = splitDropMarkers(mine.length ? mine : events);
          const out = a.algo === 'tls' ? reconstructTls(evs) : a.algo === 'udp' ? reconstructUdp(evs) : reconstructHmacSha256(evs);
          return dropped > 0
            ? { ...out, incomplete: true, dropped, warning: `el agente descartó al menos ${dropped} disparos (tope de tasa o ring lleno): el resultado tiene huecos` }
            : out;
        }
        return send(ctx, ops.nativeHookList(a.pkg));
      }),
    def('inspector_tap', 'Tocar una vista',
      'TOCA el centro del bounds de un nodo del árbol (requiere «Permitir intervenir»). Indica view (viewId: completo "pkg:id/foo" o solo "foo") o id (el id del nodo de inspector_ui_tree; el tap toma un árbol nuevo, así que si la pantalla cambió el mismo id puede ser otro nodo: prefiere view si lo tiene y comprueba el nodo devuelto). Más fiable que adivinar coordenadas. `longPress:true` mantiene el toque ~600 ms (menú contextual, arrastrar, etc.). Devuelve el nodo tocado {id, viewId, cls, x, y, longPress}.',
      { pkg, view: z.string().min(1).max(200).optional().describe('viewId del nodo'), id: z.number().int().min(0).optional().describe('id del nodo de inspector_ui_tree'),
        longPress: z.boolean().optional().describe('pulsación larga (~600 ms) en vez de toque corto') }, ACT,
      (a, ctx) => {
        if ((a.view === undefined) === (a.id === undefined)) throw usage('inspector_tap: indica view o id (exactamente uno)');
        return send(ctx, ops.uiTap(a.pkg, { view: a.view, id: a.id, long: a.longPress }));
      }),
    def('inspector_swipe', 'Deslizar / hacer scroll',
      'DESLIZA por accesibilidad (requiere «Permitir intervenir»). Dos formas: (1) por nodo — indica view o id más dir (up|down|left|right = dirección del DEDO) y opcional frac (cuánto del nodo recorre, 0.05..1, por defecto 0.6): sirve para hacer scroll dentro de una lista/scrollview (para bajar por la lista el dedo va dir:"up"); (2) por coordenadas — fromX,fromY → toX,toY en píxeles de pantalla. durMs = duración del gesto (50..5000, por defecto 300; más lento = scroll más controlado, menos inercia). Devuelve {swiped:{from,to,durMs,...}}.',
      { pkg, view: z.string().min(1).max(200).optional().describe('viewId del nodo a deslizar (modo por nodo)'),
        id: z.number().int().min(0).optional().describe('id del nodo de inspector_ui_tree (modo por nodo)'),
        dir: z.enum(['up', 'down', 'left', 'right']).optional().describe('dirección del dedo (modo por nodo); para scrollear una lista hacia abajo usa "up"'),
        frac: z.number().min(0.05).max(1).optional().describe('fracción del tamaño del nodo que recorre el dedo (por defecto 0.6)'),
        fromX: z.number().int().min(0).optional().describe('x inicial en píxeles (modo por coordenadas)'),
        fromY: z.number().int().min(0).optional().describe('y inicial en píxeles (modo por coordenadas)'),
        toX: z.number().int().min(0).optional().describe('x final en píxeles (modo por coordenadas)'),
        toY: z.number().int().min(0).optional().describe('y final en píxeles (modo por coordenadas)'),
        durMs: z.number().int().min(50).max(5000).optional().describe('duración del gesto en ms (por defecto 300)') }, ACT,
      (a, ctx) => {
        const coords = a.fromX !== undefined || a.fromY !== undefined || a.toX !== undefined || a.toY !== undefined;
        const node = a.dir !== undefined || a.view !== undefined || a.id !== undefined || a.frac !== undefined;
        if (coords && node) throw usage('inspector_swipe: usa dir (por nodo) o fromX/fromY/toX/toY (coordenadas), no ambos');
        if (coords) {
          if (a.fromX === undefined || a.fromY === undefined || a.toX === undefined || a.toY === undefined) throw usage('inspector_swipe por coordenadas: indica fromX, fromY, toX y toY');
          return send(ctx, ops.uiSwipe(a.pkg, { from: `${a.fromX},${a.fromY}`, to: `${a.toX},${a.toY}`, dur: a.durMs }));
        }
        if (a.dir === undefined) throw usage('inspector_swipe: indica dir (up|down|left|right) para el modo por nodo, o fromX/fromY/toX/toY para coordenadas');
        if ((a.view === undefined) === (a.id === undefined)) throw usage('inspector_swipe por nodo: indica view o id (exactamente uno)');
        return send(ctx, ops.uiSwipe(a.pkg, { view: a.view, id: a.id, dir: a.dir, frac: a.frac, dur: a.durMs }));
      }),
    def('inspector_input', 'Escribir texto o teclas',
      'ESCRIBE texto en un campo y/o ejecuta una tecla (requiere «Permitir intervenir»). text = texto a poner en el campo (con view: ese campo; sin view: el que tiene el foco de entrada). key = back | home | recents | notifications | enter. Indica text y/o key.',
      { pkg, view: z.string().min(1).max(200).optional().describe('viewId del campo a escribir'), text: z.string().min(1).max(300).optional().describe('1..300 caracteres'),
        key: z.enum(['back', 'home', 'recents', 'notifications', 'enter']).optional() }, ACT,
      (a, ctx) => {
        if (a.text === undefined && a.key === undefined) throw usage('inspector_input: indica text y/o key');
        return send(ctx, ops.uiInput(a.pkg, { view: a.view, text: a.text, key: a.key }));
      }),
    def('inspector_pin', 'Fijar o soltar un handle',
      'Fija (pin) un handle de Memoria/API para que el GC no lo recolecte entre llamadas, o lo suelta (unpin; ref=all suelta todos). MANTIENE VIVOS hasta 256 objetos de la app (puede aumentar su memoria): suelta al terminar; se sueltan solos al cerrar la sesión. Sin fijar, un handle puede dejar de existir tras un GC ("ya no existe (GC)").',
      { pkg, action: z.enum(['pin', 'unpin']), ref: z.string().min(1).describe('Handle (n o #n); con unpin también all') }, ACT,
      (a, ctx) => send(ctx, ops.pin(a.pkg, a.ref, a.action === 'pin'))),
    def('inspector_permission', 'Permisos de la app',
      'Enciende o apaga una puerta por app del Inspector: permission=enable (habilita la app en el Inspector), call ("Permitir llamar") o intervene ("Permitir intervenir"). Se aplica al instante, sin confirmar en el teléfono, y queda en el log de intervenciones (origen PC). La app debe estar habilitada (permission=enable) antes de permitir llamar. Tras encender, relanza la app si la respuesta trae relaunch=true.',
      { pkg, permission: z.enum(['enable', 'call', 'intervene']), on: z.boolean() }, ACT,
      (a, ctx) => send(ctx, a.permission === 'enable' ? ops.raw(a.pkg, 'enable', a.on ? 'on' : 'off')
        : a.permission === 'call' ? ops.raw(a.pkg, 'allow-call', a.on ? 'on' : 'off') : ops.raw(a.pkg, 'iv', 'allow', a.on ? 'on' : 'off'))),
    def('inspector_undo_all', 'Deshacer todo',
      'Quita todas las reglas, puntos de parada y pausas activas y reanuda los hilos. Devuelve el estado.',
      { pkg }, ACT, (a, ctx) => send(ctx, ops.raw(a.pkg, 'iv', 'undo-all'))),
  ];
  return [...read, ...actions];
}
