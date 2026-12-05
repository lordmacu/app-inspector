import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { readToFile, safeOutPath } from '../lib/ops.js';

const inTmp = async (fn) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ops-'));
  const old = process.cwd();
  process.chdir(dir);
  try { return await fn(fs.realpathSync(dir)); } finally { process.chdir(old); fs.rmSync(dir, { recursive: true, force: true }); }
};
const b64 = (s) => Buffer.from(s).toString('base64');

test('I2: readToFile no pisa un archivo existente', () => inTmp(async () => {
  fs.writeFileSync('x.bin', 'previo');
  await assert.rejects(readToFile(async () => ({ chunk: b64('nuevo'), total: 5 }), 'a.b', 1, 'x.bin'), /ya existe/);
  assert.equal(fs.readFileSync('x.bin', 'utf8'), 'previo');
}));

test('I2: si la lectura falla a mitad no queda archivo parcial', () => inTmp(async () => {
  let n = 0;
  const ask = async () => { if (n++ === 0) return { chunk: b64('abc'), total: 9, more: true }; throw new Error('corte'); };
  await assert.rejects(readToFile(ask, 'a.b', 1, 'y.bin'), /corte/);
  assert.equal(fs.existsSync('y.bin'), false);
}));

test('safeOutPath rechaza un directorio intermedio symlink que sale del cwd', (t) => inTmp(async () => {
  const fuera = fs.mkdtempSync(path.join(os.tmpdir(), 'fuera-'));
  try {
    try { fs.symlinkSync(fuera, 'enlace', 'junction'); } catch (e) { t.skip(`no se pudo crear el symlink: ${e.code}`); return; }
    assert.throws(() => safeOutPath('enlace/x.bin', 'read --out'), /se sale del directorio/);
    assert.doesNotThrow(() => safeOutPath('x.bin', 'read --out'));
  } finally { fs.rmSync(fuera, { recursive: true, force: true }); }
}));

test('safeOutPath con cwd en la raíz del disco no duplica el separador', () => {
  const old = process.cwd();
  const root = path.parse(old).root;
  process.chdir(root);
  try { assert.equal(safeOutPath('x.bin', 'l'), path.join(root, 'x.bin')); } finally { process.chdir(old); }
});
