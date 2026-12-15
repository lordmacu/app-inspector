import { open, writeFile, unlink, mkdir } from 'node:fs/promises';
import { realpathSync } from 'node:fs';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { quoteArg } from './quote.js';
import { InspectorError } from './transport.js';

// Cada operación arma la línea del socket de consultas: { line, timeoutMs? }.
export const PKG = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const build = (cmd, ...parts) => parts.flat().filter((p) => p !== undefined && p !== null && p !== false)
  .reduce((acc, p) => acc + ' ' + quoteArg(p), cmd);
const opt = (name, v) => (v === undefined || v === null ? [] : [`--${name}`, v]);
const req = (pkg) => {
  if (!PKG.test(pkg ?? '')) throw new InspectorError(`paquete no válido: ${pkg ?? '(falta)'}`, 2);
  return pkg;
};
const pidArg = (v) => (v === undefined || v === null ? v : String(v));
const line = (cmd, pkg, ...rest) => ({ line: build(cmd, req(pkg), ...rest) });

// Firma, condición, valor, patrón, cabecera y cuerpo de bp/rule/net-rule: el Inspector los lee con %XX (IV_TOKEN de
// QueryProtocol.kt); un byte UTF-8 fuera de ese alfabeto (o `%`) sin codificar da "pedido no válido".
export const encIv = (s) => (s === undefined || s === null ? s : [...Buffer.from(String(s), 'utf8')]
  .map((b) => (/[A-Za-z0-9._+:\/=,@$-]/.test(String.fromCharCode(b)) ? String.fromCharCode(b) : '%' + b.toString(16).toUpperCase().padStart(2, '0'))).join(''));

// Texto libre (find-value, heap-text, captures --text): el servidor solo acepta [A-Za-z0-9._+-] y %XX (TEXT_TOKEN).
export const enc = (s, keep) => [...Buffer.from(String(s), 'utf8')]
  .map((b) => (keep.test(String.fromCharCode(b)) ? String.fromCharCode(b) : '%' + b.toString(16).toUpperCase().padStart(2, '0'))).join('');
export const encText = (s) => enc(s, /[A-Za-z0-9._+-]/);
// Ids de estado (clase.campo, con `*` y `:` codificados): igual que decodeStateId del Inspector.
export const encStateId = (s) => enc(s, /[A-Za-z0-9._$+-]/);

// Texto de búsqueda ya codificado; un tope común para find-value y state search.
const searchText = (text) => {
  const t = encText(text);
  if (t.length > 300) throw new InspectorError('el texto es demasiado largo una vez codificado (máx. 300 caracteres codificados; con acentos o símbolos usa un texto más corto)', 2);
  return t;
};

/** `state search` sin coincidencias (y no recortada): apunta al heap, donde sí puede estar el valor. */
export const withSearchHint = (req, r) => (req.line.startsWith('state-search ') && r?.total === 0 && r.truncated === false
  ? { ...r, hint: 'no está en lo vigilado: busca en el heap con inspector_find_value where=heap (o inspector_heap_find)' } : r);

/** Parte heap recortada por plazo/máximo: cómo seguir (misma convención que state search: after = scannedTo). */
export const withHeapHint = (r, after = 0) => {
  if (r?.truncated !== true) return r;
  if (r.scannedTo > Number(after)) return { ...r, hint: `recorrido parcial del heap: sigue con after=${r.scannedTo} (inspector_find_value where=heap)` };
  // sin progreso: la página no pasó de after; repetir el mismo after volvería a dar lo mismo, así que se avisa en vez de invitar al bucle
  return { ...r, noProgress: true, hint: `no se pudo avanzar en el heap desde after=${after}: no repitas el mismo after (el recorrido no progresó); busca con un texto más específico` };
};

/** gomobile/Go: libgojni/libmg* o go.Seq/refnum en la respuesta => receta del oráculo de firma (informativo; no pisa un hint previo). */
export const withGoHint = (r, { readOnly = false } = {}) => (r && typeof r === 'object' && !r.hint && /libgojni|libmg[A-Za-z0-9_]*\.so|go\.Seq|incGoObjectRef|refnum/.test(JSON.stringify(r))
  ? { ...r, hint: readOnly ? 'la app carga Go (gomobile): si no ves la firma en hooks Java, puede estar en Go. En esta sesión no se puede llamar al wrapper Java (inspector_call no está disponible).' : 'la app carga Go (gomobile): si no ves la firma en hooks Java, puede estar en Go. Receta: inspector_heap_find de la clase wrapper Java (go.Seq / wrapper del módulo Go) → inspector_methods para elegir el método que devuelve String/byte[] → inspector_call sobre ese handle con los args vistos (necesita "Permitir llamar"; puede tocar contadores/refnum). Sirve de oráculo de firma en el dispositivo.' } : r);

/** Única detección de «esta versión no soporta/rechazó el pedido» (cruda `pedido no válido`, o ya traducida por CLI/MCP): {unavailable: motivo} o null. */
export const unavailableOf = (e, line = '') => {
  if (!(e instanceof InspectorError) || e.code !== 4) return null;
  if (e.message === 'pedido no válido') return { unavailable: `esta versión del Inspector no soporta o no acepta ${line.split(' ')[0]}` };
  return /^esta versión del Inspector no soporta /.test(e.message) ? { unavailable: e.message } : null;
};

// Solo get/methods/call/find-value tienen gramática propia; el resto va por `raw`.
export const ops = {
  apps: () => ({ line: 'apps' }),
  // Tokens tras el trace (el socket los acepta en cualquier orden; aquí el del daemon): [main], [procs=a,b], [nativetls=1], [webviewdbg=1], [memcap=<mod>], [late=1].
  launch: (pkg, { trace = false, main = false, nativeTls = false, webviewDbg = false, memcap, late = false, procs } = {}) => ({ ...line('launch', pkg, trace ? '1' : '0', main ? '1' : undefined, procs && `procs=${Array.isArray(procs) ? procs.join(',') : procs}`, nativeTls && 'nativetls=1', webviewDbg && 'webviewdbg=1', memcap && `memcap=${memcap}`, late && 'late=1'), timeoutMs: 120_000 }),
  reconnect: (pkg, pid) => ({ ...line('reconnect', pkg, String(pid)), timeoutMs: 120_000 }),
  // Solo lectura del data dir de la app (con root vía el daemon): prefs = lista o un XML parseado; readFile = bytes por rango.
  prefs: (pkg, name) => line('prefs', pkg, name),
  readFile: (pkg, path, o = {}) => line('read-file', pkg, encIv(path), opt('offset', o.offset), opt('len', o.len), opt('enc', o.enc)),
  // SQL de solo lectura sobre una BD del data dir, corrido EN EL DISPOSITIVO (SQLite de Android en el daemon): no se baja la BD.
  sqlite: (pkg, db, query, max) => ({ ...line('sqlite', pkg, encIv(db), encIv(query), opt('max', max)), timeoutMs: 20_000 }),
  screen: (pkg) => line('screen', pkg),
  ui: (pkg) => line('ui', pkg),
  // Toque por viewId o id del árbol `ui`; escribir texto (%XX) y/o una tecla. Necesitan «Permitir intervenir».
  uiTap: (pkg, { view, id, long } = {}) => line('ui-tap', pkg, opt('view', view), opt('id', id === undefined || id === null ? id : String(id)), long && '--long'),
  uiSwipe: (pkg, { view, id, dir, frac, from, to, dur } = {}) => line('ui-swipe', pkg,
    opt('view', view), opt('id', id === undefined || id === null ? id : String(id)), opt('dir', dir),
    opt('frac', frac === undefined || frac === null ? frac : String(frac)), opt('from', from), opt('to', to),
    opt('dur', dur === undefined || dur === null ? dur : String(dur))),
  uiInput: (pkg, { view, text, key } = {}) => line('ui-input', pkg, opt('view', view), opt('text', text === undefined || text === null ? text : encIv(text)), opt('key', key)),
  get: (pkg, target) => line('get', pkg, target),
  methods: (pkg, cls, o = {}) => line('methods', pkg, cls, o.inherited && '--inherited'),
  methodsLive: (pkg, o = {}) => line('methods-live', pkg, opt('after', o.after), opt('limit', o.limit)),
  traceSet: (pkg, o = {}) => line('trace-set', pkg, o.on === true && '--on', o.on === false && '--off', opt('include', o.include?.length ? o.include.join(',') : undefined), opt('exclude', o.exclude?.length ? o.exclude.join(',') : undefined)),
  modules: (pkg, o = {}) => line('modules', pkg, opt('pid', pidArg(o.pid)), o.procs && '--procs', o.regions && '--regions', o.all && '--all', opt('from', o.from), opt('to', o.to)),
  // `target` = `0xADDR` o `módulo+0xOFF`; len 1..65536 (el servidor lo valida de nuevo)
  nativeRead: (pkg, target, len, o = {}) => line('native-read', pkg, target, String(len), o.b64 && '--b64', opt('pid', pidArg(o.pid))),
  // Dex en memoria (agente: magic + cabecera valida); pagina con from = nextFrom.
  dexScan: (pkg, o = {}) => line('dex-scan', pkg, o.all && '--all', opt('from', o.from), opt('to', o.to), opt('max', o.max)),
  // Lee el trozo [offset, offset+len) de un handle (String/byte[]/char[]/arreglo primitivo); len 1..16384, enc text|hex|base64.
  read: (pkg, handle, { offset, len, enc } = {}) => {
    if (!/^\d+$/.test(String(handle ?? ''))) throw new InspectorError(`read: <handle> debe ser el número del objeto (recibí ${handle})`, 2);
    if (enc !== undefined && enc !== null && !['text', 'hex', 'base64'].includes(enc)) throw new InspectorError(`read: --enc debe ser text, hex o base64 (recibí ${enc})`, 2);
    return line('read', pkg, String(handle), opt('offset', offset), opt('len', len), opt('enc', enc));
  },
  // `pattern` ya va como hex, o como texto %XX si text; module opcional (acota el escaneo)
  nativeHwbp: (pkg, address, o = {}) => line('native-hwbp', pkg, address, opt('pid', pidArg(o.pid)), opt('type', o.type), opt('count', o.count), opt('timeout', o.timeoutMs), opt('len', o.len), opt('deref', o.deref), o.ret && '--ret', opt('stack', o.stack)),
  nativeHwbpWatch: (pkg, address, o = {}) => line('native-hwbp-watch', pkg, address, opt('pid', pidArg(o.pid)), opt('type', o.type), opt('count', o.count), opt('timeout', o.timeoutMs), opt('len', o.len), opt('deref', o.deref), o.ret && '--ret', o.follow && '--follow-threads', o.stop && '--stop', opt('filter', o.filter), opt('chain', o.chain), opt('stack', o.stack)),
  nativeHwbpPoll: (pkg, token) => line('native-hwbp-poll', pkg, opt('token', token)),
  nativeHwbpStop: (pkg, token) => line('native-hwbp-stop', pkg, opt('token', token)),
  // Reanuda (SIGCONT) un proceso congelado por --stop (freeze-on-hit).
  nativeHwbpResume: (pkg, o = {}) => line('native-hwbp-resume', pkg, opt('pid', pidArg(o.pid))),
  // El .pcap queda en el device (devicePath); el PC lo baja con pullDeviceFile.
  pcap: (pkg, o = {}) => line('pcap', pkg, opt('port', o.port), opt('host', o.host), opt('iface', o.iface), opt('seconds', o.seconds), opt('max', o.maxPkts)),
  // El .bin queda en el device (devicePath); el PC lo baja con pullDeviceFile.
  pdump: (pkg, address, length, o = {}) => line('pdump', pkg, address, String(length), opt('pid', pidArg(o.pid))),
  nativeFind: (pkg, pattern, o = {}) => line('native-find', pkg, pattern, o.text && '--text', opt('module', o.module), opt('max', o.max), opt('from', o.from), opt('to', o.to), opt('after', o.after), opt('pid', pidArg(o.pid))),
  // Bytes (representación DEX) de UNA clase viva; `cls` con puntos (com.foo.Bar) -> firma JNI Lcom/foo/Bar;. Responde {handle,total}.
  classDump: (pkg, cls, format) => {
    if (!/^[A-Za-z0-9_$.\-]{1,300}$/.test(cls ?? '')) throw new InspectorError(`class-dump: nombre de clase no válido (${cls}); usa com.foo.Bar`, 2);
    return line('class-dump', pkg, `L${cls.replace(/\./g, '/')};`, ...(format === 'listing' ? ['--format', 'listing'] : []));
  },
  // Enumera clases cargadas por interfaz (implements) o por retorno JNI (returns); inApp limita al classloader de la app.
  classes: (pkg, o = {}) => line('classes', pkg, opt('implements', o.implements), opt('returns', o.returns), opt('assignable-to', o.assignableTo), opt('declares', o.declares), opt('annotated', o.annotated), opt('name-contains', o.nameContains), o.all && '--all', o.inApp && '--in-app', opt('from', o.from), opt('max', o.max)),
  // Ganchos nativos: `loc` = patrón hex, `0xADDR` o `+0xOFF`; dump = `x0:32,...`. SET necesita «Permitir intervenir».
  nativeHookSet: (pkg, module, loc, { maxHits, dump, hw, allModules } = {}) =>
    line('native-hook', pkg, 'set', module, loc, opt('max-hits', maxHits), opt('dump', dump), hw && '--hw', allModules && '--all'),
  nativeHookList: (pkg) => line('native-hook', pkg, 'list'),
  nativeHookClear: (pkg, id) => line('native-hook', pkg, 'clear', String(id)),
  stateCurrent: (pkg, session = 'live') => line('state', pkg, String(session)),
  stateList: (pkg) => line('state', pkg, 'list'),
  // target `Clase.campo`/`Clase.*` (initial emite el valor inicial, full guarda el valor completo) o `Clase.método@return` (sig = firma JNI para sobrecargas).
  stateWatch: (pkg, target, { initial, sig, full } = {}) =>
    line('state', pkg, 'watch', encStateId(target), initial && '--initial', full && '--full', opt('sig', sig === undefined || sig === null ? undefined : encText(sig))),
  // Sirve por trozos el valor completo guardado del evento `seq` (limit 1..16384); total en la respuesta.
  stateValue: (pkg, seq, { session = 'live', offset, limit } = {}) => {
    if (!/^\d+$/.test(String(seq ?? ''))) throw new InspectorError(`state value: <seq> debe ser el número de evento (recibí ${seq})`, 2);
    return line('state-value', pkg, String(session), String(seq), opt('offset', offset), opt('limit', limit));
  },
  // hw (1/2/4/8 alineado) y poll (>=20 ms, por defecto 100 en el Inspector) son excluyentes; el rango lo valida quien lo recibe.
  stateWatchNative: (pkg, target, len, { hw, poll } = {}) => {
    if (hw && poll !== undefined && poll !== null) throw new InspectorError('--hw y --poll son excluyentes', 2);
    if (!/^[1-9][0-9]*$/.test(String(len ?? ''))) throw new InspectorError('watch-native necesita <len> (bytes)', 2);
    return line('state', pkg, 'watch-native', target, String(len), hw && '--hw', opt('poll', poll));
  },
  stateUnwatch: (pkg, id) => line('state', pkg, 'unwatch', encStateId(id)),
  stateFrameworks: (pkg, on) => line('state', pkg, 'frameworks', on ? 'on' : 'off'),
  // Fija (pin) o suelta (unpin) un handle de Memoria/API para que el GC no lo recolecte; `all` solo al soltar.
  pin: (pkg, ref, on = true) => {
    const n = String(ref).replace(/^#/, '');
    if (!on && n === 'all') return line('unpin', pkg, 'all');
    if (!/^[1-9]\d*$/.test(n)) throw new InspectorError(`${on ? 'pin' : 'unpin'}: el handle debe ser un número${on ? '' : ' o all'} (recibí ${ref})`, 2);
    return line(on ? 'pin' : 'unpin', pkg, encIv(n));
  },
  stateFromView: (pkg, { cls, watch } = {}) => line('state', pkg, 'from-view', opt('class', cls && encStateId(cls)), watch && '--watch'),
  stateOwner: (pkg, obj) => {
    const n = String(obj).replace(/^#/, '');
    if (!/^\d+$/.test(n)) throw new InspectorError(`owner: obj debe ser el número del objeto (recibí ${obj})`, 2);
    return line('referrers', pkg, encIv(n));
  },
  stateHistory: (pkg, id, { session = 'live', obj, after, limit } = {}) =>
    line('state-history', pkg, String(session), encStateId(id), opt('obj', obj), opt('after', after), opt('limit', limit)),
  // after = scannedTo de una respuesta recortada: sigue la búsqueda desde ahí
  stateSearch: (pkg, text, { session = 'live', ci, after, limit } = {}) => {
    if (Number(limit) > 500) throw new InspectorError('state search: limit máximo 500', 2);
    return line('state-search', pkg, String(session), searchText(text), ci && '--ci', opt('after', after), opt('limit', limit));
  },
  // Capturas: set = `capture` (REEMPLAZA la config de ese método); list = `captures`; get = `capture-get`. Misma gramática que QueryProtocol.kt.
  captureSet: (pkg, method, { sig, depth, this: t = true, args = true, ret = true, rate, off, stack = true } = {}) =>
    line('capture', pkg, method, opt('sig', sig === undefined ? sig : encText(sig)), opt('depth', depth), !t && '--no-this', !args && '--no-args', !ret && '--no-ret', opt('rate', rate), off && '--off', !stack && '--no-stack'),
  // Modo predicado (sin método): `capture <pkg> --returns <JNI> --in-app [--arm] [--from n] [--max n]`; sin --arm es dry-run.
  // Con `declares` en vez de `returns`: `--declares <método>` (todas las clases que lo declaran).
  capturePredicate: (pkg, { returns, declares, arm, from, max, stack = true } = {}) =>
    line('capture', pkg, declares !== undefined ? '--declares' : '--returns', declares !== undefined ? declares : returns, '--in-app', arm && '--arm', opt('from', from), opt('max', max), !stack && '--no-stack'),
  // Vacía las capturas guardadas (también las de predicado); los ganchos vivos siguen hasta relanzar.
  captureClear: (pkg) => line('capture', pkg, '--clear'),
  captureList: (pkg, { session = 'live', method, limit, text, before, after } = {}) => {
    if (before !== undefined && text === undefined) throw new InspectorError('captures: before solo se usa con text; sin texto pagina con after', 2);
    if (after !== undefined && text !== undefined) throw new InspectorError('captures: after no se combina con text; con texto pagina con before', 2);
    return line('captures', pkg, '--session', String(session), opt('method', method), opt('limit', limit), opt('text', text === undefined ? text : searchText(text)), opt('before', before), opt('after', after));
  },
  // Operaciones crypto agrupadas por instancia; method = Clase.método o varios separados por coma.
  captureOps: (pkg, { session = 'live', method, after, limit, bytes } = {}) =>
    line('capture-ops', pkg, '--session', String(session), opt('method', method), opt('after', after), opt('limit', limit), bytes && '--bytes'),
  captureGet: (pkg, id, session = 'live') => line('capture-get', pkg, String(id), '--session', String(session)),
  call: (pkg, method, argsJson = '[]', o = {}) => ({
    ...line('call', pkg, method, argsJson, opt('on', o.on), o.onNew && '--on-new', o.construct && '--construct',o.onMain && '--on-main', o.pin && '--pin', opt('timeout', o.timeout), opt('sig', o.sig), o.observe && '--observe'),
    timeoutMs: (Number(o.timeout ?? 5) + 10) * 1000, // timeout pedido + 10 s
  }),
  // `all` = origen + texto en el heap + capturas + estado (ruling a); los nombres de las partes son provisionales: lo no soportado sale como unavailable
  // Única fuente de la gramática de find-value (CLI, MCP y panel): sesión explícita y texto %XX (TEXT_TOKEN del servidor).
  // heapAfter = heap.scannedTo de una respuesta recortada: la parte heap sigue desde ahí
  findValue: (pkg, text, where = 'all', { session = 'live', heapMax = 50, heapAfter, captureLimit = 20, stateLimit = 20 } = {}) => {
    if (!['all', 'trace', 'heap', 'captures', 'state'].includes(where)) throw new InspectorError(`--where no válido: ${where}`, 2);
    if (heapAfter !== undefined && !/^\d+$/.test(String(heapAfter))) throw new InspectorError(`after no válido: ${heapAfter}`, 2);
    const t = searchText(text);
    const parts = {
      origin: line('find-value', pkg, String(session), t),
      heap: line('heap-text', pkg, t, '--max', String(heapMax), ...opt('after', heapAfter)),
      captures: line('captures', pkg, '--session', String(session), '--text', t, '--limit', String(captureLimit)),
      state: line('state-search', pkg, String(session), t, '--limit', String(stateLimit)),
    };
    if (where === 'all') return { parts };
    const k = where === 'trace' ? 'origin' : where;
    return { parts: { [k]: parts[k] } };
  },
  // Retención de red: fija una petición por id, o una regla de captura por patrón de URL (el patrón va %XX, IV_TOKEN).
  netPin: (pkg, id, { session = 'live', off } = {}) => {
    if (!/^[1-9]\d*$/.test(String(id ?? ''))) throw new InspectorError(`net-pin: el id debe ser un número (recibí ${id})`, 2);
    return line('net-pin', pkg, String(session), String(id), off && '--off');
  },
  netCaptureRule: (pkg, { action = 'add', pattern } = {}) => {
    if (action === 'list') return line('net-capture-rule', pkg, 'list');
    if (action === 'clear') return line('net-capture-rule', pkg, 'clear', pattern === undefined ? undefined : encIv(pattern));
    if (!pattern) throw new InspectorError('net-capture-rule add necesita un patrón de URL', 2);
    // un patrón exacto `list`/`clear` el servidor lo leería como el subcomando (clear borra TODAS las reglas): se codifica la primera letra (%6C/%63)
    const p = encIv(pattern);
    return line('net-capture-rule', pkg, p === 'list' || p === 'clear' ? '%' + p.charCodeAt(0).toString(16).toUpperCase() + p.slice(1) : p);
  },
  raw: (pkg, cmd, ...args) => {
    if (!/^[a-z][a-z0-9-]*$/.test(cmd ?? '')) throw new InspectorError(`comando no válido: ${cmd}`, 2);
    return line(cmd, pkg, ...args);
  },
};

/**
 * Vuelca TODOS los bytes de un handle a un archivo del PC: el bucle de lecturas por trozos lo hace el cliente, el
 * dispositivo solo sirve rangos. Devuelve {path, handle, total, sha256} SIN los bytes (no pasan por la respuesta).
 * Siempre en base64 (bytes crudos, sin pérdida); [outPath] se resuelve contra el cwd del usuario (su propia máquina).
 */
export async function readToFile(ask, pkg, handle, outPath, { chunk = 16384 } = {}) {
  if (!outPath) throw new InspectorError('read --out necesita la ruta del archivo', 2);
  const resolved = safeOutPath(outPath, 'read --out'); // defensa en profundidad: solo relativa dentro del cwd
  const hash = createHash('sha256');
  let fd;
  try { fd = await open(resolved, 'wx'); } // wx: no pisa archivos ni sigue un symlink final
  catch (e) { if (e?.code === 'EEXIST') throw new InspectorError(`ya existe ${resolved}: elige otra ruta (no se pisa)`, 2); throw e; }
  let ok = false;
  try {
    let off = 0, total = 0;
    for (;;) {
      const r = await ask(ops.read(pkg, handle, { offset: off, len: chunk, enc: 'base64' }));
      total = r.total ?? 0;
      const buf = Buffer.from(r.chunk ?? '', 'base64');
      if (buf.length) { await fd.write(buf); hash.update(buf); off += buf.length; }
      if (!r.more || buf.length === 0) break;
    }
    ok = true;
    return { path: resolved, handle: Number(handle), total, sha256: hash.digest('hex') };
  } finally {
    await fd.close();
    if (!ok) await unlink(resolved).catch(() => {}); // sin archivo parcial si la lectura falla
  }
}

/** FileHandle.write puede escribir menos de lo pedido (disco lleno): se repite con el resto o se falla. */
export async function writeAll(fd, buf) {
  for (let o = 0; o < buf.length;) {
    const { bytesWritten } = await fd.write(buf, o, buf.length - o);
    if (!bytesWritten) throw new InspectorError('dex-dump: escritura sin avance (¿disco lleno?)', 3);
    o += bytesWritten;
  }
}

/**
 * Contenedor DEX 041 (varios DEX lógicos seguidos): verifica CADA uno, avanzando por file_size EXACTO (como el cargador de Android).
 * Cada header debe llevar el magic completo `dex\n041\0`, header_size 0x78, endian_tag, container_size = largo del contenedor y
 * header_offset = su posición; el adler32 cubre [off+12, off+file_size). ok solo si los headers encadenan hasta terminar EXACTAMENTE
 * en container_size (un contenedor con datos compartidos tras el último DEX da false: falso negativo, nunca falso pase).
 */
export function containerChecksums(buf) {
  const magic = 'dex' + String.fromCharCode(10) + '041' + String.fromCharCode(0);
  let off = 0, n = 0;
  while (off < buf.length) {
    if (off + 0x78 > buf.length || buf.toString('latin1', off, off + 8) !== magic || buf.readUInt32LE(off + 36) !== 0x78
      || buf.readUInt32LE(off + 40) !== 0x12345678 || buf.readUInt32LE(off + 0x70) !== buf.length || buf.readUInt32LE(off + 0x74) !== off) return { ok: false, n };
    const fs = buf.readUInt32LE(off + 32);
    if (fs < 0x78 || off + fs > buf.length) return { ok: false, n };
    let a = 1, b = 0;
    for (let i = off + 12; i < off + fs; i++) { a = (a + buf[i]) % 65521; b = (b + a) % 65521; }
    if ((((b << 16) | a) >>> 0) !== buf.readUInt32LE(off + 8)) return { ok: false, n };
    n++;
    off += fs;
  }
  return { ok: n > 0 && off === buf.length, n };
}

/**
 * Baja los dex hallados en la memoria de la app a <outDir>/dex-<addrhex>.dex (el cliente hace el bucle de native-read
 * --b64 de 64 KiB; no pisa archivos, sin parcial si falla, sha256 de lo escrito). `list` solo lista. Topes por llamada:
 * 64 dex y 256 MiB. Devuelve {files:[{path?, address, size, version, checksumOk, sha256?, region}], skipped, truncated} sin bytes.
 */
export async function dexDump(ask, pkg, outDir, { all, from, to, list, maxBytes = 256 << 20 } = {}) {
  if (!list && !outDir) throw new InspectorError('dex-dump necesita --out <directorio> (o list)', 2);
  // safeOutPath valida el realpath del PADRE: se le pasa un archivo dentro de outDir para que valide outDir mismo (un symlink/junction a fuera se rechaza)
  const dir = list ? null : path.dirname(safeOutPath(path.join(outDir, 'dex-x.dex'), 'dex-dump --out'));
  const found = [];
  let truncated = false, cur = from;
  for (;;) {
    const r = await ask(ops.dexScan(pkg, { all, from: cur, to, max: 64 - found.length }));
    found.push(...(r.dex ?? []));
    if (!r.truncated) break;
    if (found.length >= 64) { truncated = true; break; }
    if (r.nextFrom === cur || (!r.dex?.length && r.scannedBytes === 0)) { truncated = true; break; } // sin avance: no se repite
    cur = r.nextFrom;
  }
  const files = [], skipped = [];
  if (list) return { files: found.map(({ address, size, version, checksumOk, region }) => ({ address, size, version, checksumOk, region })), skipped, truncated };
  await mkdir(dir, { recursive: true });
  safeOutPath(path.join(outDir, 'dex-x.dex'), 'dex-dump --out'); // de nuevo ya creado
  let total = 0;
  for (const d of found) {
    if (d.version === 0) { skipped.push({ address: d.address, reason: 'cdex' }); continue; }
    if (total + d.size > maxBytes) { truncated = true; break; }
    const file = path.join(dir, `dex-${BigInt(d.address).toString(16)}.dex`);
    let fd;
    try { fd = await open(file, 'wx'); }
    catch (e) { if (e?.code === 'EEXIST') { skipped.push({ address: d.address, reason: 'exists', path: file }); continue; } throw e; }
    const hash = createHash('sha256');
    let ok = false, head = null, fsize = 0, outcome = null;
    let verify = null; // 041: UN buffer preasignado (container_size) con lo ESCRITO, para verificar cada DEX lógico sin reabrir ni duplicar el pico
    let a = 1, b = 0; // adler32 de lo ESCRITO, de [12, file_size) del primer header
    try {
      const base = BigInt(d.address);
      // native-read exige que el trozo quepa en UN mapping: si uno cruza dos, se parte a la mitad hasta caer en el límite.
      // Solo ese error ("rango no legible") biseca; cualquier otro fallo (timeout, desconexión...) se propaga de inmediato.
      const readRange = async (off, len) => {
        try {
          const r = await ask(ops.nativeRead(pkg, '0x' + (base + BigInt(off)).toString(16), len, { b64: true }));
          const buf = Buffer.from(r.b64 ?? '', 'base64');
          if (buf.length !== len) throw new InspectorError(`dex-dump: lectura corta en ${d.address}+${off} (${buf.length} de ${len})`, 3);
          total += buf.length; // se cobra cada lectura recibida ANTES de devolverla: una mitad bajada cuenta aunque la otra falle
          return [buf];
        } catch (e) {
          if (!(e instanceof InspectorError) || !/rango no legible/i.test(e.message)) throw e;
          if (len <= 1) throw Object.assign(new Error(`rango ilegible en ${d.address}+${off}`), { unreadable: true });
          const h = len >> 1;
          return [...await readRange(off, h), ...await readRange(off + h, len - h)];
        }
      };
      try {
        for (let off = 0; off < d.size;) {
          const len = Math.min(65536, d.size - off);
          const buf = Buffer.concat(await readRange(off, len));
          if (off === 0) {
            head = buf;
            // el packer pudo liberar o reescribir la memoria entre el scan y la lectura: se comprueba antes de bajar el resto
            const sizeField = d.version >= 41 ? head.readUInt32LE(0x70) : head.readUInt32LE(32);
            // 041: mismos checks que el escáner (header_offset 0, file_size dentro del contenedor)
            const bad041 = d.version >= 41 && (head.readUInt32LE(0x74) !== 0 || head.readUInt32LE(32) < 0x78 || head.readUInt32LE(32) > d.size);
            if (bad041 || head.toString('latin1', 0, 8) !== 'dex' + String.fromCharCode(10) + '0' + d.version + String.fromCharCode(0) || sizeField !== d.size) { outcome = { reason: 'changed', changed: true }; break; }
            fsize = head.readUInt32LE(32);
          }
          await writeAll(fd, buf); hash.update(buf);
          if (d.version >= 41) { verify ??= Buffer.allocUnsafe(d.size); buf.copy(verify, off); }
          for (let i = Math.max(off, 12); i < Math.min(off + len, fsize); i++) { a = (a + buf[i - off]) % 65521; b = (b + a) % 65521; }
          off += len;
        }
      } catch (e) { if (!e?.unreadable) throw e; outcome = { reason: 'unreadable' }; } // un mapping desapareció: este candidato se salta, los demás siguen
      if (!outcome) ok = true;
    } finally {
      await fd.close();
      if (!ok) await unlink(file).catch(() => {});
    }
    if (outcome) { skipped.push({ address: d.address, ...outcome }); continue; }
    let checksumOk = fsize >= 12 && fsize <= d.size && (((b << 16) | a) >>> 0) === head.readUInt32LE(8); // de los bytes escritos, no del escaneo
    let logicalDexes;
    if (d.version >= 41) ({ ok: checksumOk, n: logicalDexes } = containerChecksums(verify)); // cada DEX lógico del contenedor
    files.push({ path: file, address: d.address, size: d.size, version: d.version, checksumOk, ...(logicalDexes !== undefined ? { logicalDexes } : {}), sha256: hash.digest('hex'), region: d.region });
  }
  return { files, skipped, truncated };
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const sessList = (r) => (Array.isArray(r) ? r : r?.sessions ?? []);

/**
 * launch + espera opcional: tras la respuesta ("starting") sondea `sessions <pkg>` cada pollMs hasta que haya una sesión
 * sin cerrar (endedAt null) con id mayor que las previas al launch (el id evita comparar relojes PC/dispositivo).
 * Sin waitSeconds devuelve solo la respuesta del launch. Error (código 3) si vence el plazo.
 */
export async function launchAndWait(ask, pkg, o = {}, waitSeconds, pollMs = 500) {
  if (waitSeconds === undefined || waitSeconds === null) return ask(ops.launch(pkg, o));
  const maxId = (r) => Math.max(0, ...sessList(r).map((s) => Number(s.id) || 0));
  const base = await ask(ops.raw(pkg, 'sessions')).then(maxId, () => 0); // sin sesiones previas el servidor responde err
  const reply = await ask(ops.launch(pkg, o));
  const deadline = Date.now() + waitSeconds * 1000;
  let last = 'no apareció ninguna sesión nueva';
  for (;;) {
    try {
      const all = sessList(await ask(ops.raw(pkg, 'sessions')));
      const s = all.filter((x) => Number(x.id) > base && (x.endedAt ?? null) === null).sort((a, b) => b.id - a.id)[0];
      if (s) return { ...reply, ready: true, sessionId: s.id, pid: /pid[=:\s]*(\d+)/i.exec(s.name ?? '')?.[1] ? Number(/pid[=:\s]*(\d+)/i.exec(s.name)[1]) : null };
      if (all.length) last = `sesiones sin nueva viva (última id ${maxId(all)})`;
    } catch (e) { last = e.message; }
    if (Date.now() + pollMs > deadline) break;
    await sleep(pollMs);
  }
  throw new InspectorError(`la app no quedó grabando en ${waitSeconds}s: ${last}`, 3);
}

/**
 * Arma capturas y relanza en un paso (nunca `pm clear`: solo launch). 1) `capture --clear` si [reset]; 2) `capture set` de cada
 * spec, en orden, parando al primer error (sin relanzar); 3) launchAndWait; 4) repite cada set (idempotente) para leer el estado real.
 */
export async function armAndLaunch(ask, pkg, { captures, resetCaptures, launch = {}, waitSeconds } = {}) {
  const out = { steps: [], launched: false };
  if (resetCaptures) out.cleared = (await ask(ops.captureClear(pkg))).cleared;
  const set = (c) => ask(ops.captureSet(pkg, c.method, c));
  // config llena (outOfLimit) o método no planeable (reason): no queda armado; relanzar sería perder el gancho de arranque pedido
  const bad = (r) => (r.outOfLimit > 0 ? `config llena: ${r.outOfLimit} capturas fuera del tope` : r.reason ? String(r.reason) : null);
  const stepOf = (c, r) => ({ method: c.method, applied: r.applied, state: r.hooks?.[0]?.state ?? r.state, reason: r.reason });
  for (const c of captures) {
    try {
      const r = await set(c);
      const why = bad(r);
      out.steps.push(why ? { ...stepOf(c, r), error: why } : stepOf(c, r));
      if (why) return out;
    } catch (e) { out.steps.push({ method: c.method, error: e.message }); return out; }
  }
  const l = await launchAndWait(ask, pkg, launch, waitSeconds);
  out.launched = true;
  out.launch = { ready: l.ready ?? false, sessionId: l.sessionId ?? null, pid: l.pid ?? null };
  if (l.ready) for (const [i, c] of captures.entries()) { try { out.steps[i] = stepOf(c, await set(c)); } catch { /* se queda el estado de antes */ } }
  return out;
}

/** Ruta de salida segura (misma regla que `read --out`): relativa y dentro del cwd, sin absolutas ni `..` que se escapen. */
export function safeOutPath(outPath, label) {
  if (path.isAbsolute(outPath)) throw new InspectorError(`${label}: usa una ruta relativa dentro del directorio actual, no una absoluta`, 2);
  const cwd = path.resolve(process.cwd());
  const resolved = path.resolve(cwd, outPath);
  const base = cwd.endsWith(path.sep) ? cwd : cwd + path.sep; // cwd = raíz del disco ya termina en separador
  if (resolved !== cwd && !resolved.startsWith(base)) throw new InspectorError(`${label}: la ruta se sale del directorio actual (${outPath})`, 2);
  // un directorio intermedio symlink/junction puede sacar la escritura del cwd: el realpath del padre (el que exista) debe seguir bajo el del cwd
  let dir = path.dirname(resolved);
  for (;;) { try { dir = realpathSync(dir); break; } catch (e) { if (e?.code !== 'ENOENT' || dir === path.dirname(dir)) throw e; dir = path.dirname(dir); } }
  const realCwd = realpathSync(cwd);
  const realBase = realCwd.endsWith(path.sep) ? realCwd : realCwd + path.sep;
  if (dir !== realCwd && !dir.startsWith(realBase)) throw new InspectorError(`${label}: la ruta se sale del directorio actual por un enlace simbólico (${outPath})`, 2);
  return resolved;
}

/** Guarda [bytes] sin pisar nada: un archivo existente es un error claro. */
export async function writeNew(file, bytes) {
  try { await writeFile(file, bytes, { flag: 'wx' }); }
  catch (e) { if (e?.code === 'EEXIST') throw new InspectorError(`ya existe ${file}: elige otra ruta (no se pisa)`, 2); throw e; }
}
