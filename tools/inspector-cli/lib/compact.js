export const LIMITS = { maxResponseBytes: 24 * 1024, maxText: 512, maxHeader: 4096, maxBody: 8 * 1024, traceDefault: 200, traceMax: 2000, uiNodes: 300, heapObjects: 50 };
export const MARK = '…[recortado]';

const DATA_KEYS = new Set(['chunk', 'data', 'base64', 'hex', 'ascii', 'bytes', 'sig']); // hex/ascii: native_read (length acotado en la herramienta)
const size = (v) => Buffer.byteLength(JSON.stringify(v));

// Recorta cada texto (maxBody si la clave habla de un cuerpo) y devuelve el valor nuevo; st.cut = algo se recortó.
function trim(v, key, st) {
  if (typeof v === 'string') {
    // datos de paginación (chunk de object/state, data de file, base64 de screenshot): cortarlos a 512 daría un trozo que el cliente pagina como completo; manda solo el tope total
    if (DATA_KEYS.has(key)) return v;
    // `value` (valor de cabecera en net/net-get, y de get/object/call) cabe hasta maxHeader: una cabecera entera (token, SPKI) no se clipa a 512
    // `decoded` (cuerpo descifrado de net-get) se trata como un cuerpo (maxBody), no como texto suelto
    const max = (/body/i.test(key) || key === 'decoded') ? LIMITS.maxBody : key === 'value' ? LIMITS.maxHeader : LIMITS.maxText;
    if (v.length <= max) return v;
    st.cut = true;
    return v.slice(0, max) + MARK;
  }
  if (Array.isArray(v)) return v.map((x) => trim(x, key, st));
  // el texto de inspector_help ({topic,text}) ya viene ajustado al tope total y no se clipa a maxText
  // el volcado nhook (hasta 16 KiB: registros + derefs) no se clipa a maxText: cortaría los escalares que siguen a un deref; manda el tope total
  if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, ((v.category === 'nhook' || typeof v.topic === 'string') && k === 'text' && typeof x === 'string') ? x : trim(x, k, st)]));
  return v;
}

// La lista más larga del árbol: { owner, key, len } (owner[key] es el array).
function longest(v, best = { len: 0 }) {
  if (Array.isArray(v)) v.forEach((x, i) => { if (v.length > best.len) Object.assign(best, { owner: v, key: null, len: v.length }); longest(x, best); });
  else if (v && typeof v === 'object') for (const [k, x] of Object.entries(v)) {
    if (Array.isArray(x) && x.length > best.len) Object.assign(best, { owner: v, key: k, len: x.length });
    longest(x, best);
  }
  return best;
}

/** Recorta textos y la lista más larga hasta caber en maxResponseBytes; marca `truncated` y deja `next` apuntando a lo último conservado. */
export function compact(result) {
  const st = { cut: false };
  const r = trim(result, '', st);
  const isObj = r && typeof r === 'object' && !Array.isArray(r);
  if (st.cut && isObj) r.truncated = true; // se marca antes de medir: la marca cuenta dentro del tope
  while (size(r) > LIMITS.maxResponseBytes) {
    const b = longest(r);
    if (!b.owner || b.key === null) break;
    // red: el dispositivo da las últimas N (takeLast) y `net` no tiene after: se quedan las más nuevas y next (= la más nueva) no cambia
    const newest = b.key === 'requests';
    const half = Math.floor(b.len / 2);
    const dropped = b.owner[b.key];  // para el cursor de native-find: primer hit omitido
    b.owner[b.key] = newest ? (half ? b.owner[b.key].slice(-half) : []) : b.owner[b.key].slice(0, half);  // slice(-0) sería todo
    if (isObj) r.truncated = true;
    if (newest) continue;
    // al recortar la página, el cursor pasa al último ítem conservado, solo con un campo de su misma unidad:
    // next (trace/events/history = seq; capturas y red = id) y scannedTo de state search (= seq de la fila escaneada)
    const o = b.owner, kept = o[b.key].at(-1);
    const last = kept?.seq ?? kept?.id;
    if ('truncated' in o) o.truncated = true;
    if ('next' in o && typeof last === 'number') { o.next = last; if (typeof o.count === 'number') o.count = o[b.key].length; }
    if ('scannedTo' in o) {
      // heap-text: scannedTo cuenta objetos del heap y no equivale a ningún campo de los hits: no se puede reanudar tras recortar
      const firstOmitted = b.key === 'hits' ? dropped[Math.floor(dropped.length / 2)]?.address : undefined;
      if (o.scannedTo !== null && typeof firstOmitted === 'string' && /^0x[0-9a-f]+$/i.test(firstOmitted)) {
        // native-find: los hits van por dirección y `after` es inclusivo; reanudar en el primero omitido no salta ni repite
        o.scannedTo = firstOmitted;
      } else if (o.scannedTo === null && b.key === 'hits') {
        o.hint = 'respuesta recortada: faltan coincidencias; repite con un max menor';  // agente sin rango: no hay cursor y no se inventa uno (scannedTo sigue null)
      } else if (typeof kept?.seq === 'number') {
        // state search: total y first son del tramo (after, scannedTo]; al acortarlo se recalculan (sumarlos no cuenta dos veces)
        o.scannedTo = kept.seq;
        if (typeof o.total === 'number') o.total = o[b.key].length;
        if (Array.isArray(o.first) && o.first !== o[b.key]) o.first = o.first.filter((f) => typeof f?.seq === 'number' && f.seq <= kept.seq);
      } else { delete o.scannedTo; o.hint = b.key === 'classes' ? 'respuesta recortada: faltan clases; repite con un max menor' : 'respuesta recortada: faltan coincidencias y no se puede reanudar desde un punto; repite con un texto más específico'; }
    }
  }
  if (size(r) <= LIMITS.maxResponseBytes) return r;
  // sin listas que recortar: se corta el JSON por bytes hasta que el envoltorio (con sus escapes) quepa
  const buf = Buffer.from(JSON.stringify(r));
  let n = LIMITS.maxResponseBytes;
  for (;;) {
    const out = { truncated: true, partial: buf.subarray(0, n).toString('utf8') };
    const over = size(out) - LIMITS.maxResponseBytes;
    if (over <= 0) return out;
    n = Math.max(0, n - Math.ceil(over / 6)); // un byte puede escaparse hasta en 6 (\u00XX)
  }
}
