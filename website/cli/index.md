# Referencia del CLI

App Inspector trae **dos CLIs** para la PC. Hacen casi lo mismo que el [MCP](../mcp/index.md), pero desde la terminal.

| | `ctl` | `inspector` (Node) |
|---|---|---|
| **Qué es** | `InspectorCtl` (Kotlin), corre **como root en el dispositivo** con `app_process` | CLI de Node en la PC, habla con la app por `adb forward` |
| **Cómo se invoca** | `tools\ctl.ps1 <comando> …` (PowerShell, Windows) | `node tools/inspector-cli/bin/inspector.js <comando> …` (o `inspector` si lo enlazas con npm) |
| **Cobertura** | La más completa: lanzar, observar, heap, memoria nativa, intervenir, hwbp, `mem`/`ivs` por lotes | Las mismas operaciones que las herramientas del MCP (`lib/ops.js`, `lib/tools.js`) |
| **Salida** | Una línea `ok …` / `err …` o JSON (ver abajo) | JSON de una línea, o texto con `--human` |
| **Úsalo cuando** | Necesitas un comando que el CLI de Node no tiene, o trabajas sin Node | Quieres lo mismo que el MCP desde scripts, o hay un tool MCP equivalente |

`inspector tool` da acceso desde la terminal a **todas** las herramientas del MCP (mismo esquema y argumentos JSON); `inspector tools` las lista.

Si ya usas Claude, el [MCP](../mcp/index.md) es el camino normal; estos CLIs sirven para scripts, depuración y comandos que no tienen herramienta MCP.

## Requisitos

- Dispositivo o emulador **con root**, con la app App Inspector instalada y el daemon activo (ver [instalar la app](../instalar-app.md)).
- **adb** en la PC. `ctl` además necesita PowerShell; `inspector` necesita **Node ≥ 21**.
- La app objetivo debe estar **habilitada** en la pantalla *Apps* del Inspector. Los comandos que llaman o intervienen necesitan además *Permitir llamar* / *Permitir intervenir* (se abren con `allow-call`, `iv allow` o `inspector permission`).

## Elegir el dispositivo

Ambos CLIs usan la misma regla, en este orden:

1. `inspector --serial <serie> …` (solo el CLI de Node).
2. La variable de entorno `ANDROID_SERIAL`.
3. El único dispositivo listo de `adb devices`.

Con varios dispositivos y sin elegir, dan error con la lista de series. `tools\ctl.ps1` solo admite `ANDROID_SERIAL` (no tiene `--serial`):

```powershell
$env:ANDROID_SERIAL = "emulator-5554"
tools\ctl.ps1 status
```

## Sesiones: `<sesión|live>`

Muchos comandos de lectura piden `<sesión|live>`: el id de una sesión grabada (se listan con `sessions <pkg>`) o la palabra `live` para la sesión que está corriendo ahora.

## Formato de salida

- **`ctl`**: los comandos de control (`status`, `stop`, `agents`, `app-launch`…) imprimen `ok …` si salen bien; los errores salen como `err <mensaje>` (o el mensaje a secas) y el proceso termina con código distinto de 0 (`2` con el texto de uso si los argumentos no cuadran). Los comandos de consulta (traza, red, heap…) devuelven el JSON de la app tal cual. `snapshot --png` y `dump` tienen su propia salida de texto (ver [ctl-lanzar](ctl-lanzar.md)); `pcap` y `pdump` aceptan `--out <archivo-en-la-PC>` para bajar el archivo (ver [ctl-nativo](ctl-nativo.md)).
- **`inspector`**: imprime un JSON de una línea; con `--human` lo muestra como texto indentado. Los errores salen como `{"error": "…"}` (o `error: …` con `--human`) y el código de salida es `2` (uso incorrecto), `3` (dispositivo o conexión) o `4` (error del Inspector o interno). Opciones globales antes del comando: `--serial <s>`, `--human`, `--no-verify-peer`.

## Textos con espacios o caracteres especiales (`%XX`)

La línea viaja por el `sh` del dispositivo y se parte por espacios, así que `tools\ctl.ps1` **rechaza** cualquier argumento que no sea `A-Z a-z 0-9 _ . : / = , @ % + $ [ ] -` (`argumento no permitido: …`). Para el texto libre, el wrapper lo codifica solo en estos casos:

| Comando | Qué codifica |
|---|---|
| `heap-text` | el texto a buscar (máx. 128 caracteres) |
| `find-value` | el texto a buscar (máx. 128 caracteres) |
| `capture`, `captures` | el valor de `--sig` y `--text` |
| `net-capture-rule` | el patrón de URL (no `list`/`clear`) |
| `get` | el objetivo |
| `call` | la clase.método y los valores de `--on` y `--sig` |
| `native-hook` | el valor de `--dump` |
| `heap`, `statics`, `object` | clases de arreglo con `[` o `;` |
| `native-find` | el patrón, solo con `--text` |
| `ui-input` | el valor de `--text` |
| `trace` | el valor de `--match` y de `--match-re` |
| `state-search`, `state-history` | el texto / el id |
| `read-file`, `sqlite` | la ruta (y el SQL de `sqlite`) |
| `state watch`, `state unwatch`, `state from-view` | el id, y `--sig` / `--class` |

En los demás comandos (por ejemplo `rule`, `net-rule`, `iv`, `ivs`) el texto va **ya codificado por ti** (también `bp`/`rule`, `read-file`, `sqlite`) como `%XX` (UTF-8): `%20` es el espacio, `%2A` es `*`, `%22` son comillas. Lo que codifica el wrapper lo escribes **normal**: si ya lo pasas como `%XX`, se vuelve a codificar (`%` pasa a `%25`), igual que en `heap-text` o `find-value`. Los argumentos JSON de `call` se escriben normales; el wrapper los codifica y `InspectorCtl` los decodifica.

El CLI de Node no tiene esta limitación: recibe los argumentos tal cual (ponlos entre comillas en tu shell).

## Timeouts

- **`ctl`**: cada comando tiene un plazo propio al hablar con la app: 15 s (`ui-tap`, `ui-swipe`, `ui-input`), 30 s por defecto (`screen`, `ui`, `sessions`, `apps`…), 75 s (`bp`, `rule`, `iv`; `bp wait` espera hasta 60 s), 90 s (memoria y nativo; `alloc` suma su ventana), 120 s (`trace`, `events`, `net`, `app-launch`, `profile`…) y 180 s (`call`).
- **`inspector`**: 30 s por pedido salvo que la operación pida otro plazo; `launch --wait [segundos]` acepta hasta 120 s y `--timeout` de `call` debe ser positivo.

## Todos los comandos de `ctl`

| Comando | Para qué | Página |
|---|---|---|
| `launch` | Lanzar una app con el agente desde el daemon | [ctl-lanzar](ctl-lanzar.md) |
| `app-launch` | Lanzar una app a través de la app del Inspector | [ctl-lanzar](ctl-lanzar.md) |
| `app-reconnect` | Reconectar a un agente ya inyectado | [ctl-lanzar](ctl-lanzar.md) |
| `stop` | Detener la sesión de una app | [ctl-lanzar](ctl-lanzar.md) |
| `status` | Estado del daemon | [ctl-lanzar](ctl-lanzar.md) |
| `agents` | Agentes conectados de una app | [ctl-lanzar](ctl-lanzar.md) |
| `apps` | Apps inspeccionables y sus permisos | [ctl-lanzar](ctl-lanzar.md) |
| `allow-call` | Activar o apagar *Permitir llamar* | [ctl-lanzar](ctl-lanzar.md) |
| `sessions` | Listar las sesiones de una app | [ctl-lanzar](ctl-lanzar.md) |
| `snapshot` | Instantánea de pantalla (JSON o PNG) | [ctl-lanzar](ctl-lanzar.md) |
| `mapping` | Subir un `mapping.txt` de R8 | [ctl-lanzar](ctl-lanzar.md) |
| `plan` | Planear ganchos desde un `mapping.txt` | [ctl-lanzar](ctl-lanzar.md) |
| `dump` | Volcar la traza de un pid durante unos segundos | [ctl-lanzar](ctl-lanzar.md) |
| `trace` | Traza de métodos de una sesión | [ctl-observar](ctl-observar.md) |
| `events` | Eventos por categoría | [ctl-observar](ctl-observar.md) |
| `net` | Lista de peticiones de red | [ctl-observar](ctl-observar.md) |
| `net-get` | Una petición de red completa | [ctl-observar](ctl-observar.md) |
| `net-pin` | Fijar una petición para que no se evicte | [ctl-observar](ctl-observar.md) |
| `net-capture-rule` | Guardar completas las URLs que casen con un patrón | [ctl-observar](ctl-observar.md) |
| `screen` | Pantalla actual | [ctl-observar](ctl-observar.md) |
| `ui` | Árbol de vistas | [ctl-observar](ctl-observar.md) |
| `ui-tap` | Tocar una vista por accesibilidad | [ctl-observar](ctl-observar.md) |
| `ui-swipe` | Deslizar o hacer scroll | [ctl-observar](ctl-observar.md) |
| `ui-input` | Escribir texto o teclas | [ctl-observar](ctl-observar.md) |
| `exceptions` | Excepciones de una sesión | [ctl-observar](ctl-observar.md) |
| `follow` | Seguir un valor o el retorno de un método | [ctl-observar](ctl-observar.md) |
| `anaperf` | Retención de escritura del indexado | [ctl-observar](ctl-observar.md) |
| `profile` | Perfil de tiempos del hilo | [ctl-observar](ctl-observar.md) |
| `jank` | Árbol de llamadas y tirones del hilo principal | [ctl-observar](ctl-observar.md) |
| `taps` | Toques y cambios de pantalla | [ctl-observar](ctl-observar.md) |
| `tap` | Qué corrió tras el toque n | [ctl-observar](ctl-observar.md) |
| `find-value` | Dónde apareció un valor | [ctl-observar](ctl-observar.md) |
| `state` | Estado en vivo (campos vigilados) | [ctl-observar](ctl-observar.md) |
| `state-history` | Historial de un valor vigilado | [ctl-observar](ctl-observar.md) |
| `state-search` | Buscar un valor en el historial de estado | [ctl-observar](ctl-observar.md) |
| `state-value` | Valor completo de un cambio de estado | [ctl-observar](ctl-observar.md) |
| `summary` | Resumen de una sesión | [ctl-observar](ctl-observar.md) |
| `trace-set` | Encender, apagar y filtrar la traza en vivo | [ctl-observar](ctl-observar.md) |
| `methods-live` | Métodos vistos en vivo | [ctl-observar](ctl-observar.md) |
| `prefs` | SharedPreferences de la app | [ctl-observar](ctl-observar.md) |
| `read-file` | Leer un archivo del data dir | [ctl-observar](ctl-observar.md) |
| `sqlite` | Consultar una base SQLite de la app | [ctl-observar](ctl-observar.md) |
| `heap-histo` | Histograma del heap | [ctl-memoria](ctl-memoria.md) |
| `heap` | Instancias de una clase | [ctl-memoria](ctl-memoria.md) |
| `object` | Inspeccionar un objeto | [ctl-memoria](ctl-memoria.md) |
| `referrers` | Quién referencia un objeto | [ctl-memoria](ctl-memoria.md) |
| `pin` | Fijar un handle | [ctl-memoria](ctl-memoria.md) |
| `unpin` | Soltar un handle | [ctl-memoria](ctl-memoria.md) |
| `statics` | Campos estáticos de una clase | [ctl-memoria](ctl-memoria.md) |
| `heap-text` | Buscar texto en el heap | [ctl-memoria](ctl-memoria.md) |
| `read` | Leer el contenido de un handle | [ctl-memoria](ctl-memoria.md) |
| `classes` | Listar clases por interfaz o forma | [ctl-memoria](ctl-memoria.md) |
| `capture` | Armar capturas de objetos de un método | [ctl-memoria](ctl-memoria.md) |
| `captures` | Consultar capturas | [ctl-memoria](ctl-memoria.md) |
| `capture-ops` | Capturas agrupadas por operación | [ctl-memoria](ctl-memoria.md) |
| `capture-get` | Una captura completa | [ctl-memoria](ctl-memoria.md) |
| `alloc` | Grabar asignaciones durante unos segundos | [ctl-memoria](ctl-memoria.md) |
| `dex-scan` | Buscar dex en memoria | [ctl-memoria](ctl-memoria.md) |
| `mem` | Consultas de memoria por lotes desde un archivo | [ctl-memoria](ctl-memoria.md) |
| `modules` | Módulos nativos cargados | [ctl-nativo](ctl-nativo.md) |
| `native-read` | Leer memoria nativa | [ctl-nativo](ctl-nativo.md) |
| `native-find` | Buscar bytes o texto en memoria nativa | [ctl-nativo](ctl-nativo.md) |
| `native-hook` | Ganchos nativos inline | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp` | Breakpoint de hardware puntual | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-watch` | Breakpoint de hardware persistente | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-poll` | Consultar un hwbp persistente | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-stop` | Detener un hwbp persistente | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-resume` | Reanudar un proceso congelado | [ctl-nativo](ctl-nativo.md) |
| `pcap` | Captura de red a `.pcap` | [ctl-nativo](ctl-nativo.md) |
| `pdump` | Volcar memoria de otro proceso | [ctl-nativo](ctl-nativo.md) |
| `get` | Leer un valor (campo, estático, handle) | [ctl-intervenir](ctl-intervenir.md) |
| `methods` | Métodos de una clase | [ctl-intervenir](ctl-intervenir.md) |
| `call` | Llamar a un método | [ctl-intervenir](ctl-intervenir.md) |
| `bp` | Breakpoints | [ctl-intervenir](ctl-intervenir.md) |
| `rule` | Reglas de valores (retorno y argumentos) | [ctl-intervenir](ctl-intervenir.md) |
| `iv` | Estado, log y permiso de intervención | [ctl-intervenir](ctl-intervenir.md) |
| `net-rule` | Reglas que sustituyen respuestas de red | [ctl-intervenir](ctl-intervenir.md) |
| `ivs` | Intervenciones por lotes desde un archivo | [ctl-intervenir](ctl-intervenir.md) |

## Todos los comandos de `inspector` (Node)

Detalle en [CLI de Node](node.md). `help` y `devices` no tienen equivalente MCP exacto (`help` = `inspector_help`; `devices` = `inspector_device list`).

| Comando | Equivalente MCP | Página |
|---|---|---|
| `devices` | [`inspector_device`](../mcp/primeros-pasos.md) (`list`) | [node](node.md) |
| `help` | [`inspector_help`](../mcp/primeros-pasos.md) | [node](node.md) |
| `apps` | [`inspector_apps`](../mcp/primeros-pasos.md) | [node](node.md) |
| `launch` | [`inspector_launch`](../mcp/primeros-pasos.md) | [node](node.md) |
| `analyze` | [`inspector_analyze`](../mcp/primeros-pasos.md) | [node](node.md) |
| `reconnect` | [`inspector_reconnect`](../mcp/primeros-pasos.md) | [node](node.md) |
| `permission` | [`inspector_permission`](../mcp/primeros-pasos.md) | [node](node.md) |
| `screen` | [`inspector_screen`](../mcp/pantalla.md) | [node](node.md) |
| `ui` | [`inspector_ui_tree`](../mcp/pantalla.md) | [node](node.md) |
| `screenshot` | [`inspector_screenshot`](../mcp/pantalla.md) | [node](node.md) |
| `tap` | [`inspector_tap`](../mcp/pantalla.md) | [node](node.md) |
| `input` | [`inspector_input`](../mcp/pantalla.md) | [node](node.md) |
| `get` | [`inspector_get`](../mcp/heap-java.md) | [node](node.md) |
| `methods` | [`inspector_methods`](../mcp/heap-java.md) | [node](node.md) |
| `methods-live` | [`inspector_methods_live`](../mcp/traza-y-estado.md) | [node](node.md) |
| `call` | [`inspector_call`](../mcp/llamar-e-intervenir.md) | [node](node.md) |
| `pin` / `unpin` | [`inspector_pin`](../mcp/heap-java.md) | [node](node.md) |
| `find-value` | [`inspector_find_value`](../mcp/traza-y-estado.md) | [node](node.md) |
| `read` | [`inspector_object`](../mcp/heap-java.md) (lectura de un handle) | [node](node.md) |
| `dex-dump` | [`inspector_dex_dump`](../mcp/heap-java.md) | [node](node.md) |
| `state` | [`inspector_state`](../mcp/traza-y-estado.md) | [node](node.md) |
| `prefs` | [`inspector_prefs`](../mcp/almacenamiento.md) | [node](node.md) |
| `read-file` | [`inspector_file`](../mcp/almacenamiento.md) | [node](node.md) |
| `sqlite` | [`inspector_sqlite`](../mcp/almacenamiento.md) | [node](node.md) |
| `net-pin` | [`inspector_network`](../mcp/red.md) (pin) | [node](node.md) |
| `net-capture-rule` | [`inspector_network`](../mcp/red.md) (capture-rule) | [node](node.md) |
| `pcap` | [`inspector_pcap`](../mcp/red.md) | [node](node.md) |
| `pdump` | [`inspector_native_dump`](../mcp/memoria-nativa.md) | [node](node.md) |
| `tools` | [Referencia del MCP](../mcp/index.md) (lista de herramientas) | [node](node.md) |
| `tool` | Cualquier herramienta del MCP (`inspector tool <nombre> '<json>'`) | [node](node.md) |
| `raw` | — (pedido directo al socket) | [node](node.md) |
