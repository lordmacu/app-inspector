import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { quoteArg } from '../lib/quote.js';
import { tokenize } from './fake-server.js';

const cases = readFileSync(new URL('./data/quoting.txt', import.meta.url), 'utf8').split('\n').filter(Boolean).map((l) => l.split('\t'));

test('casos compartidos de quoting.txt', () => {
  assert.ok(cases.length >= 10);
  for (const [arg, enc] of cases) {
    assert.equal(quoteArg(arg), enc, arg);
    assert.deepEqual(tokenize(`x ${enc}`), ['x', arg], `ida y vuelta de ${arg}`);
  }
});

test('vacío va entre comillas y un salto de línea es error de uso', () => {
  assert.equal(quoteArg(''), '""');
  assert.throws(() => quoteArg('a\nb'), { code: 2 });
});
