import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { readToFile, safeOutPath, dexDump, writeAll } from '../lib/ops.js';
import { InspectorError } from '../lib/transport.js';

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

// --- dexDump: dex-scan + native-read --b64 a <outDir>/dex-<addr>.dex ---
const makeDex = (size, fill) => { const b = Buffer.alloc(size, fill); b.write('dex\n035\0', 0, 'latin1'); b.writeUInt32LE(size, 32); return b; };
const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');
// memoria falsa: {addr(number): Buffer}; dexes = lo que informa el scan; mutate(addr) cambia la memoria tras el scan
function fakeDevice(mem, hits, { pageSize = 64, boundary = null } = {}) {
  const scans = [];
  const reads = [];
  const ask = async ({ line }) => {
    const t = line.split(' ');
    if (t[0] === 'dex-scan') {
      scans.push(line);
      const from = t.includes('--from') ? Number(t[t.indexOf('--from') + 1]) : 0;
      const max = Math.min(pageSize, Number(t[t.indexOf('--max') + 1] ?? 64));
      const rest = hits.filter((h) => Number(h.address) >= from);
      const page = rest.slice(0, max);
      const more = rest.length > page.length;
      return { truncated: more, nextFrom: more ? rest[page.length].address : '0x0', dex: page.map((h) => ({ ...h, address: h.address })) };
    }
    reads.push(line);
    const addr = Number(t[2]); const len = Number(t[3]);
    if (boundary !== null && addr < boundary && addr + len > boundary) throw new InspectorError('rango no legible: no cae entero en una región', 6); // como native-read
    const base = Object.keys(mem).map(Number).filter((a) => a <= addr && addr < a + mem[a].length)[0];
    return { address: t[2], length: len, b64: mem[base].subarray(addr - base, addr - base + len).toString('base64') };
  };
  return { ask, scans, reads };
}
const hit = (addr, size, over = {}) => ({ address: '0x' + addr.toString(16), size, version: 35, checksumOk: true, fileBacked: false, region: '[anon:dalvik-DEX data]', ...over });

test('dexDump: baja cada dex a dex-<addr>.dex y la sha256 cuadra; paginas > 64 KiB', () => inTmp(async () => {
  const d1 = makeDex(70000, 1), d2 = makeDex(3000, 2);
  const dev = fakeDevice({ 4096: d1, 200000: d2 }, [hit(4096, 70000), hit(200000, 3000)]);
  const r = await dexDump(dev.ask, 'a.b', 'out');
  assert.equal(r.files.length, 2); assert.equal(r.truncated, false);
  assert.equal(r.files[0].sha256, sha(d1)); assert.equal(r.files[1].sha256, sha(d2));
  assert.ok(fs.readFileSync('out/dex-1000.dex').equals(d1));
  assert.ok(fs.readFileSync(`out/dex-${(200000).toString(16)}.dex`).equals(d2));
  assert.equal(r.files[0].size, 70000); assert.equal(r.files[0].checksumOk, true);
  assert.equal(dev.reads.filter((l) => l.includes(' 65536 --b64')).length, 1); // 70000 = 65536 + 4464
}));

test('dexDump: no pisa un archivo existente (lo salta) y list no escribe nada', () => inTmp(async () => {
  fs.mkdirSync('out'); fs.writeFileSync('out/dex-1000.dex', 'previo');
  const d1 = makeDex(100, 1);
  const dev = fakeDevice({ 4096: d1 }, [hit(4096, 100)]);
  const r = await dexDump(dev.ask, 'a.b', 'out');
  assert.equal(fs.readFileSync('out/dex-1000.dex', 'utf8'), 'previo');
  assert.equal(r.files.length, 0); assert.equal(r.skipped[0].reason, 'exists');
  const l = await dexDump(dev.ask, 'a.b', undefined, { list: true });
  assert.equal(l.files.length, 1); assert.equal(l.files[0].sha256, undefined); assert.equal(dev.reads.length, 0);
}));

test('dexDump: si la memoria cambia entre scan y lectura se borra el archivo y se marca changed', () => inTmp(async () => {
  const d1 = makeDex(100, 1); const bad = Buffer.from(d1); bad.write('XXXX', 0, 'latin1');
  const dev = fakeDevice({ 4096: bad }, [hit(4096, 100)]);
  const r = await dexDump(dev.ask, 'a.b', 'out');
  assert.equal(r.files.length, 0); assert.equal(r.skipped[0].changed, true);
  assert.equal(fs.existsSync('out/dex-1000.dex'), false);
  const bad2 = makeDex(100, 1); bad2.writeUInt32LE(99, 32); // file_size distinto
  const r2 = await dexDump(fakeDevice({ 4096: bad2 }, [hit(4096, 100)]).ask, 'a.b', 'out');
  assert.equal(r2.skipped[0].changed, true); assert.equal(fs.existsSync('out/dex-1000.dex'), false);
}));

test('dexDump: si la lectura falla a mitad no queda archivo parcial', () => inTmp(async () => {
  const d1 = makeDex(70000, 1); let n = 0;
  const dev = fakeDevice({ 4096: d1 }, [hit(4096, 70000)]);
  const ask = async (r) => { if (r.line.startsWith('native-read') && n++ === 1) throw new Error('corte'); return dev.ask(r); };
  await assert.rejects(dexDump(ask, 'a.b', 'out'), /corte/);
  assert.equal(fs.existsSync('out/dex-1000.dex'), false);
}));

test('dexDump: topes de 64 dex y de 256 MiB por llamada; cdex no se baja; pagina por nextFrom', () => inTmp(async () => {
  const many = Array.from({ length: 70 }, (_, i) => hit(0x1000 + i * 0x100, 64));
  const mem = {}; for (const h of many) mem[Number(h.address)] = makeDex(64, 3);
  const r = await dexDump(fakeDevice(mem, many, { pageSize: 30 }).ask, 'a.b', 'out');
  assert.equal(r.files.length, 64); assert.equal(r.truncated, true);
  const three = [hit(0x1000, 100), hit(0x2000, 100), hit(0x3000, 100)];
  const m3 = { 0x1000: makeDex(100, 1), 0x2000: makeDex(100, 2), 0x3000: makeDex(100, 3) };
  const t = await dexDump(fakeDevice(m3, three).ask, 'a.b', 'out3', { maxBytes: 250 }); // el tercero rebasa el tope de bytes
  assert.equal(t.files.length, 2); assert.equal(t.truncated, true);
  const cd = await dexDump(fakeDevice({}, [hit(0x1000, 100, { version: 0 })]).ask, 'a.b', 'out2');
  assert.equal(cd.files.length, 0); assert.equal(cd.skipped[0].reason, 'cdex');
}));

test('dexDump: rechaza outDir absoluto o con ..', () => inTmp(async () => {
  const dev = fakeDevice({}, []);
  await assert.rejects(dexDump(dev.ask, 'a.b', path.resolve('/tmp/x')), /relativa/);
  await assert.rejects(dexDump(dev.ask, 'a.b', '../fuera'), /se sale/);
  await assert.rejects(dexDump(dev.ask, 'a.b', undefined), /necesita/);
}));

test('dexDump: rechaza un outDir que es symlink/junction hacia fuera del cwd (y no escribe fuera)', (t) => inTmp(async () => {
  const fuera = fs.mkdtempSync(path.join(os.tmpdir(), 'fuera-'));
  try {
    try { fs.symlinkSync(fuera, 'enlace', 'junction'); } catch (e) { t.skip(`no se pudo crear el symlink: ${e.code}`); return; }
    const dev = fakeDevice({ 4096: makeDex(100, 1) }, [hit(4096, 100)]);
    await assert.rejects(dexDump(dev.ask, 'a.b', 'enlace'), /se sale del directorio/);
    assert.deepEqual(fs.readdirSync(fuera), []);
  } finally { fs.rmSync(fuera, { recursive: true, force: true }); }
}));

test('dexDump: un trozo que cruza dos mappings se parte en el límite y el dump sigue', () => inTmp(async () => {
  const d1 = makeDex(70000, 1);
  const dev = fakeDevice({ 4096: d1 }, [hit(4096, 70000)], { boundary: 4096 + 30001 });
  const r = await dexDump(dev.ask, 'a.b', 'out');
  assert.equal(r.files.length, 1); assert.equal(r.files[0].sha256, sha(d1));
}));

test('dexDump: si cambian la versión o el NUL del magic tras el scan se borra y se marca changed', () => inTmp(async () => {
  const bad = makeDex(100, 1); bad.write('dex" + BS + "n036', 0, 'latin1'); // mismo prefijo y tamaño, otra versión
  const r = await dexDump(fakeDevice({ 4096: bad }, [hit(4096, 100)]).ask, 'a.b', 'out');
  assert.equal(r.skipped[0].changed, true); assert.equal(fs.existsSync('out/dex-1000.dex'), false);
  const bad2 = makeDex(100, 1); bad2[7] = 1;
  const r2 = await dexDump(fakeDevice({ 4096: bad2 }, [hit(4096, 100)]).ask, 'a.b', 'out');
  assert.equal(r2.skipped[0].changed, true);
}));

test('writeAll: repite con el resto ante escrituras cortas y falla si no avanza', async () => {
  const got = [];
  const fd = { write: async (b, o, n) => { const k = Math.min(3, n); got.push(Buffer.from(b.subarray(o, o + k))); return { bytesWritten: k }; } };
  await writeAll(fd, Buffer.from('abcdefgh'));
  assert.equal(Buffer.concat(got).toString(), 'abcdefgh');
  await assert.rejects(writeAll({ write: async () => ({ bytesWritten: 0 }) }, Buffer.from('x')), /sin avance/);
});
