import { InspectorError } from './transport.js';

// Sin espacios, `"` ni `\` (ni vacío) → igual; si no, entre comillas con \" y \\ escapados.
// OJO: el servidor real de la fase 3 no tokeniza comillas (split(' ')): solo para comandos nuevos.
export function quoteArg(s) {
  s = String(s);
  if (/[\n\r]/.test(s)) throw new InspectorError('un argumento no puede llevar saltos de línea', 2);
  if (s !== '' && !/[ "\\]/.test(s)) return s;
  return '"' + s.replace(/[\\"]/g, '\\$&') + '"';
}
