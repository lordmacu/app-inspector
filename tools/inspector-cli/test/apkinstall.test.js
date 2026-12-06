import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { parsePkgFromBadging, mergeEnabledLines, pickAapt } from '../lib/apkinstall.js';

test('parsePkgFromBadging', () => {
  assert.equal(parsePkgFromBadging("package: name='com.x.y' versionCode='1' versionName='2'\nsdkVersion:'21'"), 'com.x.y');
  assert.equal(parsePkgFromBadging('nada'), null);
});

test('mergeEnabledLines: dedup, sin vacías, alfabético, añade si falta', () => {
  assert.deepEqual(mergeEnabledLines(['b.app', '', 'a.app', 'b.app'], 'c.app'), { lines: ['a.app', 'b.app', 'c.app'], added: true });
  assert.deepEqual(mergeEnabledLines(['b.app', 'a.app'], 'a.app'), { lines: ['a.app', 'b.app'], added: false });
  assert.deepEqual(mergeEnabledLines([], 'a.app'), { lines: ['a.app'], added: true });
});

test('pickAapt: build-tools más nuevo (numérico) con aapt2 o aapt', () => {
  const sdk = path.join('sdk');
  const files = new Set([path.join(sdk, 'build-tools', '9.0.0', 'aapt2.exe'), path.join(sdk, 'build-tools', '34.0.0', 'aapt.exe'), path.join(sdk, 'build-tools', '35.0.0')]);
  const fsx = { readdirSync: () => ['9.0.0', '35.0.0', '34.0.0'], existsSync: (p) => files.has(p) };
  assert.equal(pickAapt(sdk, fsx), path.join(sdk, 'build-tools', '34.0.0', 'aapt.exe'));
  assert.equal(pickAapt(sdk, { readdirSync: () => { throw new Error('x'); }, existsSync: () => false }), null);
  assert.equal(pickAapt(sdk, { readdirSync: () => ['1.0.0'], existsSync: () => false }), null);
});
