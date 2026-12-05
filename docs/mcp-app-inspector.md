# MCP `app-inspector`: guía para agentes

## 1. Qué es

Servidor MCP local (stdio, nombre `app-inspector`) que te permite inspeccionar y manejar apps Android en un dispositivo o emulador a través del Inspector instalado en él (`com.lordmacu.inspector`). Habla con el Inspector por `adb forward tcp:0 localabstract:inspector.app` (socket `@inspector.app`). No hablas con la app directamente: siempre pasas por el Inspector.

Código fuente: `tools/inspector-cli/` (`bin/mcp.js`, `lib/tools.js`).

## 2. Puesta en marcha

Copia `tools/inspector-cli/mcp.example.json` como `.mcp.json` en la raíz del repo (las rutas relativas se resuelven desde la carpeta del proyecto):

```json
{
  "mcpServers": {
    "app-inspector": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js"]
    },
    "app-inspector-lectura": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js", "--read-only"]
    }
  }
}
```

O con la CLI de Claude Code:

```
claude mcp add app-inspector -- node tools/inspector-cli/bin/mcp.js
claude mcp add app-inspector-lectura -- node tools/inspector-cli/bin/mcp.js --read-only
```

Opciones de `mcp.js`: `--serial <s>`, `--read-only`, `--no-verify-peer`, `--decoders <ruta>`. Cualquier otra opción da error (código 2).

- **Dispositivo**: `--serial`, o la variable `ANDROID_SERIAL`; sin ninguno, el único dispositivo listo de `adb devices` (con varios, error con la lista). En caliente: `inspector_device list` / `inspector_device use <serial>` (la elección es de esa sesión MCP y también la sigue el panel `--web`). Hace falta `adb` (se busca en `ADB_PATH`, `ANDROID_HOME/platform-tools`, `%LOCALAPPDATA%\Android\Sdk\platform-tools` y por último el `adb` del PATH).
- **Dos modos** (decisión del dueño: las acciones van **activadas por defecto**):
  - Por defecto: 36 herramientas (26 de lectura/lanzar/dispositivo/ayuda/panel + 10 de acción).
  - `--read-only` (o `APP_INSPECTOR_READ_ONLY=1`): quita las 10 de acción; quedan 26. Por eso el ejemplo declara dos servidores.
  - Las herramientas de acción llevan `readOnlyHint: false`, así que Claude Code pide permiso en cada llamada.
- **Verificación del par**: antes del primer pedido se compara el uid de `@inspector.app` con el de `com.lordmacu.inspector`. `--no-verify-peer` la omite.
- **Debe estar corriendo en el dispositivo**: el Inspector con su servicio de accesibilidad activo (Ajustes > Accesibilidad); sin él el socket no acepta conexiones y las herramientas devuelven "el servicio de accesibilidad del Inspector está apagado o no acepta esta conexión". Además la app a inspeccionar debe estar habilitada en el Inspector. `inspector_screen` e `inspector_ui_tree` dependen de la accesibilidad (y de que la app esté en pantalla). El resto de la infraestructura (daemon `inspectord`, agente) la gestiona el Inspector; `inspector_launch` arranca la app con traza.

### Decodificadores de respuesta

Una **receta** declarativa por patrón de URL transforma, **en la PC**, el cuerpo de respuesta capturado. Se decodifica sobre el tráfico que ya se tiene: nada sale a la red y la clave **nunca abandona la máquina**. Las recetas se cargan de `--decoders <ruta>` o, por defecto, de `~/.inspector/decoders.json` (ausente = no cambia nada; mal formado = error claro y el MCP no arranca). `inspector_network` con `id` y el panel (pestaña **Descifrado**) aplican la primera receta cuyo patrón de `url` (subcadena, sin distinguir mayúsculas) aparezca en la URL.

Una receta es una lista de **pasos** de un conjunto FIJO que se aplican en orden sobre el cuerpo crudo (nunca ejecuta código del cuerpo ni de la config; solo `node:crypto`/`node:zlib`):

- `base64`, `hex` — decodifican el valor actual (texto) a bytes.
- `gunzip`, `inflate` — descomprimen.
- `slice` (`off`, `len` opcional) — recorta un rango de bytes.
- `aes-ctr` / `aes-gcm` (`key`, `nonce`, y `tag` opcional en GCM) — descifran. La clave/IV/tag salen de **una** fuente declarativa: `hex`, `base64` o `utf8` (valor fijo), `header` (cabecera con nombre, con `enc` = `hex`|`base64`|`utf8`) o `body` (`{off,len}` del cuerpo ORIGINAL). Clave de 16/24/32 B → AES-128/192/256.
- `sha256` — digesto.
- `utf8` — bytes → texto; `json` — texto → objeto.

Un paso string sin parámetros (`"base64"`) equivale a `{ "op": "base64" }`. El esquema es estricto: una `op` o una llave desconocida se rechaza al cargar.

```json
{
  "recipes": [
    { "name": "example-session", "url": "api/client/session",
      "steps": [
        { "op": "slice", "off": 16 },
        { "op": "aes-ctr", "key": { "hex": "00112233...eeff" }, "nonce": { "body": { "off": 0, "len": 16 } } },
        { "op": "gunzip" },
        { "op": "json" }
      ] }
  ]
}
```

## 3. Permisos

Cada app tiene sus propias puertas en el Inspector:

| Puerta | Por defecto | Qué habilita |
|---|---|---|
| App habilitada (`enabled`) | apagada | Que el Inspector la observe. `inspector_apps` muestra el estado. |
| "Permitir llamar" (`allow-call`) | **apagada** | `inspector_call`. Tras activarla con la app abierta, esta se relanza (`{"relaunch":true}`). |
| "Permitir intervenir" (`allow-intervene`) | **apagada** | `inspector_breakpoint`, `inspector_rule`. |

- `inspector_apps` devuelve por app `intervene` y `allowCall` (los permisos de intervenir/llamar).
- La herramienta `inspector_permission` {pkg, permission: `call`|`intervene`, on} (CLI: `inspector permission <pkg> <call|intervene> <on|off>`; `ctl allow-call <pkg> on|off`, `ctl iv … allow on|off`) enciende o apaga estas puertas al instante, sin confirmar en el teléfono; cada cambio queda en `iv log` con origen PC. Siguen apagadas por defecto y la app debe estar habilitada antes de permitir llamar. Con `--read-only` la herramienta no existe.
- Si falta el permiso, el Inspector devuelve un error (p. ej. "Llamar métodos está apagado…") y la herramienta responde `isError`.
- `inspector_get` y `inspector_methods` son solo lectura y funcionan aunque `allow-call` esté apagado.

## 4. Catálogo de herramientas

Todas aceptan `pkg` (obligatorio salvo en `inspector_apps`, p. ej. `com.lordmacu.fixture`). `session` es un id numérico o `"live"` (por defecto, la viva o la última guardada).

### Solo lectura (`readOnlyHint: true`, no destructivas)

| Herramienta | Qué hace | Args principales |
|---|---|---|
| `inspector_help` | Qué puede y qué no puede hacer App Inspector: sin `topic`, el índice; `estado`, la situación actual (dispositivo, solo lectura, apps y permisos); `herramientas`, este catálogo generado del código; el resto, secciones de estos docs. El servidor además manda un resumen como instrucciones al conectar. | `topic` |
| `inspector_apps` | Lista apps conocidas: paquete, activa/viva, pid, versión, permisos de intervenir/llamar. | (ninguno) |
| `inspector_sessions` | Sesiones de captura (la viva y las guardadas) con su id. | `pkg` |
| `inspector_trace` | Eventos de la traza de métodos (seq, ts, hilo, kind, profundidad, método, args, ret, threw) más `next` y `truncated`. | `session`, `limit` (1-2000, por defecto 200), `after`, `include` (prefijos), `sinceSeconds` |
| `inspector_events` | Eventos de sistema (red, UI, logs…) con seq, ts, categoría, nombre y texto, más `next`. | `session`, `category` (p. ej. `net`), `limit`, `after` |
| `inspector_find_value` | Busca un texto: `{origin, heap, captures, state}` (origen en traza/red, hasta 50 coincidencias en el heap vivo, capturas guardadas, campos de estado en vivo). Una parte no disponible sale como `{"unavailable": motivo}`. | `text` (1-128 car.), `session`, `where` (`all`/`trace`/`heap`/`captures`/`state`) |
| `inspector_screen` | Pantalla/actividad actual, spans recientes y toques. | `pkg` |
| `inspector_ui_tree` | Árbol de vistas accesible (cls, viewId, text, bounds, clickable). | `maxNodes` (1-2000, por defecto 300) |
| `inspector_network` | Sin `id` ni `action`: lista peticiones (id, método, URL, estado, ms, modified). Con `id`: detalle con headers y cuerpos (8 KB, salvo las fijadas o que casan una regla, que salen enteras). `action` = retención: `pin`/`unpin` (con `id`) evita que esa petición se evicte y la da sin recortar; `rule-add`/`rule-clear` (con `pattern`) o `rule-list` guardan req+resp completos de las URLs que casen. Si hay **decodificadores** configurados (ver abajo) y uno casa la URL, el detalle añade `decoded` (cuerpo transformado, recortado a 8 KB con `decodedTotal` = bytes totales), `decoder` (nombre de la receta) y, si un paso falla, `error`. | `session`, `url` (patrón), `id`, `action`, `pattern` |
| `inspector_heap_find` | Instancias vivas de una clase: handles y resumen. | `class` (nombre completo), `max` (por defecto 50, tope 1000) |
| `inspector_object` | `action` `fields` (por omisión): campos de un objeto por handle (`n` o `#n`) o `Clase@hash`. `action` `read`: lee un valor grande de un handle numérico (`String`/`byte[]`/`char[]`/arreglo) por rangos sin recorte (`offset`, `len` 1..16384, `enc` `text`/`hex`/`base64`) → `{total, offset, len, kind, encoding, chunk, more}`; con `out` vuelca TODO a un archivo del PC y devuelve `{path, total, sha256}` sin los bytes. | `ref`, `field`, `action`, `offset`, `len`, `enc`, `out` |
| `inspector_get` | Lee un valor (campo estático, handle…) y devuelve `{type, value, handle}`. No ejecuta código de la app. | `target` (p. ej. `Clase.campo`) |
| `inspector_methods` | Métodos de una clase (`{name, sig, static, real}`). | `class`, `inherited` |
| `inspector_prefs` | SharedPreferences de la app (solo lectura): sin `name` lista los XML; con `name` devuelve `{clave: valor}` parseado. | `pkg`, `name` |
| `inspector_file` | Lee bytes de un archivo dentro del data dir de la app (solo lectura, por rango, máx. 64 KiB; `total` en la respuesta). | `path`, `offset`, `len`, `enc` (`text`/`hex`/`base64`) |
| `inspector_modules` | Módulos nativos (`.so`) cargados en el proceso: `{name, base, size, path}`. Resuelve la base para `native_read`. | `pkg` |
| `inspector_native_read` | Lee bytes crudos (1-65536) de la memoria nativa por `address` (`0xADDR`) o `module`+`offset`. Solo si todo el rango es legible. | `address` o `module`+`offset`, `length` |
| `inspector_native_find` | Busca un patrón (hex, o texto con `text:true`) en la memoria legible; acota con `module`. Devuelve hits con ~16 B de contexto. Topes: patrón 1-256 B, 512 MiB, 15 s. | `pattern`, `text`, `module`, `max` |
| `inspector_summary` | Resumen de una sesión: qué pasó, hilos, red y excepciones. | `session` |

### Acción

| Herramienta | Qué hace | Args principales | Anotaciones |
|---|---|---|---|
| `inspector_device` | `list`: dispositivos de adb (serial, estado, modelo, emulador/físico) y el activo. `use`: cambia el dispositivo de esta sesión en caliente (debe estar en estado `device`). No toca ninguna app. | `action`, `serial` | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** |
| `inspector_launch` | **Relanza** la app (la cierra y la abre); con `trace=true` arranca con traza; con `nativeTls=true` captura el TLS nativo (BoringSSL/Cronet, ver `captura-tls-nativa.md`); con `main=true` incluye el hilo UI en la traza. Devuelve `{pkg, trace, started, state}`. El launch es asíncrono (~10 s hasta grabar): con `wait=true` espera a una sesión viva nueva y añade `{ready, sessionId, pid}`; si no queda grabando en `waitSeconds` (def. 30, máx. 120) da error. | `trace`, `main`, `nativeTls`, `wait`, `waitSeconds` | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** |
| `inspector_reconnect` | **Reconecta** a un agente ya inyectado en `pid` **sin relanzar** la app: recupera una sesión que se cayó. Devuelve `{pkg, pid, started}`. | `pid` (de `inspector_sessions`/`inspector_apps`) | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** |
| `inspector_call` | **Ejecuta** un método de la app y devuelve `{status, value, handle, exception, ms}`. Requiere "Permitir llamar". | `method` (`Clase.método`), `args` (arreglo JSON), `on` (`#n` o `Clase@hash` para instancia existente), `onNew` (crea una instancia temporal con el constructor sin argumentos; alternativa a `on`), `onMain`, `timeoutSeconds` (1-60) | **destructiva** |
| `inspector_webview` | Opera sobre el **WebView de cualquier app** por `pkg` (o por `pid` si el WebView corre en otro proceso) vía Chrome DevTools Protocol; **requiere el depurado del WebView habilitado** (`enable` lo activa). `action`: `enable` (`WebView.setWebContentsDebuggingEnabled(true)` por `call`; requiere "Permitir llamar"), `targets` (lista las páginas), `eval` (`expression`: JS en la página, devuelve el valor; **ejecuta código**), `network` (`seconds` 1-50, por defecto 3: intercambios `{requestId, url, method, type, timestamp, status, mimeType, finished, encodedDataLength}`), `navigate` (`url`), `reload`, `close` (cierra las sesiones CDP cacheadas). La sesión CDP se cachea por (dispositivo, pid, página) y se reconecta sola si cae. Límite de concurrencia: un `eval` que vence (~30 s) evicciona la sesión compartida y puede truncar una captura `network` concurrente sobre la misma página (datos parciales, sin crash ni fuga). | `pkg`, `action`, `pid?`, `target?` (id o url, parcial; sin él, la más reciente: la primera de `/json/list`), `expression`, `seconds`, `url` | **destructiva** (por `eval`/`navigate`/`enable`; no está en `--read-only`) |
| `inspector_breakpoint` | Puntos de parada. Requiere "Permitir intervenir". Pausa hilos de la app; se reanudan solos al agotar el tiempo. | `action`: `set` (`method`, `sig?`, `line?`, `once?`, `main?`, `timeoutSeconds?`, `condition?`), `clear` (`id`), `list`, `wait` (`timeoutSeconds?`), `resume` (`parkId` o `"all"`, `step?` = `over`/`into`/`out`), `frame` (`parkId`, `depth`) | **destructiva** |
| `inspector_rule` | Reglas que cambian el comportamiento de la app hasta `inspector_undo_all`. `kind=value`: `add` con `valueKind` `return` (`method`, `value`) o `arg` (`method`, `argIndex`, `value`), opcionales `sig`, `condition`, `once`. `kind=net`: `add` con `httpMethod` (o `*`), `pattern`, `body`, `status?`, `headers?`, `once?`. `clear` (`id`) y `list` para ambos. | `kind`, `action` (`add`/`clear`/`list`) y lo anterior | **destructiva** |
| `inspector_native_hook` | Engancha **cualquier** función nativa de un `.so` y en cada llamada vuelca registros + memoria apuntada; los disparos salen por `inspector_events` con `category="nhook"`. Requiere "Permitir intervenir". `action`: `set` (`module`, `pattern`, `dump?`, `maxHits?`, `hw?`), `list`, `clear` (`id` 0-7 o `"all"`). `pattern` = bytes hex, `0xADDR` o `+0xOFF`. `dump` = `REG`, `REG:bytes`, `REG+OFF:bytes` o `REG[+OFF](->|=>)+OFF[(->|=>)+OFF...]:bytes` (`REG+OFF` = el valor arranca en REG+OFF, p. ej. `x0+0xc10->+0:256` = `*(u64*)(x0+0xc10)`; hasta 4 saltos; cada salto lee el valor actual y suma OFF, `->` 8 B, `=>` 4 B = ref de ART, p. ej. `x2=>+12:256`; deref ≤ 8192 B; evento ≤ 16 KiB con recorte `...+N`; inline se resuelve dentro del gancho; con `hw:true` lo lee el hilo lector de perf después de que el hilo siga y puede ver memoria ya cambiada: para datos efímeros usa inline; el gancho se llama `nhook#N <desc> [<dump>]`). **`hw:true`** = breakpoint de hardware (no toca `.text`, invisible al anti-tamper, captura x0–x30/sp/pc; límite: hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU); si no queda ranura el error lo dice). Ver [`hooks-nativos.md`](hooks-nativos.md). | `module`, `pattern`, `dump`, `maxHits`, `hw`, `id` | **destructiva** |
| `inspector_state` | Estado en vivo (detalle en [`estado-en-vivo.md`](estado-en-vivo.md)). `action`: `current` (valores actuales), `list`, `history` (`target` = id; `obj`/`after`/`limit` 1..2000), `search` (`text`, `ci`, `limit` 1..500; sin coincidencias trae un `hint` hacia `inspector_find_value where=heap`, a diferencia de `history`; `after` = `scannedTo` para seguir una búsqueda recortada; con mapping, un escritor `(ambiguo)` es una lista de candidatos que incluye el real), `owner` (`obj`; quién lo retiene), `value` (`seq`, `offset`, `limit` 1..16384: sirve por trozos el valor completo guardado de un evento → `{total, offset, chunk, encoding, more}`), y los que cambian qué se vigila: `watch` (`target` = `Clase.campo` o `Clase.*`, `initial`, `full` = emite el valor completo hasta 64 KiB, leíble con `value`; o `target` = `Clase.método@return` para el valor que devuelve un método, con `sig` opcional = firma JNI para sobrecargas y el llamador real como escritor), `unwatch` (`target` = id), `frameworks` (`on`: contenedores estándar), `watch-native` (`target` = `módulo+0xOFF` o `0xADDR`, `len`, `hw` o `poll`). No exige "Permitir intervenir"; máx. 32 vigilancias por app. | `action`, `target`, `sig`, `len`, `hw`, `poll`, `on`, `initial`, `full`, `seq`, `offset`, `obj`, `text`, `ci`, `after`, `limit`, `session` | acción no destructiva. `watch`/`watch-native`/`unwatch`/`frameworks` no están en `--read-only` |
| `inspector_capture` | Capturas de objetos de un método (`capture`, `captures`, `capture-get`): copia de `this`, argumentos y retorno en cada llamada; sirve para ver lo que **devuelve** un método. `action`: `set` (`method` = `Clase.método`, `sig`, `depth` 1..8, `this`/`args`/`ret` = false no copia esa parte, `rate` 1..1000, `off`), `list` (`session`, `method`, `limit` 1..200, `text` + `before`, o `after` sin texto), `get` (`id`, `session`). No exige "Permitir intervenir". | `action`, `method`, `sig`, `depth`, `this`, `args`, `ret`, `rate`, `off`, `id`, `text`, `before`, `after`, `limit`, `session` | acción no destructiva; `set` reemplaza la configuración de ese método y no está en `--read-only` |
| `inspector_undo_all` | Quita todas las reglas, puntos de parada y pausas activas y reanuda los hilos. Devuelve el estado. | `pkg` | acción no destructiva |

`condition` (en `inspector_breakpoint` e `inspector_rule` de valores) es **una** comparación `<origen> (==|!=) <literal>`. El origen es `argN` (parámetro N desde 0), `this.campo:Descriptor` o `argN.campo:Descriptor` (1 a 3 saltos, el descriptor JNI es obligatorio, p. ej. `this.token:Ljava/lang/String;`). El literal es un entero, `true`, `false`, `null` o `"texto"`. Si el origen es ilegible, la condición no se cumple. Gramática completa en [cli-referencia.md → Condiciones](cli-referencia.md#condiciones---if-de-bp-y-rule). Se manda sin codificar: el MCP la pasa a `%XX`.

Si falta un argumento obligatorio de `breakpoint` o `rule` (p. ej. `set` sin `method`), la herramienta responde `isError` con un mensaje de uso en español.

## 5. Flujo para un agente

1. **Descubrir**: `inspector_apps` → elige un `pkg` habilitado (y mira `allowCall`/`intervene`).
2. **Lanzar con traza**: `inspector_launch {pkg, trace: true}` (cierra y reabre la app).
3. **Observar**: `inspector_screen`, `inspector_ui_tree`, `inspector_sessions` (para obtener ids), `inspector_trace`, `inspector_events`, `inspector_network`, `inspector_find_value`, `inspector_heap_find`, `inspector_summary`.
4. **Leer / llamar**: `inspector_methods`, `inspector_get` (solo lectura) y, si hay permiso, `inspector_call`.
   - **Memoria nativa** (`.so`): `inspector_modules` → `inspector_native_read` / `inspector_native_find`.
5. **Vigilar estado**: `inspector_state` (`watch Clase.campo` → `current`/`history`/`search`; `frameworks on` para StateFlow/LiveData/Compose; `watch-native` para memoria nativa). No necesita permisos. Para ver el arranque de la app, vigila **antes** de `inspector_launch`. La receta paso a paso, cómo leer las respuestas y qué hacer ante cada error están en `inspector_help estado-en-vivo`, sección 0 ([estado-en-vivo.md](estado-en-vivo.md)).
6. **Intervenir**: `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook` (usa `hw:true` contra libs anti-tamper).
7. **Limpiar**: `inspector_undo_all` al terminar (o ante cualquier duda).

Ejemplos (app de prueba `com.lordmacu.fixture`; los nombres de clase y método son ilustrativos, usa `inspector_methods` para ver los reales):

```json
// Traza de los últimos 30 s, solo código de la app
{"tool":"inspector_trace","pkg":"com.lordmacu.fixture","session":"live","sinceSeconds":30,"include":["com.lordmacu.fixture"],"limit":100}

// Página siguiente: after = next de la respuesta anterior
{"tool":"inspector_trace","pkg":"com.lordmacu.fixture","session":"live","after":412,"limit":100}

// De dónde sale un valor
{"tool":"inspector_find_value","pkg":"com.lordmacu.fixture","text":"hola-http1"}

// Listar métodos y llamar a uno
{"tool":"inspector_methods","pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.Api"}
{"tool":"inspector_call","pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.Api.suma","args":[2,3],"timeoutSeconds":10}

// Forzar la respuesta de una URL y deshacer
{"tool":"inspector_rule","pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"/hello","status":200,"body":"{\"msg\":\"forzado\"}","once":true}
{"tool":"inspector_undo_all","pkg":"com.lordmacu.fixture"}
```

## 6. Límites y notas

- **Recorte de respuestas** (`lib/compact.js`): cada respuesta cabe en 24 KB; los textos se recortan a 512 caracteres (los campos con `body` en el nombre, a 8 KB) con la marca `…[recortado]` y `truncated: true`. Si aun así excede, se reduce a la mitad la lista más larga; si no hay listas, la respuesta pasa a `{truncated, partial}`.
- **Paginación**: `inspector_find_value` (parte `heap`) recorre el heap por páginas de unos 8 s: si `heap.truncated` y trae `scannedTo` (y `hint`), repite con `after = scannedTo` y `where=heap`. `inspector_trace` e `inspector_events` devuelven `next`; pásalo como `after`. Si se recortó la página, `next` apunta al último evento conservado, así que no se pierde nada. Traza/eventos: 200 por página por defecto, máximo 2000. Árbol de vistas: 300 nodos por defecto. Heap: 50 objetos por defecto (`heap_find`, tope 1000; la búsqueda de texto del heap en `find_value`, 50).
- **Capacidades por fase**: según el plan de la fase 9, algunas herramientas dependen de capacidades del Inspector que llegan por fase: `inspector_apps`, `screen`, `ui_tree`, `launch` (fase 3); `sessions`, `events`, `trace`, `network` (fases 2 y 4); `find_value` (origen: fase 6; heap y capturas: fase 5); `heap_find`, `object`, `get`, `methods` (fase 5); `summary` (fase 8); `call`, `breakpoint`, `rule`, `undo_all` (fase 7). Ninguna está bloqueada ni sin implementar en `tools.js`; si el Inspector conectado no conoce el comando, la herramienta responde `isError`: "esta versión del Inspector no soporta `<comando>`…". `inspector_find_value` se degrada por partes (`{"unavailable": motivo}`) en vez de fallar entera.
- **Apps release en dispositivo físico**: puede haber JVMTI limitado (caveat `kArtTiVersion` del agente), de modo que parte de la traza, el heap o las llamadas podrían no estar disponibles. No he podido comprobarlo en el código de esta rama; trátalo como posible limitación, no como garantía.
- **Errores**: salen como resultado MCP con `isError: true` y un mensaje en español (p. ej. "tiempo de espera agotado esperando al Inspector", "no se pudo ejecutar adb… ¿hay un dispositivo conectado?"). Los fallos internos llevan el prefijo "error interno:". Un `ECONNRESET` nunca se reintenta (una acción podría ejecutarse dos veces); el Inspector admite como máximo 4 consultas simultáneas y "ocupado" se reintenta hasta 3 veces.
- `inspector_launch` y las acciones reinician o alteran la app: úsalas con intención.

## 7. Panel web

Además del MCP hay un panel en el navegador (una sola página, sin dependencias) para mirar y operar lo mismo a mano: pestañas de traza, eventos, red, excepciones, heap, objeto, **Estado** (valores vigilados con su historial, búsqueda y «¿quién lo tiene?») y más. Sigue al dispositivo activo de `inspector_device`.

Cómo abrirlo:

- Desde el agente: `inspector_panel` con `action: "open"` (opcional `port`; por defecto un puerto libre). Devuelve `{open, url, readOnly, serial}`; abrir dos veces da la misma URL; `action: "status"` dice si está abierto. `inspector_help estado` también informa de su URL.
- `node tools/inspector-cli/bin/mcp.js --web [puerto]`: lo abre al arrancar el MCP (la URL sale por stderr).
- Por separado: `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--decoders ruta]`.

La URL es `http://127.0.0.1:<puerto>`. Escucha **solo en 127.0.0.1** y rechaza peticiones con `Host` u origen ajenos (protección CSRF / DNS rebinding), porque el panel puede llamar métodos de la app e intervenir (reglas, puntos de parada, watch). Para verlo desde otra máquina, solo por túnel SSH (`ssh -L <puerto>:127.0.0.1:<puerto> host`). Con `--read-only` el panel también es de solo lectura. Dentro del MCP, el panel se cierra al terminar el proceso. Con decodificadores (ver arriba), el detalle de una petición muestra una pestaña **Descifrado** con el cuerpo transformado.
