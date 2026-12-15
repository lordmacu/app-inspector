import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { resolveTool, decompileCmd, decompile, pickAssetEntry } from '../lib/decompile.js';

const none = () => null;
// caché que NO existe: fuerza el camino env/PATH/no-encontrada sin depender del ~/.inspector/tools real de la máquina.
const NOCACHE = path.join(os.tmpdir(), 'inspector-nocache-does-not-exist-xyz');

test('baksmali por INSPECTOR_BAKSMALI (.jar) → java -jar', () => {
  const r = resolveTool('baksmali', { INSPECTOR_BAKSMALI: 'C:\\Program Files\\x\\baksmali.jar' }, none, NOCACHE);
  assert.deepEqual(r, { kind: 'jar', path: 'C:\\Program Files\\x\\baksmali.jar' });
  const c = decompileCmd('baksmali', r, 'a.dex', 'out', (n) => `/jdk/${n}`);
  assert.deepEqual(c, { cmd: '/jdk/java', args: ['-jar', 'C:\\Program Files\\x\\baksmali.jar', 'd', 'a.dex', '-o', 'out'] });
});

test('baksmali por PATH', () => {
  const r = resolveTool('baksmali', {}, (n) => `/bin/${n}`, NOCACHE);
  assert.deepEqual(r, { kind: 'bin', path: '/bin/baksmali' });
  assert.deepEqual(decompileCmd('baksmali', r, 'a.dex', 'out'), { cmd: '/bin/baksmali', args: ['d', 'a.dex', '-o', 'out'] });
});

test('jadx por env y por PATH', () => {
  assert.deepEqual(resolveTool('jadx', { INSPECTOR_JADX: '/opt/jadx' }, none, NOCACHE), { kind: 'bin', path: '/opt/jadx' });
  const r = resolveTool('jadx', {}, (n) => `/bin/${n}`, NOCACHE);
  assert.deepEqual(decompileCmd('jadx', r, 'a.dex', 'out'), { cmd: '/bin/jadx', args: ['a.dex', '-d', 'out'] });
});

test('caché local: <tool>*.jar en cacheDir → java -jar sin env ni PATH', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'dc-cache-'));
  writeFileSync(path.join(dir, 'baksmali-3.0.10-fat.jar'), 'x');
  const r = resolveTool('baksmali', {}, none, dir);  // none = no PATH; igual lo encuentra en el caché
  assert.deepEqual(r, { kind: 'jar', path: path.join(dir, 'baksmali-3.0.10-fat.jar') });
});

test('no encontrada → null y error claro (código 2)', async () => {
  assert.deepEqual(resolveTool('baksmali', {}, none, NOCACHE), { kind: null, path: null });
  const dir = mkdtempSync(path.join(os.tmpdir(), 'dc-'));
  const prev = process.cwd();
  process.chdir(dir);
  try {
    writeFileSync('a.dex', 'dex');
    await assert.rejects(decompile({ dex: 'a.dex', outDir: 'o' }, {}, none, NOCACHE),
      (e) => e.code === 2 && /no encontré baksmali/.test(e.message));
    await assert.rejects(decompile({ dex: '../a.dex', outDir: 'o' }, {}, none, NOCACHE), { code: 2 });
  } finally { process.chdir(prev); }
});

test('pickAssetEntry: elige assets/baksmali*.jar e ignora el resto', () => {
  const out = `Archive:  base.apk
  Length      Date    Time    Name
---------  ---------- -----   ----
     1234  2026-01-01 00:00   classes.dex
  4455286  2026-01-01 00:00   assets/baksmali-3.0.10-fat.jar
      100  2026-01-01 00:00   assets/other.jar
`;
  assert.equal(pickAssetEntry(out), 'assets/baksmali-3.0.10-fat.jar');
  assert.equal(pickAssetEntry('  10  2026-01-01 00:00   assets/other.jar\n'), null);
});
