import test, { before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { startFakeServer, makeFakeAdb } from './fake-server.js';
import { main } from '../bin/inspector.js';
import { toolDefinitions } from '../lib/tools.js';

let srv, adb;
before(async () => {
  srv = await startFakeServer();
  adb = makeFakeAdb(srv.port);
  process.env.ADB_PATH = adb.path;
  delete process.env.ANDROID_SERIAL;
});
after(() => srv.close());

let n = 0;
async function run(...argv) {
  const out = [];
  const code = await main(['--serial', `tool-${n++}`, '--no-verify-peer', ...argv], (s) => out.push(s));
  return { code, out: out.join('\n') };
}

test('tools lista todas las herramientas del MCP y marca las de solo lectura', async () => {
  const r = await run('tools');
  assert.equal(r.code, 0);
  const list = JSON.parse(r.out);
  assert.deepEqual(list.map((t) => t.name), toolDefinitions().map((t) => t.name));
  assert.equal(list.find((t) => t.name === 'inspector_call').readOnly, false);
  assert.equal(list.find((t) => t.name === 'inspector_apps').readOnly, true);
  assert.ok((await run('tools', '--read-only')).out.length < r.out.length);
  assert.match((await run('--human', 'tools')).out, /inspector_apps .*\[read-only\]/);
});

test('tool acepta el nombre con y sin prefijo y ejecuta la herramienta', async () => {
  const a = await run('tool', 'apps', '{}');
  const b = await run('tool', 'inspector_apps');
  assert.equal(a.code, 0);
  assert.deepEqual(JSON.parse(a.out), JSON.parse(b.out));
  assert.equal(srv.lines.at(-1).split(' ')[0], 'apps');
});

test('tool valida con el esquema zod: código 2 y el parámetro que falla', async () => {
  const r = await run('tool', 'reconnect', '{"pkg":"com.example.app","pid":"x"}');
  assert.equal(r.code, 2);
  assert.match(JSON.parse(r.out).error, /pid/);
  const j = await run('tool', 'apps', '{no');
  assert.equal(j.code, 2);
  assert.equal((await run('tool', 'noexiste')).code, 2);
});

test('tool lee los argumentos de @archivo.json', async () => {
  const f = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'tool-')), 'a.json');
  fs.writeFileSync(f, '{"pkg":"com.example.app","pid":4242}');
  await run('tool', 'reconnect', `@${f}`);
  assert.match(srv.lines.at(-1), /^reconnect com\.example\.app 4242/);
  assert.equal((await run('tool', 'apps', '@/no/existe.json')).code, 2);
});

test('tool --read-only: una herramienta de acción no existe', async () => {
  const r = await run('tool', 'call', '{}', '--read-only');
  assert.equal(r.code, 2);
  assert.match(JSON.parse(r.out).error, /desconocida.*read-only/);
  assert.equal((await run('tool', 'apps', '{}', '--read-only')).code, 0);
});
