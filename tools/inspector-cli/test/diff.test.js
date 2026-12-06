import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { pairCalls, diffCaptures } from '../lib/diff.js';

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

test('ids explícitos: usa tid/phase de cada get', async () => {
  const f = fake(['uno', 'dos'], sha);
  const r = await diffCaptures({ get: f.get, ids: [1, 2, 3, 4] });
  assert.equal(r.calls, 2);
});
