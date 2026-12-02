export const LIMITS = { maxResponseBytes: 24 * 1024, maxText: 512, maxBody: 8 * 1024, traceDefault: 200, traceMax: 2000, uiNodes: 300, heapObjects: 50 };
export const MARK = '…[recortado]';

const size = (v) => Buffer.byteLength(JSON.stringify(v));

// Recorta cada texto (maxBody si la clave habla de un cuerpo) y devuelve el valor nuevo; st.cut = algo se recortó.
function trim(v, key, st) {
  if (typeof v === 'string') {
    const max = /body/i.test(key) ? LIMITS.maxBody : LIMITS.maxText;
    if (v.length <= max) return v;
    st.cut = true;
    return v.slice(0, max) + MARK;
  }
  if (Array.isArray(v)) return v.map((x) => trim(x, key, st));
  if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, trim(x, k, st)]));
  return v;
}

// La lista más larga del árbol: { owner, key, len } (owner[key] es el array).
function longest(v, best = { len: 1 }) {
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
  while (size(r) > LIMITS.maxResponseBytes) {
    const b = longest(r);
    if (!b.owner || b.key === null) break;
    const keep = Math.floor(b.len / 2);
    const kept = b.owner[b.key].slice(0, keep);
    b.owner[b.key] = kept;
    st.cut = true;
    // `next` se pagina con --after <seq>: si recortamos la página, la siguiente empieza tras el último evento conservado
    const last = kept.at(-1)?.seq;
    if (typeof last === 'number' && 'next' in b.owner) b.owner.next = last;
  }
  if (size(r) > LIMITS.maxResponseBytes) { // sin listas que recortar: se corta el JSON entero
    return { truncated: true, partial: JSON.stringify(r).slice(0, LIMITS.maxResponseBytes - 200) };
  }
  if (st.cut && r && typeof r === 'object' && !Array.isArray(r)) r.truncated = true;
  return r;
}
