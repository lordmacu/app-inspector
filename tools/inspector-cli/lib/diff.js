import crypto from 'node:crypto';
import { InspectorError } from './transport.js';

// Diff de N llamadas capturadas de un mismo método: empareja entry/return, tabla de valores y hipótesis de transform.
// Lógica pura: las lecturas (`captures`, `capture-get`) las inyecta quien llama (ops.js / tools.js).

/** Empareja filas entry/return por hilo (pila LIFO). Un entry sin return (o al revés) queda fuera y se cuenta. */
export function pairCalls(rows) {
  const stacks = new Map(); // por hilo + método + firma: sobrecargas y métodos distintos no se emparejan entre sí
  const pairs = [];
  let unpaired = 0;
  for (const r of [...rows].sort((a, b) => a.id - b.id)) {
    const k = `${r.tid}|${r.method}|${r.sig}`;
    const st = stacks.get(k) ?? stacks.set(k, []).get(k);
    if (r.phase === 'entry') st.push(r);
    else if (st.length) pairs.push({ entry: st.pop(), ret: r });
    else unpaired++;
  }
  for (const st of stacks.values()) unpaired += st.length;
  return { pairs: pairs.sort((a, b) => a.entry.id - b.entry.id), unpaired };
}

// Un String copiado puede venir como texto suelto, como {bytes} o como nodo java.lang.String con campos: se busca lo legible.
function scalar(root) {
  if (root === null || root === undefined) return { type: 'null', buf: null, text: null };
  if (typeof root === 'string') return { type: 'string', buf: Buffer.from(root, 'utf8'), text: root };
  if (typeof root === 'number' || typeof root === 'boolean') return { type: typeof root, buf: Buffer.from(String(root)), text: String(root) };
  if (typeof root.bytes === 'string') {
    const buf = Buffer.from(root.bytes, 'base64');
    // byte[] recortado por la captura: es un prefijo, no el valor; fuera de la igualdad exacta y de las hipótesis
    return { type: 'byte[]', buf, text: null, incomplete: root.truncated === true || (root.totalLen ?? buf.length) > buf.length, totalLen: root.totalLen };
  }
  if (root.fields) {
    for (const f of Object.values(root.fields)) {
      const s = scalar(f);
      if (s.buf && (s.type === 'string' || s.type === 'byte[]')) return { ...s, type: root.class ?? s.type };
    }
  }
  return { type: root.class ?? 'object', buf: null, text: null };
}

const sha8 = (b) => crypto.createHash('sha256').update(b).digest('hex').slice(0, 8);
const full = (s) => (s?.incomplete ? null : s?.buf ?? null);
const toValue = (s) => (s.buf
  ? { type: s.type, len: s.buf.length, view: s.text !== null ? s.text.slice(0, 64) : s.buf.subarray(0, 32).toString('hex'), sha8: sha8(s.buf), ...(s.incomplete ? { incomplete: true, totalLen: s.totalLen } : {}) }
  : { type: s.type, len: null, view: null, sha8: null });

/** `get` de una captura → { this?, args:[scalar], ret:scalar } (los pasos son this, arg0.., ret). */
export function readCopies(got) {
  const out = { args: [], ret: scalar(null), stack: Array.isArray(got.stack) ? got.stack : null };
  for (const c of got.copies ?? []) {
    if (c.step === 'ret') out.ret = scalar(c.root);
    else if (/^arg\d+$/.test(c.step)) out.args[Number(c.step.slice(3))] = scalar(c.root);
  }
  return out;
}

const ENC = {
  raw: (b) => b,
  hex: (b) => Buffer.from(b.toString('hex')),
  HEX: (b) => Buffer.from(b.toString('hex').toUpperCase()),
  base64: (b) => Buffer.from(b.toString('base64')),
  base64url: (b) => Buffer.from(b.toString('base64url')),
};
const HASH = ['md5', 'sha1', 'sha256', 'sha512'];

/** Hipótesis f(arg) y hmac(arg, clave=otro arg) × codificaciones; solo las que aciertan en TODOS los pares. */
export function hypotheses(calls) {
  const n = calls.length;
  const nargs = Math.min(...calls.map((c) => c.args.length));
  const cands = []; // { name, fn(call) -> Buffer|null }
  const argBuf = (c, i) => full(c.args[i]);
  const srcs = [];
  for (let i = 0; i < nargs; i++) srcs.push([`arg${i}`, (c) => argBuf(c, i)]);
  if (nargs > 1) srcs.push(['concat(args)', (c) => { const bs = Array.from(c.args, full); return bs.every(Boolean) ? Buffer.concat(bs) : null; }]);
  for (const [sn, get] of srcs) {
    cands.push([sn, get]);
    for (const h of HASH) cands.push([`${h}(${sn})`, (c) => { const b = get(c); return b && crypto.createHash(h).update(b).digest(); }]);
  }
  for (const h of ['sha1', 'sha256'])
    for (let i = 0; i < nargs; i++) for (let j = 0; j < nargs; j++) if (i !== j)
      cands.push([`hmac-${h}(arg${i}, key=arg${j})`, (c) => { const d = argBuf(c, i), k = argBuf(c, j); return d && k && crypto.createHmac(h, k).update(d).digest(); }]);
  const matches = [];
  for (const [name, fn] of cands) for (const [en, enc] of Object.entries(ENC)) {
    let hits = 0;
    for (const c of calls) { const o = fn(c); if (o && full(c.ret) && enc(o).equals(c.ret.buf)) hits++; }
    if (hits === n && n > 0) matches.push({ fn: en === 'raw' ? name : `${en}(${name})`, hits: `${hits}/${n}` });
  }
  return matches;
}

const common = (bufs) => {
  let p = 0;
  while (bufs.every((b) => b.length > p && b[p] === bufs[0][p])) p++;
  let s = 0;
  while (bufs.every((b) => b.length > s + p && b[b.length - 1 - s] === bufs[0][bufs[0].length - 1 - s])) s++;
  return { p, s };
};

/** calls = [{entryId, returnId, args:[scalar], ret:scalar, stack}] → { table, columns, ret, matches, hint, callers }. */
export function analyze(calls) {
  const table = calls.map((c) => ({ entryId: c.entryId, returnId: c.returnId, args: c.args.map(toValue), ret: toValue(c.ret) }));
  const col = (vals) => {
    const h = vals.map((v) => (full(v) ? v.buf.toString('hex') : null));
    const lens = vals.map((v) => v.buf?.length);
    const inc = vals.some((v) => v?.incomplete);
    // un valor incompleto nunca prueba igualdad; la longitud real es totalLen, no la del prefijo
    return { constant: !inc && h.every((x) => x === h[0]), fixedLen: !inc && lens.every((l) => l === lens[0]) ? lens[0] ?? null : null, ...(inc ? { incomplete: true } : {}) };
  };
  const nargs = Math.max(0, ...calls.map((c) => c.args.length));
  const columns = { args: Array.from({ length: nargs }, (_, i) => col(calls.map((c) => c.args[i] ?? scalar(null)))), ret: col(calls.map((c) => c.ret)) };
  const retBufs = calls.map((c) => full(c.ret));
  const ret = {};
  if (calls.length >= 2 && retBufs.every(Boolean)) {
    const { p, s } = common(retBufs);
    Object.assign(ret, { commonPrefix: p, commonSuffix: s, fixedLen: columns.ret.fixedLen });
    const deltas = [];
    for (let i = 0; i < nargs; i++) {
      const d = calls.map((c) => (full(c.args[i]) ? c.ret.buf.length - c.args[i].buf.length : null));
      if (d.every((x) => x !== null && x === d[0])) deltas.push({ arg: i, delta: d[0] });
    }
    if (deltas.length) ret.lenMinusArg = deltas;
  }
  const matches = calls.length && retBufs.every(Boolean) ? hypotheses(calls) : [];
  const out = { table, columns, ret, matches };
  if (!matches.length) out.hint = 'ninguna hipótesis simple acierta: la clave puede estar fuera de los args; captura javax.crypto.Mac.init/update/doFinal (o MessageDigest.digest) para ver clave y datos';
  const frames = [];
  for (const c of calls) for (const f of c.stack ?? []) if (typeof f === 'string' && !/^(java|javax|android|androidx|dalvik|libcore|kotlin|kotlinx|com\.android)\./.test(f) && !frames.includes(f)) frames.push(f);
  if (frames.length) out.callers = frames.slice(0, 5);
  return out;
}

const gkey = (p) => `${p.entry.sig}|${p.entry.method}`;
const biggest = (pairs) => {
  const c = new Map();
  for (const p of pairs) c.set(gkey(p), (c.get(gkey(p)) ?? 0) + 1);
  return Math.max(0, ...c.values());
};

const notVerifiable = (method, hooks) => new InspectorError(`capture diff: no se puede verificar a qué clase pertenece el gancho ${[...hooks].join(', ')} de ${method} (hay otra clase con el mismo nombre simple, o la config ya no existe); vuelve a armar la captura de la clase exacta`, 2);

/**
 * Orquesta la lectura: `list({after, limit?})` → { captures, next, unverifiedHooks? } (filas con id/tid/phase/method/sig; el servidor
 * filtra por `method` y marca en `unverifiedHooks` los ganchos que NO puede atribuir a esa clase), `get(id)` → capture-get.
 * INVARIANTE: un gancho no verificable nunca se adjudica: si solo hay de esos (o se piden ids suyos) es error, no se elige en silencio.
 * Toma hasta `limit` llamadas completas de UN grupo (firma + gancho verificado, el más frecuente; pagina hasta que un grupo llegue al
 * límite) o las `ids` dadas (máx. 32 filas), cada una comprobada con una consulta de 1 fila. Todo secuencial.
 */
export async function diffCaptures({ list, get, method, after = 0, limit = 8, ids }) {
  let rows = [];
  const unverified = new Set();
  const note = (page) => { for (const h of page?.unverifiedHooks ?? []) unverified.add(h); return page; };
  if (ids) {
    for (const id of ids) {
      // pertenencia por id (una consulta de 1 fila desde id-1 con el filtro exacto del servidor): no depende de cuántas filas hay entre ids
      const one = note(await list({ after: id - 1, limit: 1 }));
      if (one.captures?.[0]?.id !== id) throw new InspectorError(`capture diff: la captura ${id} no es de ${method} según el Inspector (o no existe en esa sesión)`, 2);
      if (unverified.has(one.captures[0].method)) throw notVerifiable(method, [one.captures[0].method]);
      const g = await get(id);
      rows.push({ id, tid: g.tid, phase: g.phase, method: g.method, sig: g.sig, got: g });
    }
  } else {
    let cursor = after;
    for (let guard = 0; guard < 20; guard++) {
      const page = note(await list({ after: cursor }));
      rows.push(...(page.captures ?? []));
      const ok = pairCalls(rows).pairs.filter((p) => !unverified.has(p.entry.method));
      if (!page.next || biggest(ok) >= limit) break;
      cursor = page.next;
    }
  }
  const { pairs: all, unpaired } = pairCalls(rows);
  // los no verificables se recogen de las FILAS listadas, antes de emparejar: un rango sin par completo tampoco es un «0 llamadas» silencioso
  const bad = new Set(rows.filter((r) => unverified.has(r.method)).map((r) => r.method));
  const pairs = all.filter((p) => !unverified.has(p.entry.method));
  if (!pairs.length && bad.size) throw notVerifiable(method, bad);
  const byGroup = new Map();
  for (const p of pairs) byGroup.set(gkey(p), [...(byGroup.get(gkey(p)) ?? []), p]);
  const groups = [...byGroup.values()].sort((a, b) => b.length - a.length);
  const chosen = (groups[0] ?? []).slice(0, limit);
  const calls = [];
  for (const { entry, ret } of chosen) {
    const ge = entry.got ?? await get(entry.id);
    const gr = ret.got ?? await get(ret.id);
    const e = readCopies(ge), r = readCopies(gr);
    calls.push({ entryId: entry.id, returnId: ret.id, args: e.args, ret: r.ret, stack: e.stack });
  }
  const out = { calls: calls.length, unpaired, ...analyze(calls) };
  if (groups[0]) { out.sig = groups[0][0].entry.sig; out.hook = groups[0][0].entry.method; }
  const same = groups.slice(1).filter((g) => g[0].entry.sig === out.sig);
  const sigs = new Map();
  for (const g of groups.slice(1)) if (g[0].entry.sig !== out.sig) sigs.set(g[0].entry.sig, (sigs.get(g[0].entry.sig) ?? 0) + g.length);
  if (sigs.size) out.otherSigs = [...sigs].map(([sig, calls]) => ({ sig, calls }));
  if (same.length) out.otherHooks = same.map((g) => ({ hook: g[0].entry.method, calls: g.length })); // otros ganchos VERIFICADOS del mismo método
  if (bad.size) out.unverifiedHooks = [...bad]; // ignorados: no se pueden atribuir a esta clase
  return out;
}
