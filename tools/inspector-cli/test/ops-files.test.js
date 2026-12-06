import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { readToFile, safeOutPath, dexDump, writeAll, containerChecksums } from '../lib/ops.js';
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
const adler = (b) => { let a = 1, c = 0; for (const x of b) { a = (a + x) % 65521; c = (c + a) % 65521; } return ((c << 16) | a) >>> 0; };
const makeDex = (size, fill) => { const b = Buffer.alloc(size, fill); b.write('dex\n035\0', 0, 'latin1'); b.writeUInt32LE(size, 32); b.writeUInt32LE(adler(b.subarray(12)), 8); return b; };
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
  const bad = makeDex(100, 1); bad[6] = 0x36; // solo el digito de la version (035 -> 036): prefijo, NUL y tamano intactos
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

test('dexDump: solo biseca ante "rango no legible"; un timeout se propaga de inmediato', () => inTmp(async () => {
  const dev = fakeDevice({ 4096: makeDex(70000, 1) }, [hit(4096, 70000)]);
  let reads = 0;
  const ask = async (r) => { if (r.line.startsWith('native-read')) { reads++; throw new InspectorError('tiempo de espera agotado', 3); } return dev.ask(r); };
  await assert.rejects(dexDump(ask, 'a.b', 'out'), /tiempo de espera/);
  assert.equal(reads, 1);
  assert.equal(fs.existsSync('out/dex-1000.dex'), false);
}));

test('dexDump: un rango que desaparece se salta (unreadable) y los demas candidatos siguen', () => inTmp(async () => {
  const d2 = makeDex(100, 2);
  const mem = { 4096: makeDex(100, 1), 20480: d2 };
  const dev = fakeDevice(mem, [hit(4096, 100), hit(20480, 100)]);
  const ask = async (r) => { if (r.line.includes(' 0x1000 ')) throw new InspectorError('rango no legible: se desmapeó', 6); return dev.ask(r); };
  const r = await dexDump(ask, 'a.b', 'out');
  assert.equal(r.skipped.length, 1); assert.equal(r.skipped[0].reason, 'unreadable');
  assert.equal(r.files.length, 1); assert.equal(r.files[0].sha256, sha(d2));
  assert.equal(fs.existsSync('out/dex-1000.dex'), false);
}));

test('dexDump: checksumOk sale de los bytes escritos (datos cambiados tras el scan, mismo magic y tamano)', () => inTmp(async () => {
  const d = makeDex(100, 1); const good = makeDex(100, 1);
  const r0 = await dexDump(fakeDevice({ 4096: good }, [hit(4096, 100, { checksumOk: false })]).ask, 'a.b', 'ok');
  assert.equal(r0.files[0].checksumOk, true); // el scan decia false: manda lo escrito
  d[50] ^= 0xff; // cambia un dato, el header intacto
  const r = await dexDump(fakeDevice({ 4096: d }, [hit(4096, 100, { checksumOk: true })]).ask, 'a.b', 'out');
  assert.equal(r.files[0].checksumOk, false);
}));

test('dexDump: los candidatos descartados (changed) cuentan para el tope y se detecta en el 1er trozo', () => inTmp(async () => {
  const bad = makeDex(100, 1); bad[6] = 0x36;
  const mem = { 4096: bad, 8192: bad, 12288: bad };
  const dev = fakeDevice(mem, [hit(4096, 100), hit(8192, 100), hit(12288, 100)]);
  const r = await dexDump(dev.ask, 'a.b', 'out', { maxBytes: 250 });
  assert.equal(r.skipped.length, 2); assert.equal(r.truncated, true); // el 3.o no entra: 200 recibidos + 100 > 250
  const big = makeDex(70000, 1); big[6] = 0x36;
  const dev2 = fakeDevice({ 4096: big }, [hit(4096, 70000)]);
  await dexDump(dev2.ask, 'a.b', 'out2');
  assert.equal(dev2.reads.length, 1); // el changed corta tras el primer trozo de 64 KiB
}));

// contenedor 041 de `sizes.length` DEX lógicos seguidos (cada uno con su header_offset y adler32 correctos)
const makeContainer = (sizes) => {
  const total = sizes.reduce((x, y) => x + y, 0), c = Buffer.alloc(total, 9);
  let off = 0;
  for (const fs of sizes) {
    c.write('dex\n041\0', off, 'latin1'); c.writeUInt32LE(fs, off + 32); c.writeUInt32LE(0x78, off + 36); c.writeUInt32LE(total, off + 0x70); c.writeUInt32LE(off, off + 0x74); c.writeUInt32LE(0x12345678, off + 40);
    c.writeUInt32LE(adler(c.subarray(off + 12, off + fs)), off + 8);
    off += fs;
  }
  return c;
};

test('dexDump: contenedor 041 se baja entero y checksumOk verifica cada DEX lógico', () => inTmp(async () => {
  const c = makeContainer([2000, 4000]);
  const r = await dexDump(fakeDevice({ 4096: c }, [hit(4096, 6000, { version: 41 })]).ask, 'a.b', 'out');
  assert.equal(r.files.length, 1); assert.equal(r.files[0].sha256, sha(c)); assert.equal(r.files[0].size, 6000);
  assert.equal(r.files[0].checksumOk, true); assert.equal(r.files[0].logicalDexes, 2);
  const bad = Buffer.from(c); bad[3000] ^= 0xff; // un dato del 2.o DEX lógico
  const r2 = await dexDump(fakeDevice({ 4096: bad }, [hit(4096, 6000, { version: 41, checksumOk: true })]).ask, 'a.b', 'out2');
  assert.equal(r2.files[0].checksumOk, false); assert.equal(r2.files[0].logicalDexes, 1);
}));

test('dexDump: un 041 descargado con header_offset != 0 o file_size fuera del contenedor es changed', () => inTmp(async () => {
  const a = makeContainer([6000]); a.writeUInt32LE(8, 0x74);
  const b = makeContainer([6000]); b.writeUInt32LE(7000, 32);
  for (const [i, m] of [a, b].entries()) {
    const r = await dexDump(fakeDevice({ 4096: m }, [hit(4096, 6000, { version: 41 })]).ask, 'a.b', `o${i}`);
    assert.equal(r.skipped[0].changed, true); assert.equal(r.files.length, 0);
  }
}));

test('dexDump: las lecturas parciales (mitad izquierda bajada y derecha desaparecida) cuentan para el tope', () => inTmp(async () => {
  const mem = { 4096: makeDex(100, 1), 20480: makeDex(100, 2) };
  const dev = fakeDevice(mem, [hit(4096, 100), hit(20480, 100)]);
  const ask = async (r) => { // a partir de 4096+50 el mapping "desapareció"
    const t = r.line.split(' ');
    if (t[0] === 'native-read' && Number(t[2]) + Number(t[3]) > 4096 + 50 && Number(t[2]) < 4096 + 100) throw new InspectorError('rango no legible: se desmapeó', 6);
    return dev.ask(r);
  };
  const r = await dexDump(ask, 'a.b', 'out', { maxBytes: 120 });
  assert.equal(r.skipped[0].reason, 'unreadable'); assert.equal(r.files.length, 0);
  assert.equal(r.truncated, true); // 50 B recibidos del 1.o + 100 del 2.o > 120
}));

test('containerChecksums: avance por file_size exacto, fin == container_size y cada header lógico validado', () => {
  const ok = makeContainer([2000, 4000]);
  assert.deepEqual(containerChecksums(ok), { ok: true, n: 2 });
  // 3 bytes sin cubrir tras el último DEX: el redondeo a 4 los pasaría por alto, el avance exacto no
  const tail = Buffer.concat([makeContainer([2001, 3999]), Buffer.alloc(0)]);
  assert.equal(containerChecksums(tail).ok, true); // 2001 + 3999 = 6000 exacto, sin redondeo
  const loose = Buffer.alloc(6003, 9); makeContainer([2000, 4000]).copy(loose); // container_size dice 6000 pero hay 6003 bytes
  assert.equal(containerChecksums(loose).ok, false);
  const v42 = makeContainer([2000, 4000]); v42[2000 + 6] = 0x32; // 2.o header con versión 042 (adler recalculado no importa: falla antes)
  assert.equal(containerChecksums(v42).ok, false);
  const bs = makeContainer([2000, 4000]); bs.writeUInt32LE(5000, 2000 + 0x70);
  assert.equal(containerChecksums(bs).ok, false);
  const hs = makeContainer([2000, 4000]); hs.writeUInt32LE(0x70, 2000 + 36);
  assert.equal(containerChecksums(hs).ok, false);
});

test('dexDump: contenedor 041 de varios trozos (> 64 KiB) se verifica en el buffer preasignado', () => inTmp(async () => {
  const c = makeContainer([40000, 40000]);
  const r = await dexDump(fakeDevice({ 4096: c }, [hit(4096, 80000, { version: 41 })]).ask, 'a.b', 'out');
  assert.equal(r.files[0].sha256, sha(c)); assert.equal(r.files[0].checksumOk, true); assert.equal(r.files[0].logicalDexes, 2);
}));
