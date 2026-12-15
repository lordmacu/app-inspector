import net from 'node:net';
import { readFileSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const PKG = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const KNOWN = ['screen', 'ui', 'launch', 'mapping', 'apps', 'trace', 'events', 'net', 'net-get', 'get', 'methods', 'call', 'allow-call',
  'sessions', 'methods-live', 'trace-set', 'find-value', 'heap-text', 'captures', 'capture-get', 'capture-ops', 'heap', 'object', 'statics', 'referrers', 'pin', 'unpin', 'bp', 'rule', 'net-rule', 'iv',
  'capture', 'summary', 'bookmarks', 'taps', 'profile', 'jank', 'diff', 'exceptions', 'follow', 'state', 'state-history', 'state-search', 'state-value', 'read',
  'net-pin', 'net-capture-rule', 'snapshot', 'shot', 'ui-tap', 'ui-swipe', 'ui-input', 'native-hook', 'read-file', 'sqlite', 'native-read', 'native-find', 'native-hwbp-watch', 'pdump', 'classes', 'dex-scan', 'tap', 'heap-histo', 'alloc'];
const REAL_PHASE3 = ['screen', 'ui', 'launch', 'mapping']; // el servidor real solo hace split(' ') con estos
const VERSION_TOKEN = /^[A-Za-z0-9._+%-]{1,200}$/;

/** Igual que QueryProtocol.decodeVersion: %XX exacto, 1..64 caracteres, sin controles. */
function versionOk(t) {
  if (!VERSION_TOKEN.test(t)) return false;
  const bytes = [];
  for (let i = 0; i < t.length; i++) {
    if (t[i] === '%') {
      const h = t.slice(i + 1, i + 3);
      if (!/^[0-9A-Fa-f]{2}$/.test(h)) return false;
      bytes.push(parseInt(h, 16)); i += 2;
    } else bytes.push(t.charCodeAt(i));
  }
  const v = Buffer.from(bytes).toString('utf8');
  return v.length >= 1 && v.length <= 64 && ![...v].some((c) => c < ' ' || c.charCodeAt(0) === 127);
}

/** Igual que QueryProtocol.tokenize de Task 5a (legacy:false): sin comillas = split(' '); con "…" admite solo \" y \\ (otra barra = null). */
export function tokenize(line) {
  const out = [];
  let i = 0;
  const s = line.trim();
  while (i <= s.length) {
    let tok = '';
    if (s[i] === '"') {
      i++;
      for (; i < s.length && s[i] !== '"'; i++) {
        if (s[i] === '\\') { if (s[i + 1] !== '"' && s[i + 1] !== '\\') return null; i++; }  // solo \" y \\
        tok += s[i];
      }
      if (s[i] !== '"') return null;
      i++;
      if (i < s.length && s[i] !== ' ') return null;
    } else {
      while (i < s.length && s[i] !== ' ') tok += s[i++];
    }
    out.push(tok);
    i++;
  }
  return out;
}

/**
 * Servidor falso del socket de consultas.
 * opts: { mode, ms, unsupported:[cmds], readTimeoutMs, peerUid (uid del cliente; 2000 = adb shell), allowedUids (por defecto 0, 2000 y el propio 10123) }.
 */
export async function startFakeServer(opts = {}) {
  const server = {
    lines: [], bodies: [], mode: opts.mode ?? 'normal', ms: opts.ms ?? 0, unsupported: new Set(opts.unsupported ?? []), active: 0, conns: 0,
    peerUid: opts.peerUid ?? 2000, allowedUids: new Set(opts.allowedUids ?? [0, 2000, 10123]),
  };
  const readTimeoutMs = opts.readTimeoutMs ?? 10_000;
  const reply = (cmd, t) => server.dyn?.(cmd, t) ?? server.replies?.[cmd] ?? readFileSync(path.join(here, 'data', 'replies', `${cmd}.json`), 'utf8');
  // respuesta binaria (p. ej. el PNG de `shot`): va como Buffer tras el encabezado sin pasar por utf8
  const ok = (j) => Buffer.isBuffer(j) ? Buffer.concat([Buffer.from(`ok ${j.length}\n`), j]) : `ok ${Buffer.byteLength(j)}\n${j}`;

  const srv = net.createServer((sock) => {
    server.conns++;
    sock.on('error', () => {});
    if (server.active >= 4) { sock.end('err ocupado: demasiadas consultas a la vez\n'); return; }
    server.active++;
    let released = false; // libera el cupo una sola vez y de forma síncrona, también antes de cada destroy()
    const release = () => { if (!released) { released = true; server.active--; clearTimeout(timer); } };
    sock.on('close', release);
    const drop = () => { release(); sock.destroy(); };
    let buf = Buffer.alloc(0), handled = false, need = -1, head = null, bodyCmd = 'mapping';
    const timer = setTimeout(() => { if (!handled) { handled = true; sock.end('err tiempo de espera agotado\n'); } }, readTimeoutMs);
    // uid no admitido: cierra sin escribir nada (como el servidor real)
    if (!server.allowedUids.has(server.peerUid)) { drop(); return; }
    const finish = (text) => { if (server.mode === 'slow') setTimeout(() => sock.end(text), server.ms); else sock.end(text); };

    function process_() {
      const nl = buf.indexOf(10);
      if (head === null) {
        // la línea llega a 512 caracteres: se descarta sin respuesta, aunque el \n venga en el mismo trozo
        if (nl >= 512 || (nl < 0 && buf.length >= 512)) { handled = true; drop(); return; }
        if (nl < 0) return;
        head = buf.subarray(0, nl).toString('utf8');
        buf = buf.subarray(nl + 1);
        handled = true;
        server.lines.push(head);
        if (server.mode === 'eof' || server.mode === 'badUid') { drop(); return; }
        if (server.mode === 'partial') { sock.end('ok 100\n' + 'x'.repeat(10)); return; }
        const t0 = head.trim().split(' ');
        const t = REAL_PHASE3.includes(t0[0]) ? t0 : tokenize(head);
        const cmd = t?.[0];
        const bad = !t || !KNOWN.includes(cmd) || server.unsupported.has(cmd) || (cmd !== 'apps' && !PKG.test(t[1] ?? ''))
          || ((cmd === 'screen' || cmd === 'ui') && t.length !== 2)
          || (cmd === 'launch' && !((t[2] === '0' || t[2] === '1') && (() => {
            const rest = t.slice(3);
            const tls = rest.filter((x) => x === 'nativetls=1').length;
            const late = rest.filter((x) => x === 'late=1').length;
            const mains = rest.filter((x) => x === '0' || x === '1').length;
            const memcap = rest.filter((x) => /^memcap=[A-Za-z0-9_.+-]{1,128}$/.test(x)).length; // como QueryProtocol: un módulo no vacío
            const wv = rest.filter((x) => x === 'webviewdbg=1').length;
            const procs = rest.filter((x) => /^procs=[^,]+(,[^,]+)*$/.test(x)).length;
            return tls <= 1 && mains <= 1 && late <= 1 && memcap <= 1 && wv <= 1 && procs <= 1 && rest.length === tls + mains + late + memcap + wv + procs;
          })()))
          || (cmd === 'mapping' && !(t.length === 4 && versionOk(t[2]) && Number(t[3]) > 0 && Number(t[3]) <= 200 * 1024 * 1024));
        if (bad) { sock.end('err pedido no válido\n'); return; }
        if (t[1] === 'com.lordmacu.ausente' && cmd !== 'apps') { sock.end('err no hay sesiones de com.lordmacu.ausente\n'); return; }
        const bl = cmd === 'net-rule' ? t.indexOf('--body-len') : -1; // el cuerpo de la regla viaja tras la línea
        if (cmd === 'mapping') need = Number(t[3]);
        else if (bl > 0) { need = Number(t[bl + 1]); bodyCmd = cmd; }
        else { finish(ok(reply(cmd, t))); return; }
      }
      if (need >= 0 && buf.length >= need) {
        server.bodies.push(buf.subarray(0, need));
        finish(ok(reply(bodyCmd)));
        need = -1;
      }
    }
    sock.on('data', (d) => { buf = Buffer.concat([buf, d]); process_(); });
  });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  server.port = srv.address().port;
  server.close = () => new Promise((r) => { srv.close(r); srv.closeAllConnections?.(); });
  return server;
}

/**
 * adb falso (script Node; transport.js lo ejecuta con node porque ADB_PATH acaba en .js: SOLO PARA TESTS).
 * Entorno: FAKE_DEVICES (`serial estado [modelo]` separados por ;), FAKE_NODEV (falla todo), FAKE_UID, FAKE_NOISE (ruido antes del puerto), FAKE_NO_CMD (`cmd package` falla: cae a `pm`).
 */
export function makeFakeAdb(port, uid = 10123) {
  const dir = mkdtempSync(path.join(tmpdir(), 'fake-adb-'));
  const logFile = path.join(dir, 'log.txt');
  const file = path.join(dir, 'adb.js');
  writeFileSync(file, `
const fs = require('fs');
const a = process.argv.slice(2);
if (process.env.FAKE_NODEV) { console.error("error: no devices/emulators found"); process.exit(1); }
fs.appendFileSync(${JSON.stringify(logFile)}, a.join(' ') + '\\n');
if (a[0] === 'devices') {
  const spec = process.env.FAKE_DEVICES === undefined ? 'fake-1 device Fake' : process.env.FAKE_DEVICES;
  console.log('List of devices attached');
  for (const d of spec.split(';').filter(Boolean)) { const [s, st, m] = d.split(' '); console.log(s + '\t' + st + (m ? ' product:x model:' + m + ' transport_id:1' : '')); }
  console.log('');
  process.exit(0);
}
if (a.includes('--remove')) process.exit(0);
else if (a.includes('forward')) { if (process.env.FAKE_NOISE) console.log('* daemon started successfully'); console.log(${port}); }
else if (a.includes('list') && a.includes('packages')) {
  if (process.env.FAKE_NO_CMD && a.includes('cmd')) process.exit(255);
  console.log('package:com.lordmacu.inspector uid:' + (process.env.FAKE_UID || ${uid}));
}
else { console.error('error: no devices'); process.exit(1); }
`);
  return { path: file, dir, log: () => { try { return readFileSync(logFile, 'utf8').trim().split('\n').filter(Boolean); } catch { return []; } } };
}
