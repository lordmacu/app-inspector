#!/usr/bin/env node
import { realpathSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { toolDefinitions, closeWebviewSessions } from '../lib/tools.js';
import { withGoHint } from '../lib/ops.js';
import { compact } from '../lib/compact.js';
import { query, verifyPeer, close, InspectorError, resolveSerial } from '../lib/transport.js';
import { startWeb } from '../lib/webserver.js';
import { INSTRUCTIONS } from '../lib/help.js';
import { prepareDevice } from '../lib/prepare.js';
import { loadDecoders } from '../lib/decoders.js';

const MCP_HINT = 'inspector_device use <serial> (inspector_device list los muestra)';
const version = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')).version ?? '0.0.0';

/** Pide una línea al Inspector; un comando que esta versión no conoce sale como InspectorError que `unavailableOf` (lib/ops.js) reconoce. */
function makeAsk({ getSerial, verify, prepare = prepareDevice }) {
  const checked = new Set();
  // una sola preparación en vuelo por serial: un pedido concurrente (o la ruta de error) espera a la misma en vez de lanzar otro daemon
  const inflight = new Map();
  const prep = (serial) => {
    if (!inflight.has(serial)) inflight.set(serial, prepare(serial).catch((e) => ({ error: e.message })).finally(() => inflight.delete(serial)));
    return inflight.get(serial);
  };
  return async (r) => {
    const serial = r.serial ?? await getSerial(); // r.serial: un pedido multipaso (dex_dump) fija el dispositivo una vez
    // autónomo: inspectord y la accesibilidad listos antes del primer pedido y de cada launch/reconnect (sin cambios si ya lo están)
    if (!checked.has(serial) || /^(launch|reconnect) /.test(r.line)) {
      checked.add(serial);
      const p = await prep(serial);
      if (p.error) process.stderr.write(`preparar ${serial}: ${p.error}\n`);
    } else await inflight.get(serial); // ya marcado pero aún preparando: esperar en vez de pedir con el daemon a medio lanzar
    try {
      if (verify) await verifyPeer(serial);
      return await query(r.line, { serial, timeoutMs: r.timeoutMs, body: r.body });
    } catch (e) {
      if (e.code === 4 && e.message === 'pedido no válido') {
        throw new InspectorError(`esta versión del Inspector no soporta \`${r.line.split(' ')[0]}\` o rechazó los argumentos (revisa pkg, sesión y texto)`, 4);
      }
      // sin socket del Inspector: se prepara y se pide reintentar (no se reenvía solo: un comando que modifica podría ejecutarse dos veces)
      if (e.code === 3 && /accesibilidad|no se pudo hablar con el Inspector/.test(e.message)) {
        const p = await prep(serial);
        if (p.error) throw new InspectorError(`${e.message}; al preparar el dispositivo: ${p.error}`, 3);
        if (p.daemon !== 'ya estaba' || p.accessibility !== 'ya estaba') {
          throw new InspectorError(`${e.message}. Ya preparé el dispositivo (inspectord ${p.daemon}, accesibilidad ${p.accessibility}): vuelve a intentarlo`, 3);
        }
      }
      throw e;
    }
  };
}

const GO_TOOLS = new Set(['inspector_modules', 'inspector_classes', 'inspector_methods', 'inspector_heap_find']);

/** device: {serial} mutable de este proceso (inspector_device use lo cambia); sin serial se autodetecta en el primer uso. */
/** Contexto que reciben las herramientas (`run(args, ctx)`); lo comparten el servidor MCP y `inspector tool` (CLI). */
export function makeCtx({ serial, readOnly = false, verify = true, recipes = null, device = { serial: serial ?? null } } = {}) {
  const getSerial = async () => (device.serial ??= await resolveSerial(undefined, MCP_HINT));
  const panel = makePanel({ device, getSerial, readOnly, verify, recipes });
  return { device, getSerial, readOnly, verify, recipes, ask: makeAsk({ getSerial, verify }), panel };
}

export function createServer({ serial, readOnly = false, verify = true, recipes = null, device = { serial: serial ?? null } } = {}) {
  const server = new McpServer({ name: 'app-inspector', version }, { instructions: INSTRUCTIONS });
  const ctx = makeCtx({ readOnly, verify, recipes, device });
  const panel = ctx.panel;
  for (const t of toolDefinitions({ readOnly })) {
    server.registerTool(t.name, { title: t.title, description: t.description, inputSchema: t.inputSchema, annotations: t.annotations }, async (args) => {
      try {
        // al reconectar o cambiar de dispositivo el cliente puede tener cacheado un tools/list viejo: que lo pida de nuevo (no lanza sin transporte)
        let r;
        try { r = await t.run(args, ctx); } finally { if (t.name === 'inspector_reconnect') server.sendToolListChanged(); }
        if (t.name === 'inspector_device' && args.action === 'use') server.sendToolListChanged();
        let out = compact(r);
        if (GO_TOOLS.has(t.name)) { // el aviso es opcional: solo si la respuesta sigue cabiendo igual (no fuerza recorte)
          const h = compact(withGoHint(r, { readOnly }));
          const { hint, ...rest } = h ?? {};
          if (hint && JSON.stringify(rest) === JSON.stringify(out)) out = h;
        }
        return { content: [{ type: 'text', text: JSON.stringify(out) }] };
      } catch (e) {
        const msg = e instanceof InspectorError ? e.message : `error interno: ${e?.message ?? e}`;
        return { isError: true, content: [{ type: 'text', text: msg }] };
      }
    });
  }
  server.panel = panel; // main lo abre con --web y lo cierra al salir
  return server;
}

/** Único camino del panel web dentro del proceso MCP (--web e inspector_panel): comparte forward, verificación y dispositivo activo. */
function makePanel({ device, getSerial, readOnly, verify, recipes = null }) {
  let web = null, opening = null;
  const info = async () => (web ? { open: true, url: `http://127.0.0.1:${web.port}`, readOnly, serial: await getSerial().catch(() => null) } : { open: false });
  return {
    status: info,
    url: () => (web ? `http://127.0.0.1:${web.port}` : null),
    open: async (port = 0) => {
      if (!web) web = await (opening ??= startWeb({ device, getSerial, readOnly, verify, recipes, port }).finally(() => { opening = null; }));
      return info();
    },
    close: async () => { const w = web; web = null; await w?.close(); },
  };
}

function parseArgs(argv, env = process.env) {
  const o = { readOnly: env.APP_INSPECTOR_READ_ONLY === '1', verify: true,
    web: env.APP_INSPECTOR_WEB === '1', webPort: env.APP_INSPECTOR_WEB_PORT ? Number(env.APP_INSPECTOR_WEB_PORT) : 0 };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--serial') { o.serial = argv[++i]; if (!o.serial) throw new Error('falta el valor de --serial'); }
    else if (argv[i] === '--read-only') o.readOnly = true;
    else if (argv[i] === '--no-verify-peer') o.verify = false;
    else if (argv[i] === '--web') { o.web = true; if (/^\d+$/.test(argv[i + 1] ?? '')) o.webPort = Number(argv[++i]); }
    else if (argv[i] === '--decoders') { o.decoders = argv[++i]; if (!o.decoders) throw new Error('falta el valor de --decoders'); }
    else throw new Error(`opción desconocida: ${argv[i]}`);
  }
  if (!Number.isInteger(o.webPort) || o.webPort < 0 || o.webPort > 65535) throw new Error('puerto del panel web no válido');
  return o;
}

function isMain() {
  try { return realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url)); } catch { return false; }
}
if (isMain()) {
  let opts, recipes;
  try { opts = parseArgs(process.argv.slice(2)); } catch (e) { process.stderr.write(`${e.message}\nuso: mcp.js [--serial s] [--read-only] [--no-verify-peer] [--web [puerto]] [--decoders ruta]\n`); process.exit(2); }
  // Decodificadores: --decoders <ruta> o ~/.inspector/decoders.json (ausente = ninguno). Config mal formada = error claro y no arranca.
  try { recipes = loadDecoders(opts.decoders); } catch (e) { process.stderr.write(`${e.message}\n`); process.exit(2); }
  const device = { serial: opts.serial ?? null };
  const server = createServer({ ...opts, recipes, device });
  if (opts.web) {
    // el panel comparte proceso, forward y verificación con el MCP; la URL va por stderr (stdout es el canal MCP)
    // si el panel no abre (p. ej. puerto ocupado) el MCP sigue; solo se avisa por stderr
    try {
      process.stderr.write(`panel web: ${(await server.panel.open(opts.webPort)).url}\n`);
    } catch (e) { process.stderr.write(`panel web: ${e.message}\n`); }
  }
  const bye = () => server.panel.close().catch(() => {}).finally(() => closeWebviewSessions().then(() => close()).finally(() => process.exit(0)));
  process.once('SIGINT', bye);
  process.once('SIGTERM', bye);
  process.stdin.once('end', bye);
  await server.connect(new StdioServerTransport());
}
