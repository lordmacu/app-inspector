# App Inspector — índice y prompt para una IA

Herramienta para **inspeccionar, analizar e intervenir apps Android** en un dispositivo o emulador, sin recompilar la app. Un agente `libinspector.so` (JVMTI + nativo) se inyecta en el proceso objetivo; un daemon root (`inspectord`) y la app Inspector (`com.lordmacu.inspector`) lo orquestan; desde la PC se maneja con el CLI `ctl` o con el servidor MCP `app-inspector`.

Una IA habla normalmente por **MCP** ([`mcp-app-inspector.md`](mcp-app-inspector.md)). El **CLI** `ctl` ([`cli-referencia.md`](cli-referencia.md)) expone lo mismo (y algo más) para la PC/depuración. El canal binario agente↔Inspector está en [`protocol.md`](protocol.md).

## Uso previsto

App Inspector es una herramienta de **análisis dinámico y depuración**. Los casos documentados en esta carpeta ilustran el flujo de inspección de protocolos HTTP/TLS y comportamiento en tiempo de ejecución, con fines de investigación técnica y desarrollo de integraciones. Todos los análisis se realizaron en dispositivos propios con apps instaladas legítimamente.

---

## Prompt para la IA operadora

> Copia este bloque como contexto/sistema cuando pongas a una IA a usar el Inspector.

```
Operas apps Android a través de App Inspector (MCP "app-inspector" o CLI "ctl"). No hablas con la
app directamente: todo pasa por el Inspector. Tu trabajo: inspeccionar la app (traza, red, UI, heap,
memoria nativa), entender cómo funciona y, cuando se pida y haya permiso, intervenirla (llamar
métodos, puntos de parada, reglas, ganchos nativos).

FLUJO:
1. Descubre: inspector_apps → elige un pkg habilitado; mira allowCall/intervene.
2. Lanza con traza: inspector_launch {pkg, trace:true} (relanza la app). Para una sesión caída,
   inspector_reconnect {pkg, pid} en vez de relanzar.
3. Observa: trace, events, network, screen, ui_tree, find_value, heap_find, summary.
4. Memoria nativa (.so): modules → native_read / native_find.
5. Lee/llama: methods, get (lectura) y, con "Permitir llamar", call.
6. Interviene (con "Permitir intervenir"): breakpoint, rule (valor/red), native_hook, tap/input (UI).
7. Limpia SIEMPRE al terminar o ante cualquier duda: inspector_undo_all.

REGLAS DURAS:
- Las acciones (launch/call/breakpoint/rule/native_hook) relanzan o alteran la app: úsalas con intención.
- "App habilitada" se activa en el Inspector del dispositivo. Los permisos por app (allow-call,
  allow-intervene) los cambia inspector_permission {pkg, permission: call|intervene, on} (o ctl: allow-call
  <pkg> on, iv <pkg> allow on): al instante, sin confirmar en el teléfono, y queda en iv log (origen PC).
- native_hook por INLINE modifica .text y una lib ANTI-TAMPER lo detecta (degrada la app). Contra una
  lib que chequea su propio código usa hw:true (breakpoint de hardware: no toca .text, captura x0–x30).
  Hw: hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU).
- En dispositivo FÍSICO: SELinux permisivo y servicio de accesibilidad del Inspector encendido, o el
  socket no acepta la conexión. Relanzar/reinstalar rompe la sesión (ver despliegue-redmi-runbook.md).
- Respuestas recortadas a ~24 KB; pagina trace/events con el campo next → after.
```

---

## Todas las opciones (menú de capacidades)

Comando CLI `ctl` → herramienta MCP. 🔒 = acción (altera/relanza la app; pide permiso). El resto es solo lectura.

### Lanzar y administrar — [cli-referencia §2](cli-referencia.md)
- `launch` / `app-launch` → `inspector_launch` 🔒 — lanza con el agente; `--trace` traza desde el arranque; `--native-tls` captura TLS nativo (BoringSSL/Cronet, [`captura-tls-nativa.md`](captura-tls-nativa.md)); `main` incluye el hilo UI.
- `app-reconnect` → `inspector_reconnect` 🔒 — reengancha a un pid ya inyectado sin relanzar (recupera una sesión caída).
- `stop`, `agents`, `apps` → `inspector_apps` — detener, listar procesos con agente, listar apps conocidas.
- `allow-call <pkg> on|off`, `iv <pkg> allow on|off` — permisos por app desde la PC.

### Observar — [cli-referencia §3](cli-referencia.md)
- `trace` → `inspector_trace` — traza de métodos (seq, hilo, args, ret, excepción).
- `events` → `inspector_events` — eventos de sistema por categoría (red, UI, logs, SQL, prefs, excepciones, y **`nhook`** = disparos de ganchos nativos).
- `net`, `net-get` → `inspector_network` — red decodificada (HTTP/WS) con cabeceras y cuerpos.
- `screen` → `inspector_screen` — pantalla/actividad actual.
- `ui` → `inspector_ui_tree` — árbol de vistas accesible.
- `snapshot [--png]` — instantánea de UI (+ captura de pantalla).
- `sessions` → `inspector_sessions`, `exceptions`, `summary` → `inspector_summary` — sesiones, excepciones, resumen.

### Memoria Java (heap) — [cli-referencia §4](cli-referencia.md)
- `heap-histo`, `heap` → `inspector_heap_find`, `object` → `inspector_object`, `referrers`, `statics` — histograma, instancias, campos, retenedores, estáticos.
- `heap-text` — buscar texto/bytes en el heap (String/char[]/byte[]).
- `get` → `inspector_get`, `methods` → `inspector_methods` — leer un valor, listar métodos.
- `capture`, `captures`, `capture-get` — copiar `this`/args/retorno de un método en cada llamada.
- `alloc` — grabar asignaciones de objetos (app ~3× más lenta).
- `mem <pid> --steps` — serie de consultas de memoria directa al agente de un pid.

### Memoria nativa (.so) — [memoria-nativa.md](memoria-nativa.md)
- `modules` → `inspector_modules` — `.so` cargados (name, base, size, path).
- `native-read` → `inspector_native_read` — leer bytes por `módulo+0xOFF` o `0xADDR` (solo lectura; el socket admite hasta 64 KiB, el MCP hasta 4096 por llamada).
- `native-find` → `inspector_native_find` — buscar hex/texto en la memoria legible (acota con `--module`).

### Análisis — [cli-referencia §5](cli-referencia.md)
- `find-value` → `inspector_find_value` — de dónde salió un valor (traza/red/heap/capturas).
- `profile` — dónde gasta tiempo la app; `jank` — tirones del hilo principal.
- `taps`, `tap <n>` — toques y qué corrió tras cada uno; `follow <hash>` — seguir un objeto por la sesión.
- `mapping`, `plan` — subir el `mapping.txt` de R8 (desofuscar) y planear ganchos de pantalla.

### Llamar e intervenir — [cli-referencia §6-7](cli-referencia.md) · requiere permiso
- `call` → `inspector_call` 🔒 — ejecutar un método (estático, sobre instancia `#n`/`Clase@hash`, o `--on-new`).
- `inspector_webview` 🔒 (solo MCP) — WebView de cualquier app por `pkg`/`pid` vía CDP (requiere depurado del WebView habilitado): `enable`, `targets`, `eval`, `network`, `navigate`, `reload`, `close`. [mcp-app-inspector.md](mcp-app-inspector.md)
- `bp` → `inspector_breakpoint` 🔒 — puntos de parada: `set`/`list`/`clear`/`wait`/`resume`/`frame`/`set-local`.
- `rule` → `inspector_rule` (kind=value) 🔒 — forzar el retorno o un argumento de un método.
- `net-rule` → `inspector_rule` (kind=net) 🔒 — respuestas de red falsas (status/headers/body).
- `native-hook` → `inspector_native_hook` 🔒 — enganchar CUALQUIER función nativa y volcar registros. [hooks-nativos.md](hooks-nativos.md)
  - **inline** (modifica `.text`, x0–x7): rápido, pero una lib **anti-tamper** lo detecta.
  - **`--hw` / `hw:true`** (breakpoint de hardware, x0–x30+sp/pc): no toca `.text`, invisible al chequeo de integridad; límite: hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU).
  - **traza nativa ordenada**: varios ganchos `--hw` (unos 6, según la CPU) + `events --category nhook` ordenados por timestamp = orden real de llamadas.
- `iv status|log|undo-all` → `inspector_undo_all` 🔒 — estado de la intervención, registro, y **deshacer todo** (límpialo siempre al final).

---

## Guías y notas de soporte
- [despliegue-redmi-runbook.md](despliegue-redmi-runbook.md) — poner una sesión en un dispositivo físico (Redmi): SELinux, accesibilidad, orden que funciona.
- [instalar-mcp.md](instalar-mcp.md) · [burbuja-guia.md](burbuja-guia.md) — instalar el MCP; la burbuja/permisos en el dispositivo.
- [captura-tls-nativa.md](captura-tls-nativa.md) · [hooks-nativos.md](hooks-nativos.md) · [memoria-nativa.md](memoria-nativa.md) — lo nativo en detalle.
- [traza-sin-hilo-principal.md](traza-sin-hilo-principal.md) — por qué la traza excluye el hilo UI por defecto.
- [estado-en-vivo.md](estado-en-vivo.md) — vigilar campos, contenedores y memoria nativa (`state`, `inspector_state`).
- [manual-memcap.md](manual-memcap.md) — capturar el claro de un cliente nativo con `--memcap`.
- [example-flujo-emulador.md](example-flujo-emulador.md) · [metodo-captura-example-inspector.md](metodo-captura-example-inspector.md) · [caso-example-catalogo-firmas.md](caso-example-catalogo-firmas.md) — caso la app: flujo capturado, método y catálogo/firmas.
- [caso-example-capa2-y-requisito-webview.md](caso-example-capa2-y-requisito-webview.md) — caso la app Animes: descifrado y el requisito de inspeccionar JS en WebView.

### Panel web (PC)
- `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]`, o `mcp.js --web [puerto]` (o `APP_INSPECTOR_WEB=1`) para abrirlo junto al MCP. Solo escucha en `127.0.0.1`; ver [`tools/inspector-cli/README.md`](../tools/inspector-cli/README.md).

### Notas de sesión (`notes/`)
- [2026-11-30-sigsys-child.md](notes/2026-11-30-sigsys-child.md) — Causa del hijo que muere con SIGSYS en modo wrap
- [2026-12-01-eventos-excepciones.md](notes/2026-12-01-eventos-excepciones.md) — Eventos de excepciones (exception.throw / exception.catch)
- [2026-12-01-ganchos-async-android15.md](notes/2026-12-01-ganchos-async-android15.md) — Ganchos de traspaso entre hilos (`async.*`) en Android 15 (API 35)
- [2026-12-01-ganchos-pantalla-android15.md](notes/2026-12-01-ganchos-pantalla-android15.md) — Ganchos de pantalla e interfaz en Android 15 (API 35) — métodos y campos reales
- [2026-12-01-ganchos-red-android15.md](notes/2026-12-01-ganchos-red-android15.md) — Ganchos de red en Android 15 (API 35) — métodos reales y convención
- [2026-12-01-heap-art-android15.md](notes/2026-12-01-heap-art-android15.md) — Heap a pedido en ART (Android 15) — sondeo de la Task 3, fase 5
- [2026-12-01-intervenir-art-android15.md](notes/2026-12-01-intervenir-art-android15.md) — Intervenir en ART (Android 15, runtime depurable por el plugin) — fase 7
- [2026-12-01-redmi-magisk-selinux.md](notes/2026-12-01-redmi-magisk-selinux.md) — Redmi con Magisk — módulo, SELinux e inyección sigilosa (punto de partida)
- [2026-12-01-rendimiento-arranque.md](notes/2026-12-01-rendimiento-arranque.md) — Rendimiento del arranque con el agente (Task 10, fase 2)
- [2026-12-02-cambios-antitamper-hw.md](notes/2026-12-02-cambios-antitamper-hw.md) — Cambios para evadir el anti-tamper: modo `--hw` de native-hook (2026-12-02)
- [2026-12-02-native-hook-validacion-example.md](notes/2026-12-02-native-hook-validacion-example.md) — native-hook: validación en dispositivo + caso example (2026-12-02)

### Diseño y planes (`superpowers/`)
- [2026-11-30-app-inspector-design.md](superpowers/specs/2026-11-30-app-inspector-design.md) — diseño
- [2026-11-30-fase1-base.md](superpowers/plans/2026-11-30-fase1-base.md) — Fase 1: base de punta a punta
- [2026-12-01-fase2-red-eventos.md](superpowers/plans/2026-12-01-fase2-red-eventos.md) — Fase 2: Red y eventos
- [2026-12-01-fase3-pantallas-ui.md](superpowers/plans/2026-12-01-fase3-pantallas-ui.md) — Fase 3: Pantallas, interfaz y mapping
- [2026-12-01-fase4-extras.md](superpowers/plans/2026-12-01-fase4-extras.md) — Fase 4: Extras
- [2026-12-01-fase5-memoria.md](superpowers/plans/2026-12-01-fase5-memoria.md) — Fase 5: Memoria
- [2026-12-01-fase6-analisis.md](superpowers/plans/2026-12-01-fase6-analisis.md) — Fase 6: Análisis
- [2026-12-01-fase7-intervenir.md](superpowers/plans/2026-12-01-fase7-intervenir.md) — Fase 7: Intervenir la app
- [2026-12-01-fase8-alcance.md](superpowers/plans/2026-12-01-fase8-alcance.md) — Fase 8: Alcance y comodidad
- [2026-12-01-fase9-api-claude.md](superpowers/plans/2026-12-01-fase9-api-claude.md) — Fase 9: API para Claude (CLI + servidor MCP)
- [2026-12-02-native-hook-hardware-breakpoint.md](superpowers/plans/2026-12-02-native-hook-hardware-breakpoint.md) — native-hook: modo breakpoint de hardware
