// Deja el dispositivo listo para el Inspector sin pasos a mano: inspectord (root) vivo y respondiendo, y el servicio de
// accesibilidad del Inspector encendido (sin él no hay @inspector.app). Lo mismo que tools/start-daemon.ps1 + Ajustes >
// Accesibilidad. No toca nada si ya está bien. El adb forward lo pone transport.js solo.
import { randomBytes } from 'node:crypto';
import { writeFile, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { runAdb, InspectorError } from './transport.js';
import { sh as adbShell } from './apkinstall.js';

const PKG = 'com.lordmacu.inspector';
const A11Y = `${PKG}/${PKG}.service.ForegroundWatcher`;
const MODULE_APK = '/data/adb/inspectord/inspector.apk'; // la copia que verificó service.sh del módulo Magisk
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const profiles = new Map();

/** avd (emulador: `su 0 sh -c`) o magisk (teléfono: `su -c`); sin root, error. */
async function deviceProfile(serial, sh) {
  if (profiles.has(serial)) return profiles.get(serial);
  let p;
  if (serial.startsWith('emulator-') || (await sh('getprop ro.kernel.qemu')).trim() === '1') p = 'avd';
  else if (/uid=0/.test(await sh('su -c id').catch(() => ''))) p = 'magisk';
  else throw new InspectorError(`${serial} no da root (su -c id): el Inspector necesita root`, 3);
  profiles.set(serial, p);
  return p;
}

// En MIUI/HyperOS `su -c '...'` maltrata comillas, $(...) y &: el comando va como script (empujado sin root a
// /data/local/tmp y movido con root a una carpeta de root antes de correrlo; se borra solo al empezar).
async function rootScript(run, serial, inner) {
  const rand = randomBytes(4).toString('hex');
  const local = path.join(os.tmpdir(), `inspector-mcp-${rand}.sh`);
  const staged = `/data/local/tmp/inspector-mcp-${rand}.sh`, final = `/data/local/tmp/inspectord/inspector-mcp-${rand}.sh`;
  await writeFile(local, `#!/system/bin/sh\nrm -f "$0"\n${inner}\n`);
  try {
    await run(['-s', serial, 'push', local, staged]);
    return await run(['-s', serial, 'shell', `su -c 'mkdir -p /data/local/tmp/inspectord && mv ${staged} ${final} && chmod 755 ${final} && ${final}'`]);
  } finally { await rm(local, { force: true }); }
}

/** Devuelve {serial, profile, daemon, accessibility} con 'ya estaba' | 'lanzado' | 'relanzado' | 'encendida'. run/wait: para las pruebas. */
export async function prepareDevice(serial, { run = runAdb, wait = sleep } = {}) {
  const sh = (cmd) => adbShell(serial, cmd, run);
  const sockets = async () => {
    const u = await sh('cat /proc/net/unix');
    return { daemon: /@inspectord\s*$/m.test(u), app: /@inspector\.app\s*$/m.test(u) };
  };
  const poll = async (ok, tries, ms) => { for (let i = 0; i < tries; i++) { if (await ok()) return true; await wait(ms); } return false; };

  const apk = /package:(\S+)/.exec(await sh(`pm path ${PKG}`).catch(() => ''))?.[1];
  if (!apk) throw new InspectorError(`el Inspector (${PKG}) no está instalado en ${serial}: instala su APK`, 3);
  const profile = await deviceProfile(serial, sh);
  const root = (inner) => (profile === 'avd' ? sh(`su 0 sh -c '${inner}'`) : rootScript(run, serial, inner));
  const module = profile === 'magisk' && /modulo/.test(await root('test -f /data/adb/modules/app-inspector/service.sh && echo modulo || true'));
  // tras un `install -r` el daemon viejo sigue escuchando hasta su chequeo de confianza: solo una respuesta cuenta como vivo
  // (ok, `err ocupado` con los cupos llenos, o `uso:` de un InspectorCtl sin `status`); `err no-response` = cerró el socket sin responder
  const responds = async () => /^(ok|err (?!no-response)|uso:)/m.test(await root(`CLASSPATH=${module ? MODULE_APK : apk} app_process /system/bin ${PKG}.daemon.InspectorCtl status 2>&1 || true`));
  const out = { serial, profile, daemon: 'ya estaba', accessibility: 'ya estaba' };

  let s = await sockets();
  if (!s.daemon || !(await responds())) {
    // [I]: el patrón no casa con la propia línea del sh que corre pkill (si no, pkill mata a su shell y adb da error)
    if (s.daemon) await root(`pkill -f ${PKG}.daemon.[I]nspectorDaemon || true`);
    // con el módulo Magisk lo relanza service.sh (verifica la firma de la APK; mira cada 10 s): nunca un daemon propio
    if (!module) {
      await root('mkdir -p /data/local/tmp/inspectord');
      // solo el app_process en segundo plano: `a && b &` deja un subshell con el stdout de adb abierto y adb no vuelve
      await root(`CLASSPATH=${apk} setsid app_process /system/bin ${PKG}.daemon.InspectorDaemon >/data/local/tmp/inspectord/log 2>&1 &`);
    }
    const up = await poll(async () => (await sockets()).daemon && await responds(), module ? 30 : 20, module ? 1000 : 500);
    if (!up) throw new InspectorError(`inspectord no arrancó en ${serial}${module ? ' (el módulo Magisk no lo lanzó en 30 s: firma de la APK o cert.sha256)' : ''}; revisa /data/local/tmp/inspectord/log`, 3);
    out.daemon = s.daemon ? 'relanzado' : 'lanzado';
    s = await sockets();
  }
  if (!s.app) {
    const cur = (await sh('settings get secure enabled_accessibility_services')).trim();
    // sin comillas simples: el valor va entre comillas simples al sh remoto
    const list = cur === 'null' ? [] : cur.split(':').filter((x) => x && !x.includes("'"));
    // ya en la lista: puede estar enlazándose (el A11yKeeper del daemon acaba de encenderlo); si no aparece, quitar y poner lo re-enlaza
    if (list.includes(A11Y) && await poll(async () => (await sockets()).app, 10, 500)) return out;
    const others = list.filter((x) => x !== A11Y);
    const put = (l) => sh(l.length ? `settings put secure enabled_accessibility_services '${l.join(':')}'` : 'settings delete secure enabled_accessibility_services');
    if (list.includes(A11Y)) await put(others);
    await put([...others, A11Y]);
    await sh('settings put secure accessibility_enabled 1');
    if (!(await poll(async () => (await sockets()).app, 30, 500))) {
      throw new InspectorError(`encendí la accesibilidad del Inspector en ${serial} pero @inspector.app no apareció en 15 s: abre el Inspector una vez en el teléfono`, 3);
    }
    out.accessibility = 'encendida';
  }
  return out;
}

/** Detiene la app como `ctl stop <pkg>`: InspectorCtl (root) pide `stop` al daemon, que limpia sus wrap.<pkg> y hace force-stop. */
export async function stopApp(serial, pkg, { run = runAdb } = {}) {
  if (!/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/.test(pkg) || pkg.length > 255) throw new InspectorError(`paquete no válido: ${pkg}`, 2);
  const sh = (cmd) => adbShell(serial, cmd, run);
  const profile = await deviceProfile(serial, sh);
  const inner = `CLASSPATH=$(pm path ${PKG} | cut -d: -f2) app_process /system/bin ${PKG}.daemon.InspectorCtl stop ${pkg} 2>&1 || true`;
  const out = (profile === 'avd' ? await sh(`su 0 sh -c '${inner}'`) : await rootScript(run, serial, inner)).trim();
  if (!/^ok\b/.test(out)) throw new InspectorError(`stop ${pkg}: ${out || 'sin respuesta del daemon'}${/err|no-response/.test(out) || !out ? ' (prueba inspector_device prepare)' : ''}`, 4);
  return { pkg, stopped: true };
}
