#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { ops } from '../lib/ops.js';
import { query, runAdb, InspectorError, DEFAULT_SERIAL } from '../lib/transport.js';

const BOOL = new Set(['trace', 'on-main', 'human', 'no-verify-peer', 'inherited']);
const usage = (m) => new InspectorError(m, 2);

function parseArgs(argv) {
  const pos = [], o = {}, flags = new Set();
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) { pos.push(a); continue; }
    const k = a.slice(2);
    if (BOOL.has(k)) { flags.add(k); continue; }
    if (i + 1 >= argv.length) throw usage(`falta el valor de ${a}`);
    (o[k] ??= []).push(argv[++i]);
  }
  return { pos, o, flags, one: (k) => o[k]?.[0] };
}

const USO = 'uso: inspector [--serial s] [--human] [--no-verify-peer] <apps|sessions|launch|trace|events|find-value|screen|ui|net|net-get|heap|object|get|methods|call|break|step|continue|rule|net-rule|undo-all|summary|bookmarks|taps|profile|jank|diff|exceptions|follow> …';

function plan(cmd, a) {
  const [pkg, ...rest] = a.pos;
  const need = (n, what) => { if (a.pos.length < n) throw usage(`uso: inspector ${cmd} ${what}`); };
  switch (cmd) {
    case 'apps': return ops.apps();
    case 'sessions': need(1, '<pkg>'); return ops.sessions(pkg);
    case 'launch': need(1, '<pkg> [--trace] [--include p]…'); return ops.launch(pkg, { trace: a.flags.has('trace'), include: a.o.include });
    case 'trace': need(1, '<pkg>'); return ops.trace(pkg, { session: a.one('session'), since: a.one('since'), include: a.o.include, limit: a.one('limit'), after: a.one('after') });
    case 'events': need(1, '<pkg> [--category c]'); return ops.events(pkg, { session: a.one('session'), category: a.one('category'), after: a.one('after'), limit: a.one('limit') });
    case 'find-value': need(2, '<pkg> "<texto>" [--where all|trace|heap|captures]'); return ops.findValue(pkg, rest[0], a.one('where'));
    case 'screen': need(1, '<pkg>'); return ops.screen(pkg);
    case 'ui': need(1, '<pkg>'); return ops.ui(pkg);
    case 'net': need(1, '<pkg> [--url patrón]'); return ops.net(pkg, { session: a.one('session'), url: a.one('url'), limit: a.one('limit') });
    case 'net-get': need(2, '<pkg> <id>'); return ops.netGet(pkg, rest[0], { session: a.one('session') });
    case 'heap': need(2, '<pkg> <Clase> [--max n]'); return ops.heap(pkg, rest[0], { max: a.one('max') });
    case 'object': need(2, '<pkg> <#n|Clase@hash>'); return ops.object(pkg, rest[0]);
    case 'get': need(2, '<pkg> <objetivo>'); return ops.get(pkg, rest[0]);
    case 'methods': need(2, '<pkg> <Clase>'); return ops.methods(pkg, rest[0], { inherited: a.flags.has('inherited') });
    case 'call': {
      need(2, "<pkg> '<Clase.método>(<args JSON>)' [--on …] [--on-main] [--timeout s]");
      const m = /^([^()\s]+)\((.*)\)$/s.exec(rest[0]);
      if (!m) throw usage("el método debe ser Clase.método(args JSON), por ejemplo 'com.x.Calc.sumar(2,3)'");
      const args = `[${m[2]}]`;
      try { JSON.parse(args); } catch { throw usage(`los argumentos no son JSON válido: ${m[2]}`); }
      return ops.call(pkg, m[1], args, { on: a.one('on'), onMain: a.flags.has('on-main'), timeout: a.one('timeout') });
    }
    case 'break': need(2, '<pkg> set|clear|list|wait …'); return ops.bp(pkg, ...rest);
    case 'step': need(2, '<pkg> <parkId> [over|into|out]'); return ops.bp(pkg, 'step', ...rest);
    case 'continue': need(2, '<pkg> <parkId|all>'); return ops.bp(pkg, 'continue', ...rest);
    case 'rule': need(1, '<pkg> …'); return ops.rule(pkg, ...rest);
    case 'net-rule': need(1, '<pkg> …'); return ops.netRule(pkg, ...rest);
    case 'undo-all': need(1, '<pkg>'); return ops.iv(pkg, 'undo-all');
    case 'summary': need(1, '<pkg> [--session id]'); return ops.summary(pkg, { session: a.one('session') });
    case 'bookmarks': case 'taps': case 'profile': case 'jank': case 'diff': case 'exceptions': case 'follow':
      need(1, '<pkg> …'); return ops[cmd](pkg, ...rest);
    default: throw usage(cmd ? `comando desconocido: ${cmd}\n${USO}` : USO);
  }
}

async function ask(r, serial) {
  try { return await query(r.line, { serial, timeoutMs: r.timeoutMs }); }
  catch (e) {
    if (e.code === 4 && e.message === 'pedido no válido') {
      throw new InspectorError(`esta versión del Inspector no soporta ${r.line.split(' ')[0]}`, 4);
    }
    throw e;
  }
}

// El cliente TCP no ve el uid del servidor: se compara el que declara `apps` con el dueño del directorio de datos.
async function verifyPeer(serial, uid) {
  if (uid === undefined) return; // Inspector anterior a Task 5a: no declara su uid
  const real = (await runAdb(['-s', serial, 'shell', 'stat', '-c', '%u', '/data/data/com.lordmacu.inspector'])).trim();
  if (String(uid) !== real) {
    throw new InspectorError(`el socket inspector.app no pertenece al Inspector (uid ${uid}, esperado ${real}); usa --no-verify-peer para omitir la comprobación`, 3);
  }
}

export function human(v, ind = '') {
  if (v === null || typeof v !== 'object') return `${ind}${v}`;
  return Object.entries(v).map(([k, x]) => (x !== null && typeof x === 'object'
    ? `${ind}${k}:\n${human(x, ind + '  ')}` : `${ind}${k}: ${x}`)).join('\n');
}

export async function main(argv, out = (s) => process.stdout.write(s + '\n')) {
  let hum = false;
  try {
    const args = argv.slice();
    const i = args.indexOf('--serial');
    const serialArg = i < 0 ? undefined : args.splice(i, 2)[1];
    const a = parseArgs(args);
    hum = a.flags.has('human');
    const serial = serialArg ?? process.env.ANDROID_SERIAL ?? DEFAULT_SERIAL;
    const [cmd, ...pos] = a.pos;
    a.pos = pos;
    const r = plan(cmd, a);
    const verify = !a.flags.has('no-verify-peer');
    let uid, result;
    if (verify && cmd !== 'apps') uid = (await ask(ops.apps(), serial)).inspectorUid;
    if (r.parts) {
      result = {};
      for (const [k, pr] of Object.entries(r.parts)) {
        try { result[k] = await ask(pr, serial); }
        catch (e) { if (e.code === 4 && /no soporta/.test(e.message)) result[k] = { unavailable: e.message }; else throw e; }
      }
    } else result = await ask(r, serial);
    if (verify) await verifyPeer(serial, cmd === 'apps' ? result.inspectorUid : uid);
    out(hum ? human(result) : JSON.stringify(result));
    return 0;
  } catch (e) {
    if (!(e instanceof InspectorError)) throw e;
    out(hum ? `error: ${e.message}` : JSON.stringify({ error: e.message }));
    return e.code;
  }
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  main(process.argv.slice(2)).then((c) => { process.exitCode = c; });
}
