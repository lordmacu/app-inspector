#!/usr/bin/env node
import { realpathSync, existsSync, readFileSync, mkdirSync } from 'node:fs';
import { z } from 'zod';
import { makeCtx } from './mcp.js';
import { compact } from '../lib/compact.js';
import { loadDecoders } from '../lib/decoders.js';
import path from 'node:path';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import { safeOutPath, writeNew, ops, launchAndWait, readToFile, dexDump, unavailableOf, withSearchHint, withHeapHint } from '../lib/ops.js';
import { query, verifyPeer, close, InspectorError, listDevices, resolveSerial, pullDeviceFile } from '../lib/transport.js';
import { helpIndex, readTopic, toolsCatalog, pickSection } from '../lib/help.js';
import { toolDefinitions, captureScreenshot, closeWebviewSessions } from '../lib/tools.js';
import { provisionHelperAgent } from '../lib/helperagent.js';
import { decompile } from '../lib/decompile.js';
import { pkgOfApk, ensureInstalled, ensureEnabled, launchRetrying } from '../lib/apkinstall.js';

const BOOL = new Set(['trace', 'main', 'on-main', 'on-new', 'human', 'no-verify-peer', 'inherited', 'native-tls', 'initial', 'ci', 'hw', 'pin', 'observe', 'watch', 'full', 'off', 'all', 'list', 'reinstall', 'late', 'webview-dbg']);
const VALUE = new Set(['serial', 'where', 'on', 'timeout', 'session', 'obj', 'after', 'limit', 'poll', 'sig', 'offset', 'len', 'enc', 'class', 'out', 'view', 'id', 'text', 'key', 'from', 'to', 'port', 'host', 'iface', 'seconds', 'max', 'pid', 'filter', 'chain', 'format', 'tool', 'memcap', 'procs']);
const usage = (m) => new InspectorError(m, 2);

function parseArgs(argv) {
  const pos = [], o = {}, flags = new Set();
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--') { pos.push(...argv.slice(i + 1)); break; } // fin de opciones: un texto que empiece por -- va después
    if (!a.startsWith('--')) { pos.push(a); continue; }
    const k = a.slice(2);
    if (k === 'wait') { o.wait = /^\d+(\.\d+)?$/.test(argv[i + 1] ?? '') ? argv[++i] : '30'; continue; } // valor opcional
    if (BOOL.has(k)) { flags.add(k); continue; }
    if (!VALUE.has(k)) throw usage(`opción desconocida: ${a}`);
    if (i + 1 >= argv.length) throw usage(`falta el valor de ${a}`);
    o[k] = argv[++i];
  }
  if (o.wait !== undefined && !(Number(o.wait) > 0 && Number(o.wait) <= 120)) throw usage(`--wait debe estar entre 0 y 120 s: ${o.wait}`);
  if (o.timeout !== undefined && !(Number(o.timeout) > 0)) throw usage(`--timeout debe ser un número positivo: ${o.timeout}`);
  return { pos, o, flags };
}

const USO = 'uso: inspector [--serial s] [--human] [--no-verify-peer] <devices|help|apps|launch|analyze|reconnect|screen|ui|screenshot|tap|input|get|methods|methods-live|call|pin|unpin|find-value|read|dex-dump|class-dump|decompile|state|prefs|read-file|net-pin|net-capture-rule|permission|pcap|tools|tool|raw> …\n  class-dump <pkg> <Clase> --out <dir> [--format dex|listing]: baja UNA clase viva por nombre; dex (jadx, exige runtime debuggable) o listing (texto por GetBytecodes, funciona en físico)\n  decompile <dexfile> --out <dir> [--tool baksmali|jadx]: decompila un .dex ya bajado (baksmali por defecto; INSPECTOR_BAKSMALI/INSPECTOR_JADX o PATH)\n  devices: dispositivos de adb (sin --serial se usa ANDROID_SERIAL o el único conectado)\n  launch <pkg> [--trace] [--main] [--native-tls] [--webview-dbg] [--memcap <módulo .so>] [--procs <p1,p2>] [--late] [--wait [segundos]] (--memcap: claro HTTP de un cliente nativo por GOT memcpy de ese módulo; --procs: graba también esos procesos hijo, una sesión por proceso; --webview-dbg: depuración del WebView desde el arranque; --late: adjunta a la app ya abierta sin relanzarla, para apps anti-tamper) / reconnect <pkg> <pid> / permission <pkg> <call|intervene> <on|off>\n  analyze <pkg|ruta.apk> [--reinstall] [--main] [--native-tls]: (con .apk: instala si falta —o reinstala con --reinstall— y habilita) relanza con traza (--main incluye el hilo UI; --native-tls captura TLS nativo), espera sesión y provisiona el subagente inspector-experto en .claude/agents/\n  screenshot <pkg> [--out <archivo.png>]: guarda un PNG de la pantalla (necesita sesión grabando)\n  pcap <pkg> --port n [--host ip] [--iface i|any] [--seconds s] [--max n] [--out archivo.pcap]: captura de red (root) a un .pcap; con --out lo baja al PC\n  tap <pkg> (--view <viewId>|--id <n>) / input <pkg> [--view v] [--text t] [--key back|home|recents|notifications|enter]: necesitan «Permitir intervenir»\n  tools: lista las herramientas del MCP (nombre, título, si está en --read-only)\n  tool <nombre> [<json>|@archivo.json] [--read-only]: ejecuta una herramienta del MCP (con o sin prefijo inspector_) validando con su esquema\n  raw <pkg> <cmd> [args…]: pedido directo al socket (sessions, trace, events, net, heap, bp, summary…) sin interpretar opciones\n  docs: guías y recetas paso a paso en https://lordmacu.github.io/app-inspector/ (recetas en /recetas/; referencia del MCP en /mcp/; toda la doc en un archivo: /llms-full.txt) — leé la receta del flujo que vas a hacer';

const isApk = (x) => /\.apk$/i.test(x ?? '') && existsSync(x);
const launchOpts = (a) => ({ trace: a.flags.has('trace'), main: a.flags.has('main'), nativeTls: a.flags.has('native-tls'), webviewDbg: a.flags.has('webview-dbg'), memcap: a.o.memcap, procs: a.o.procs, late: a.flags.has('late') });

function plan(cmd, a, rawRest) {
  const [pkg, ...rest] = a.pos;
  const need = (n, what) => { if (a.pos.length < n) throw usage(`uso: inspector ${cmd} ${what}`); };
  switch (cmd) {
    case 'apps': return ops.apps();
    case 'launch': need(1, '<pkg> [--trace] [--main] [--native-tls] [--webview-dbg] [--memcap <módulo>] [--procs <p1,p2>] [--late] [--wait [segundos]]'); return ops.launch(pkg, launchOpts(a));
    case 'analyze': need(1, '<pkg|ruta.apk>'); if (isApk(pkg)) return ops.apps(); return ops.launch(pkg, { trace: true });
    case 'reconnect': need(2, '<pkg> <pid>'); return ops.reconnect(pkg, Number(rest[0]));
    case 'screen': need(1, '<pkg>'); return ops.screen(pkg);
    case 'ui': need(1, '<pkg>'); return ops.ui(pkg);
    case 'tap':
      need(1, '<pkg> (--view <viewId> | --id <n>)');
      if ((a.o.view === undefined) === (a.o.id === undefined)) throw usage('tap: indica --view o --id (exactamente uno)');
      return ops.uiTap(pkg, { view: a.o.view, id: a.o.id === undefined ? undefined : Number(a.o.id) });
    case 'input':
      need(1, '<pkg> [--view <viewId>] [--text <t>] [--key back|home|recents|notifications|enter]');
      if (a.o.text === undefined && a.o.key === undefined) throw usage('input: indica --text y/o --key');
      return ops.uiInput(pkg, { view: a.o.view, text: a.o.text, key: a.o.key });
    case 'dex-dump': need(1, '<pkg> (--out <directorio> | --list) [--all] [--from 0xADDR] [--to 0xADDR]'); return ops.dexScan(pkg, { all: a.flags.has('all'), from: a.o.from, to: a.o.to });
    case 'class-dump': need(2, '<pkg> <Clase> --out <directorio> [--format dex|listing]'); return ops.classDump(pkg, rest[0], a.o.format);
    case 'get': need(2, '<pkg> <objetivo>'); return ops.get(pkg, rest[0]);
    case 'methods': need(2, '<pkg> <Clase> [--inherited]'); return ops.methods(pkg, rest[0], { inherited: a.flags.has('inherited') });
    case 'methods-live': need(1, '<pkg> [--after <cursor>] [--limit <n>]'); return ops.methodsLive(pkg, { after: a.o.after, limit: a.o.limit });
    case 'find-value': need(2, '<pkg> "<texto>" [--where all|trace|heap|captures|state] [--after <heap.scannedTo>] [--session <id|live>]'); return ops.findValue(pkg, rest[0], a.o.where, { heapAfter: a.o.after, session: a.o.session });
    case 'prefs': need(1, '<pkg> [<nombre>]'); return ops.prefs(pkg, rest[0]);
    case 'read-file': need(2, '<pkg> <ruta> [--offset n] [--len n] [--enc text|hex|base64]'); return ops.readFile(pkg, rest[0], { offset: a.o.offset, len: a.o.len, enc: a.o.enc });
    case 'sqlite': need(3, '<pkg> <db> <query SQL> [--max n]'); return ops.sqlite(pkg, rest[0], rest[1], a.o.max);
    case 'read':
      need(2, '<pkg> <handle> [--offset n] [--len n] [--enc text|hex|base64] [--out archivo]');
      // Con --out el volcado es multipaso (lo arma main con readToFile); aquí solo validamos el handle.
      return ops.read(pkg, rest[0], { offset: a.o.offset, len: a.o.len, enc: a.o.enc });
    case 'state': {
      const SUB = '<pkg> <current|list|watch|watch-native|unwatch|frameworks|owner|history|search|from-view|value> …';
      need(2, SUB);
      const [sub, x] = rest, sess = a.o.session;
      const arg = (what) => { if (x === undefined) throw usage(`uso: inspector state <pkg> ${sub} ${what}`); return x; };
      switch (sub) {
        case 'current': return ops.stateCurrent(pkg, sess);
        case 'list': return ops.stateList(pkg);
        case 'watch': return ops.stateWatch(pkg, arg('<Clase.campo|patrón|Clase.método@return> [--initial] [--full] [--sig <firma JNI>]'), { initial: a.flags.has('initial'), full: a.flags.has('full'), sig: a.o.sig });
        case 'value': return ops.stateValue(pkg, arg('<seq> [--session s] [--offset n] [--limit n]'), { session: sess, offset: a.o.offset, limit: a.o.limit });
        case 'watch-native': {
          const len = rest[2]; if (len === undefined) throw usage('uso: inspector state <pkg> watch-native <mód+0xOFF|0xADDR> <len> [--hw|--poll ms]');
          return ops.stateWatchNative(pkg, arg('<mód+0xOFF|0xADDR> <len>'), len, { hw: a.flags.has('hw'), poll: a.o.poll });
        }
        case 'unwatch': return ops.stateUnwatch(pkg, arg('<id>'));
        case 'frameworks': if (x !== 'on' && x !== 'off') throw usage('uso: inspector state <pkg> frameworks on|off'); return ops.stateFrameworks(pkg, x === 'on');
        case 'owner': return ops.stateOwner(pkg, arg('<obj>'));
        case 'from-view': return ops.stateFromView(pkg, { cls: a.o.class, watch: a.flags.has('watch') });
        case 'history': return ops.stateHistory(pkg, arg('<id> [--session s] [--obj n] [--after n] [--limit n]'), { session: sess, obj: a.o.obj, after: a.o.after, limit: a.o.limit });
        case 'search': return ops.stateSearch(pkg, arg('"<texto>" [--session s] [--ci] [--after n] [--limit n]'), { session: sess, ci: a.flags.has('ci'), after: a.o.after, limit: a.o.limit });
        default: throw usage(`uso: inspector state ${SUB}`);
      }
    }
    case 'call': {
      need(2, "<pkg> '<Clase.método>(<args JSON>)' [--on …|--on-new] [--on-main] [--pin] [--observe] [--timeout s] [--sig <firma JNI>]");
      const m = /^([^()\s]+)\((.*)\)$/s.exec(rest[0]);
      if (!m) throw usage("el método debe ser Clase.método(args JSON), por ejemplo 'com.x.Calc.sumar(2,3)'");
      const args = `[${m[2]}]`;
      try { JSON.parse(args); } catch { throw usage(`los argumentos no son JSON válido: ${m[2]}`); }
      return ops.call(pkg, m[1], args, { on: a.o.on, onNew: a.flags.has('on-new'), onMain: a.flags.has('on-main'), pin: a.flags.has('pin'), observe: a.flags.has('observe'), timeout: a.o.timeout, sig: a.o.sig });
    }
    case 'pin': case 'unpin': need(2, '<pkg> <handle>' + (cmd === 'unpin' ? '|all' : '')); return ops.pin(pkg, rest[0], cmd === 'pin');
    case 'net-pin': need(3, '<pkg> <sesión|live> <id> [--off]'); return ops.netPin(pkg, rest[1], { session: rest[0], off: a.flags.has('off') });
    case 'net-capture-rule': {
      need(2, '<pkg> <patrón|list|clear [patrón]>');
      if (rest[0] === 'list') return ops.netCaptureRule(pkg, { action: 'list' });
      if (rest[0] === 'clear') return ops.netCaptureRule(pkg, { action: 'clear', pattern: rest[1] });
      return ops.netCaptureRule(pkg, { action: 'add', pattern: rest[0] });
    }
    case 'permission': {
      need(3, '<pkg> <call|intervene> <on|off>');
      if (!['call', 'intervene'].includes(rest[0]) || !['on', 'off'].includes(rest[1])) throw usage('uso: inspector permission <pkg> <call|intervene> <on|off>');
      return rest[0] === 'call' ? ops.raw(pkg, 'allow-call', rest[1]) : ops.raw(pkg, 'iv', 'allow', rest[1]);
    }
    case 'raw':
      if (rawRest.length < 2) throw usage('uso: inspector raw <pkg> <cmd> [args…]');
      return ops.raw(rawRest[0], rawRest[1], ...rawRest.slice(2));
    default: throw usage(cmd ? `comando desconocido: ${cmd}\n${USO}` : USO);
  }
}

async function ask(r, serial) {
  try { return await query(r.line, { serial, timeoutMs: r.timeoutMs }); }
  catch (e) {
    if (e.code === 4 && e.message === 'pedido no válido') {
      throw new InspectorError(`esta versión del Inspector no soporta o no acepta ${r.line.split(' ')[0]}`, 4);
    }
    throw e;
  }
}

/** `help [tema]`: la misma ayuda que inspector_help; `estado` aquí = dispositivos + apps del serial resuelto. */
async function help(topic, explicitSerial, section) {
  if (!topic) return { index: helpIndex() };
  if (topic === 'herramientas') return { topic, text: toolsCatalog(toolDefinitions()) };
  if (topic !== 'estado') { const text = await readTopic(topic); return { topic, text: section === undefined ? text : pickSection(text, section) }; }
  const tryOr = async (f) => { try { return await f(); } catch (e) { return { error: e.message }; } };
  return { devices: await tryOr(listDevices), inspector: await tryOr(async () => ask(ops.apps(), await resolveSerial(explicitSerial))) };
}

export function human(v, ind = '') {
  if (v === null || typeof v !== 'object') return `${ind}${v}`;
  return Object.entries(v).map(([k, x]) => (x !== null && typeof x === 'object'
    ? `${ind}${k}:\n${human(x, ind + '  ')}` : `${ind}${k}: ${x}`)).join('\n');
}

/** Separa opciones globales (hasta el comando) del resto; tras `raw` todo va tal cual. */
function split(argv) {
  const g = { flags: new Set() };
  let i = 0;
  for (; i < argv.length && argv[i].startsWith('--'); i++) {
    if (argv[i] === '--serial') { g.serial = argv[++i]; if (g.serial === undefined) throw usage('falta el valor de --serial'); }
    else if (argv[i] === '--human' || argv[i] === '--no-verify-peer') g.flags.add(argv[i].slice(2));
    else break;
  }
  return { g, cmd: argv[i], rest: argv.slice(i + 1) };
}

/** `tools` y `tool`: el MCP completo desde la línea de comandos (mismas definiciones, esquema zod y contexto que bin/mcp.js). */
async function toolCommand(cmd, rest, g, hum, out) {
  let readOnly = false, verify = !g.flags.has('no-verify-peer');
  const pos = [];
  for (const x of rest) { if (x === '--read-only') readOnly = true; else if (x === '--human') hum = true; else if (x === '--no-verify-peer') verify = false; else pos.push(x); }
  const defs = toolDefinitions({ readOnly });
  if (cmd === 'tools') {
    const ro = new Set(toolDefinitions({ readOnly: true }).map((t) => t.name));
    const list = defs.map((t) => ({ name: t.name, title: t.title, readOnly: ro.has(t.name) }));
    out(hum ? list.map((t) => `${t.name}  ${t.title}${t.readOnly ? '  [read-only]' : ''}`).join('\n') : JSON.stringify(list));
    return 0;
  }
  if (!pos[0] || pos.length > 2) throw usage('uso: inspector tool <nombre> [<json> | @archivo.json] [--read-only]  (inspector tools los lista)');
  const name = pos[0].startsWith('inspector_') ? pos[0] : `inspector_${pos[0]}`;
  const t = defs.find((d) => d.name === name);
  if (!t) throw usage(`herramienta desconocida${readOnly ? ' (en --read-only)' : ''}: ${pos[0]} (inspector tools las lista)`);
  let raw = pos[1] ?? '{}';
  if (raw.startsWith('@')) { try { raw = readFileSync(raw.slice(1), 'utf8'); } catch (e) { throw usage(`no se pudo leer ${raw.slice(1)}: ${e.message}`); } }
  let args;
  try { args = JSON.parse(raw); } catch (e) { throw usage(`los argumentos no son JSON válido: ${e.message}`); }
  const v = z.object(t.inputSchema).safeParse(args);
  if (!v.success) throw usage(`${t.name}: argumentos no válidos: ${v.error.issues.map((i) => `${i.path.join('.') || '(raíz)'}: ${i.message}`).join('; ')}`);
  let recipes;
  try { recipes = loadDecoders(); } catch (e) { throw usage(e.message); }
  const ctx = makeCtx({ serial: g.serial, readOnly, verify, recipes });
  try { const r = compact(await t.run(v.data, ctx)); out(hum ? human(r) : JSON.stringify(r)); } finally { await closeWebviewSessions(); }
  return 0;
}

export async function main(argv, out = (s) => process.stdout.write(s + '\n')) {
  let hum = argv.includes('--human');
  try {
    const { g, cmd, rest } = split(argv);
    if (cmd === 'tools' || cmd === 'tool') return await toolCommand(cmd, rest, g, hum, out);
    const a = cmd === 'raw' ? { pos: [], o: {}, flags: new Set() } : parseArgs(rest);
    for (const f of g.flags) a.flags.add(f);
    hum = a.flags.has('human');
    if (cmd === 'decompile') {
      if (a.pos.length < 1 || !a.o.out) throw usage('uso: inspector decompile <dexfile> --out <dir> [--tool baksmali|jadx]');
      const r = await decompile({ dex: a.pos[0], outDir: a.o.out, tool: a.o.tool }, process.env, undefined, undefined, () => resolveSerial(g.serial ?? a.o.serial).catch(() => null));
      out(hum ? human(r) : JSON.stringify(r));
      return 0;
    }
    const early = cmd === 'devices' ? { devices: await listDevices() } : cmd === 'help' ? await help(a.pos[0], g.serial ?? a.o.serial, a.pos[1]) : null;
    if (early) { out(hum ? human(early) : JSON.stringify(early)); return 0; }
    if (cmd === 'screenshot') {
      const pkg = a.pos[0];
      if (!pkg) throw usage('uso: inspector screenshot <pkg> [--out <archivo.png>]');
      const serial = await resolveSerial(g.serial ?? a.o.serial);
      const { png, snap } = await captureScreenshot(pkg, { ask: (rq) => ask(rq, serial), serial, verify: !a.flags.has('no-verify-peer') });
      const file = a.o.out ? safeOutPath(a.o.out, 'screenshot --out') : path.join(os.tmpdir(), `inspector-${pkg}-${Date.now()}.png`);
      await writeNew(file, png);
      const result = { path: file, bytes: png.length, screenW: snap.screenW ?? 0, screenH: snap.screenH ?? 0, ...(snap.note ? { note: snap.note } : {}) };
      out(hum ? human(result) : JSON.stringify(result));
      return 0;
    }
    if (cmd === 'pcap') {
      const pkg = a.pos[0];
      if (!pkg || !a.o.port) throw usage('uso: inspector pcap <pkg> --port n [--host ip] [--iface i] [--seconds s] [--max n] [--out archivo.pcap]');
      const serial = await resolveSerial(g.serial ?? a.o.serial);
      if (!a.flags.has('no-verify-peer')) await verifyPeer(serial);
      const res = await ask(ops.pcap(pkg, { port: a.o.port, host: a.o.host, iface: a.o.iface, seconds: a.o.seconds, maxPkts: a.o.max }), serial);
      let result = res;
      if (a.o.out) {  // baja el .pcap del device al PC (como screenshot); sin --out queda en devicePath
        const file = safeOutPath(a.o.out, 'pcap --out');
        await pullDeviceFile(serial, res.devicePath, file);
        result = { pcFile: file, packets: res.packets };
      }
      out(hum ? human(result) : JSON.stringify(result));
      return 0;
    }
    if (cmd === 'pdump') {
      const pkg = a.pos[0];
      if (!pkg || !a.pos[1] || !a.pos[2] || !a.o.pid) throw usage('uso: inspector pdump <pkg> <0xADDR> <len> --pid N [--out archivo.bin]');
      const serial = await resolveSerial(g.serial ?? a.o.serial);
      if (!a.flags.has('no-verify-peer')) await verifyPeer(serial);
      const res = await ask(ops.pdump(pkg, a.pos[1], Number(a.pos[2]), { pid: a.o.pid }), serial);
      let result = res;
      if (a.o.out) {  // baja el .bin del device al PC (como pcap); sin --out queda en devicePath
        const file = safeOutPath(a.o.out, 'pdump --out');
        await pullDeviceFile(serial, res.devicePath, file);
        result = { pcFile: file, bytes: res.bytes };
      }
      out(hum ? human(result) : JSON.stringify(result));
      return 0;
    }
    const r = plan(cmd, a, rest);
    const pkg = a.pos[0];
    const serial = await resolveSerial(g.serial ?? a.o.serial);
    let apps;
    if (!a.flags.has('no-verify-peer')) apps = await verifyPeer(serial); // antes de mandar el pedido real
    let result;
    if (cmd === 'apps' && apps) result = apps;
    else if (r.parts) {
      result = {};
      for (const [k, pr] of Object.entries(r.parts)) {
        try { result[k] = await ask(pr, serial); if (k === 'heap') result[k] = withHeapHint(result[k], a.o.after); }  // como el MCP: pista y noProgress
        catch (e) { const u = unavailableOf(e, pr.line); if (u) result[k] = u; else throw e; }
      }
    } else if (cmd === 'launch' && a.o.wait !== undefined) result = await launchAndWait((x) => ask(x, serial), pkg, launchOpts(a), Number(a.o.wait));
    else if (cmd === 'analyze') {
      const directive = 'Delega en el subagente inspector-experto (SendMessage) para decidir qué herramienta del inspector usar; no tiene contexto del app, solo del inspector.';
      const go = (p) => launchAndWait((x) => ask(x, serial), p, { trace: true, main: a.flags.has('main'), nativeTls: a.flags.has('native-tls') }, 30);
      if (!isApk(pkg)) result = { ...await go(pkg), helper: provisionHelperAgent(), directive };
      else {
        const apkPkg = await pkgOfApk(pkg);
        const installed = await ensureInstalled(serial, apkPkg, pkg, a.flags.has('reinstall'));
        await ensureEnabled(serial, apkPkg);
        const { r, enabled } = await launchRetrying(serial, apkPkg, () => go(apkPkg));
        result = { pkg: apkPkg, justInstalled: installed, enabled, ...r, helper: provisionHelperAgent(), directive };
      }
    }
    else if (cmd === 'read' && a.o.out !== undefined) result = await readToFile((x) => ask(x, serial), pkg, a.pos[1], a.o.out, {});
    else if (cmd === 'dex-dump') result = await dexDump((x) => ask(x, serial), pkg, a.o.out, { all: a.flags.has('all'), from: a.o.from, to: a.o.to, list: a.flags.has('list') });
    else if (cmd === 'class-dump') {
      if (!a.o.out) throw usage('uso: inspector class-dump <pkg> <Clase> --out <directorio> [--format dex|listing]');
      const cls = a.pos[1];
      const base = (cls.split('.').pop() || 'class').replace(/[^A-Za-z0-9_$-]/g, '_') || 'class';
      const file = path.join(a.o.out, `${base}.${a.o.format === 'listing' ? 'txt' : 'dex'}`);  // relativa: readToFile valida con safeOutPath
      safeOutPath(file, 'class-dump --out');  // valida (rechaza absolutas/.. fuera del cwd) antes de crear el dir
      mkdirSync(path.dirname(file), { recursive: true });
      const { handle } = await ask(ops.classDump(pkg, cls, a.o.format), serial);
      try { result = await readToFile((x) => ask(x, serial), pkg, handle, file); }
      finally { await ask(ops.pin(pkg, handle, false), serial).catch(() => {}); } // suelta el byte[] fijado
    }
    else result = withSearchHint(r, await ask(r, serial));
    out(hum ? human(result) : JSON.stringify(result));
    return 0;
  } catch (e) {
    const code = e instanceof InspectorError ? e.code : (typeof e?.code === 'string' ? 3 : 4);
    const msg = e instanceof InspectorError ? e.message : `error interno: ${e?.message ?? e}`;
    out(hum ? `error: ${msg}` : JSON.stringify({ error: msg }));
    return code;
  } finally {
    await close();
  }
}

function isMain() {
  try { return realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url)); } catch { return false; }
}
if (isMain()) {
  const bye = (c) => () => close().finally(() => process.exit(c));
  process.once('SIGINT', bye(130));
  process.once('SIGTERM', bye(143));
  main(process.argv.slice(2)).then((c) => { process.exitCode = c; }, (e) => { console.error(e); process.exitCode = 4; });
}
