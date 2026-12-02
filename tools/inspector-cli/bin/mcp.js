#!/usr/bin/env node
import { realpathSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { toolDefinitions } from '../lib/tools.js';
import { compact } from '../lib/compact.js';
import { query, verifyPeer, close, InspectorError, DEFAULT_SERIAL } from '../lib/transport.js';

const version = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')).version ?? '0.0.0';

/** Pide una línea al Inspector; un comando que esta versión no conoce sale como InspectorError con `unsupported`. */
function makeAsk({ serial, verify }) {
  return async (r) => {
    if (verify) await verifyPeer(serial);
    try { return await query(r.line, { serial, timeoutMs: r.timeoutMs }); } catch (e) {
      if (e.code === 4 && e.message === 'pedido no válido') {
        const err = new InspectorError(`esta versión del Inspector no soporta \`${r.line.split(' ')[0]}\` o rechazó los argumentos (revisa pkg, sesión y texto)`, 4);
        err.unsupported = true;
        throw err;
      }
      throw e;
    }
  };
}

export function createServer({ serial = process.env.ANDROID_SERIAL || DEFAULT_SERIAL, readOnly = false, verify = true } = {}) {
  const server = new McpServer({ name: 'app-inspector', version });
  const ctx = { serial, ask: makeAsk({ serial, verify }) };
  for (const t of toolDefinitions({ readOnly })) {
    server.registerTool(t.name, { title: t.title, description: t.description, inputSchema: t.inputSchema, annotations: t.annotations }, async (args) => {
      try {
        return { content: [{ type: 'text', text: JSON.stringify(compact(await t.run(args, ctx))) }] };
      } catch (e) {
        const msg = e instanceof InspectorError ? e.message : `error interno: ${e?.message ?? e}`;
        return { isError: true, content: [{ type: 'text', text: msg }] };
      }
    });
  }
  return server;
}

function parseArgs(argv, env = process.env) {
  const o = { readOnly: env.APP_INSPECTOR_READ_ONLY === '1', verify: true };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--serial') { o.serial = argv[++i]; if (!o.serial) throw new Error('falta el valor de --serial'); }
    else if (argv[i] === '--read-only') o.readOnly = true;
    else if (argv[i] === '--no-verify-peer') o.verify = false;
    else throw new Error(`opción desconocida: ${argv[i]}`);
  }
  return o;
}

function isMain() {
  try { return realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url)); } catch { return false; }
}
if (isMain()) {
  let opts;
  try { opts = parseArgs(process.argv.slice(2)); } catch (e) { process.stderr.write(`${e.message}\nuso: mcp.js [--serial s] [--read-only] [--no-verify-peer]\n`); process.exit(2); }
  const server = createServer(opts);
  const bye = () => close().finally(() => process.exit(0));
  process.once('SIGINT', bye);
  process.once('SIGTERM', bye);
  process.stdin.once('end', bye);
  await server.connect(new StdioServerTransport());
}
