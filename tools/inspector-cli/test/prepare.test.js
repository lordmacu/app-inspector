import { test } from 'node:test';
import assert from 'node:assert/strict';
import { prepareDevice, stopApp } from '../lib/prepare.js';

const A11Y = 'com.lordmacu.inspector/com.lordmacu.inspector.service.ForegroundWatcher';

/** Dispositivo simulado: sockets, accesibilidad y daemon; run hace de adb y anota cada comando. */
function fakeDevice({ daemon = false, responds = daemon, app = false, a11y = 'null', qemu = false, su = '', installed = true } = {}) {
  const d = { daemon, responds, app, a11y, log: [] };
  d.run = async (args) => {
    const cmd = args.slice(2).join(' ');
    d.log.push(cmd);
    if (args[2] === 'push') return '1 file pushed';
    const c = args[3];
    if (c === 'pm path com.lordmacu.inspector') return installed ? 'package:/data/app/~~x==/com.lordmacu.inspector-y==/base.apk\n' : '';
    if (c === 'getprop ro.kernel.qemu') return qemu ? '1\n' : '\n';
    if (c === 'su -c id') return su;
    if (c === 'cat /proc/net/unix') return `Num RefCount\n${d.daemon ? '00000: 2 @inspectord\n' : ''}${d.app ? '00000: 2 @inspector.app\n' : ''}`;
    if (c === 'settings get secure enabled_accessibility_services') return `${d.a11y}\n`;
    if (c.startsWith('settings put secure enabled_accessibility_services ')) { d.a11y = c.split(' ').at(-1).replace(/'/g, ''); d.app = d.a11y.split(':').includes(A11Y); return ''; }
    if (c === 'settings delete secure enabled_accessibility_services') { d.a11y = 'null'; d.app = false; return ''; }
    if (c === 'settings put secure accessibility_enabled 1') return '';
    if (c.startsWith('su -c ') && c.includes('/data/local/tmp/inspectord/inspector-mcp-')) {  // script de root (magisk): ver qué lleva por el nombre del paso
      d.scripts = (d.scripts ?? 0) + 1;
      return d.nextScript?.() ?? '';
    }
    if (c.startsWith("su 0 sh -c '")) {
      if (c.includes('InspectorCtl status')) return d.responds ? 'ok\n' : 'err no-response\n'; // lo que imprime DaemonClient si el daemon cierra sin responder
      if (c.includes('setsid app_process')) { d.daemon = true; d.responds = true; return ''; }
      if (c.includes('pkill')) { d.daemon = false; d.responds = false; return ''; }
      return '';
    }
    throw new Error(`comando inesperado: ${cmd}`);
  };
  return d;
}
const noWait = async () => {};

test('prepare en emulador: lanza inspectord y enciende la accesibilidad sin perder otros servicios', async () => {
  const d = fakeDevice({ a11y: 'com.other/.Svc' });
  const r = await prepareDevice('emulator-5554', { run: d.run, wait: noWait });
  assert.deepEqual(r, { serial: 'emulator-5554', profile: 'avd', daemon: 'lanzado', accessibility: 'encendida' });
  assert.equal(d.a11y, `com.other/.Svc:${A11Y}`);
  assert.ok(d.log.some((c) => c.includes('CLASSPATH=/data/app/~~x==/com.lordmacu.inspector-y==/base.apk setsid app_process')));
  assert.ok(d.log.includes('shell settings put secure accessibility_enabled 1'));
});

test('prepare con todo listo no cambia nada', async () => {
  const d = fakeDevice({ daemon: true, app: true, a11y: A11Y });
  const r = await prepareDevice('emulator-5556', { run: d.run, wait: noWait });
  assert.equal(r.daemon, 'ya estaba'); assert.equal(r.accessibility, 'ya estaba');
  assert.ok(!d.log.some((c) => /setsid|pkill|settings put/.test(c)), d.log.join('\n'));
});

test('prepare: daemon que escucha pero no responde (tras install -r) se relanza; accesibilidad en la lista sin socket se re-enlaza', async () => {
  const d = fakeDevice({ daemon: true, responds: false, a11y: A11Y });
  const r = await prepareDevice('emulator-5558', { run: d.run, wait: noWait });
  assert.equal(r.daemon, 'relanzado'); assert.equal(r.accessibility, 'encendida');
  const i = d.log.findIndex((c) => c.includes('pkill')), j = d.log.findIndex((c) => c.includes('setsid'));
  assert.ok(i >= 0 && j > i);
  assert.ok(d.log.includes('shell settings delete secure enabled_accessibility_services'));  // quitar y poner
});

test('prepare en teléfono con módulo Magisk: nunca lanza un daemon propio, espera al de service.sh', async () => {
  const d = fakeDevice({ su: 'uid=0(root) gid=0(root)\n', app: true, a11y: A11Y });
  // scripts de root: el primero pregunta por el módulo; los demás son el status (responde cuando service.sh ya lo lanzó)
  d.nextScript = () => (d.scripts === 1 ? 'modulo\n' : d.daemon ? 'ok\n' : '');
  const r = await prepareDevice('985cd7aa', { run: d.run, wait: async () => { d.daemon = true; } });  // service.sh lo lanza mientras se espera
  assert.equal(r.profile, 'magisk'); assert.equal(r.daemon, 'lanzado');
  assert.ok(!d.log.some((c) => c.includes('setsid')), 'con el módulo no se lanza un daemon propio');
  assert.ok(d.log.some((c) => c.startsWith('push ')), 'en magisk los comandos de root van como script');
});

test('prepare sin el Inspector instalado o sin root da error claro', async () => {
  await assert.rejects(prepareDevice('emulator-5560', { run: fakeDevice({ installed: false }).run, wait: noWait }), /no está instalado/);
  await assert.rejects(prepareDevice('noroot-1', { run: fakeDevice({ su: 'su: not found' }).run, wait: noWait }), /no da root/);
});

test('prepare: los servicios de accesibilidad van entre comillas simples (un $Inner no se expande en el sh remoto)', async () => {
  const d = fakeDevice({ daemon: true, app: false, a11y: 'com.x/.Svc$Inner' });
  await prepareDevice('emulator-5561', { run: d.run, wait: noWait });
  assert.ok(d.log.some((c) => c === `shell settings put secure enabled_accessibility_services 'com.x/.Svc$Inner:${A11Y}'`), d.log.join('\n'));
});

test('stopApp en emulador: corre InspectorCtl stop <pkg> como root y exige ok', async () => {
  const d = fakeDevice({ qemu: true });
  const base = d.run;
  d.run = async (args) => (args[3]?.includes('InspectorCtl stop ') ? (d.log.push(args.slice(2).join(' ')), d.stopOut) : base(args));
  d.stopOut = 'ok\n';
  assert.deepEqual(await stopApp('emulator-5554', 'com.example.app', { run: d.run }), { pkg: 'com.example.app', stopped: true });
  assert.ok(d.log.some((c) => c.includes('app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl stop com.example.app')));
  d.stopOut = 'err no-response\n';
  await assert.rejects(stopApp('emulator-5554', 'com.example.app', { run: d.run }), /err no-response/);
  await assert.rejects(stopApp('emulator-5554', 'x; rm -rf /', { run: d.run }), /no válido/);
});
