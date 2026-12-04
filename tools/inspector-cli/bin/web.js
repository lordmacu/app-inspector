#!/usr/bin/env node
import { startWeb } from '../lib/webserver.js';
import { close, resolveSerial } from '../lib/transport.js';
import { loadDecoders, defaultDecodersPath } from '../lib/decoders.js';

function parseArgs(argv, env = process.env) {
  const o = { readOnly: env.APP_INSPECTOR_READ_ONLY === '1', verify: true, port: 0 };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--serial') { o.serial = argv[++i]; if (!o.serial) throw new Error('falta el valor de --serial'); }
    else if (a === '--port') { o.port = Number(argv[++i]); if (!Number.isInteger(o.port) || o.port < 0 || o.port > 65535) throw new Error('--port no válido'); }
    else if (a === '--read-only') o.readOnly = true;
    else if (a === '--no-verify-peer') o.verify = false;
    else if (a === '--decoders') { o.decoders = argv[++i]; if (!o.decoders) throw new Error('falta el valor de --decoders'); }
    else throw new Error(`opción desconocida: ${a}`);
  }
  return o;
}

let opts;
try { opts = parseArgs(process.argv.slice(2)); }
catch (e) { process.stderr.write(`${e.message}\nuso: web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]\n`); process.exit(2); }

let web;
try {
  opts.serial = await resolveSerial(opts.serial);
  opts.recipes = loadDecoders(opts.decoders ?? defaultDecodersPath());
  web = await startWeb(opts);
}
catch (e) { process.stderr.write(`${e.message}\n`); process.exit(1); }
process.stdout.write(`Panel del Inspector: http://127.0.0.1:${web.port}  (serial ${opts.serial}${opts.readOnly ? ', solo lectura' : ''})\nCtrl+C para salir.\n`);
const bye = () => web.close().catch(() => {}).finally(() => close().finally(() => process.exit(0)));
process.once('SIGINT', bye);
process.once('SIGTERM', bye);
