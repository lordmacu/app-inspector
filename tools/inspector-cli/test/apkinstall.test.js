import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { parsePkgFromBadging, mergeEnabledLines, pickAapt, ensureInstalled } from '../lib/apkinstall.js';

test('parsePkgFromBadging', () => {
  assert.equal(parsePkgFromBadging("package: name='com.x.y' versionCode='1' versionName='2'\nsdkVersion:'21'"), 'com.x.y');
  assert.equal(parsePkgFromBadging('nada'), null);
  assert.equal(parsePkgFromBadging("package: name='com.x; reboot' versionCode='1'"), null);
});

test('mergeEnabledLines: dedup, sin vacías, alfabético, añade si falta', () => {
  assert.deepEqual(mergeEnabledLines(['b.app', '', 'a.app', 'b.app'], 'c.app'), { lines: ['a.app', 'b.app', 'c.app'], added: true });
  assert.deepEqual(mergeEnabledLines(['b.app', 'a.app'], 'a.app'), { lines: ['a.app', 'b.app'], added: false });
  assert.deepEqual(mergeEnabledLines([], 'a.app'), { lines: ['a.app'], added: true });
});

test('ensureInstalled: reinstall=false salta si ya está; reinstall=true fuerza install -r', async () => {
  const calls = [];
  const run = async (args) => { calls.push(args.join(' ')); return args.includes('shell') ? 'package:com.x' : 'Success'; };
  assert.equal(await ensureInstalled('s', 'com.x', '/a.apk', false, run), false);
  assert.ok(!calls.some((c) => c.includes('install')));
  calls.length = 0;
  assert.equal(await ensureInstalled('s', 'com.x', '/a.apk', true, run), true);
  assert.ok(calls.some((c) => c.includes('install -r /a.apk')));
  assert.ok(!calls.some((c) => c.includes('shell')));  // reinstall no consulta pm list
});

test('pickAapt: build-tools más nuevo (numérico) con aapt2 o aapt', () => {
  const sdk = path.join('sdk');
  const files = new Set([path.join(sdk, 'build-tools', '9.0.0', 'aapt2.exe'), path.join(sdk, 'build-tools', '34.0.0', 'aapt.exe'), path.join(sdk, 'build-tools', '35.0.0')]);
  const fsx = { readdirSync: () => ['9.0.0', '35.0.0', '34.0.0'], existsSync: (p) => files.has(p) };
  assert.equal(pickAapt(sdk, fsx), path.join(sdk, 'build-tools', '34.0.0', 'aapt.exe'));
  assert.equal(pickAapt(sdk, { readdirSync: () => { throw new Error('x'); }, existsSync: () => false }), null);
  assert.equal(pickAapt(sdk, { readdirSync: () => ['1.0.0'], existsSync: () => false }), null);
});
