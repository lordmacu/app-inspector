import { spawn } from 'node:child_process';
import { mkdir, readdir, stat } from 'node:fs/promises';
import { existsSync, readdirSync } from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { InspectorError } from './transport.js';
import { safeOutPath } from './ops.js';

const ENV = { baksmali: 'INSPECTOR_BAKSMALI', jadx: 'INSPECTOR_JADX' };
// Caché local de herramientas (p. ej. el fat-jar de baksmali construido de source): se auto-descubre sin env ni PATH.
export const TOOLS_CACHE = path.join(os.homedir(), '.inspector', 'tools');

/** `which` real: primer ejecutable `name` en PATH (con PATHEXT en Windows), o null. */
export function whichBin(name, env = process.env) {
  const exts = process.platform === 'win32' ? ['', ...(env.PATHEXT ?? '.EXE;.CMD;.BAT').split(';')] : [''];
  for (const dir of (env.PATH ?? env.Path ?? '').split(path.delimiter).filter(Boolean))
    for (const e of exts) { const p = path.join(dir, name + e); if (existsSync(p)) return p; }
  return null;
}

/** Resuelve la herramienta: env (.jar → java -jar; otro → binario), caché local (~/.inspector/tools/<tool>*.jar) o PATH. */
export function resolveTool(tool, env = process.env, which = whichBin, cacheDir = TOOLS_CACHE) {
  const v = env[ENV[tool]];
  if (v) return /\.jar$/i.test(v) ? { kind: 'jar', path: v } : { kind: 'bin', path: v };
  if (cacheDir && existsSync(cacheDir)) {  // el fat-jar cacheado (construido de source o extraído del APK) se usa sin env ni PATH
    const jar = readdirSync(cacheDir).filter((f) => f.toLowerCase().startsWith(tool) && f.toLowerCase().endsWith('.jar')).sort().pop();
    if (jar) return { kind: 'jar', path: path.join(cacheDir, jar) };
  }
  const p = which(tool);
  return p ? { kind: 'bin', path: p } : { kind: null, path: null };
}

/** Arma el comando sin ejecutarlo. */
export function decompileCmd(tool, resolved, dexPath, outDir, which = whichBin) {
  const rest = tool === 'jadx' ? [dexPath, '-d', outDir] : ['d', dexPath, '-o', outDir];
  if (resolved.kind === 'jar') return { cmd: which('java') ?? 'java', args: ['-jar', resolved.path, ...rest] };
  return { cmd: resolved.path, args: rest };
}

const count = async (d) => { let n = 0; for (const e of await readdir(d, { withFileTypes: true })) n += e.isDirectory() ? await count(path.join(d, e.name)) : 1; return n; };

export async function decompile({ dex, outDir, tool = 'baksmali' }, env = process.env, which = whichBin, cacheDir = TOOLS_CACHE) {
  if (tool !== 'baksmali' && tool !== 'jadx') throw new InspectorError(`decompile: tool debe ser baksmali o jadx (${tool})`, 2);
  const dexPath = safeOutPath(dex, 'decompile dex');
  const out = safeOutPath(path.join(outDir, 'x'), 'decompile outDir');
  const outAbs = path.dirname(out);
  if (!/\.dex$/i.test(dexPath) || !(await stat(dexPath).catch(() => null))?.isFile()) throw new InspectorError(`decompile: ${dex} no es un .dex existente`, 2);
  const resolved = resolveTool(tool, env, which, cacheDir);
  if (!resolved.kind) throw new InspectorError(tool === 'baksmali'
    ? 'no encontré baksmali. Bajá el fat-jar EJECUTABLE (p. ej. baksmali-2.5.2.jar de las releases de smali) y apuntá INSPECTOR_BAKSMALI a ese .jar, o poné `baksmali` en PATH. OJO: el artefacto de Maven Central org.smali:baksmali es la LIBRERÍA, no es ejecutable con `java -jar`.'
    : 'no encontré jadx: bajá jadx (https://github.com/skylot/jadx/releases) y poné `jadx` en PATH, o apuntá INSPECTOR_JADX al binario.', 2);
  const { cmd, args } = decompileCmd(tool, resolved, dexPath, outAbs, which);
  await mkdir(outAbs, { recursive: true });
  const err = await new Promise((resolve, reject) => {
    const p = spawn(cmd, args, { shell: false, windowsHide: true });
    let se = '', so = '';
    const t = setTimeout(() => { p.kill(); reject(new InspectorError(`decompile: ${tool} excedió 120 s`, 3)); }, 120_000);
    p.stdout.on('data', (d) => { so += d; });
    p.stderr.on('data', (d) => { se += d; });
    p.on('error', (e) => { clearTimeout(t); reject(new InspectorError(`decompile: no se pudo ejecutar ${cmd}: ${e.message}`, 3)); });
    p.on('close', (code) => { clearTimeout(t); resolve(code === 0 ? null : (se || so).trim().slice(-1000) || `código ${code}`); });
  });
  if (err) throw new InspectorError(`decompile: ${tool} falló: ${err}`, 3);
  return { outDir: outAbs, tool, ok: true, files: await count(outAbs) };
}
