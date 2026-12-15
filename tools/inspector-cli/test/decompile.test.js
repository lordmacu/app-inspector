import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { resolveTool, decompileCmd, decompile } from '../lib/decompile.js';

const none = () => null;

test('baksmali por INSPECTOR_BAKSMALI (.jar) → java -jar', () => {
  const r = resolveTool('baksmali', { INSPECTOR_BAKSMALI: 'C:\\Program Files\\x\\baksmali.jar' }, none);
  assert.deepEqual(r, { kind: 'jar', path: 'C:\\Program Files\\x\\baksmali.jar' });
  const c = decompileCmd('baksmali', r, 'a.dex', 'out', (n) => `/jdk/${n}`);
  assert.deepEqual(c, { cmd: '/jdk/java', args: ['-jar', 'C:\\Program Files\\x\\baksmali.jar', 'd', 'a.dex', '-o', 'out'] });
});

test('baksmali por PATH', () => {
  const r = resolveTool('baksmali', {}, (n) => `/bin/${n}`);
  assert.deepEqual(r, { kind: 'bin', path: '/bin/baksmali' });
  assert.deepEqual(decompileCmd('baksmali', r, 'a.dex', 'out'), { cmd: '/bin/baksmali', args: ['d', 'a.dex', '-o', 'out'] });
});

test('jadx por env y por PATH', () => {
  assert.deepEqual(resolveTool('jadx', { INSPECTOR_JADX: '/opt/jadx' }, none), { kind: 'bin', path: '/opt/jadx' });
  const r = resolveTool('jadx', {}, (n) => `/bin/${n}`);
  assert.deepEqual(decompileCmd('jadx', r, 'a.dex', 'out'), { cmd: '/bin/jadx', args: ['a.dex', '-d', 'out'] });
});

test('no encontrada → null y error claro (código 2)', async () => {
  assert.deepEqual(resolveTool('baksmali', {}, none), { kind: null, path: null });
  const dir = mkdtempSync(path.join(os.tmpdir(), 'dc-'));
  const prev = process.cwd();
  process.chdir(dir);
  try {
    writeFileSync('a.dex', 'dex');
    await assert.rejects(decompile({ dex: 'a.dex', outDir: 'o' }, {}, none),
      { code: 2, message: 'no encontré baksmali: instalalo y ponelo en PATH, o apuntá INSPECTOR_BAKSMALI al .jar' });
    await assert.rejects(decompile({ dex: '../a.dex', outDir: 'o' }, {}, none), { code: 2 });
  } finally { process.chdir(prev); }
});
