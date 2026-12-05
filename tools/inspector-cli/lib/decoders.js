import crypto from 'node:crypto';
import zlib from 'node:zlib';
import os from 'node:os';
import fs from 'node:fs';
import path from 'node:path';
import { z } from 'zod';
import { InspectorError } from './transport.js';
import { LIMITS } from './compact.js';

// Decodificadores de respuesta: una "receta" declarativa por patrón de URL transforma el cuerpo capturado
// con primitivas FIJAS (node:crypto/node:zlib). Nunca ejecuta código del cuerpo ni de la config, ni habla por red.

// --- Esquema estricto (zod): rechaza llaves y pasos desconocidos. ---
const Ref = z.object({
  hex: z.string().regex(/^[0-9a-fA-F]*$/).optional(),
  base64: z.string().optional(),
  utf8: z.string().optional(),
  header: z.string().min(1).optional(),
  enc: z.enum(['hex', 'base64', 'utf8']).optional(), // cómo interpretar un valor de cabecera (por defecto utf8)
  body: z.object({ off: z.number().int().min(0), len: z.number().int().min(1) }).strict().optional(),
}).strict().refine(
  (r) => ['hex', 'base64', 'utf8', 'header', 'body'].filter((k) => r[k] !== undefined).length === 1,
  'una clave/nonce debe venir de exactamente una fuente: hex, base64, utf8, header o body',
);
const NOARG = z.enum(['base64', 'hex', 'gunzip', 'inflate', 'sha256', 'utf8', 'json']);
const Step = z.union([
  NOARG, // atajo: "base64" equivale a { op: "base64" }
  z.object({ op: NOARG }).strict(),
  z.object({ op: z.literal('slice'), off: z.number().int().min(0).default(0), len: z.number().int().min(1).optional() }).strict(),
  z.object({ op: z.literal('aes-ctr'), key: Ref, nonce: Ref }).strict(),
  z.object({ op: z.literal('aes-gcm'), key: Ref, nonce: Ref, tag: Ref.optional() }).strict(),
]);
const Recipe = z.object({ name: z.string().min(1), url: z.string().min(1), steps: z.array(Step).min(1) }).strict();
const Schema = z.object({ recipes: z.array(Recipe).min(1) }).strict();

const norm = (s) => (typeof s === 'string' ? { op: s } : s); // string → objeto

export function defaultDecodersPath() {
  return path.join(os.homedir(), '.inspector', 'decoders.json');
}

/** Carga y valida las recetas. `pathArg` = ruta explícita (--decoders); sin ella usa la de por defecto y devuelve null si no existe. */
export function loadDecoders(pathArg) {
  const explicit = pathArg != null;
  const p = explicit ? pathArg : defaultDecodersPath();
  let txt;
  try { txt = fs.readFileSync(p, 'utf8'); }
  catch (e) {
    if (!explicit && e.code === 'ENOENT') return null; // sin decoders configurados: no se cambia nada
    throw new InspectorError(`no se pudo leer los decodificadores (${p}): ${e.message}`, 2);
  }
  let data;
  try { data = JSON.parse(txt); }
  catch (e) { throw new InspectorError(`decoders.json no es JSON válido (${p}): ${e.message}`, 2); }
  const r = Schema.safeParse(data);
  if (!r.success) {
    const i = r.error.issues[0];
    throw new InspectorError(`decoders.json no válido (${p}): ${i ? `${i.path.join('.') || '(raíz)'}: ${i.message}` : 'estructura inesperada'}`, 2);
  }
  return r.data.recipes.map((rec) => ({ ...rec, steps: rec.steps.map(norm) }));
}

/** Primera receta cuyo patrón `url` aparezca (subcadena, sin distinguir mayúsculas) en la URL, o undefined. */
export function matchRecipe(recipes, url) {
  if (!recipes || !url) return undefined;
  const u = String(url).toLowerCase();
  return recipes.find((r) => u.includes(r.url.toLowerCase()));
}

const toBuf = (v) => (Buffer.isBuffer(v) ? v : typeof v === 'string' ? Buffer.from(v, 'utf8') : Buffer.from(JSON.stringify(v), 'utf8'));
const toStr = (v) => (typeof v === 'string' ? v : Buffer.isBuffer(v) ? v.toString('utf8') : JSON.stringify(v));

/** Resuelve una clave/nonce/tag a bytes de forma declarativa (valor fijo, cabecera o rango del cuerpo ORIGINAL). */
function resolveRef(ref, raw, headers) {
  if (ref.hex !== undefined) return Buffer.from(ref.hex, 'hex');
  if (ref.base64 !== undefined) return Buffer.from(ref.base64, 'base64');
  if (ref.utf8 !== undefined) return Buffer.from(ref.utf8, 'utf8');
  if (ref.body !== undefined) return raw.subarray(ref.body.off, ref.body.off + ref.body.len);
  // cabecera con nombre (sin distinguir mayúsculas); enc dice cómo leer el valor
  const h = (headers || []).find((x) => String(x.name).toLowerCase() === ref.header.toLowerCase());
  if (!h) throw new Error(`falta la cabecera ${ref.header}`);
  return Buffer.from(String(h.value), ref.enc || 'utf8');
}

function aes(mode, cur, step, raw, headers) {
  const key = resolveRef(step.key, raw, headers);
  if (![16, 24, 32].includes(key.length)) throw new Error(`la clave debe ser de 16, 24 o 32 bytes (es de ${key.length})`);
  const bits = key.length * 8;
  const data = toBuf(cur);
  if (mode === 'ctr') {
    const nonce = resolveRef(step.nonce, raw, headers);
    const iv = Buffer.alloc(16);
    nonce.copy(iv, 0, 0, Math.min(16, nonce.length)); // CTR usa bloque de 16 B; un nonce más corto se alinea a la izquierda
    const d = crypto.createDecipheriv(`aes-${bits}-ctr`, key, iv);
    return Buffer.concat([d.update(data), d.final()]);
  }
  const iv = resolveRef(step.nonce, raw, headers); // GCM: IV típico de 12 B
  const tag = step.tag ? resolveRef(step.tag, raw, headers) : data.subarray(data.length - 16);
  const ct = step.tag ? data : data.subarray(0, data.length - 16); // sin tag explícito: los últimos 16 B son el tag
  const d = crypto.createDecipheriv(`aes-${bits}-gcm`, key, iv);
  d.setAuthTag(tag);
  return Buffer.concat([d.update(ct), d.final()]);
}

// tope de lo que puede expandir un gunzip/inflate (bomba de descompresión)
export const MAX_INFLATE = 16 * 1024 * 1024;
const inflateWith = (fn, buf, max) => {
  try { return fn(buf, { maxOutputLength: max }); }
  catch (e) { if (e?.code === 'ERR_BUFFER_TOO_LARGE') throw new Error(`expande por encima del tope de ${max} bytes`); throw e; }
};

function applyStep(cur, step, raw, headers, maxInflate = MAX_INFLATE) {
  switch (step.op) {
    case 'base64': return Buffer.from(toStr(cur).trim(), 'base64');
    case 'hex': return Buffer.from(toStr(cur).trim(), 'hex');
    case 'gunzip': return inflateWith(zlib.gunzipSync, toBuf(cur), maxInflate);
    case 'inflate': return inflateWith(zlib.inflateSync, toBuf(cur), maxInflate);
    case 'sha256': return crypto.createHash('sha256').update(toBuf(cur)).digest();
    case 'slice': { const b = toBuf(cur); return b.subarray(step.off, step.len === undefined ? b.length : step.off + step.len); }
    case 'utf8': return toBuf(cur).toString('utf8');
    case 'json': return JSON.parse(toStr(cur));
    case 'aes-ctr': return aes('ctr', cur, step, raw, headers);
    case 'aes-gcm': return aes('gcm', cur, step, raw, headers);
    default: throw new Error(`paso desconocido: ${step.op}`); // no debería ocurrir (validado al cargar)
  }
}

const looksBinary = (buf) => {
  const n = Math.min(buf.length, 512);
  for (let i = 0; i < n; i++) { const b = buf[i]; if (b === 0 || (b < 0x20 && b !== 9 && b !== 10 && b !== 13)) return true; }
  return false;
};

/** Serializa el valor final a texto y lo recorta a maxBody bytes; decodedTotal = bytes totales antes de recortar. */
function finalize(cur, maxBody) {
  const str = typeof cur === 'string' ? cur
    : Buffer.isBuffer(cur) ? (looksBinary(cur) ? cur.toString('base64') : cur.toString('utf8'))
    : JSON.stringify(cur);
  const total = Buffer.byteLength(str, 'utf8');
  const decoded = total > maxBody ? Buffer.from(str, 'utf8').subarray(0, maxBody).toString('utf8') : str;
  return { decoded, decodedTotal: total };
}

/** Aplica la receta sobre el cuerpo crudo (Buffer). Devuelve {decoded, decodedTotal} o {error} nombrando el paso que falló. */
export function runRecipe(recipe, raw, headers = [], maxBody = LIMITS.maxBody, maxInflate = MAX_INFLATE) {
  let cur = raw;
  for (let i = 0; i < recipe.steps.length; i++) {
    const step = norm(recipe.steps[i]);
    try { cur = applyStep(cur, step, raw, headers, maxInflate); }
    catch (e) { return { error: `paso ${i + 1} (${step.op}): ${e.message}` }; }
  }
  return finalize(cur, maxBody);
}

/** Cuerpo crudo de net-get a Buffer según su `encoding` (base64 binario, o texto utf8/decoded del agente). */
const rawBuffer = (body, encoding) => (encoding === 'base64' ? Buffer.from(body, 'base64') : Buffer.from(String(body), 'utf8'));

/**
 * Si una receta casa la URL del resultado de net-get, añade `decoder` (nombre) y `decoded`/`decodedTotal`
 * (o `error` si un paso falla). Sin receta que case no cambia nada. Muta y devuelve `result`.
 */
export function applyDecoder(result, recipes, { maxBody = LIMITS.maxBody } = {}) {
  if (!result || typeof result !== 'object' || !result.url) return result;
  const recipe = matchRecipe(recipes, result.url);
  if (!recipe) return result;
  result.decoder = recipe.name;
  const resp = result.response;
  if (!resp || resp.body == null || resp.body === '') { result.error = 'la respuesta no tiene cuerpo para descifrar'; return result; }
  const raw = rawBuffer(resp.body, resp.encoding);
  const headers = [...(resp.headers || []), ...(result.request?.headers || [])];
  const out = runRecipe(recipe, raw, headers, maxBody);
  if (out.error) result.error = out.error;
  else { result.decoded = out.decoded; result.decodedTotal = out.decodedTotal; }
  if (resp.truncated) result.decodeNote = 'el cuerpo capturado venía recortado: el descifrado puede estar incompleto';
  return result;
}
