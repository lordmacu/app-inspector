import crypto from 'node:crypto';

// Diff de N llamadas capturadas de un mismo método: empareja entry/return, tabla de valores y hipótesis de transform.
// Lógica pura: las lecturas (`captures`, `capture-get`) las inyecta quien llama (ops.js / tools.js).

/** Empareja filas entry/return por hilo (pila LIFO). Un entry sin return (o al revés) queda fuera y se cuenta. */
export function pairCalls(rows) {
  const stacks = new Map();
  const pairs = [];
  let unpaired = 0;
  for (const r of [...rows].sort((a, b) => a.id - b.id)) {
    const st = stacks.get(r.tid) ?? stacks.set(r.tid, []).get(r.tid);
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
  if (typeof root.bytes === 'string') return { type: 'byte[]', buf: Buffer.from(root.bytes, 'base64'), text: null };
  if (root.fields) {
    for (const f of Object.values(root.fields)) {
      const s = scalar(f);
      if (s.buf && (s.type === 'string' || s.type === 'byte[]')) return { ...s, type: root.class ?? s.type };
    }
  }
  return { type: root.class ?? 'object', buf: null, text: null };
}

const sha8 = (b) => crypto.createHash('sha256').update(b).digest('hex').slice(0, 8);
const toValue = (s) => (s.buf
  ? { type: s.type, len: s.buf.length, view: s.text !== null ? s.text.slice(0, 64) : s.buf.subarray(0, 32).toString('hex'), sha8: sha8(s.buf) }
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
  const argBuf = (c, i) => c.args[i]?.buf ?? null;
  const srcs = [];
  for (let i = 0; i < nargs; i++) srcs.push([`arg${i}`, (c) => argBuf(c, i)]);
  if (nargs > 1) srcs.push(['concat(args)', (c) => (c.args.every((a) => a?.buf) ? Buffer.concat(c.args.map((a) => a.buf)) : null)]);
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
    for (const c of calls) { const o = fn(c); if (o && c.ret.buf && enc(o).equals(c.ret.buf)) hits++; }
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
    const h = vals.map((v) => (v.buf ? v.buf.toString('hex') : null));
    const lens = vals.map((v) => v.buf?.length);
    return { constant: h.every((x) => x === h[0]), fixedLen: lens.every((l) => l === lens[0]) ? lens[0] ?? null : null };
  };
  const nargs = Math.max(0, ...calls.map((c) => c.args.length));
  const columns = { args: Array.from({ length: nargs }, (_, i) => col(calls.map((c) => c.args[i] ?? scalar(null)))), ret: col(calls.map((c) => c.ret)) };
  const retBufs = calls.map((c) => c.ret.buf);
  const ret = {};
  if (calls.length >= 2 && retBufs.every(Boolean)) {
    const { p, s } = common(retBufs);
    Object.assign(ret, { commonPrefix: p, commonSuffix: s, fixedLen: columns.ret.fixedLen });
    const deltas = [];
    for (let i = 0; i < nargs; i++) {
      const d = calls.map((c) => (c.args[i]?.buf ? c.ret.buf.length - c.args[i].buf.length : null));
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

/**
 * Orquesta la lectura: `list({after})` → { captures, next } (filas con id/tid/phase), `get(id)` → capture-get.
 * Toma hasta `limit` llamadas completas (más antiguas desde `after`) o las `ids` dadas (máx. 32 filas).
 */
export async function diffCaptures({ list, get, after = 0, limit = 8, ids }) {
  let rows = [];
  if (ids) rows = await Promise.all(ids.map(async (id) => { const g = await get(id); return { id, tid: g.tid, phase: g.phase, got: g }; }));
  else {
    let cursor = after;
    for (let guard = 0; guard < 20; guard++) {
      const page = await list({ after: cursor });
      rows.push(...(page.captures ?? []));
      if (!page.next || pairCalls(rows).pairs.length >= limit) break;
      cursor = page.next;
    }
  }
  const { pairs, unpaired } = pairCalls(rows);
  const chosen = pairs.slice(0, limit);
  const calls = [];
  for (const { entry, ret } of chosen) {
    const ge = entry.got ?? await get(entry.id);
    const gr = ret.got ?? await get(ret.id);
    const e = readCopies(ge), r = readCopies(gr);
    calls.push({ entryId: entry.id, returnId: ret.id, args: e.args, ret: r.ret, stack: e.stack });
  }
  return { calls: calls.length, unpaired, ...analyze(calls) };
}
