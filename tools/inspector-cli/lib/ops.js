import { quoteArg } from './quote.js';
import { InspectorError } from './transport.js';

// Cada operación arma la línea del socket de consultas: { line, timeoutMs? }.
const PKG = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const build = (cmd, ...parts) => parts.flat().filter((p) => p !== undefined && p !== null && p !== false)
  .reduce((acc, p) => acc + ' ' + quoteArg(p), cmd);
const opt = (name, v) => (v === undefined || v === null ? [] : [`--${name}`, v]);
const req = (pkg) => {
  if (!PKG.test(pkg ?? '')) throw new InspectorError(`paquete no válido: ${pkg ?? '(falta)'}`, 2);
  return pkg;
};
const line = (cmd, pkg, ...rest) => ({ line: build(cmd, req(pkg), ...rest) });
const passthrough = (cmd) => (pkg, ...rest) => line(cmd, pkg, ...rest);

// Solo get/methods/call/find-value tienen gramática fijada por el plan de esta fase; el resto es passthrough puro
// (`<cmd> <pkg> args…`, sin flags interpretados) hasta que su fase fije la línea.
export const ops = {
  apps: () => ({ line: 'apps' }),
  launch: (pkg, { trace = false } = {}) => ({ ...line('launch', pkg, trace ? '1' : '0'), timeoutMs: 120_000 }),
  screen: (pkg) => line('screen', pkg),
  ui: (pkg) => line('ui', pkg),
  get: (pkg, target) => line('get', pkg, target),
  methods: (pkg, cls, o = {}) => line('methods', pkg, cls, o.inherited && '--inherited'),
  call: (pkg, method, argsJson = '[]', o = {}) => ({
    ...line('call', pkg, method, argsJson, opt('on', o.on), o.onMain && '--on-main', opt('timeout', o.timeout)),
    timeoutMs: (Number(o.timeout ?? 5) + 10) * 1000, // timeout pedido + 10 s
  }),
  // `all` = origen + texto en el heap + capturas (ruling a); los nombres de las partes son provisionales: lo no soportado sale como unavailable
  findValue: (pkg, text, where = 'all') => {
    if (!['all', 'trace', 'heap', 'captures'].includes(where)) throw new InspectorError(`--where no válido: ${where}`, 2);
    const parts = { origin: line('find-value', pkg, text), heap: line('heap-text', pkg, text), captures: line('captures', pkg, '--text', text) };
    if (where === 'all') return { parts };
    const k = where === 'trace' ? 'origin' : where;
    return { parts: { [k]: parts[k] } };
  },
  raw: (pkg, cmd, ...args) => line(cmd, pkg, ...args),
};
for (const c of ['sessions', 'trace', 'events', 'net', 'net-get', 'heap', 'object', 'summary', 'bookmarks', 'taps', 'profile', 'jank', 'diff',
  'exceptions', 'follow', 'bp', 'rule', 'net-rule', 'iv']) {
  ops[c.replace(/-(.)/g, (_, x) => x.toUpperCase())] = passthrough(c);
}
