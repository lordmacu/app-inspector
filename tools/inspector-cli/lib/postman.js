// Convierte eventos `memcap` (claro HTTP/JSON que un cliente nativo movio por memcpy, ver agent/src/memcap.cpp) en una
// coleccion Postman v2.1. PURO: recibe los eventos ya grabados (events --category memcap, cada uno con dir req/resp y el
// texto en claro), NO toca el dispositivo. Espejo de tlsreconstruct.js / diff.js.
//
// Pareo request<->response: el claro memcap NO pasa por el reensamblador de `net`, asi que cada memcpy es un evento suelto.
// Patrones vistos en capturas reales (capturas reales, sesión 18):
//  - HTTP/1: el cliente manda VARIAS requests seguidas por un hilo y luego recibe sus responses EN ORDEN (4 REQ -> 4 RESP):
//    cola FIFO por tid (no "la ultima": eso dejaba 3 de cada 4 responses huerfanas).
//  - el mismo payload se memcpy-a 2-3 veces seguidas, a veces desde otro hilo: se descartan copias identicas recientes.
//  - envelopes del portal: la request y su response pueden ir por hilos distintos -> cola FIFO global, y la misma response
//    llega a la vez dentro del envelope ({status,headers,body}) y como cuerpo suelto ({"returnCode":...}): se cuenta una vez.
// Un cliente HTTP/2 que mueve solo un cuerpo que no se reconoce (JSON suelto) se cuenta en skipped.body y se omite.

// Hosts de analitica/telemetria: aunque el agente ya suelta P2P/stream, esto limpia lo que llega a la coleccion.
const ANALYTICS = /(^|\.)(umeng|crashlytics|googletagmanager|google-analytics|app-measurement|firebaseinstallations|facebook|doubleclick|sentry|bugly|appsflyer)\b/i;

const headersOf = (lines) => {
  const header = [];
  let host = '';
  for (const line of lines) {
    const i = line.indexOf(':');
    if (i <= 0) continue;
    const key = line.slice(0, i).trim(), value = line.slice(i + 1).trim();
    header.push({ key, value });
    if (key.toLowerCase() === 'host') host = value;
  }
  return { header, host };
};

const isJson = (s) => /^\s*[[{]/.test(s);
const rawBody = (s) => ({ mode: 'raw', raw: s, ...(isJson(s) ? { options: { raw: { language: 'json' } } } : {}) });

// Separa cabecera (hasta la primera linea en blanco) y cuerpo. first = indice tras la linea de peticion/estado.
const splitHead = (text, firstLineEnd) => {
  const sep = text.indexOf('\r\n\r\n', firstLineEnd) >= 0 ? text.indexOf('\r\n\r\n', firstLineEnd) : text.indexOf('\n\n', firstLineEnd);
  const headLines = text.slice(firstLineEnd, sep < 0 ? undefined : sep).split(/\r?\n/).filter(Boolean);
  const body = sep < 0 ? '' : text.slice(sep).replace(/^(\r\n\r\n|\n\n)/, '');
  return { headLines, body };
};

function parseReq(text) {
  const m = /^([A-Z]+) (\S+) HTTP\/\d\.\d\r?\n/.exec(text);
  if (!m) return null; // JSON suelto u otra cosa que no es una peticion HTTP/1 completa
  const { headLines, body } = splitHead(text, m[0].length - 1);
  const { header, host } = headersOf(headLines);
  return { method: m[1], target: m[2], host, header, body };
}

function parseResp(text) {
  const m = /^HTTP\/\d\.\d (\d{3})([^\r\n]*)\r?\n/.exec(text);
  if (!m) return null;
  const { headLines, body } = splitHead(text, m[0].length - 1);
  return { code: Number(m[1]), status: m[2].trim(), header: headersOf(headLines).header, body };
}

// target puede ser absoluto (http://host/path) u origin-form (/path). scheme: el claro no dice http/https; el portal va por
// TLS, asi que por defecto https. shortcut: scheme fijo; si capturas http plano (segmentos), pasa scheme:'http'.
function toUrl(scheme, host, target) {
  const raw = /^https?:\/\//i.test(target) ? target : `${scheme}://${host}${target.startsWith('/') ? '' : '/'}${target}`;
  let u;
  try { u = new URL(raw); } catch { return { raw }; }
  return {
    raw,
    protocol: u.protocol.replace(':', ''),
    host: u.hostname.split('.'),
    path: u.pathname.split('/').filter(Boolean),
    query: [...u.searchParams].map(([key, value]) => ({ key, value })),
  };
}

// Envelopes del portal (magis/ranger): el claro NO viene como HTTP/1 sino como JSON. El de bajada lleva status+headers+body
// DENTRO del JSON (descifrado). Se reconocen por forma, no por dir (el dir del agente marca el de bajada como req por ser JSON).
const isReqEnvelope = (o) => !!o && typeof o === 'object' && (o.portalCode !== undefined || o.apkVersion !== undefined);
const isRespEnvelope = (o) => !!o && typeof o === 'object' && o.status !== undefined && o.headers !== undefined;
// Cuerpo de respuesta del portal sin envelope (el claro ya descifrado): {"returnCode":..., "errorMessage":..., "data":...}.
const isPortalBody = (o) => !!o && typeof o === 'object' && !Array.isArray(o) && o.returnCode !== undefined;
// Copia = mismo claro a < DUP_NS del anterior identico. Medido en una captura real: las copias de un memcpy caen a < 500 us y las
// repeticiones legitimas (4 '200 OK' iguales a 4 requests) a varios ms: por contenido solo, se comian responses reales.
const DUP_WINDOW = 8, DUP_NS = 1_000_000;
const tryJson = (text) => { if (!isJson(text)) return null; try { return JSON.parse(text); } catch { return null; } };
const bodyStr = (b) => (b == null ? '' : typeof b === 'string' ? b : JSON.stringify(b));
// `o.headers` es un string CRLF ("content-type: ...\r\n..."): se parsea como cabeceras HTTP.
const envHeaders = (o) => headersOf(String(o.headers ?? '').split(/\r?\n/).filter(Boolean)).header;

/** Eventos memcap -> { collection (Postman v2.1), stats }. name = nombre de la coleccion; scheme = http|https (por defecto https). */
export function toPostman(events, { name = 'memcap', scheme = 'https' } = {}) {
  const item = [];
  // shortcut: un hilo con VARIAS conexiones a la vez (event loop P2P a varios *.peer) recibe en orden de llegada, no de
  // envio, y la FIFO puede cruzar parejas; memcap no trae id de conexion. Si hace falta, anclar por host/fd del hook.
  const pendingByTid = new Map(); // HTTP/1: tid -> cola FIFO de requests sin response
  const portalPending = [];       // envelopes del portal: cola FIFO global (req y resp en hilos distintos)
  const skipped = { body: 0, analytics: 0, unparsed: 0, respNoReq: 0, truncated: 0, dup: 0 };
  const recent = [], recentBodies = [];
  // sin ts (fromOps: cada op es una llamada real, no una copia) nunca es copia
  const isCopy = (arr, s, ts) => ts != null && arr.some((r) => r.s === s && Math.abs(ts - r.ts) < DUP_NS);
  const remember = (arr, s, ts) => { arr.push({ s, ts }); if (arr.length > DUP_WINDOW) arr.shift(); };
  // Saca la request mas vieja de la cola y le adjunta la response; false si no habia (p. ej. solo se capturo la bajada).
  const attach = (q, resp) => { const it = q?.shift(); if (!it) return false; resp.originalRequest = it.request; it.response.push(resp); return true; };
  const pushReq = (tid, it) => { item.push(it); if (!pendingByTid.has(tid)) pendingByTid.set(tid, []); pendingByTid.get(tid).push(it); };
  const mkResp = (code, status, header, body) => ({ name: `${code}${status ? ' ' + status : ''}`.trim() || 'response', status, code, header, body, _postman_previewlanguage: isJson(body) ? 'json' : 'text' });
  // Response del portal (envelope o cuerpo suelto): la misma bajada llega por las dos vias -> una sola vez.
  const portalResp = (resp, ts) => {
    if (isCopy(recentBodies, resp.body, ts)) { skipped.dup++; return; }
    remember(recentBodies, resp.body, ts);
    if (!attach(portalPending, resp)) {  // bajada sin request visible (solo se capturo el claro de respuesta): no perder la vista
      const ph = { method: 'GET', header: [], url: { raw: '{{portalBase}}' } };
      resp.originalRequest = ph;
      item.push({ name: `portal ${resp.code || resp.status} (sin request)`, request: ph, response: [resp] });
    }
  };
  for (const e of events ?? []) {
    const text = e.text ?? '';
    if (isCopy(recent, text, e.ts)) { skipped.dup++; continue; }  // copia del mismo memcpy (mismo u otro hilo)
    remember(recent, text, e.ts);
    // 1) HTTP/1 clasico (un cliente que arma texto HTTP/1 en claro).
    const req1 = parseReq(text);
    if (req1) {
      if (ANALYTICS.test(req1.host)) { skipped.analytics++; continue; }
      const pathForName = req1.target.replace(/^https?:\/\/[^/]+/, '') || '/';
      pushReq(e.tid, { name: `${req1.method} ${req1.host}${pathForName}`,
        request: { method: req1.method, header: req1.header, ...(req1.body ? { body: rawBody(req1.body) } : {}), url: toUrl(scheme, req1.host, req1.target) }, response: [] });
      continue;
    }
    if (/^HTTP\/\d/.test(text)) {
      const r = parseResp(text);
      if (!r) { skipped.unparsed++; continue; }
      if (!attach(pendingByTid.get(e.tid), mkResp(r.code, r.status, r.header, r.body))) skipped.respNoReq++;
      continue;
    }
    // 2) envelope del portal (HTTP/2: el claro viene como JSON suelto). Se clasifica por su forma, no por dir.
    const obj = tryJson(text);
    if (isRespEnvelope(obj)) { portalResp(mkResp(Number(obj.status) || 0, '', envHeaders(obj), bodyStr(obj.body)), e.ts); continue; }
    if (isReqEnvelope(obj)) {
      const it = { name: `POST ${obj.portalCode || obj.appId || 'portal'}`,
        request: { method: 'POST', header: [], body: rawBody(text), url: { raw: '{{portalBase}}' } }, response: [] };
      item.push(it); portalPending.push(it);
      continue;
    }
    // cuerpo suelto: sin envelope no hay codigo HTTP (0 = desconocido), el estado es el returnCode de la app
    if (isPortalBody(obj)) { portalResp(mkResp(0, `returnCode ${obj.returnCode}`, [], text), e.ts); continue; }
    // 3) nada reconocido: distinguir un envelope cortado por el tope de 16KB (util para el usuario) del ruido.
    if (isJson(text) && /"status"|"portalCode"|"apkVersion"|"headers"|"returnCode"/.test(text)) skipped.truncated++;
    else if (isJson(text)) skipped.body++;
    else skipped.unparsed++;
  }
  return {
    collection: { info: { name, schema: 'https://schema.getpostman.com/json/collection/v2.1.0/collection.json' }, item },
    stats: { requests: item.length, withResponse: item.filter((i) => i.response.length).length, skipped },
  };
}

// Solo el lado en claro (JSON/HTTP) de un op; el lado cifrado es binario y no interesa.
const looksClear = (t) => /^\s*[[{]/.test(t) || /^HTTP\/\d/.test(t) || /^[A-Z]+ \S+ HTTP\//.test(t);

/**
 * Fuente ALTERNA a memcap: convierte los ops de `capture-ops --bytes` (crypto) en pseudo-eventos {tid,text} con el claro
 * descifrado por el propio Cipher — robusto frente al truncado de memcap (el claro sale entero del op, no del memcpy).
 * De cada op toma input y/o output que sean texto en claro (request-envelope del cifrado, response-envelope del descifrado);
 * el orden por id hace que el request caiga antes que su response. Alimenta toPostman igual que los eventos memcap.
 */
export function fromOps(ops) {
  const out = [];
  for (const op of [...(ops ?? [])].sort((a, b) => (a.id ?? 0) - (b.id ?? 0)))
    for (const side of [op.input, op.output]) {
      if (!side || typeof side.bytes !== 'string') continue;
      const text = Buffer.from(side.bytes, 'base64').toString('utf8');
      if (looksClear(text)) out.push({ tid: op.tid, text });
    }
  return out;
}
