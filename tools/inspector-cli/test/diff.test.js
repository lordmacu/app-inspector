import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { pairCalls, diffCaptures, readCopies, hypotheses } from '../lib/diff.js';

const row = (id, tid, phase) => ({ id, tid, phase });
const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');

test('empareja entry/return por hilo con dos tids intercalados; un entry sin return queda fuera y se cuenta', () => {
  const { pairs, unpaired } = pairCalls([row(1, 10, 'entry'), row(2, 11, 'entry'), row(3, 11, 'return'), row(4, 10, 'return'), row(5, 10, 'entry')]);
  assert.deepEqual(pairs.map((p) => [p.entry.id, p.ret.id]), [[1, 4], [2, 3]]);
  assert.equal(unpaired, 1);
});

// get falso: entry id impar con arg0 = texto, return par con ret = f(texto)
const fake = (inputs, f, extra = {}) => {
  const rows = [], got = {};
  inputs.forEach((s, i) => {
    const e = 2 * i + 1, r = 2 * i + 2;
    rows.push(row(e, 1, 'entry'), row(r, 1, 'return'));
    got[e] = { id: e, tid: 1, phase: 'entry', copies: [{ step: 'this', root: { class: 'x.F' } }, { step: 'arg0', root: s }] };
    got[r] = { id: r, tid: 1, phase: 'return', copies: [{ step: 'ret', root: f(s) }], ...extra };
  });
  return { list: async () => ({ captures: rows, next: null }), get: async (id) => got[id] };
};

test('hex(sha256(arg0)) acierta 3/3 y se informa la tabla', async () => {
  const r = await diffCaptures(fake(['uno', 'dos', 'tres'], sha));
  assert.equal(r.calls, 3);
  assert.ok(r.matches.some((m) => m.fn === 'hex(sha256(arg0))' && m.hits === '3/3'));
  assert.equal(r.table[0].args[0].view, 'uno');
  assert.equal(r.table[0].ret.len, 64);
  assert.equal(r.columns.ret.fixedLen, 64);
});

test('retorno con prefijo común y delta de longitud constante', async () => {
  const r = await diffCaptures(fake(['aaa', 'bbb', 'ccc'], (s) => 'tk-' + s + '!'));
  assert.equal(r.ret.commonPrefix, 3);
  assert.equal(r.ret.commonSuffix, 1);
  assert.deepEqual(r.ret.lenMinusArg, [{ arg: 0, delta: 4 }]);
  assert.equal(r.matches.length, 0);
  assert.match(r.hint, /Mac/);
});

test('bytes al azar no dan falsos positivos', async () => {
  const r = await diffCaptures(fake(['uno', 'dos', 'tres'], () => ({ bytes: crypto.randomBytes(32).toString('base64') })));
  assert.deepEqual(r.matches, []);
});

test('HMAC con otro arg como clave y callers de la app desde stack', async () => {
  const inputs = [['m1', 'k1'], ['m2', 'k2']];
  const rows = [], got = {};
  inputs.forEach(([m, k], i) => {
    const e = 2 * i + 1, r = e + 1;
    rows.push(row(e, 1, 'entry'), row(r, 1, 'return'));
    got[e] = { tid: 1, phase: 'entry', stack: ['java.lang.Thread.x', 'com.app.Net.sign'], copies: [{ step: 'arg0', root: m }, { step: 'arg1', root: k }] };
    got[r] = { tid: 1, phase: 'return', copies: [{ step: 'ret', root: crypto.createHmac('sha256', k).update(m).digest('hex') }] };
  });
  const r = await diffCaptures({ list: async () => ({ captures: rows }), get: async (id) => got[id] });
  assert.ok(r.matches.some((x) => x.fn === 'hex(hmac-sha256(arg0, key=arg1))'));
  assert.deepEqual(r.callers, ['com.app.Net.sign']);
});

// listado «del servidor»: filas con id > after, máx. limit (como `captures --after --limit`)
const serverList = (rows) => async ({ after, limit = 200 }) => ({ captures: rows.filter((r) => r.id > after).slice(0, limit), next: null });

test('ids explícitos: cada id se comprueba con una consulta de 1 fila; no depende de la distancia entre ids', async () => {
  const f = fake(['uno', 'dos'], sha);
  const get = async (id) => ({ ...(await f.get(id)), method: 'cap.F.firmar', sig: '(S)S' });
  const calls = [];
  const rows = (await f.list()).captures;
  const list = async (o) => { calls.push(o); return serverList(rows)(o); };
  const r = await diffCaptures({ get, list, method: 'x.F.firmar', ids: [1, 2, 3, 4] });
  assert.equal(r.calls, 2);
  assert.ok(calls.every((c) => c.limit === 1) && calls.length === 4);
  // el servidor no lista ese id para el método (otro gancho, aunque case por prefijo): error de uso, no un diff «exitoso»
  const filtered = rows.filter((x) => x.id > 2); // 1 y 2 no son de este gancho
  await assert.rejects(diffCaptures({ get, list: serverList(filtered), method: 'b.F.firmar', ids: [1, 2] }), /no es de b\.F\.firmar/);
  // ids muy separados (más filas que casan entre medias que cualquier paginado): se validan igual
  const far = [{ id: 1, tid: 1, phase: 'entry' }, { id: 2, tid: 1, phase: 'return' }, { id: 50_000, tid: 1, phase: 'entry' }, { id: 50_001, tid: 1, phase: 'return' }];
  const got = { 1: { tid: 1, phase: 'entry', method: 'cap.F.m', sig: 's', copies: [] }, 2: { tid: 1, phase: 'return', method: 'cap.F.m', sig: 's', copies: [] },
    50000: { tid: 1, phase: 'entry', method: 'cap.F.m', sig: 's', copies: [] }, 50001: { tid: 1, phase: 'return', method: 'cap.F.m', sig: 's', copies: [] } };
  const rf = await diffCaptures({ get: async (id) => got[id], list: serverList(far), method: 'x.F.m', ids: [1, 2, 50_000, 50_001] });
  assert.equal(rf.calls, 2);
});

test('varios ganchos que observan el mismo método: se toman las muestras de UNO y se informa el otro', async () => {
  const rows = [row(1, 1, 'entry'), row(2, 1, 'return'), row(3, 1, 'entry'), row(4, 1, 'return'), row(5, 1, 'entry'), row(6, 1, 'return')]
    .map((r) => ({ ...r, method: r.id <= 4 ? 'cap.T.read' : 'cap.T.read_aaaaaa', sig: '(S)S' }));
  const got = Object.fromEntries(rows.map((r) => [r.id, { tid: 1, phase: r.phase, copies: [] }]));
  const out = await diffCaptures({ list: async () => ({ captures: rows }), get: async (id) => got[id], method: 'a.T.read' });
  assert.equal(out.calls, 2);
  assert.deepEqual(out.otherHooks, [{ hook: 'cap.T.read_aaaaaa', calls: 1 }]);
});

test('INVARIANTE: ganchos no verificables por el servidor nunca se adjudican; se rechazan o se ignoran', async () => {
  const mk = (base, hook) => [row(base, 1, 'entry'), row(base + 1, 1, 'return')].map((r) => ({ ...r, method: hook, sig: '(S)S' }));
  const rows = [...mk(1, 'cap.Token.read_aaaaaa'), ...mk(3, 'cap.Token.read_bbbbbb'), ...mk(5, 'cap.Token.read_bbbbbb')];
  const got = Object.fromEntries(rows.map((r) => [r.id, { tid: 1, phase: r.phase, copies: [] }]));
  const get = async (id) => got[id];
  // dos ganchos de dos clases, ninguno verificable (p. ej. tras --clear): error, no «el que tenga más llamadas»
  const both = { captures: rows, next: null, unverifiedHooks: ['cap.Token.read_aaaaaa', 'cap.Token.read_bbbbbb'] };
  await assert.rejects(diffCaptures({ list: async () => both, get, method: 'a.Token.read' }), /no se puede verificar/);
  // si uno sí está verificado, se usa solo ese y el otro se informa como ignorado
  const one = { captures: rows, next: null, unverifiedHooks: ['cap.Token.read_bbbbbb'] };
  const r = await diffCaptures({ list: async () => one, get, method: 'a.Token.read' });
  assert.equal(r.calls, 1);
  assert.equal(r.hook, 'cap.Token.read_aaaaaa');
  assert.deepEqual(r.unverifiedHooks, ['cap.Token.read_bbbbbb']);
  // ids explícitos de un gancho no verificable: error
  await assert.rejects(diffCaptures({ get, method: 'a.Token.read', ids: [3, 4],
    list: async ({ after }) => ({ captures: rows.filter((x) => x.id > after).slice(0, 1), next: null, unverifiedHooks: ['cap.Token.read_bbbbbb'] }) }), /no se puede verificar/);
});

test('un rango con solo filas de un gancho no verificable y sin par completo da error de propiedad, no 0 llamadas OK', async () => {
  const rows = [{ ...row(2, 1, 'return'), method: 'cap.Token.read', sig: '(S)S' }]; // --after dejó solo un return
  const list = async () => ({ captures: rows, next: null, unverifiedHooks: ['cap.Token.read'] });
  await assert.rejects(diffCaptures({ list, get: async () => ({}), method: 'b.Token.read' }), /no se puede verificar/);
  // sin marca de no verificable, el mismo rango sí es un diff vacío normal
  const ok = await diffCaptures({ list: async () => ({ captures: rows, next: null }), get: async () => ({}), method: 'b.Token.read' });
  assert.equal(ok.calls, 0);
});

test('la paginación usa el mismo grupo (firma + gancho) que la selección', async () => {
  const mk = (base, hook) => [row(base, 1, 'entry'), row(base + 1, 1, 'return')].map((r) => ({ ...r, method: hook, sig: '(S)S' }));
  const p1 = [...mk(1, 'cap.T.m'), ...mk(3, 'cap.T.m'), ...mk(5, 'cap.T.m_aaaaaa'), ...mk(7, 'cap.T.m_aaaaaa')];
  const p2 = [...mk(9, 'cap.T.m'), ...mk(11, 'cap.T.m')];
  const got = Object.fromEntries([...p1, ...p2].map((r) => [r.id, { tid: 1, phase: r.phase, copies: [] }]));
  const list = async ({ after }) => (after === 0 ? { captures: p1, next: 8 } : { captures: p2, next: null });
  const r = await diffCaptures({ list, get: async (id) => got[id], method: 'x.T.m', limit: 4 });
  assert.equal(r.calls, 4);
  assert.equal(r.hook, 'cap.T.m');
});

test('pagina hasta que UNA firma llegue al límite, no el total de pares', async () => {
  const mk = (base, sig) => [row(base, 1, 'entry'), row(base + 1, 1, 'return')].map((r) => ({ ...r, method: 'cap.F.m', sig }));
  const p1 = [...mk(1, 'A'), ...mk(3, 'B'), ...mk(5, 'A'), ...mk(7, 'B')];
  const p2 = [...mk(9, 'A'), ...mk(11, 'B')];
  const got = Object.fromEntries([...p1, ...p2].map((r) => [r.id, { tid: 1, phase: r.phase, copies: [] }]));
  let pages = 0;
  const list = async ({ after }) => { pages++; return after === 0 ? { captures: p1, next: 8 } : { captures: p2, next: null }; };
  const r = await diffCaptures({ list, get: async (id) => got[id], method: 'x.F.m', limit: 3 });
  assert.equal(pages, 2);
  assert.equal(r.calls, 3);
});

test('firmas distintas no se emparejan entre sí; se compara la más frecuente y se informa el resto', async () => {
  const rows = [
    row(1, 1, 'entry'), row(2, 1, 'return'), row(3, 1, 'entry'), row(4, 1, 'return'), row(5, 1, 'entry'), row(6, 1, 'return'),
  ].map((r) => ({ ...r, method: 'cap.F.m', sig: r.id <= 4 ? '(S)S' : '([B)S' }));
  const got = Object.fromEntries(rows.map((r) => [r.id, { tid: 1, phase: r.phase, copies: r.phase === 'entry' ? [{ step: 'arg0', root: 'a' + r.id }] : [{ step: 'ret', root: 'r' }] }]));
  const out = await diffCaptures({ list: async () => ({ captures: rows }), get: async (id) => got[id], method: 'x.F.m' });
  assert.equal(out.calls, 2);
  assert.equal(out.sig, '(S)S');
  assert.deepEqual(out.otherSigs, [{ sig: '([B)S', calls: 1 }]);
});

test('byte[] truncado: no cuenta como constante, ni longitud fija, ni acierta hipótesis', async () => {
  const half = crypto.createHash('sha256').update('x').digest().subarray(0, 8);
  const f = fake(['uno', 'uno'], () => ({ bytes: half.toString('base64'), len: 8, totalLen: 32, truncated: true }));
  const r = await diffCaptures(f);
  assert.equal(r.columns.ret.constant, false);
  assert.equal(r.columns.ret.fixedLen, null);
  assert.equal(r.table[0].ret.incomplete, true);
  assert.deepEqual(r.matches, []);
  // un arg truncado tampoco alimenta hipótesis aunque el retorno completo coincida con hash(prefijo)
  const g = fake(['uno'], (s) => crypto.createHash('sha256').update(s).digest('hex'));
  const gg = await g.get(1);
  gg.copies[1] = { step: 'arg0', root: { bytes: Buffer.from('uno').toString('base64'), len: 3, totalLen: 9, truncated: true } };
  const r2 = await diffCaptures({ list: g.list, get: async (id) => (id === 1 ? gg : g.get(id)) });
  assert.deepEqual(r2.matches, []);
});

test('los capture-get son secuenciales (el servidor acepta pocas conexiones)', async () => {
  let active = 0, peak = 0;
  const f = fake(['a', 'b', 'c', 'd', 'e'], sha);
  const get = async (id) => { active++; peak = Math.max(peak, active); await new Promise((r) => setTimeout(r, 2)); active--; return { ...(await f.get(id)), method: 'cap.F.m', sig: 's' }; };
  await diffCaptures({ get, list: serverList((await f.list()).captures), method: 'x.F.m', ids: [1, 2, 3, 4, 5, 6, 7, 8] });
  assert.equal(peak, 1);
});

test('hypotheses: copias solo de arg1 y ret (args disperso) no revienta', () => {
  const call = readCopies({ copies: [{ step: 'arg1', root: 'a' }, { step: 'ret', root: 'b' }] });
  assert.deepEqual(hypotheses([call, call]), []);
});
