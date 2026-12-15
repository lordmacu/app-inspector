import http from 'node:http';
import { readFileSync } from 'node:fs';
import { ops, encIv, unavailableOf } from './ops.js';
import { LIMITS } from './compact.js';
import { applyDecoder } from './decoders.js';
import { query, verifyPeer, runAdb, InspectorError } from './transport.js';
import { z } from 'zod';
import { toolDefinitions } from './tools.js';

// inspector_panel no tiene sentido desde el propio panel; analyze copia un subagente al .claude/ del directorio de trabajo
const WEB_SKIP = new Set(['inspector_panel', 'inspector_analyze']);
/** Herramientas del MCP que el panel ofrece en la pestaña Herramientas (misma validación zod y mismo run). */
export const webTools = (readOnly) => toolDefinitions({ readOnly }).filter((t) => !WEB_SKIP.has(t.name));

function readBody(rq, max = 262144) {
  return new Promise((resolve, reject) => {
    const parts = []; let n = 0;
    rq.on('data', (c) => { n += c.length; if (n > max) { reject(new InspectorError('cuerpo demasiado grande', 2)); rq.destroy(); } else parts.push(c); });
    rq.on('end', () => resolve(Buffer.concat(parts).toString('utf8')));
    rq.on('error', reject);
  });
}

const PAGE = readFileSync(new URL('../public/index.html', import.meta.url)); // una sola página, cargada una vez

const one = (req) => ({ ops: [{ key: null, req }] });

/**
 * Mapea método + ruta + query a operaciones del Inspector (reusa lib/ops.js). Función pura: no habla con el socket.
 * Devuelve { ops: [{key, req}] } (key null = respuesta directa; varias keys = objeto combinado) o { status, error }.
 */
export function routeReq(method, pathname, p, { readOnly = false, recipes = null } = {}) {
  const pkg = p.get('pkg');
  const sess = p.get('session') || 'live';
  const r = pathname.split('/').filter(Boolean).slice(1); // tras 'api'
  const G = method === 'GET', P = method === 'POST';
  try {
    if (G && r[0] === 'apps' && r.length === 1) return one(ops.apps());
    if (G && r[0] === 'sessions' && r.length === 1) return one(ops.raw(pkg, 'sessions'));
    if (G && r[0] === 'summary' && r.length === 1) return one(ops.raw(pkg, 'summary', sess));
    if (G && r[0] === 'net' && r.length === 1) {
      const url = p.get('url');
      const limit = Math.min(500, Math.max(1, Number(p.get('limit')) || 500)); // el panel pedía sin límite (topaba en 100); 500 = máximo del Inspector
      return one(ops.raw(pkg, 'net', sess, ...(url ? ['--url', url] : []), '--limit', String(limit)));
    }
    if (G && r[0] === 'net' && r.length === 2) {
      const id = Number(r[1]);
      if (!Number.isInteger(id) || id <= 0) return { status: 400, error: 'id no válido' };
      const maxBody = recipes?.length ? 65536 : LIMITS.maxBody; // con receta pedimos el cuerpo completo para descifrar bien
      return one(ops.raw(pkg, 'net-get', sess, String(id), '--max-body', String(maxBody)));
    }
    if (G && r[0] === 'capturerule' && r.length === 1) return one(ops.netCaptureRule(pkg, { action: 'list' }));
    if (G && r[0] === 'trace' && r.length === 1) {
      const after = p.get('after'), limit = p.get('limit');
      return one(ops.raw(pkg, 'trace', sess, ...(after ? ['--after', after] : []), '--limit', String(limit || LIMITS.traceDefault)));
    }
    if (G && r[0] === 'events' && r.length === 1) {
      const after = p.get('after'), cat = p.get('category'), limit = p.get('limit');
      return one(ops.raw(pkg, 'events', sess, ...(cat ? ['--category', cat] : []), ...(after ? ['--after', after] : []), '--limit', String(limit || LIMITS.traceDefault)));
    }
    if (G && r[0] === 'exceptions' && r.length === 1) return one(ops.raw(pkg, 'exceptions', sess));
    if (G && r[0] === 'screen' && r.length === 1) return one(ops.screen(pkg));
    if (G && r[0] === 'ui' && r.length === 1) return one(ops.ui(pkg));
    if (G && r[0] === 'snapshot' && r.length === 1) return one({ ...ops.raw(pkg, 'snapshot'), timeoutMs: 60_000 }); // captura árbol + PNG
    if (G && r[0] === 'heap' && r.length === 1) {
      const cls = p.get('class');
      if (!cls) return { status: 400, error: 'falta class' };
      return one(ops.raw(pkg, 'heap', cls, '--max', String(p.get('max') || LIMITS.heapObjects)));
    }
    if (G && r[0] === 'object' && r.length === 1) {
      const ref = p.get('ref');
      if (!ref) return { status: 400, error: 'falta ref' };
      const field = p.get('field');
      return one(ops.raw(pkg, 'object', encIv(ref.replace(/^#/, '')), ...(field ? ['--field', field] : [])));
    }
    if (G && r[0] === 'get' && r.length === 1) {
      const target = p.get('target'); if (!target) return { status: 400, error: 'falta target' };
      return one(ops.get(pkg, target));
    }
    if (G && r[0] === 'methods' && r.length === 1) {
      const cls = p.get('class'); if (!cls) return { status: 400, error: 'falta class' };
      return one(ops.methods(pkg, cls, { inherited: p.get('inherited') === '1' }));
    }
    if (G && r[0] === 'modules' && r.length === 1) return one(ops.modules(pkg));
    if (G && r[0] === 'native' && r.length === 1) {
      const target = p.get('target'); if (!target) return { status: 400, error: 'falta target' };
      const len = Number(p.get('len'));
      if (!Number.isInteger(len) || len < 1 || len > 65536) return { status: 400, error: 'len fuera de rango (1..65536)' };
      return one(ops.nativeRead(pkg, target, len));
    }
    if (G && r[0] === 'find' && r.length === 1) { // find-value combinado: origin (traza/red) + heap + capturas (como el MCP)
      const text = p.get('text'); if (!text) return { status: 400, error: 'falta text' };
      const { parts } = ops.findValue(pkg, text, 'all', { session: sess, heapMax: LIMITS.heapObjects });
      return { ops: Object.entries(parts).map(([key, req]) => ({ key, req })) };
    }
    if (G && r[0] === 'state' && r.length === 1) return { ops: [{ key: 'current', req: ops.stateCurrent(pkg, sess) }, { key: 'list', req: ops.stateList(pkg) }] };
    if (G && r[0] === 'state' && r[1] === 'history') {
      const id = p.get('id'); if (!id) return { status: 400, error: 'falta id' };
      return one(ops.stateHistory(pkg, id, { session: sess, obj: p.get('obj') || undefined, after: p.get('after') || undefined, limit: p.get('limit') || undefined }));
    }
    if (G && r[0] === 'state' && r[1] === 'search') {
      const text = p.get('text'); if (!text) return { status: 400, error: 'falta text' };
      return one(ops.stateSearch(pkg, text, { session: sess, ci: p.get('ci') === '1', after: p.get('after') || undefined, limit: p.get('limit') || undefined }));
    }
    if (G && r[0] === 'state' && r[1] === 'value') {  // "ver completo": valor por trozos de un evento
      const seq = p.get('seq'); if (!seq) return { status: 400, error: 'falta seq' };
      return one(ops.stateValue(pkg, seq, { session: sess, offset: p.get('offset') || undefined, limit: p.get('limit') || undefined }));
    }
    if (G && r[0] === 'read' && r.length === 1) {  // "descargar"/leer un handle grande por trozos (el front ensambla los base64)
      const handle = p.get('handle'); if (!handle) return { status: 400, error: 'falta handle' };
      return one(ops.read(pkg, handle, { offset: p.get('offset') || undefined, len: p.get('len') || undefined, enc: p.get('enc') || undefined }));
    }
    if (P && r[0] === 'state' && (r[1] === 'watch' || r[1] === 'unwatch')) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      if (r[1] === 'watch') { const t = p.get('target'); if (!t) return { status: 400, error: 'falta target' };
        return one(ops.stateWatch(pkg, t, t.endsWith('@return') ? { sig: p.get('sig') || undefined } : { initial: p.get('initial') === '1', full: p.get('full') === '1' })); }
      const id = p.get('id'); if (!id) return { status: 400, error: 'falta id' };
      return one(ops.stateUnwatch(pkg, id));
    }
    if (P && r[0] === 'state' && r[1] === 'watch-native') {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      const t = p.get('target'), len = p.get('len'); if (!t || !len) return { status: 400, error: 'falta target o len' };
      return one(ops.stateWatchNative(pkg, t, len, { hw: p.get('hw') === '1', poll: p.get('poll') || undefined }));
    }
    if (P && r[0] === 'state' && r[1] === 'frameworks') {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      return one(ops.stateFrameworks(pkg, p.get('on') === '1'));
    }
    if (G && r[0] === 'referrers' && r.length === 1) {
      const ref = p.get('ref'); if (!ref) return { status: 400, error: 'falta ref' };
      return one(ops.stateOwner(pkg, ref));
    }
    if (G && r[0] === 'intervene' && r.length === 1) {
      return { ops: [
        { key: 'bp', req: ops.raw(pkg, 'bp', 'list') },
        { key: 'rules', req: ops.raw(pkg, 'rule', 'list') },
        { key: 'netRules', req: ops.raw(pkg, 'net-rule', 'list') },
      ] };
    }
    if (P && r[0] === 'undo-all' && r.length === 1) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      return one(ops.raw(pkg, 'iv', 'undo-all'));
    }
    // acciones que ejecutan/relanzan (ACT): solo si el panel NO es solo lectura
    if (P && ['call', 'launch', 'reconnect'].includes(r[0]) && r.length === 1) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      if (r[0] === 'call') {
        const method = p.get('method'); if (!method) return { status: 400, error: 'falta method' };
        return one(ops.call(pkg, method, p.get('args') || '[]',
          { on: p.get('on') || undefined, onNew: p.get('onNew') === '1', onMain: p.get('onMain') === '1', timeout: p.get('timeout') || undefined }));
      }
      if (r[0] === 'launch') return one(ops.launch(pkg, { trace: p.get('trace') === '1', main: p.get('main') === '1', nativeTls: p.get('nativeTls') === '1', late: p.get('late') === '1', procs: p.get('procs') || undefined, memcap: p.get('memcap') || undefined, webviewDbg: p.get('webviewDbg') === '1' }));
      const pid = p.get('pid'); if (!pid) return { status: 400, error: 'falta pid' };
      return one(ops.reconnect(pkg, Number(pid)));
    }
    // acciones de intervención: crear/borrar reglas de valor, de red y puntos de parada (mismas líneas que tools.js)
    if (P && ['rule', 'netrule', 'bp'].includes(r[0])) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      const need = (k) => { const v = p.get(k); if (!v) throw new InspectorError(`falta ${k}`, 2); return v; };
      const opt = (fl, k) => { const v = p.get(k); return v ? [fl, encIv(v)] : []; };
      const once = () => (p.get('once') === '1' ? ['--once'] : []);
      if (r[0] === 'rule' && r[1] === 'add') {
        const common = [...opt('--sig', 'sig'), ...opt('--if', 'condition'), ...once()];
        if (p.get('valueKind') === 'arg') return one(ops.raw(pkg, 'rule', 'arg', need('method'), need('argIndex'), encIv(need('value')), ...common));
        return one(ops.raw(pkg, 'rule', 'return', need('method'), encIv(need('value')), ...common));
      }
      if (r[0] === 'rule' && r[1] === 'clear') return one(ops.raw(pkg, 'rule', 'clear', need('id')));
      if (r[0] === 'netrule' && r[1] === 'add') {
        const headers = (p.get('headers') || '').split('\n').map((h) => h.trim()).filter(Boolean);
        return one(ops.raw(pkg, 'net-rule', need('httpMethod'), encIv(need('pattern')), ...opt('--status', 'status'),
          ...headers.flatMap((h) => ['--header', encIv(h)]), ...(p.get('body') ? ['--body', encIv(p.get('body'))] : []), ...once()));
      }
      if (r[0] === 'netrule' && r[1] === 'clear') return one(ops.raw(pkg, 'net-rule', 'clear', need('id')));
      if (r[0] === 'bp' && r[1] === 'set') {
        return one(ops.raw(pkg, 'bp', 'set', need('method'), ...opt('--sig', 'sig'), ...opt('--line', 'line'),
          ...once(), ...(p.get('main') === '1' ? ['--main'] : []), ...opt('--timeout', 'timeoutSeconds'), ...opt('--if', 'condition')));
      }
      if (r[0] === 'bp' && r[1] === 'clear') return one(ops.raw(pkg, 'bp', 'clear', need('id')));
    }
    // retención de red: fijar una petición o gestionar reglas de captura por URL
    if (P && r[0] === 'netpin' && r.length === 1) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      const id = p.get('id'); if (!id) return { status: 400, error: 'falta id' };
      return one(ops.netPin(pkg, id, { session: sess, off: p.get('off') === '1' }));
    }
    if (P && r[0] === 'capturerule' && r.length === 1) {
      if (readOnly) return { status: 403, error: 'el panel está en modo solo lectura' };
      const action = p.get('action') === 'clear' ? 'clear' : 'add';
      return one(ops.netCaptureRule(pkg, { action, pattern: p.get('pattern') || undefined }));
    }
    return { status: 404, error: 'ruta desconocida' };
  } catch (e) {
    if (e instanceof InspectorError) return { status: e.code === 2 ? 400 : 502, error: e.message };
    throw e;
  }
}

function json(rs, status, body) {
  const b = Buffer.from(JSON.stringify(body));
  rs.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'content-length': b.length });
  rs.end(b);
}

async function ask(serial, verify, req) {
  if (verify) await verifyPeer(serial);
  return query(req.line, { serial, timeoutMs: req.timeoutMs });
}

/**
 * Levanta el panel web sobre el mismo socket del Inspector. El navegador hace polling de /api/*;
 * no guarda estado entre peticiones, así que refleja el socket tal cual (incluido el reintento por "ocupado").
 * Solo escucha en 127.0.0.1 y, con readOnly, rechaza las acciones (undo-all) con 403.
 */
/**
 * Defensa contra webs ajenas abiertas en el mismo navegador: Host debe ser el nuestro (frena DNS rebinding)
 * y los POST deben traer x-inspector (una web ajena no puede mandarla sin preflight CORS, que nunca aprobamos).
 */
export function trusted(method, headers, port) {
  if (!new Set([`127.0.0.1:${port}`, `localhost:${port}`]).has(headers.host)) return false;
  return method === 'GET' || headers['x-inspector'] === '1';
}

export function startWeb({ serial, device = { serial }, getSerial = async () => device.serial, readOnly = false, verify = true, recipes = null, port = 0, host = '127.0.0.1' } = {}) {
  const tools = new Map(webTools(readOnly).map((t) => [t.name, t]));
  let catalog = null; // JSON Schema de cada herramienta: se arma una vez, a la primera petición
  // ctx como el del MCP: device es el mismo objeto (inspector_device use cambia el dispositivo del panel y, dentro del MCP, el de la sesión)
  const ctx = {
    device, getSerial, readOnly, verify, recipes,
    ask: async (r) => { const s = r.serial ?? await getSerial(); if (verify) await verifyPeer(s); return query(r.line, { serial: s, timeoutMs: r.timeoutMs, body: r.body }); },
  };
  const server = http.createServer(async (rq, rs) => {
    try {
      if (!trusted(rq.method, rq.headers, server.address().port)) return json(rs, 403, { error: 'origen no permitido' });
      const u = new URL(rq.url, 'http://127.0.0.1');
      if (rq.method === 'GET' && (u.pathname === '/' || u.pathname === '/index.html')) {
        rs.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'content-length': PAGE.length, 'x-frame-options': 'DENY', 'content-security-policy': "frame-ancestors 'none'" });
        return rs.end(PAGE);
      }
      if (rq.method === 'GET' && u.pathname === '/api/tools') {
        catalog ??= [...tools.values()].map((t) => ({ name: t.name, title: t.title, description: t.description, act: !t.annotations?.readOnlyHint,
          schema: z.toJSONSchema(z.object(t.inputSchema), { unrepresentable: 'any' }) }));
        return json(rs, 200, { tools: catalog });
      }
      if (rq.method === 'POST' && u.pathname.startsWith('/api/tool/')) {
        const t = tools.get(u.pathname.slice('/api/tool/'.length));
        if (!t) return json(rs, 404, { error: 'herramienta desconocida' });
        let args; try { args = JSON.parse((await readBody(rq)) || '{}'); } catch (e) { return json(rs, 400, { error: e instanceof InspectorError ? e.message : 'el cuerpo no es JSON' }); }
        const v = z.object(t.inputSchema).safeParse(args);
        if (!v.success) return json(rs, 400, { error: z.prettifyError(v.error) });
        return json(rs, 200, (await t.run(v.data, ctx)) ?? {});
      }
      const serial = await getSerial(); // el MCP puede cambiar de dispositivo entre peticiones (la página no lo necesita)
      if (rq.method === 'GET' && u.pathname === '/api/shot') { // PNG binario de una instantánea (no es JSON)
        const id = u.searchParams.get('id');
        if (!/^[1-9][0-9]*$/.test(id || '')) return json(rs, 400, { error: 'id no válido' });
        const req = ops.raw(u.searchParams.get('pkg'), 'shot', id); // valida pkg
        if (verify) await verifyPeer(serial);
        const png = await query(req.line, { serial, timeoutMs: 20_000, raw: true });
        rs.writeHead(200, { 'content-type': 'image/png', 'content-length': png.length, 'cache-control': 'no-store' });
        return rs.end(png);
      }
      if (rq.method === 'GET' && u.pathname === '/api/config') return json(rs, 200, { readOnly });
      if (rq.method === 'GET' && u.pathname === '/api/device') { // foreground + procesos vivos vía adb (el flag `live` del Inspector queda obsoleto)
        const pkgs = (u.searchParams.get('pkgs') || '').split(',').map((s) => s.trim()).filter((s) => /^[\w.]+$/.test(s)).slice(0, 20);
        const out = { serial, foreground: '', alive: {} }; // serial: la página reinicia sesión y cachés si cambia
        try {
          const fg = await runAdb(['-s', serial, 'shell', 'dumpsys', 'activity', 'activities']);
          const m = fg.match(/m?ResumedActivity.*?\s([\w.]+)\/[\w.$]+/);
          out.foreground = m ? m[1] : '';
        } catch { /* sin foreground: se deja vacío */ }
        for (const pk of pkgs) { try { out.alive[pk] = /\d/.test(await runAdb(['-s', serial, 'shell', 'pidof', pk])); } catch { out.alive[pk] = false; } }
        return json(rs, 200, out);
      }
      if (u.pathname.startsWith('/api/')) {
        const routed = routeReq(rq.method, u.pathname, u.searchParams, { readOnly, recipes });
        if (routed.error) return json(rs, routed.status, { error: routed.error });
        if (routed.ops.length === 1 && routed.ops[0].key === null) {
          const req = routed.ops[0].req;
          const out = await ask(serial, verify, req);
          // detalle de red: si hay receta que case la URL, añade el cuerpo descifrado (decoded/decoder/error)
          return json(rs, 200, recipes?.length && req.line.startsWith('net-get ') ? applyDecoder(out, recipes, { maxBody: LIMITS.maxBody }) : out);
        }
        const out = {};
        for (const { key, req } of routed.ops) {
          try { out[key] = await ask(serial, verify, req); }
          catch (e) { out[key] = (e instanceof InspectorError && unavailableOf(e, req.line)) || { error: e instanceof InspectorError ? e.message : String(e?.message ?? e) }; }
        }
        return json(rs, 200, out);
      }
      json(rs, 404, { error: 'no encontrado' });
    } catch (e) {
      const status = e instanceof InspectorError ? (e.code === 2 ? 400 : 502) : 500;
      json(rs, status, { error: e instanceof InspectorError ? e.message : `error interno: ${e?.message ?? e}` });
    }
  });
  return new Promise((resolve, reject) => {
    server.once('error', (e) => reject(new Error(e.code === 'EADDRINUSE' ? `el puerto ${port} ya está en uso` : `no se pudo abrir el panel: ${e.message}`)));
    server.listen(port, host, () => resolve({
      server,
      port: server.address().port,
      close: () => new Promise((r) => { server.closeAllConnections?.(); server.close(() => r()); }),
    }));
  });
}
