// Ayuda para agentes: temas leídos de help/*.md del paquete (por sección `## …`) y el catálogo generado desde toolDefinitions.
import { readFile } from 'node:fs/promises';
import { InspectorError } from './transport.js';

const DOCS = new URL('../help/', import.meta.url);

/** tema → resumen + fuente (archivo de help/ y, opcional, título de la sección `## `). Sin file: lo arma tools.js. */
export const TOPICS = {
  flujo: { summary: 'pasos recomendados: descubrir, lanzar, observar, llamar, intervenir, limpiar', file: 'mcp-app-inspector.md', section: '5. Flujo para un agente' },
  permisos: { summary: 'qué puertas tiene cada app (habilitada, llamar, intervenir) y quién las abre', file: 'mcp-app-inspector.md', section: '3. Permisos' },
  limites: { summary: 'recortes de respuesta, paginación, errores y límites conocidos', file: 'mcp-app-inspector.md', section: '6. Límites y notas' },
  herramientas: { summary: 'catálogo de herramientas de esta sesión (generado del código)' },
  estado: { summary: 'situación actual del Inspector: dispositivo activo, dispositivos conectados, solo lectura, panel y apps (no es el estado en vivo de la app: para eso, estado-en-vivo)' },
  red: { summary: 'traza, eventos, red y consulta de sesiones (referencia de comandos)', file: 'cli-referencia.md', section: '3. Traza y consulta de sesiones' },
  memoria: { summary: 'heap, objetos y capturas de memoria', file: 'cli-referencia.md', section: '4. Memoria' },
  api: { summary: 'leer campos y llamar métodos de la app', file: 'cli-referencia.md', section: '6. API para la PC: leer y llamar' },
  intervenir: { summary: 'breakpoints, reglas de valor y de red, deshacer', file: 'cli-referencia.md', section: '7. Intervenir' },
  'tls-nativo': { summary: 'capturar TLS nativo (BoringSSL/Cronet) que los ganchos Java no ven', file: 'captura-tls-nativa.md' },
  'hooks-nativos': { summary: 'enganchar funciones de un .so por patrón o dirección y volcar registros', file: 'hooks-nativos.md' },
  'memoria-nativa': { summary: 'listar .so cargados y leer/buscar bytes en su memoria', file: 'memoria-nativa.md' },
  'estado-en-vivo': { summary: 'estado en vivo de la app: vigilar campos, contenedores y memoria nativa: valor actual, historial con valor anterior y búsqueda', file: 'estado-en-vivo.md' },
  panel: { summary: 'panel web en el navegador: qué es, cómo abrirlo (inspector_panel) y sus límites de seguridad', file: 'mcp-app-inspector.md', section: '7. Panel web' },
  memcap: { summary: 'capturar el claro de un cliente HTTP nativo que cifra en su propia lib (memcpy por GOT)', file: 'manual-memcap.md' },
};

export async function readTopic(name, topics = TOPICS) {
  const t = topics[name];
  if (!t) throw new InspectorError(`tema desconocido: ${name}; temas: ${Object.keys(topics).join(', ')}`, 2);
  const where = `help/${t.file}${t.section ? ` § ${t.section}` : ''}`;
  let text;
  try { text = (await readFile(new URL(t.file, DOCS), 'utf8')).replace(/\r\n/g, '\n'); }
  catch { throw new InspectorError(`la ayuda ${name} apunta a ${where}, que no existe`, 4); }
  if (!t.section) return text;
  const lines = text.split('\n');
  const start = lines.indexOf(`## ${t.section}`);
  if (start < 0) throw new InspectorError(`la ayuda ${name} apunta a ${where}, que no existe`, 4);
  const end = lines.findIndex((l, i) => i > start && l.startsWith('## '));
  return lines.slice(start, end < 0 ? undefined : end).join('\n').trimEnd();
}

/** Títulos `## ` de un texto (los de un bloque de código no cuentan porque los docs no los usan). */
export const sectionTitles = (text) => text.split('\n').filter((l) => l.startsWith('## ')).map((l) => l.slice(3));

/** Devuelve solo la sección `## ` pedida: por número inicial ("0" casa `## 0. …`) o por prefijo del título (sin distinguir mayúsculas). */
export function pickSection(text, section) {
  const lines = text.split('\n');
  const want = String(section).trim().toLowerCase();
  const heads = lines.map((l, i) => [l, i]).filter(([l]) => l.startsWith('## '));
  const found = heads.find(([l]) => {
    const title = l.slice(3).toLowerCase();
    const num = /^(\d+)\./.exec(title)?.[1];
    return (/^\d+$/.test(want) && num === want) || title.startsWith(want) || title.replace(/^\d+\.\s*/, '').startsWith(want);
  });
  if (!found) throw new InspectorError(`sección no encontrada: ${section}; secciones: ${heads.map(([l]) => l.slice(3)).join(' | ') || '(este tema no tiene secciones ##)'}`, 2);
  const end = heads.find(([, i]) => i > found[1]);
  return lines.slice(found[1], end ? end[1] : undefined).join('\n').trimEnd();
}

export const helpIndex = () => Object.entries(TOPICS).map(([k, t]) => `- ${k}: ${t.summary}`).join('\n');

export const toolsCatalog = (defs) => defs.map((d) =>
  `- ${d.name} — ${d.title}${d.annotations?.readOnlyHint ? ' (solo lectura)' : ''}: ${d.description}`).join('\n');

/** Índice compacto: una línea por tool (nombre + título), marca las de solo lectura. Mapa completo para el agente que no sabe por dónde empezar. */
export const toolsIndex = (defs) => defs.map((d) =>
  `- ${d.name}${d.annotations?.readOnlyHint ? ' (solo lectura)' : ''}: ${d.title}`).join('\n');

export const INSTRUCTIONS = `App Inspector: mira por dentro una app Android que corre en un dispositivo con root (aunque sea release y esté ofuscada): métodos que se ejecutan y con qué datos, red, pantalla, heap y memoria nativa; y, con permiso, llama métodos y cambia valores o respuestas de red. No modifica ni re-firma el APK.
¿No sabés por dónde empezar o qué herramienta existe? Primer gesto ante cualquier duda: llamá inspector_help SIN argumentos → índice completo (primerPaso con el flujo, herramientas con TODAS las tools, index con los temas). Para la invocación exacta de una tool, mirá su esquema; para una tarea concreta, inspector_help <tema>.
Documentación paso a paso (guías y recetas): https://lordmacu.github.io/app-inspector/ (recetas en /recetas/: capturar red, sacar el dex descifrado de memoria, decompilar un .dex a smali/Java, volcar una clase, usar la app como oráculo de firma, cripto en memoria, anti-tamper…; referencia de cada tool del MCP en /mcp/). TODA la doc en un solo archivo para ingerir de una: https://lordmacu.github.io/app-inspector/llms-full.txt (índice: /llms.txt). Ante una tarea concreta, LEÉ la receta correspondiente antes de improvisar.
Flujo: inspector_apps (elige un pkg habilitado) → inspector_launch {trace:true} → observar (inspector_screen, inspector_ui_tree, inspector_screenshot, inspector_trace, inspector_network, inspector_find_value, inspector_heap_find…) → si hay permiso, inspector_call / inspector_breakpoint / inspector_rule / inspector_tap / inspector_input → inspector_undo_all al terminar.
Pantalla: inspector_ui_tree da el árbol de vistas (cls, viewId, text, bounds, clickable) y el tamaño de pantalla; inspector_screenshot guarda un PNG en el PC (necesita sesión grabando). Con «Permitir intervenir», inspector_tap toca el centro de un nodo (por viewId o id del árbol, más fiable que adivinar coordenadas) e inspector_input escribe texto o teclas (back/home/recents/notifications/enter).
Permisos: cada app tiene puertas en el teléfono (habilitada, "Permitir llamar", "Permitir intervenir"). inspector_permission {pkg, permission: call|intervene, on} cambia el ajuste al instante, sin confirmar en el teléfono (la app debe estar habilitada); queda en el log de intervenciones. Si la app ya está viva y se lanzó sin ese permiso, la respuesta trae relaunch:true: hay que relanzarla (inspector_launch) para que surta efecto. Sin permiso, la herramienta responde isError: enciéndelo con inspector_permission (por defecto vienen apagadas).
No puede: trabajar sin root; ver TLS nativo (Cronet/BoringSSL) sin lanzar con nativeTls; garantizar traza/heap/llamadas completas en apps release de teléfonos físicos (JVMTI limitado).
Respuestas: recortadas a ~24 KB (truncated:true); trace/events paginan con next → after.
Panel web: si el usuario quiere verlo en el navegador, inspector_panel lo abre y da la URL (http://127.0.0.1:…); inspector_help panel da el detalle.
Dispositivo: esta sesión habla con un solo dispositivo a la vez. inspector_device list muestra los conectados y el activo; inspector_device use <serial> cambia en caliente. Si inspectord no responde o la accesibilidad del Inspector está apagada, el MCP lo arregla solo (antes del primer pedido, de cada launch y tras un fallo de conexión); inspector_device prepare lo fuerza.
Estado en vivo: inspector_state vigila campos (watch Clase.campo), contenedores (frameworks on: StateFlow/LiveData/Compose) y memoria nativa (watch-native) sin "Permitir intervenir"; current/history/search muestran valor actual, anterior → nuevo y dónde nació un valor. Para ver el arranque, vigila ANTES de inspector_launch. Antes de usarlo lee la receta: inspector_help {topic:"estado-en-vivo", section:"0"} (qué acción usar, cómo leer la respuesta y qué hacer ante cada error). Con mapping, un escritor «(ambiguo)» es una lista de candidatos que incluye el real.
Ayuda: inspector_help sin tema da el índice; inspector_help estado da la situación actual del Inspector (dispositivo, solo lectura, apps y permisos; NO es el estado en vivo de la app: ese es el tema estado-en-vivo); inspector_help <tema> [section] (los temas largos devuelven la lista sections y el comienzo: pide una con section, p. ej. "0" o el principio del título) (flujo, permisos, limites, herramientas, red, memoria, api, intervenir, tls-nativo, hooks-nativos, memoria-nativa, memcap, estado-en-vivo) da el detalle.`;
