# Referencia del MCP

El servidor MCP `app-inspector` (`tools/inspector-cli/bin/mcp.js`) expone a Claude **58 herramientas** `inspector_*`. Claude las llama como cualquier otra herramienta: tú describes lo que quieres averiguar y él elige la herramienta, rellena los parámetros y lee la respuesta. El servidor habla con el dispositivo por `adb`. Para instalarlo, mira [Instalar el MCP](../instalar-mcp.md).

Las páginas de esta referencia agrupan las herramientas por tema. Cada herramienta tiene su sección con permiso, parámetros, ejemplos y límites. Más abajo está la [tabla de todas las herramientas](#todas-las-herramientas).

## Conceptos comunes

### Primer gesto: `inspector_help`

Ante cualquier duda, llama `inspector_help` **sin argumentos**. Devuelve el índice: `primerPaso` (el flujo), `herramientas` (todas las tools con su título) e `index` (los temas). Con `topic` da el detalle de un tema. Ver [primeros pasos](primeros-pasos.md).

### El parámetro `pkg`

Casi todas las herramientas piden `pkg`: el paquete de la app (por ejemplo `com.example.app`). Las excepciones son `inspector_apps`, `inspector_help`, `inspector_panel` e `inspector_device`. La app debe estar **habilitada** en el Inspector; `inspector_apps` lista las que ya lo están.

### Las tres puertas por app

Cada app tiene tres puertas, **apagadas por defecto**:

| Puerta | Qué permite | Cómo se cambia |
|---|---|---|
| **Habilitada** | Que el Inspector la observe (traza, red, pantalla, heap…). | En la app Inspector del teléfono (o con `inspector_analyze` y `apkPath`, que la habilita). |
| **Permitir llamar** | Ejecutar métodos de la app (`inspector_call`, `inspector_webview` `enable`). | `inspector_permission` con `permission: "call"`. |
| **Permitir intervenir** | Cambiar su comportamiento: puntos de parada, reglas, hooks nativos, toques, deslizamientos y texto. | `inspector_permission` con `permission: "intervene"`. |

`inspector_permission` cambia el ajuste al instante, sin confirmar en el teléfono, y queda en el log de intervenciones; si la app ya está viva y se lanzó sin ese permiso, la respuesta trae `relaunch: true` y hay que relanzarla para que surta efecto. Detalle en [primeros pasos](primeros-pasos.md). Sin el permiso necesario, la herramienta responde con error (`isError`).

### Modo `--read-only`

Si arrancas el servidor con `--read-only` (o `APP_INSPECTOR_READ_ONLY=1`), se quitan **11 herramientas de acción** y quedan 47. Son las marcadas con † en la tabla (las que tienen `removedInReadOnly: true` en su ficha): `inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission` e `inspector_undo_all`. Otras herramientas siguen disponibles pero rechazan algunas de sus acciones; cada sección lo indica en «En `--read-only`».

### Respuestas recortadas y paginación

Cada respuesta cabe en unos **24 KB**. Si hace falta recortar, la respuesta trae `truncated: true`. Para seguir:

- `inspector_trace` e `inspector_events` devuelven `next`: pásalo como `after` en la siguiente llamada.
- `inspector_find_value` y `inspector_state` `search` devuelven `scannedTo`: úsalo como `after`.
- Lecturas de bytes (`inspector_file`, `inspector_object`, `inspector_native_read`…) se piden por trozos con `offset` y `len`; pasarse del tope da error de uso.

### Sesiones y grabación

Una **sesión** es una captura de una app (la viva y las guardadas). Muchas herramientas aceptan `session`: un id numérico o `"live"` (por defecto, la viva o la última guardada). `inspector_sessions` lista los ids. La traza, los eventos, la red y las capturas se graban mientras la app corre lanzada con el agente: usa `inspector_launch` con `trace: true`. Algunas herramientas, como `inspector_screenshot`, necesitan una sesión grabando.

### Handles de objetos y `inspector_pin`

Las herramientas del heap (`inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_call`) devuelven **handles**: referencias a objetos vivos de la app, como `#3` o `com.example.app.net.ApiClient@1a2b3c`. Puedes pasarlos como `ref`, `on`, etc. Un handle puede dejar de existir tras un recolector de basura (GC): `inspector_pin` lo fija para que sobreviva entre llamadas. Suelta los que ya no uses.

### Errores (`isError`)

Cuando una herramienta falla, responde con `isError: true` y un mensaje. Casos típicos:

- **Falta permiso**: enciende la puerta con `inspector_permission` y repite.
- **App no habilitada**: habilítala en el Inspector del teléfono.
- **Accesibilidad apagada o `inspectord` caído**: el MCP intenta arreglarlo solo; si no, usa `inspector_device` con `action: "prepare"`.
- **Parámetro inválido** (error de uso): el mensaje dice cuál; revisa rangos y topes en la sección de la herramienta.
- **Comando no soportado**: el Inspector instalado es más viejo que el MCP; actualiza la app.

## Todas las herramientas

† = se quita con `--read-only`.

| Herramienta | Para qué | Permiso | Página |
|---|---|---|---|
| `inspector_device` | Dispositivo activo | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_help` | Ayuda de App Inspector | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_panel` | Panel web | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_apps` | Apps inspeccionables | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_permission` † | Permisos de la app | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_sessions` | Sesiones de una app | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_mapping` | Subir mapping.txt (desofuscar) | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_intervention` | Estado y registro de intervenciones | Ninguno | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_summary` | Resumen de la sesión | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_launch` | Relanzar la app | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_analyze` | Analizar la app (instalar + habilitar + lanzar + experto) | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_reconnect` | Reconectar a la app | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_stop` | Detener la app | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_undo_all` † | Deshacer todo | Ninguno | [primeros-pasos](primeros-pasos.md) |
| `inspector_trace` | Traza de métodos | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_trace_set` | Traza on/off + filtros en vivo | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_methods_live` | Métodos vistos en vivo | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_events` | Eventos por categoría | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_find_value` | Buscar un valor | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_state` | Estado en vivo | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_analysis` | Análisis de una sesión grabada | Ninguno | [traza-y-estado](traza-y-estado.md) |
| `inspector_network` | Red | Ninguno | [red](red.md) |
| `inspector_export_postman` | Exportar a Postman | Ninguno | [red](red.md) |
| `inspector_pcap` | Captura de red a .pcap | Ninguno | [red](red.md) |
| `inspector_webview` † | WebView: depuración, red y JS | *Permitir llamar* (solo `enable`) | [red](red.md) |
| `inspector_screen` | Pantalla actual | Ninguno | [pantalla](pantalla.md) |
| `inspector_ui_tree` | Árbol de vistas | Ninguno | [pantalla](pantalla.md) |
| `inspector_screenshot` | Captura de pantalla (PNG) | Ninguno | [pantalla](pantalla.md) |
| `inspector_tap` † | Tocar una vista | *Permitir intervenir* | [pantalla](pantalla.md) |
| `inspector_swipe` † | Deslizar / hacer scroll | *Permitir intervenir* | [pantalla](pantalla.md) |
| `inspector_input` † | Escribir texto o teclas | *Permitir intervenir* | [pantalla](pantalla.md) |
| `inspector_heap_find` | Instancias en el heap | Ninguno | [heap-java](heap-java.md) |
| `inspector_object` | Inspeccionar un objeto | Ninguno | [heap-java](heap-java.md) |
| `inspector_get` | Leer un valor | Ninguno | [heap-java](heap-java.md) |
| `inspector_methods` | Métodos de una clase | Ninguno | [heap-java](heap-java.md) |
| `inspector_classes` | Listar clases por interfaz o forma | Ninguno | [heap-java](heap-java.md) |
| `inspector_pin` † | Fijar o soltar un handle | Ninguno | [heap-java](heap-java.md) |
| `inspector_dex_dump` | Volcar dex en memoria al PC | Ninguno | [heap-java](heap-java.md) |
| `inspector_capture` | Capturas de objetos de un método | Ninguno | [capturas](capturas.md) |
| `inspector_prefs` | SharedPreferences de la app | Ninguno | [almacenamiento](almacenamiento.md) |
| `inspector_file` | Leer un archivo del data dir de la app | Ninguno | [almacenamiento](almacenamiento.md) |
| `inspector_sqlite` | Consultar una BD SQLite de la app | Ninguno | [almacenamiento](almacenamiento.md) |
| `inspector_call` † | Llamar a un método | *Permitir llamar* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_breakpoint` † | Puntos de parada | *Permitir intervenir* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_rule` † | Reglas de valores y de red | *Permitir intervenir* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_modules` | Módulos nativos cargados | Ninguno | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_read` | Leer memoria nativa | Ninguno | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_find` | Buscar bytes/texto en memoria nativa | Ninguno | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_crypto_scan` | Localizar cripto por sus constantes | Ninguno | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_dump` | Volcar una región de memoria nativa al PC | Ninguno | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_hook` † | Ganchos nativos arbitrarios | *Permitir intervenir* | [hooks-nativos](hooks-nativos.md) |
| `inspector_native_trace_value` | Rastrear quién lee/escribe un valor en memoria | Ninguno | [hooks-nativos](hooks-nativos.md) |
| `inspector_native_hwbp` | HW breakpoint en otro proceso (sin agente) | Ninguno | [hwbp](hwbp.md) |
| `inspector_native_hwbp_watch` | HW breakpoint persistente (watch) | Ninguno; *Permitir intervenir* con `stop:true` | [hwbp](hwbp.md) |
| `inspector_native_hwbp_poll` | Consultar un hwbp persistente | Ninguno | [hwbp](hwbp.md) |
| `inspector_native_hwbp_stop` | Detener un hwbp persistente | Ninguno | [hwbp](hwbp.md) |
| `inspector_native_hwbp_resume` | Reanudar un proceso congelado (freeze-on-hit) | *Permitir intervenir* | [hwbp](hwbp.md) |


## Flujo típico de punta a punta

1. **Dispositivo y ayuda.** `inspector_device` con `action: "list"` para ver el dispositivo activo; `inspector_help` sin argumentos si dudas.
2. **Elegir la app.** `inspector_apps` lista las apps conocidas con sus permisos. Elige un `pkg` habilitado.
3. **Lanzar con traza.** `inspector_launch` con `pkg`, `trace: true` y `wait: true` (o `inspector_analyze` para instalar, habilitar y lanzar).
4. **Mirar la pantalla.** `inspector_screen`, `inspector_ui_tree` e `inspector_screenshot` dicen qué ve el usuario.
5. **Observar.** `inspector_trace` y `inspector_events` (qué se ejecuta), `inspector_network` (peticiones) e `inspector_find_value` (de dónde sale un valor).
6. **Profundizar.** `inspector_heap_find` e `inspector_object` para leer objetos; `inspector_capture` para ver lo que devuelve un método.
7. **Intervenir, con permiso.** `inspector_permission` abre la puerta; después `inspector_call`, `inspector_breakpoint`, `inspector_rule`, `inspector_tap` o `inspector_input`.
8. **Limpiar.** `inspector_undo_all` quita reglas y puntos de parada, y `inspector_pin` con `unpin` suelta los handles.
