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

Opciones de `mcp.js`: `--serial <s>`, `--read-only`, `--no-verify-peer`, `--web [puerto]`, `--decoders <ruta>`. Cualquier otra opción da error (código 2), igual que un puerto fuera de 0..65535. Variables: `APP_INSPECTOR_READ_ONLY=1` (= `--read-only`), `APP_INSPECTOR_WEB=1` (= `--web`) y `APP_INSPECTOR_WEB_PORT=<n>` (puerto del panel; sin él o con `0`, uno libre). Con `--web` el MCP abre el panel al arrancar y escribe la URL por stderr (§7); si no puede abrirlo (p. ej. puerto ocupado) avisa por stderr y el MCP sigue.

- **Dispositivo**: `--serial`, o la variable `ANDROID_SERIAL`; sin ninguno, el único dispositivo listo de `adb devices` (con varios, error con la lista). En caliente: `inspector_device list` / `inspector_device use <serial>` (la elección es de esa sesión MCP y también la sigue el panel `--web`).
- **Preparación automática**: antes del primer pedido a un dispositivo, antes de cada `inspector_launch`/`inspector_reconnect` y tras un fallo de conexión, el MCP comprueba y arregla lo que haría falta a mano: arranca `inspectord` como root si no responde (lo que hace `tools/start-daemon.ps1`; con el módulo Magisk solo mata el viejo y espera a que `service.sh` lo relance) y enciende el servicio de accesibilidad del Inspector si falta `@inspector.app`. El `adb forward` ya lo pone solo. Si ya está bien no cambia nada (~1,5 s). Tras un fallo de conexión no reenvía el pedido (un comando que modifica podría ejecutarse dos veces): responde que ya lo preparó y que se reintente. `inspector_device prepare` lo hace a demanda y devuelve `{daemon, accessibility}` (`ya estaba`, `lanzado`/`relanzado`, `encendida`). No instala la APK: si falta, lo dice.
- Hace falta `adb` (se busca en `ADB_PATH`, `ANDROID_HOME/platform-tools`, `%LOCALAPPDATA%\Android\Sdk\platform-tools` y por último el `adb` del PATH).
- **Dos modos** (decisión del dueño: las acciones van **activadas por defecto**):
  - Por defecto: 37 herramientas (26 de lectura/lanzar/dispositivo/ayuda/panel + 11 de acción).
  - `--read-only` (o `APP_INSPECTOR_READ_ONLY=1`): quita las 11 de acción; quedan 26. Por eso el ejemplo declara dos servidores.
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
| "Permitir intervenir" (`allow-intervene`) | **apagada** | `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook` (`set`), `inspector_tap`, `inspector_swipe` e `inspector_input`. `inspector_undo_all` funciona también con ella apagada. |

- `inspector_apps` devuelve por app `intervene` y `allowCall` (los permisos de intervenir/llamar).
- La herramienta `inspector_permission` {pkg, permission: `call`|`intervene`, on} (CLI: `inspector permission <pkg> <call|intervene> <on|off>`; `ctl allow-call <pkg> on|off`, `ctl iv … allow on|off`) enciende o apaga estas puertas al instante, sin confirmar en el teléfono; cada cambio queda en `iv log` con origen PC. Siguen apagadas por defecto y la app debe estar habilitada antes de permitir llamar. Con `--read-only` la herramienta no existe.
- Si falta el permiso, el Inspector devuelve un error (p. ej. "Llamar métodos está apagado…") y la herramienta responde `isError`.
- `inspector_get` y `inspector_methods` son solo lectura y funcionan aunque `allow-call` esté apagado.
- `inspector_state` e `inspector_capture` no exigen «Permitir intervenir» (solo observan).
- **`inspector_capture` sirve en clases del framework y se arma en el arranque.** Engancha también `java.*`/`android.*` (p. ej. `java.security.MessageDigest.digest`, `java.security.Signature.update`). Si haces el `set` **antes** de `inspector_launch`, la captura queda guardada (`applied:"relaunch"`) y se arma en VMInit, así que atrapa las primeras llamadas durante el arranque sin "Permitir intervenir". Es la vía para ver el input en claro de un hash/firma que ocurre en `onCreate` sin "Permitir intervenir" (con el permiso, `inspector_native_hook` e `inspector_breakpoint` también se pre-arman: ver abajo):
  ```
  inspector_capture({ pkg, action:"set", method:"java.security.MessageDigest.digest", sig:"([B)[B", depth:2 })
  inspector_launch({ pkg })                 // la captura ya armada dispara en el arranque
  inspector_capture({ pkg, action:"list", method:"java.security.MessageDigest.digest" })
  inspector_capture({ pkg, action:"get", id:<id> })   // copies[].step == "arg0" = los bytes en claro
  ```
  En `get`, cada `byte[]` (`{bytes,len,totalLen,truncated}`) trae además `bytesKind` (`x509`, `json`, `utf8`, `hex`, `base64`, `protobuf`, `binary`, `unknown`) y `view` (≤ 512 caracteres: CN del certificado, JSON/texto, decodificado de hex/base64, campos protobuf); `bytes` no cambia. Un buffer `truncated:true` nunca sale como `x509`/`json`/`protobuf`; se anotan hasta 8 por respuesta.
- **`inspector_native_hook` e `inspector_breakpoint` también se pre-arman** (con "Permitir intervenir"). Un `set` sin sesión viva queda guardado (`applied:"relaunch"`, `id:null`) y se arma en cada `inspector_launch`. El gancho nativo queda puesto antes de que la app use la lib (VMInit, al volver `loadLibrary` o por sondeo). El punto de parada se pone en VMInit o al prepararse su clase, con ids desde 65535 hacia abajo. Un hilo que se detuvo antes de que conectara la PC aparece en `list`/`wait` y se suelta con `resume`. Lo guardado se repite en cada lanzamiento hasta borrarlo (`inspector_native_hook` `clear` con `id:"all"`, `inspector_breakpoint` `clear` con `all:true`). Detalle: [`hooks-nativos.md` → Pre-armar](hooks-nativos.md#pre-armar-antes-de-lanzar) y [cli-referencia.md → bp](cli-referencia.md#bp-puntos-de-parada).
  ```
  inspector_permission({ pkg, permission:"intervene", on:true })
  inspector_native_hook({ pkg, action:"set", module:"libcrypto.so", pattern:"SHA256_Update", dump:"x1:64,x2" })
  // si hay dos libcrypto.so (conscrypt y la del APK): elige una por ruta…
  inspector_native_hook({ pkg, action:"set", module:"conscrypt/lib64/libcrypto.so", pattern:"SHA256_Update", dump:"x1:64,x2" })
  // …o engancha en ambas con allModules (el "where" de cada disparo dice en cuál cayó)
  inspector_native_hook({ pkg, action:"set", module:"libcrypto.so", pattern:"SHA256_Update", dump:"x1:64,x2", allModules:true })
  inspector_breakpoint({ pkg, action:"set", method:"com.x.Auth.login", sig:"(Ljava/lang/String;)Z", once:true, main:true })
  inspector_launch({ pkg, wait:true })
  inspector_events({ pkg, category:"nhook" })   // el primer SHA256_Update del arranque
  inspector_breakpoint({ pkg, action:"list" })  // bp 65535 y el hilo en pausa
  ```

## 4. Catálogo de herramientas

Todas aceptan `pkg` (obligatorio salvo en `inspector_apps`, `inspector_help`, `inspector_panel` e `inspector_device`, p. ej. `com.lordmacu.fixture`). `session` es un id numérico o `"live"` (por defecto, la viva o la última guardada).

### Solo lectura (`readOnlyHint: true`, no destructivas)

| Herramienta | Qué hace | Args principales |
|---|---|---|
| `inspector_help` | Qué puede y qué no puede hacer App Inspector: sin `topic`, el índice; `estado`, la situación actual (dispositivo, solo lectura, apps y permisos); `herramientas`, este catálogo generado del código; el resto, secciones de estos docs. Con `section` (número inicial, p. ej. `0`, o el principio del título de una sección `## `) devuelve solo esa sección; un tema largo sin `section` llega recortado con la lista `sections` (los títulos), un `hint` y el comienzo del texto. `estado` y `herramientas` no tienen secciones (con `section` dan error de uso). El servidor además manda un resumen como instrucciones al conectar. | `topic`, `section` (1-100 car.) |
| `inspector_apps` | Lista apps conocidas: paquete, activa/viva, pid, versión, permisos de intervenir/llamar. | (ninguno) |
| `inspector_sessions` | Sesiones de captura (la viva y las guardadas) con su id. | `pkg` |
| `inspector_trace` | Eventos de la traza de métodos (seq, ts, hilo, kind, profundidad, método, args, ret, threw) más `next` y `truncated`. | `session`, `limit` (1-2000, por defecto 200), `after`, `include` (prefijos), `sinceSeconds`, `method` (1-128 car.) + `regex` (bool): busca métodos por subcadena o regex sobre `clase.método` real u ofuscado; añade `methods:[{method,sig}]` (firma completa, máx. 50, `methodsTotal`) y las filas llevan `sig`. Con mapping cargado después de grabar la firma sale ofuscada |
| `inspector_events` | Eventos de sistema (red, UI, logs…) con seq, ts, categoría, nombre y texto, más `next`. | `session`, `category` (p. ej. `net`), `limit`, `after` |
| `inspector_find_value` | Busca un texto: `{origin, heap, captures, state}` (origen en traza/red, hasta 50 coincidencias en el heap vivo, capturas guardadas, campos de estado en vivo). Una parte no disponible sale como `{"unavailable": motivo}`. Si `heap` vuelve `truncated` con `scannedTo`, repite con `after` = `scannedTo` (la respuesta trae `hint`; con `noProgress: true` el recorrido no avanzó: no repitas el mismo `after`). | `text` (1-128 car.), `session`, `where` (`all`/`trace`/`heap`/`captures`/`state`), `after` |
| `inspector_screen` | Pantalla/actividad actual, spans recientes y toques. | `pkg` |
| `inspector_ui_tree` | Árbol de vistas accesible (cls, viewId, text, bounds, clickable) y `screenW`/`screenH`. Trae tantos nodos como quepan en la respuesta (~24 KB), en orden del árbol (los menos profundos primero); `truncated: true` si se recortó. Los bounds y `screenW/H` sirven para `inspector_tap`. | `maxNodes` (1-5000; baja el tope, sin valor por defecto) |
| `inspector_screenshot` | Toma un PNG de la app en pantalla y lo **guarda en un archivo del PC** (no manda los bytes por el chat salvo `base64`). Devuelve `{path, bytes, screenW, screenH}` (y `note` si el Inspector la da). Reutiliza la captura del panel: necesita una sesión grabando (p. ej. `inspector_launch {trace:true}`). Verifica el par antes de pedir. `base64:true` solo si el PNG pesa 15360 bytes o menos; si pesa más da error de uso y el archivo queda guardado. | `path` (ruta **relativa** al directorio actual, 1-500 car.; no pisa archivos existentes; por defecto un temporal), `base64` |
| `inspector_network` | Sin `id` ni `action`: lista peticiones (id, método, URL, estado, ms, modified). Los streams gRPC aún abiertos (p. ej. Firestore `Listen`) salen con `cut:true` en su sitio por hora de inicio, con un id estable mientras sigan abiertos. Con `id`: detalle con headers y cuerpos (cada cuerpo se corta a 8 KB aquí, aunque el dispositivo lo dé entero, como las fijadas o que casan una regla). `action` = retención: `pin`/`unpin` (con `id`) evita que esa petición se evicte y el dispositivo la da sin recortar; `rule-add`/`rule-clear` (con `pattern`) o `rule-list` guardan req+resp completos de las URLs que casen. Con `--read-only` solo funciona `rule-list`: `pin`, `unpin`, `rule-add` y `rule-clear` dan error de uso. Si hay **decodificadores** configurados (ver abajo) y uno casa la URL, el detalle añade `decoded` (cuerpo transformado, recortado a 8 KB con `decodedTotal` = bytes totales), `decoder` (nombre de la receta) y, si un paso falla, `error`. | `session`, `url` (patrón), `id`, `action`, `pattern` |
| `inspector_heap_find` | Instancias vivas de una clase: handles y resumen. | `class` (nombre completo), `max` (por defecto 50, tope 1000) |
| `inspector_object` | `action` `fields` (por omisión): campos de un objeto por handle (`n` o `#n`) o `Clase@hash`. `action` `read`: lee un valor grande de un handle numérico (`String`/`byte[]`/`char[]`/arreglo) por rangos sin recorte de 8 KB (`offset`; `len` por defecto 4096, máx. por trozo 10240 con `hex`, 15360 con `base64`, 4000 con `text` o sin `enc`; más da error de uso; `enc` `text`/`hex`/`base64`) → `{total, offset, len, kind, encoding, chunk, more}` (sigue con `offset` + `len`: en `text`, con `len` ≥ 4, un trozo no parte caracteres y `len` puede ser algo menor que lo pedido); con `out` vuelca TODO a un archivo del PC (ruta relativa al directorio actual; no pisa) y devuelve `{path, total, sha256}` sin los bytes. Un handle sin fijar puede dejar de existir tras un GC: fíjalo con `inspector_pin`. | `ref`, `field`, `action`, `offset`, `len`, `enc`, `out` |
| `inspector_get` | Lee un valor (campo estático, handle…) y devuelve `{type, value, handle}`. No ejecuta código de la app. | `target` (p. ej. `Clase.campo`) |
| `inspector_methods` | Métodos de una clase (`{name, sig, static, real}`). | `class`, `inherited` |
| `inspector_prefs` | SharedPreferences de la app (solo lectura): sin `name` lista los XML; con `name` devuelve `{clave: valor}` parseado. | `pkg`, `name` |
| `inspector_file` | Lee bytes de un archivo dentro del data dir de la app (solo lectura, ruta relativa sin `..`, 1-300 car.; por rango: `offset` y `len` por defecto 4096, máx. por trozo 10240 con `hex`, 15360 con `base64`, 4000 con `text` o sin `enc`; más da error de uso). La respuesta trae `total` (tamaño del archivo) y `len` para seguir con `offset` + `len` (en `text`, con `len` ≥ 4, un trozo no parte caracteres UTF-8). | `path`, `offset`, `len`, `enc` (`text`/`hex`/`base64`) |
| `inspector_modules` | Módulos nativos (`.so`) cargados en el proceso: `{name, base, size, path}`. Resuelve la base para `native_read`. | `pkg` |
| `inspector_native_read` | Lee bytes crudos (1-4096: hex y ascii deben caber en la respuesta de 24 KB) de la memoria nativa por `address` (`0xADDR`) o `module`+`offset` (hex). `module` = basename o ruta parcial con `/` (desambigua dos del mismo nombre). Solo si todo el rango está en una región mapeada legible; si no, error. Devuelve `{address, module, hex, ascii}`. | `address` o `module`+`offset`, `length` (1-4096) |
| `inspector_native_find` | Busca un patrón (hex, o texto con `text:true`) en la memoria legible; acota con `module` (basename o ruta parcial con `/`). Devuelve hits con ~16 B de contexto. Topes por llamada: patrón 1-256 B, 512 MiB, 15 s; `from`/`to` (0xADDR) acotan y `after`=`scannedTo` reanuda. | `pattern`, `text`, `module`, `max` |
| `inspector_dex_dump` | Busca en memoria los dex descifrados por un packer (magic + cabecera válida) y los baja a `outDir/dex-<dirección>.dex` en el PC (sha256, no pisa, sin parciales); `list:true` solo lista, `all:true` incluye lo file-backed del sistema/APK, `from`/`to` acotan. Topes: 64 dex y 256 MiB por llamada. Devuelve `{files, skipped, truncated}` sin bytes. **Puede contener secretos.** | `outDir`, `list`, `all`, `from`, `to` |
| `inspector_classes` | Lista clases cargadas por `implements` (interfaz), `returns` (retorno JNI) o `assignableTo` (clase o interfaz: subclases transitivas, p. ej. `android.app.Activity`) o `declares` (nombre de método exacto, sin clase: qué clases de la app lo declaran; trae `nativeSkipped` si hay nativos con ese nombre, que no se arman: usa `inspector_native_hook`) o `annotated` (subcadena del tipo de anotación, p. ej. `retrofit2.http.`; exige `inApp`; devuelve `annotations` por clase y los métodos anotados en `methods`; solo retención RUNTIME; no es lectura pura: un valor enum o Class de una anotación inicializa ese tipo y corre su <clinit>, y la respuesta lo avisa en `note`; el exceso de anotaciones de una clase sale como entrada kind `omitted`); exactamente uno; `inApp` limita al classloader de la app. |
| `inspector_summary` | Resumen de una sesión: qué pasó, hilos, red y excepciones. | `session` |

### Acción

| Herramienta | Qué hace | Args principales | Anotaciones |
|---|---|---|---|
| `inspector_device` | `list`: dispositivos de adb (serial, estado, modelo, emulador/físico) y el activo. `use`: cambia el dispositivo de esta sesión en caliente (debe estar en estado `device`). `prepare`: deja listo el activo (ver «Preparación automática» en §2). No toca ninguna app inspeccionada. | `action`, `serial` | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** |
| `inspector_launch` | **Relanza** la app (la cierra y la abre); con `trace=true` arranca con traza; con `nativeTls=true` captura el TLS nativo (BoringSSL/Cronet, ver `captura-tls-nativa.md`); con `main=true` incluye el hilo UI en la traza. Devuelve `{pkg, trace, started, state}`. El launch es asíncrono (~10 s hasta grabar): con `wait=true` espera a una sesión viva nueva y añade `{ready, sessionId, pid}`; si no queda grabando en `waitSeconds` (def. 30, máx. 120) da error. | `trace`, `main`, `nativeTls`, `wait`, `waitSeconds` | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** Con `captures` (máx. 16, mismos campos que `inspector_capture set`) arma esas capturas ANTES de relanzar (con `resetCaptures:true` vacía antes las guardadas, también las de predicado; nunca borra datos de la app), `wait` pasa a true por defecto, se para al primer error sin relanzar y no está en `--read-only`: devuelve `{steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}`. |
| `inspector_reconnect` | **Reconecta** a un agente ya inyectado en `pid` **sin relanzar** la app: recupera una sesión que se cayó. Devuelve `{pkg, pid, started}`. | `pid` (de `inspector_sessions`/`inspector_apps`) | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`.** |
| `inspector_panel` | Abre (`open`) o consulta (`status`) el panel web de este proceso (§7). Devuelve `{open, url, readOnly, serial}`; `open` es idempotente. | `action`, `port` (0..65535; por defecto uno libre) | `readOnlyHint: false`, no destructiva. **Sigue disponible con `--read-only`** (el panel entonces es de solo lectura). |
| `inspector_call` | **Ejecuta** un método de la app y devuelve `{status, value, handle, exception, ms}`. Requiere "Permitir llamar". `args` es un arreglo JSON (máx. 3500 caracteres): objeto vivo `{ref:"#n"}`; arreglos literales `{bytes:"<base64>"}` o `{hex:"…"}` → `byte[]`, `{ints:[…]}` → `int[]`, `{longs:[…]}` → `long[]`, `{strings:[…]}` → `String[]`. Con sobrecargas, `sig` (firma JNI, p. ej. `([BII)[B`, máx. 600 car.) elige una; si hay varias y no se da, el error lista las candidatas. `pin:true` fija el objeto devuelto (su handle) para que el GC no lo recolecte; se suelta con `inspector_pin`. | `method` (`Clase.método`), `args`, `on` (`#n` o `Clase@hash` para instancia existente), `onNew` (crea una instancia temporal con el constructor sin argumentos; alternativa a `on`), `onMain`, `timeoutSeconds` (1-60), `sig`, `pin` | **destructiva** |
| `inspector_webview` | Opera sobre el **WebView de cualquier app** por `pkg` (o por `pid` si el WebView corre en otro proceso) vía Chrome DevTools Protocol; **requiere el depurado del WebView habilitado** (`enable` lo activa). `action`: `enable` (`WebView.setWebContentsDebuggingEnabled(true)` por `call`; requiere "Permitir llamar"), `targets` (lista las páginas), `eval` (`expression`: JS en la página, devuelve el valor; **ejecuta código**), `network` (`seconds` 1-50, por defecto 3: intercambios `{requestId, url, method, type, timestamp, status, mimeType, finished, encodedDataLength}`), `navigate` (`url`), `reload`, `close` (cierra las sesiones CDP cacheadas). La sesión CDP se cachea por (dispositivo, pid, página) y se reconecta sola si cae. Límite de concurrencia: un `eval` que vence (~30 s) evicciona la sesión compartida y puede truncar una captura `network` concurrente sobre la misma página (datos parciales, sin crash ni fuga). | `pkg`, `action`, `pid?`, `target?` (id o url, parcial; sin él, la más reciente: la primera de `/json/list`), `expression`, `seconds`, `url` | **destructiva** (por `eval`/`navigate`/`enable`; no está en `--read-only`) |
| `inspector_breakpoint` | Puntos de parada. Requiere "Permitir intervenir". Pausa hilos de la app. El plazo (`timeoutSeconds` del `set`, 1-60) cuenta desde que el hilo se detiene, no desde el `set`; `wait`, `frame` y `hold` lo renuevan (tope duro 5 min desde la parada); si no, el hilo se reanuda solo al agotarse. Un breakpoint `once` desaparece al dispararse. | `action`: `set` (`method`, `sig?`, `line?`, `once?`, `main?`, `timeoutSeconds?`, `condition?`), `clear` (`id`, o `all:true` para quitar todos), `list`, `wait` (`timeoutSeconds?`), `resume` (`parkId` o `"all"`, `step?` = `over`/`into`/`out`), `hold` (`parkId` o `"all"`: renueva el plazo de un hilo detenido sin reanudarlo), `frame` (`parkId`, `depth`) | **destructiva** |
| `inspector_rule` | Reglas que cambian el comportamiento de la app hasta `inspector_undo_all`. `kind=value`: `add` con `valueKind` `return` (`method`, `value`) o `arg` (`method`, `argIndex`, `value`), opcionales `sig`, `condition`, `once`. `kind=net`: `add` con `httpMethod` (o `*`), `pattern`, `body`, `status?`, `headers?`, `once?`. `clear` (`id`) y `list` para ambos. | `kind`, `action` (`add`/`clear`/`list`) y lo anterior | **destructiva** |
| `inspector_native_hook` | Engancha **cualquier** función nativa de un `.so` y en cada llamada vuelca registros + memoria apuntada; los disparos salen por `inspector_events` con `category="nhook"`. Requiere "Permitir intervenir". `action`: `set` (`module`, `pattern`, `dump?`, `maxHits?`, `hw?`, `allModules?`), `list`, `clear` (`id` 0-7 o `"all"`), `reconstruct` (`algo`: `"hmac-sha256"` recupera el mensaje hasheado y la clave HMAC; `"tls"` empareja por conexión (x0=SSL*) el claro de `SSL_write` (request) y `SSL_read` (response); `"udp"` agrupa por fd los datagramas de `sendto`/`recvfrom` con su peer; lee los eventos `nhook` de la sesión sin tocar el dispositivo). `module` = basename del `.so` (`libcrypto.so`) o una ruta parcial con `/` para desambiguar dos del mismo nombre (`conscrypt/lib64/libcrypto.so`; casa por sufijo de la ruta, estable pre-armada). `pattern` = nombre de una función exportada por el módulo (`SHA256_Init`; `sym:NOMBRE` si es solo hex; las internas van con `+0xOFF`), bytes hex, `0xADDR` o `+0xOFF`. `dump` = `REG`, `REG:bytes`, `REG+OFF:bytes` o `REG[+OFF](->|=>)+OFF[(->|=>)+OFF...]:bytes` (`REG+OFF` = el valor arranca en REG+OFF, p. ej. `x0+0xc10->+0:256` = `*(u64*)(x0+0xc10)`; hasta 4 saltos; cada salto lee el valor actual y suma OFF, `->` 8 B, `=>` 4 B = ref de ART, p. ej. `x2=>+12:256`; deref ≤ 8192 B; evento ≤ 16 KiB con recorte `...+N`; inline se resuelve dentro del gancho; con `hw:true` lo lee el hilo lector de perf después de que el hilo siga y puede ver memoria ya cambiada: para datos efímeros usa inline; el gancho se llama `nhook#N <desc> [<dump>]`; token `ret` (solo `hw:true`) = captura-EN-RETORNO: los regs del `dump` se leen a la ENTRADA y `ret` es el valor devuelto (`w0`) al salir, para buffers que solo tienen el claro al retornar como `SSL_read`). **`hw:true`** = breakpoint de hardware (no toca `.text`, invisible al anti-tamper, captura x0–x30/sp/pc; límite: hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU); si no queda ranura el error lo dice). **`allModules:true`** = si el símbolo/patrón/offset casa en varios módulos (mismo nombre en apex y en el APK), engancha en todos (una ranura por módulo) en vez de rechazar por ambiguo; el `where` de cada disparo dice en qué `.so` cayó. Ver [`hooks-nativos.md`](hooks-nativos.md). | `module`, `pattern`, `dump`, `maxHits`, `hw`, `allModules`, `id` | **destructiva** |
| `inspector_tap` | **Toca** el centro del bounds de un nodo del árbol de `inspector_ui_tree`. Requiere "Permitir intervenir". Más fiable que adivinar coordenadas. Indica exactamente uno de `view` o `id`; `longPress:true` mantiene el toque ~600 ms. Devuelve el nodo tocado `{id, viewId, cls, x, y, longPress}`. | `view` (viewId completo `pkg:id/foo` o solo `foo`, máx. 200 car.), `id` (id del nodo de `ui_tree`), `longPress` | acción no destructiva; no está en `--read-only` |
| `inspector_swipe` | **Desliza / hace scroll**. Requiere "Permitir intervenir". Por nodo: `view`/`id` + `dir` (dirección del **dedo**; para bajar por una lista usa `dir:"up"`) + opcional `frac` (fracción del nodo, 0.05..1, por defecto 0.6). Por coordenadas: `fromX,fromY` → `toX,toY` en píxeles. `durMs` = duración (50..5000, por defecto 300). Los dos modos son excluyentes. | `view`, `id`, `dir` (`up`/`down`/`left`/`right`), `frac`, `fromX`, `fromY`, `toX`, `toY`, `durMs` | acción no destructiva; no está en `--read-only` |
| `inspector_input` | **Escribe** texto en un campo y/o ejecuta una tecla. Requiere "Permitir intervenir". Indica `text`, `key` o ambos. | `text` (1..300 car.; con `view`, ese campo; sin él, el que tiene el foco de entrada), `view` (viewId del campo, máx. 200 car.), `key` (`back`/`home`/`recents`/`notifications`/`enter`) | acción no destructiva; no está en `--read-only` |
| `inspector_pin` | Fija (`pin`) un handle de Memoria/API para que el GC no lo recolecte entre llamadas, o lo suelta (`unpin`; `ref=all` suelta todos). Mantiene vivos hasta 256 objetos de la app (puede subir su memoria): suelta al terminar; se sueltan solos al cerrar la sesión. | `action` (`pin`/`unpin`), `ref` (`n` o `#n`; con `unpin` también `all`) | acción no destructiva; no está en `--read-only` |
| `inspector_permission` | Enciende o apaga una puerta por app (§3): `permission` = `call` ("Permitir llamar") o `intervene` ("Permitir intervenir"), `on`. Se aplica al instante, sin confirmar en el teléfono, y queda en el log de intervenciones con origen PC. La app debe estar habilitada antes de permitir llamar; tras encender, relanza la app si la respuesta trae `relaunch:true`. | `permission`, `on` | acción no destructiva; no está en `--read-only` |
| `inspector_state` | Estado en vivo (detalle en [`estado-en-vivo.md`](estado-en-vivo.md)). `action`: `current` (valores actuales), `list`, `history` (`target` = id; `obj`/`after`/`limit` 1..2000: más de 2000 da error de uso), `search` (`text` 1-128 car., `ci`, `limit` 1..500; sin coincidencias trae un `hint` hacia `inspector_find_value where=heap`, a diferencia de `history`; si vuelve `truncated`, sigue con `after` = `scannedTo`; con mapping, un escritor `(ambiguo)` es una lista de candidatos que incluye el real), `owner` (`obj`; quién lo retiene), `value` (`seq`, `offset`, `limit` 1..4000, por defecto 4000: sirve por trozos el valor completo guardado de un evento → `{total, offset, len, chunk, encoding, more}`; sigue con `offset` + `len` (en `text` un trozo no parte caracteres); más de 4000 da error de uso), `from-view` (qué vigilar desde una lista en pantalla: busca los `RecyclerView` vivos —`class` = otro nombre de clase— y devuelve candidatos `{recycler, adapter, field, tipo, size, elemento}` leyendo solo campos del adapter; `watch:true` los vigila ya y, si es un `ListAdapter`, enciende `frameworks`), y los que cambian qué se vigila: `watch` (`target` = `Clase.campo` o `Clase.*`, `initial`, `full` = emite el valor completo hasta 64 KiB, legible con `value`; o `target` = `Clase.método@return` para el valor que devuelve un método, con `sig` opcional = firma JNI para sobrecargas y el llamador real como escritor), `unwatch` (`target` = id), `frameworks` (`on`: contenedores estándar), `watch-native` (`target` = `módulo+0xOFF` o `0xADDR`, `len` 1..4096, `hw` o `poll` 20..60000 ms; el `módulo` admite ruta parcial con `/` para desambiguar dos del mismo nombre). No exige "Permitir intervenir"; máx. 32 vigilancias por app. | `action`, `target` (≤300 car.), `sig`, `class`, `watch`, `len`, `hw`, `poll`, `on`, `initial`, `full`, `seq`, `offset`, `obj`, `text`, `ci`, `after`, `limit`, `session` | acción no destructiva. Con `--read-only` fallan `watch`, `watch-native`, `unwatch`, `frameworks` y `from-view` con `watch:true` |
| `inspector_capture` | Capturas de objetos de un método (`capture`, `captures`, `capture-get`): copia de `this`, argumentos y retorno en cada llamada; sirve para ver lo que **devuelve** un método. `action`: `set` (`method` = `Clase.método`, 3-200 car.; `sig` máx. 128 car.; `depth` 1..8; `this`/`args`/`ret` = false no copia esa parte; `rate` 1..1000; `off`), `list` (`session`, `method` máx. 200 car., `limit` 1..200, `text` 1-128 car. + `before`, o `after` sin texto), `get` (`id`, `session`). No exige "Permitir intervenir". | `action`, `method`, `sig`, `depth`, `this`, `args`, `ret`, `rate`, `off`, `id`, `text`, `before`, `after`, `limit`, `session` | acción no destructiva; `set` reemplaza la configuración de ese método y no está en `--read-only` `where.declares` (nombre de método exacto) arma ese método en todas las clases de la app que lo declaran (comparte conjunto de predicado con `returns`; nativos excluidos, contados en `nativeSkipped`); un `set` normal «no disponible» devuelve `candidates` y `hint`; `list method` casa también el nombre de gancho de las filas (`cap.Foo.m_ab12cd`, `capp.…`) o solo el método. `action:"clear"` vacía todas las capturas guardadas (`capture <pkg> --clear`; no en `--read-only`). `action:"diff"` (solo lectura; `method`, `session`, `after`, `limit` 2..16, `ids`): compara N llamadas hechas por la propia app, empareja entry/return por hilo y devuelve tabla, prefijo/sufijo común del retorno e hipótesis (`matches`, p. ej. `hex(sha256(arg0))`) que aciertan en todas; la lista y `get` traen `tid`. |
| `inspector_undo_all` | Quita todas las reglas, puntos de parada y pausas activas y reanuda los hilos. Devuelve el estado. | `pkg` | acción no destructiva |

`condition` (en `inspector_breakpoint` e `inspector_rule` de valores) es **una** comparación `<origen> (==|!=) <literal>`. El origen es `argN` (parámetro N desde 0), `this.campo:Descriptor` o `argN.campo:Descriptor` (1 a 3 saltos, el descriptor JNI es obligatorio, p. ej. `this.token:Ljava/lang/String;`). El literal es un entero, `true`, `false`, `null` o `"texto"`. Si el origen es ilegible, la condición no se cumple. Gramática completa en [cli-referencia.md → Condiciones](cli-referencia.md#condiciones---if-de-bp-y-rule). Se manda sin codificar: el MCP la pasa a `%XX`.

Si falta un argumento obligatorio de `breakpoint` o `rule` (p. ej. `set` sin `method`), la herramienta responde `isError` con un mensaje de uso en español.

## 5. Flujo para un agente

1. **Descubrir**: `inspector_apps` → elige un `pkg` habilitado (y mira `allowCall`/`intervene`). Si falta un permiso, `inspector_permission` lo enciende al instante (§3). Con varios dispositivos conectados, `inspector_device list` / `use`.
2. **Lanzar con traza**: `inspector_launch {pkg, trace: true}` (cierra y reabre la app).
3. **Observar**: `inspector_screen`, `inspector_ui_tree`, `inspector_screenshot` (PNG al PC), `inspector_sessions` (para obtener ids), `inspector_trace`, `inspector_events`, `inspector_network`, `inspector_find_value`, `inspector_heap_find`, `inspector_summary`.
4. **Leer / llamar**: `inspector_methods`, `inspector_get` (solo lectura) y, si hay permiso, `inspector_call`.
   - **Memoria nativa** (`.so`): `inspector_modules` → `inspector_native_read` / `inspector_native_find`.
5. **Vigilar estado**: `inspector_state` (`watch Clase.campo` → `current`/`history`/`search`; `frameworks on` para StateFlow/LiveData/Compose; `watch-native` para memoria nativa). No necesita permisos. Para ver el arranque de la app, vigila **antes** de `inspector_launch`. La receta paso a paso, cómo leer las respuestas y qué hacer ante cada error están en `inspector_help estado-en-vivo`, sección 0 ([estado-en-vivo.md](estado-en-vivo.md)).
6. **Intervenir**: `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook` (usa `hw:true` contra libs anti-tamper) y, sobre la UI, `inspector_tap` (con `longPress`) / `inspector_swipe` (scroll y gestos) / `inspector_input` (los bounds y `screenW/H` salen de `inspector_ui_tree`). `inspector_pin` mantiene vivo un handle entre llamadas.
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

- **Recorte de respuestas** (`lib/compact.js`): cada respuesta cabe en 24 KB. Primero se recorta cada texto: a 512 caracteres, salvo los campos con `body` en el nombre y `decoded` (8 KB) y `value` (4096, p. ej. el valor de una cabecera), con la marca `…[recortado]` y `truncated: true`. No se recortan los campos de datos de paginación (`chunk`, `data`, `base64`, `hex`, `ascii`: su tope lo pone cada herramienta, ver abajo), el `text` de `inspector_help` ni el de los eventos `nhook`. Si aun así excede, se reduce a la mitad la lista más larga hasta que quepa (`truncated: true`); si no hay listas, la respuesta pasa a `{truncated, partial}` (el JSON cortado por bytes). Dos casos tienen su propio ajuste: `inspector_ui_tree` deja el mayor prefijo de nodos que cabe, e `inspector_help` el mayor prefijo del texto.
- **Paginación tras un recorte**: al recortar una lista, el cursor pasa al último elemento conservado, así que seguir con él no pierde nada. `next` (traza, eventos, historial de estado, capturas) = `seq` o `id` del último elemento conservado (y `count` baja a lo que quedó); la lista de red (`inspector_network` sin id) son las últimas peticiones y no pagina: al recortarla se quedan las más nuevas y `next` sigue siendo la más reciente; en `inspector_state search`, `scannedTo` = `seq` de la última fila devuelta, y `total` y `first` se recalculan para ese tramo. Si `scannedTo` no equivale a ningún campo de las filas (la búsqueda de texto del heap, cuyo `scannedTo` cuenta objetos), la respuesta recortada lo quita y trae un `hint`: no se puede reanudar desde un punto, repite con un texto más específico.
- **Paginación por herramienta**: `inspector_find_value` (parte `heap`) recorre el heap por páginas de unos 8 s: si `heap.truncated` y trae `scannedTo` (y `hint`), repite con `after = scannedTo` y `where=heap`; si trae `noProgress: true`, no repitas el mismo `after`. `inspector_trace` e `inspector_events` devuelven `next`; pásalo como `after`. `inspector_state search` devuelve `truncated: true` y `scannedTo` si se agotó el plazo de la búsqueda **o** hay más coincidencias que `limit` (en ese caso `scannedTo` es el `seq` de la última devuelta): sigue con `after = scannedTo`. Traza/eventos: 200 por página por defecto, máximo 2000. Árbol de vistas: tantos nodos como quepan (`maxNodes` los baja, máx. 5000). Heap: 50 objetos por defecto (`heap_find`, tope 1000; la búsqueda de texto del heap en `find_value`, 50).
- **Topes por trozo** (para que la respuesta quepa en 24 KB; pasarse da error de uso, pide el resto con `offset`): `inspector_file` e `inspector_object read`, máx. 10240 bytes con `hex`, 15360 con `base64`, 4000 con `text` o sin `enc` (4096 por defecto, acotado al tope de su codificación); `inspector_state value`, 4000; `inspector_native_read`, `length` ≤ 4096; `inspector_screenshot base64`, PNG ≤ 15360 bytes (si pesa más, error y el archivo queda guardado); `inspector_state history`, `limit` ≤ 2000; `inspector_capture`, `sig` ≤ 128 y `method` ≤ 200 caracteres; `inspector_input`, `text` 1..300 caracteres.
- **Capacidades por fase**: según el plan de la fase 9, algunas herramientas dependen de capacidades del Inspector que llegan por fase: `inspector_apps`, `screen`, `ui_tree`, `launch` (fase 3); `sessions`, `events`, `trace`, `network` (fases 2 y 4); `find_value` (origen: fase 6; heap y capturas: fase 5); `heap_find`, `object`, `get`, `methods` (fase 5); `summary` (fase 8); `call`, `breakpoint`, `rule`, `undo_all` (fase 7). Ninguna está bloqueada ni sin implementar en `tools.js`; si el Inspector conectado no conoce el comando, la herramienta responde `isError`: "esta versión del Inspector no soporta `<comando>`…". `inspector_find_value` se degrada por partes (`{"unavailable": motivo}`) en vez de fallar entera.
- **Apps release en dispositivo físico**: puede haber JVMTI limitado (caveat `kArtTiVersion` del agente), de modo que parte de la traza, el heap o las llamadas podrían no estar disponibles. No he podido comprobarlo en el código de esta rama; trátalo como posible limitación, no como garantía.
- **Errores**: salen como resultado MCP con `isError: true` y un mensaje en español (p. ej. "tiempo de espera agotado esperando al Inspector", "no se pudo ejecutar adb… ¿hay un dispositivo conectado?"). Los fallos internos llevan el prefijo "error interno:". Un `ECONNRESET` nunca se reintenta (una acción podría ejecutarse dos veces); el Inspector admite como máximo 4 consultas simultáneas y "ocupado" se reintenta hasta 3 veces.
- **gomobile/Go**: si `inspector_modules`, `inspector_classes`, `inspector_methods` o `inspector_heap_find` muestran `libgojni`/`libmg*` o `go.Seq`/`refnum`/`incGoObjectRef`, la respuesta añade un `hint` (solo informativo, no pisa otro `hint`) con la receta: `inspector_heap_find` de la clase wrapper Java → `inspector_methods` → `inspector_call` (necesita «Permitir llamar») como oráculo de firma en el dispositivo.
- **Esquema de herramientas**: `inspector_reconnect` (aunque falle) e `inspector_device use` envían la notificación MCP `notifications/tools/list_changed` (el servidor declara `tools.listChanged`), para que el cliente vuelva a pedir `tools/list` y no se quede con un esquema cacheado viejo.
- `inspector_launch` y las acciones reinician o alteran la app: úsalas con intención.

## 7. Panel web

Además del MCP hay un panel en el navegador (una sola página, sin dependencias) para mirar y operar lo mismo a mano: pestañas de traza, eventos, red, excepciones, heap, objeto, **Estado** (valores vigilados con su historial, búsqueda y «¿quién lo tiene?») y más. Sigue al dispositivo activo de `inspector_device`.

Cómo abrirlo:

- Desde el agente: `inspector_panel` con `action: "open"` (opcional `port`; por defecto un puerto libre). Devuelve `{open, url, readOnly, serial}`; abrir dos veces da la misma URL; `action: "status"` dice si está abierto. `inspector_help estado` también informa de su URL.
- `node tools/inspector-cli/bin/mcp.js --web [puerto]` (o `APP_INSPECTOR_WEB=1` con `APP_INSPECTOR_WEB_PORT=<n>`): lo abre al arrancar el MCP (la URL sale por stderr como `panel web: …`).
- Por separado: `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]`.

La URL es `http://127.0.0.1:<puerto>`. Escucha **solo en 127.0.0.1** y rechaza peticiones con `Host` u origen ajenos (protección CSRF / DNS rebinding), porque el panel puede llamar métodos de la app e intervenir (reglas, puntos de parada, watch). Para verlo desde otra máquina, solo por túnel SSH (`ssh -L <puerto>:127.0.0.1:<puerto> host`). Con `--read-only` el panel también es de solo lectura. Dentro del MCP, el panel se cierra al terminar el proceso. Con decodificadores (ver arriba), el detalle de una petición muestra una pestaña **Descifrado** con el cuerpo transformado.
