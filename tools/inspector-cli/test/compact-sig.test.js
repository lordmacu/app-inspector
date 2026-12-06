import test from 'node:test';
import assert from 'node:assert/strict';
import { compact } from '../lib/compact.js';

test('sig (descriptor JNI) no se recorta a 512 caracteres', () => {
  const sig = '(' + 'Ljava/lang/String;'.repeat(60) + ')V';
  const r = compact({ methods: [{ method: 'a.B.c', sig }] });
  assert.equal(r.methods[0].sig, sig);
});
