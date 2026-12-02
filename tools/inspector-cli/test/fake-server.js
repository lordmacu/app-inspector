import net from 'node:net';
import { readFileSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

const here = path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1'));
const PKG = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const KNOWN = ['screen', 'ui', 'launch', 'mapping', 'apps', 'trace', 'events', 'net', 'net-get', 'get', 'methods', 'call', 'allow-call',
  'sessions', 'find-value', 'heap-text', 'captures', 'capture-get', 'heap', 'object', 'statics', 'referrers', 'bp', 'rule', 'net-rule', 'iv',
  'summary', 'bookmarks', 'taps', 'profile', 'jank', 'diff', 'exceptions', 'follow'];

/** Igual que QueryProtocol.tokenize de Task 5a (legacy:false): sin comillas = split(' '); con "…" admite \" y \\. */
export function tokenize(line) {
  const out = [];
  let i = 0;
  const s = line.trim();
  while (i <= s.length) {
    let tok = '';
    if (s[i] === '"') {
      i++;
      for (; i < s.length && s[i] !== '"'; i++) tok += s[i] === '\\' && i + 1 < s.length ? s[++i] : s[i];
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

/** Servidor falso del socket de consultas. opts: { mode, ms, unsupported:[cmds], readTimeoutMs }. */
export async function startFakeServer(opts = {}) {
  const server = { lines: [], bodies: [], mode: opts.mode ?? 'normal', ms: opts.ms ?? 0, unsupported: new Set(opts.unsupported ?? []), active: 0, conns: 0 };
  const readTimeoutMs = opts.readTimeoutMs ?? 10_000;
  const reply = (cmd) => readFileSync(path.join(here, 'data', 'replies', `${cmd}.json`), 'utf8');
  const ok = (j) => `ok ${Buffer.byteLength(j)}\n${j}`;

  const srv = net.createServer((sock) => {
    server.conns++;
    sock.on('error', () => {});
    if (server.active >= 4) { sock.end('err ocupado: demasiadas consultas a la vez\n'); return; }
    server.active++;
    sock.on('close', () => { server.active--; clearTimeout(timer); });
    let buf = Buffer.alloc(0), handled = false, need = -1, head = null;
    const timer = setTimeout(() => { if (!handled) { handled = true; sock.end('err tiempo de espera agotado\n'); } }, readTimeoutMs);
    const finish = (text) => { if (server.mode === 'slow') setTimeout(() => sock.end(text), server.ms); else sock.end(text); };

    function process_() {
      const nl = buf.indexOf(10);
      if (head === null) {
        if (nl < 0) { if (buf.length >= 512) { handled = true; sock.destroy(); } return; }
        head = buf.subarray(0, nl).toString('utf8');
        buf = buf.subarray(nl + 1);
        handled = true;
        server.lines.push(head);
        if (server.mode === 'eof' || server.mode === 'badUid') { sock.destroy(); return; }
        if (server.mode === 'partial') { sock.end('ok 100\n' + 'x'.repeat(10)); return; }
        const t = tokenize(head);
        const cmd = t?.[0];
        const bad = !t || !KNOWN.includes(cmd) || server.unsupported.has(cmd) || (cmd !== 'apps' && !PKG.test(t[1] ?? ''))
          || (cmd === 'screen' || cmd === 'ui' ? t.length !== 2 : false)
          || (cmd === 'launch' && !(t.length >= 3 && (t[2] === '0' || t[2] === '1')))
          || (cmd === 'mapping' && !(t.length === 4 && Number(t[3]) > 0));
        if (bad) { sock.end('err pedido no válido\n'); return; }
        if (t[1] === 'com.lordmacu.ausente' && cmd !== 'apps') { sock.end('err no hay sesiones de com.lordmacu.ausente\n'); return; }
        if (cmd === 'mapping') need = Number(t[3]);
        else { finish(ok(reply(cmd))); return; }
      }
      if (need >= 0 && buf.length >= need) {
        server.bodies.push(buf.subarray(0, need));
        finish(ok(reply('mapping')));
        need = -1;
      }
    }
    sock.on('data', (d) => { buf = Buffer.concat([buf, d]); if (need !== -2) process_(); });
  });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  server.port = srv.address().port;
  server.close = () => new Promise((r) => { srv.close(r); srv.closeAllConnections?.(); });
  return server;
}

/** adb falso (script Node que `transport.js` ejecuta con node). Devuelve { path, log() , dir }. */
export function makeFakeAdb(port, uid = 10123) {
  const dir = mkdtempSync(path.join(tmpdir(), 'fake-adb-'));
  const logFile = path.join(dir, 'log.txt');
  const file = path.join(dir, 'adb.js');
  writeFileSync(file, `
const fs = require('fs');
const a = process.argv.slice(2);
if (process.env.FAKE_NODEV) { console.error("error: no devices/emulators found"); process.exit(1); }
fs.appendFileSync(${JSON.stringify(logFile)}, a.join(' ') + '\\n');
if (a.includes('forward')) console.log(${port});
else if (a.includes('stat')) console.log(process.env.FAKE_UID || ${uid});
else { console.error('error: no devices'); process.exit(1); }
`);
  return { path: file, dir, log: () => { try { return readFileSync(logFile, 'utf8').trim().split('\n').filter(Boolean); } catch { return []; } } };
}
