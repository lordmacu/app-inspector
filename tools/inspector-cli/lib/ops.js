import { quoteArg } from './quote.js';
import { InspectorError } from './transport.js';

// Cada operación arma la línea del socket de consultas: { line, timeoutMs? }. Los comandos de las fases 4-8
// (sessions, bp, summary…) pasan sus argumentos tal cual; la gramática final la fija el plan de su fase.
const PKG = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
const build = (cmd, ...parts) => parts.flat().filter((p) => p !== undefined && p !== null && p !== false)
  .reduce((acc, p) => acc + ' ' + quoteArg(p), cmd);
const opt = (name, v) => (v === undefined || v === null ? [] : [`--${name}`, v]);
const optAll = (name, vs = []) => vs.flatMap((v) => [`--${name}`, v]);
const req = (pkg) => {
  if (!PKG.test(pkg ?? '')) throw new InspectorError(`paquete no válido: ${pkg ?? '(falta)'}`, 2);
  return pkg;
};
const sess = (s) => s ?? 'live';
const line = (cmd, pkg, ...rest) => ({ line: build(cmd, req(pkg), ...rest) });
const passthrough = (cmd) => (pkg, ...rest) => line(cmd, pkg, ...rest);

export const ops = {
  apps: () => ({ line: 'apps' }),
  sessions: (pkg) => line('sessions', pkg),
  launch: (pkg, { trace = false, include = [] } = {}) => ({ ...line('launch', pkg, trace ? '1' : '0', ...include), timeoutMs: 120_000 }),
  trace: (pkg, o = {}) => line('trace', pkg, sess(o.session), opt('after', o.after), opt('limit', o.limit),
    opt('since-ms', o.since === undefined ? undefined : Math.round(Number(o.since) * 1000)), optAll('include', o.include)),
  events: (pkg, o = {}) => line('events', pkg, sess(o.session), opt('category', o.category), opt('after', o.after), opt('limit', o.limit)),
  // `all` = origen (traza/red) + texto en el heap + capturas (ruling a); cada parte es una línea
  findValue: (pkg, text, where = 'all') => {
    if (!['all', 'trace', 'heap', 'captures'].includes(where)) throw new InspectorError(`--where no válido: ${where}`, 2);
    const parts = { origin: line('find-value', pkg, text), heap: line('heap-text', pkg, text), captures: line('captures', pkg, '--text', text) };
    if (where === 'all') return { parts };
    const k = where === 'trace' ? 'origin' : where;
    return { parts: { [k]: parts[k] } };
  },
  screen: (pkg) => line('screen', pkg),
  ui: (pkg) => line('ui', pkg),
  net: (pkg, o = {}) => line('net', pkg, sess(o.session), opt('url', o.url), opt('limit', o.limit)),
  netGet: (pkg, id, o = {}) => line('net-get', pkg, sess(o.session), id),
  heap: (pkg, cls, o = {}) => line('heap', pkg, cls, opt('max', o.max)),
  object: (pkg, ref) => line('object', pkg, ref),
  get: (pkg, target) => line('get', pkg, target),
  methods: (pkg, cls, o = {}) => line('methods', pkg, cls, o.inherited && '--inherited'),
  call: (pkg, method, argsJson = '[]', o = {}) => ({
    ...line('call', pkg, method, argsJson, opt('on', o.on), o.onMain && '--on-main', opt('timeout', o.timeout)),
    timeoutMs: (Number(o.timeout ?? 5) + 10) * 1000, // timeout pedido + 10 s
  }),
  bp: passthrough('bp'),
  rule: passthrough('rule'),
  netRule: passthrough('net-rule'),
  iv: passthrough('iv'),
  summary: (pkg, o = {}) => line('summary', pkg, o.session),
  bookmarks: passthrough('bookmarks'),
  taps: passthrough('taps'),
  profile: passthrough('profile'),
  jank: passthrough('jank'),
  diff: passthrough('diff'),
  exceptions: passthrough('exceptions'),
  follow: passthrough('follow'),
};
