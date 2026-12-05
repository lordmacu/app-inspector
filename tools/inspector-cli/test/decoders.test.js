import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import zlib from 'node:zlib';
import os from 'node:os';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { loadDecoders, matchRecipe, runRecipe, applyDecoder } from '../lib/decoders.js';
import { toolDefinitions } from '../lib/tools.js';

const KEY = Buffer.from('00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff', 'hex'); // 32 B → aes-256
const NONCE = Buffer.from('0102030405060708090a0b0c0d0e0f10', 'hex'); // 16 B

// body = nonce(16) || aes-256-ctr( gzip( json ) )
function sampleBody(obj) {
  const gz = zlib.gzipSync(Buffer.from(JSON.stringify(obj), 'utf8'));
  const c = crypto.createCipheriv('aes-256-ctr', KEY, NONCE);
  const ct = Buffer.concat([c.update(gz), c.final()]);
  return Buffer.concat([NONCE, ct]);
}

const CLEAR = { hello: 'world', n: 42, list: [1, 2, 3] };

test('receta slice-nonce → aes-ctr → gunzip → json da el claro esperado', () => {
  const recipe = { name: 'example', url: 'api/session', steps: [
    { op: 'slice', off: 16 },
    { op: 'aes-ctr', key: { hex: KEY.toString('hex') }, nonce: { body: { off: 0, len: 16 } } },
    { op: 'gunzip' },
    { op: 'json' },
  ] };
  const out = runRecipe(recipe, sampleBody(CLEAR));
  assert.equal(out.error, undefined);
  assert.deepEqual(JSON.parse(out.decoded), CLEAR);
  assert.equal(typeof out.decodedTotal, 'number');
});

test('nonce de una cabecera (hex) y clave fija', () => {
  const recipe = { name: 'h', url: 'x', steps: [
    { op: 'slice', off: 16 },
    { op: 'aes-ctr', key: { hex: KEY.toString('hex') }, nonce: { header: 'X-Nonce', enc: 'hex' } },
    { op: 'gunzip' }, { op: 'utf8' },
  ] };
  const out = runRecipe(recipe, sampleBody(CLEAR), [{ name: 'X-Nonce', value: NONCE.toString('hex') }]);
  assert.equal(out.error, undefined);
  assert.deepEqual(JSON.parse(out.decoded), CLEAR);
});

test('aes-gcm round-trip (tag al final del cuerpo)', () => {
  const iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv('aes-256-gcm', KEY, iv);
  const ct = Buffer.concat([c.update(Buffer.from('secreto', 'utf8')), c.final()]);
  const body = Buffer.concat([ct, c.getAuthTag()]);
  const recipe = { name: 'g', url: 'x', steps: [
    { op: 'aes-gcm', key: { hex: KEY.toString('hex') }, nonce: { hex: iv.toString('hex') } },
    { op: 'utf8' },
  ] };
  const out = runRecipe(recipe, body);
  assert.equal(out.error, undefined);
  assert.equal(out.decoded, 'secreto');
});

test('primitivas base64 / hex / sha256', () => {
  assert.equal(runRecipe({ name: 'a', url: 'x', steps: [{ op: 'base64' }, { op: 'utf8' }] }, Buffer.from(Buffer.from('hola', 'utf8').toString('base64'))).decoded, 'hola');
  assert.equal(runRecipe({ name: 'a', url: 'x', steps: [{ op: 'hex' }, { op: 'utf8' }] }, Buffer.from('686f6c61')).decoded, 'hola');
  const sha = runRecipe({ name: 'a', url: 'x', steps: [{ op: 'sha256' }] }, Buffer.from('abc', 'utf8'));
  assert.equal(sha.error, undefined); // digesto binario → base64, sin error
});

test('un paso que falla da un error claro que nombra el paso, sin tumbar', () => {
  const out = runRecipe({ name: 'bad', url: 'x', steps: [{ op: 'gunzip' }] }, Buffer.from('no es gzip'));
  assert.match(out.error, /paso 1 \(gunzip\)/);
  assert.equal(out.decoded, undefined);
});

test('clave de longitud inválida para aes da error claro', () => {
  const out = runRecipe({ name: 'bad', url: 'x', steps: [{ op: 'aes-ctr', key: { hex: 'aabb' }, nonce: { hex: NONCE.toString('hex') } }] }, Buffer.from('x'));
  assert.match(out.error, /paso 1 \(aes-ctr\)/);
});

test('loadDecoders: JSON mal formado se rechaza con mensaje claro', () => {
  const p = path.join(os.tmpdir(), `dec-bad-${process.pid}-${Math.random().toString(36).slice(2)}.json`);
  fs.writeFileSync(p, '{ esto no es json', 'utf8');
  try { assert.throws(() => loadDecoders(p), /no es JSON válido|no válido/); } finally { fs.rmSync(p, { force: true }); }
});

test('loadDecoders: op desconocida se rechaza (esquema estricto)', () => {
  const p = path.join(os.tmpdir(), `dec-unk-${process.pid}-${Math.random().toString(36).slice(2)}.json`);
  fs.writeFileSync(p, JSON.stringify({ recipes: [{ name: 'x', url: 'y', steps: [{ op: 'eval' }] }] }), 'utf8');
  try { assert.throws(() => loadDecoders(p), /no válido/); } finally { fs.rmSync(p, { force: true }); }
});

test('loadDecoders: archivo válido devuelve recetas; ruta por defecto ausente → null', () => {
  const p = path.join(os.tmpdir(), `dec-ok-${process.pid}-${Math.random().toString(36).slice(2)}.json`);
  fs.writeFileSync(p, JSON.stringify({ recipes: [{ name: 'x', url: 'api/v1', steps: ['base64', 'utf8'] }] }), 'utf8');
  try {
    const r = loadDecoders(p);
    assert.equal(r.length, 1);
    assert.equal(r[0].name, 'x');
  } finally { fs.rmSync(p, { force: true }); }
  // una ruta explícita inexistente es un error claro (no silencioso)
  assert.throws(() => loadDecoders(path.join(os.tmpdir(), `nope-${process.pid}-${Math.random().toString(36).slice(2)}.json`)), /no se pudo leer/);
});

test('matchRecipe casa por subcadena (sin distinguir mayúsculas), o undefined', () => {
  const recipes = [{ name: 'a', url: 'api/session', steps: ['utf8'] }];
  assert.equal(matchRecipe(recipes, 'https://h/API/Session?x=1').name, 'a');
  assert.equal(matchRecipe(recipes, 'https://h/other'), undefined);
});

test('applyDecoder: URL que casa añade decoded/decoder; sin receta no cambia nada', () => {
  const recipes = [{ name: 'example', url: 'api/session', steps: [
    { op: 'slice', off: 16 },
    { op: 'aes-ctr', key: { hex: KEY.toString('hex') }, nonce: { body: { off: 0, len: 16 } } },
    { op: 'gunzip' }, { op: 'json' },
  ] }];
  const res = { url: 'https://h/api/session', response: { headers: [], body: sampleBody(CLEAR).toString('base64'), encoding: 'base64' } };
  applyDecoder(res, recipes);
  assert.equal(res.decoder, 'example');
  assert.deepEqual(JSON.parse(res.decoded), CLEAR);

  const otro = { url: 'https://h/nada', response: { headers: [], body: 'abc', encoding: 'utf8' } };
  const before = JSON.stringify(otro);
  applyDecoder(otro, recipes);
  assert.equal(JSON.stringify(otro), before);
});

const NET_TOOL = toolDefinitions().find((t) => t.name === 'inspector_network');
const CTR_RECIPE = { name: 'example', url: 'api/session', steps: [
  { op: 'slice', off: 16 },
  { op: 'aes-ctr', key: { hex: KEY.toString('hex') }, nonce: { body: { off: 0, len: 16 } } },
  { op: 'gunzip' }, { op: 'json' },
] };
const netGetReply = () => ({ id: 9, url: 'https://h/api/session', response: { headers: [], body: sampleBody(CLEAR).toString('base64'), encoding: 'base64' } });

test('inspector_network con receta: pide el cuerpo completo (64 KB) y añade decoded', async () => {
  let asked;
  const ctx = { recipes: [CTR_RECIPE], ask: async (r) => { asked = r.line; return netGetReply(); } };
  const out = await NET_TOOL.run({ pkg: 'a.b', id: 9 }, ctx);
  assert.match(asked, /net-get a\.b live 9 --max-body 65536/);
  assert.equal(out.decoder, 'example');
  assert.deepEqual(JSON.parse(out.decoded), CLEAR);
});

test('inspector_network sin receta: no toca la respuesta ni sube el max-body', async () => {
  let asked;
  const ctx = { recipes: null, ask: async (r) => { asked = r.line; return netGetReply(); } };
  const out = await NET_TOOL.run({ pkg: 'a.b', id: 9 }, ctx);
  assert.match(asked, /--max-body 8192/);
  assert.equal(out.decoder, undefined);
  assert.equal(out.decoded, undefined);
});

test('applyDecoder: fallo de paso deja error pero conserva la respuesta cruda', () => {
  const recipes = [{ name: 'g', url: 'api', steps: [{ op: 'gunzip' }] }];
  const res = { url: 'https://h/api', response: { headers: [], body: 'no gzip', encoding: 'utf8' } };
  applyDecoder(res, recipes);
  assert.equal(res.decoder, 'g');
  assert.match(res.error, /paso 1 \(gunzip\)/);
  assert.equal(res.decoded, undefined);
  assert.equal(res.response.body, 'no gzip'); // la respuesta cruda sigue ahí
});

test('arranque sin --decoders y sin archivo por defecto: no falla y las recetas quedan null', () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'dec-home-'));
  const env = { ...process.env, HOME: home, USERPROFILE: home };
  try {
    // la ruta por defecto ausente es "sin recetas", no un error (ruta por defecto != ruta explícita)
    assert.equal(loadDecoders(undefined), null);
    // el bin no debe pasar defaultDecodersPath() como si fuera explícita: arrancando sin flags no sale con 2
    const dir = path.dirname(fileURLToPath(import.meta.url));
    const bin = path.join(dir, '..', 'bin', 'mcp.js');
    const r = spawnSync(process.execPath, [bin], { input: '', env, encoding: 'utf8', timeout: 15000 });
    assert.notEqual(r.status, 2, `mcp.js salió con 2: ${r.stderr}`);
  } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('gunzip/inflate: una bomba que expande por encima del tope da error claro de paso', () => {
  const raw = Buffer.alloc(2 * 1024 * 1024);
  for (const op of ['gunzip', 'inflate']) {
    const z = op === 'gunzip' ? zlib.gzipSync(raw) : zlib.deflateSync(raw);
    const r = runRecipe({ steps: [op] }, z, [], 8192, 1024 * 1024);
    assert.ok(new RegExp(`paso 1 [(]${op}[)].*(tope|expande)`).test(r.error ?? ""), `${op}: ${r.error}`);
  }
});
