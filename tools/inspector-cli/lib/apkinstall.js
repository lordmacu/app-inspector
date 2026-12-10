// Instalar-si-falta + habilitar (allowlist del Inspector) para inspector_analyze con apkPath. Espeja Allow de tools/e2e-capture.ps1.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { InspectorError, runAdb, packageUid } from './transport.js';
import { PKG } from './ops.js';

const INSP = 'com.lordmacu.inspector';
const ALLOW = `/data/data/${INSP}/files/enabled-apps.txt`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export function parsePkgFromBadging(text) {
  const n = /^package:\s+name='([^']+)'/m.exec(String(text))?.[1];
  return n && PKG.test(n) ? n : null;  // va a un `adb shell`: solo nombres de paquete válidos (pkgOfApk lanza si es null)
}

/** Como writeEnabledFile del Inspector: dedup, sin vacías, alfabético; el "\n" final lo pone quien escribe. */
export function mergeEnabledLines(current, pkg) {
  const set = new Set(current.map((l) => l.trim()).filter(Boolean));
  const added = !set.has(pkg);
  set.add(pkg);
  return { lines: [...set].sort(), added };
}

const verNum = (v) => v.split('.').map((n) => parseInt(n, 10) || 0);
const cmpVer = (a, b) => { const x = verNum(a), y = verNum(b); for (let i = 0; i < Math.max(x.length, y.length); i++) { const d = (x[i] ?? 0) - (y[i] ?? 0); if (d) return d; } return 0; };

/** aapt2 (o aapt) del build-tools más nuevo que lo tenga; fs inyectable ({readdirSync, existsSync}). */
export function pickAapt(sdkDir, fsx = fs) {
  let vers;
  try { vers = fsx.readdirSync(path.join(sdkDir, 'build-tools')); } catch { return null; }
  for (const v of [...vers].sort(cmpVer).reverse()) {
    for (const n of ['aapt2.exe', 'aapt2', 'aapt.exe', 'aapt']) {
      const p = path.join(sdkDir, 'build-tools', v, n);
      if (fsx.existsSync(p)) return p;
    }
  }
  return null;
}

// --- impuras (no testeadas: tocan adb/dispositivo) ---
export const sh = (serial, cmd, run) => run(['-s', serial, 'shell', cmd]);

export async function pkgOfApk(apkPath) {
  const sdk = process.env.ANDROID_HOME || (process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'));
  const aapt = sdk && pickAapt(sdk);
  if (!aapt) throw new InspectorError('falta aapt2 (Android SDK build-tools): define ANDROID_HOME o instala build-tools', 3);
  const out = await new Promise((resolve, reject) => execFile(aapt, ['dump', 'badging', apkPath], { timeout: 30_000, windowsHide: true, maxBuffer: 16 << 20 },
    (err, so, se) => (err ? reject(new InspectorError(`aapt falló: ${(se || err.message).trim()}`, 2)) : resolve(so))));
  const pkg = parsePkgFromBadging(out);
  if (!pkg) throw new InspectorError('no se pudo leer el paquete del APK (aapt dump badging)', 2);
  return pkg;
}

export async function ensureInstalled(serial, pkg, apkPath, reinstall = false, run = runAdb) {
  if (!reinstall) {
    const list = await sh(serial, `pm list packages ${pkg}`, run);
    if (list.split(/\r?\n/).some((l) => l.trim() === `package:${pkg}`)) return false;
  }
  const out = await run(['-s', serial, 'install', '-r', apkPath]);
  if (!/Success/.test(out)) throw new InspectorError(`adb install falló: ${out.trim()}`, 4);
  return true;
}

export async function ensureEnabled(serial, pkg, run = runAdb) {
  // uid sin root (pm list -U); `su -c '…'` y no `su 0 …` porque en algunos Magisk (p.ej. Redmi) `su 0 stat/cat` no halla toybox.
  const uid = await packageUid(serial, INSP);
  const read = async () => (await sh(serial, `su -c 'cat ${ALLOW}'`, run).catch(() => '')).split(/\r?\n/).filter((l) => l.trim() && !/No such file/.test(l));
  const { lines, added } = mergeEnabledLines(await read(), pkg);
  if (added) {
    const tmp = path.join(os.tmpdir(), `enabled-apps-${serial.replace(/[^\w.-]/g, '_')}.txt`);
    fs.writeFileSync(tmp, lines.map((l) => `${l}\n`).join(''));
    await run(['-s', serial, 'push', tmp, '/data/local/tmp/enabled-apps.txt']);
    const d = `/data/data/${INSP}`;
    await sh(serial, `su -c 'mkdir -p ${d}/files; cp /data/local/tmp/enabled-apps.txt ${ALLOW}; chown ${uid}:${uid} ${d}/files ${ALLOW}; restorecon -R ${d}/files'`, run);
  }
  return (await read()).map((l) => l.trim()).includes(pkg);
}

const notEnabled = (r) => r?.state === 'not-enabled' || /not-enabled|no está habilitada/.test(r?.error ?? '');

/** Launch con reintento si el servicio del Inspector pisó la allowlist al arrancar (bucle de e2e-capture.ps1). */
export async function launchRetrying(serial, pkg, launch, run = runAdb, wait = sleep) {
  let enabled = true;
  for (let i = 0; ; i++) {
    try {
      const r = await launch();
      if (!notEnabled(r)) return { r, enabled };
      if (i >= 3) return { r, enabled: false };
    } catch (e) { if (!notEnabled({ error: e.message }) || i >= 3) throw e; }
    await wait(3000);
    enabled = await ensureEnabled(serial, pkg, run);
  }
}
