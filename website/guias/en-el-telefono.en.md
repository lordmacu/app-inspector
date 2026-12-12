# The app on the phone: Apps, permissions and bubble

What you see and what you can do on the device: the **Apps** screen of the Inspector app (where you enable apps and open the permission gates) and the floating **bubble** with its panel, which appears on top of enabled apps. This guide is for whoever installs the app and wants to know what each control does, and how it relates to what the MCP or the CLI query from the PC.

The app's interface is in Spanish, so UI labels are quoted as they appear on screen, with a translation where it helps.

!!! note "Before you start"
    You need the app installed on a rooted device: see [Install the app](../instalar-app.md). For the PC side, see [Getting started with the MCP](../mcp/primeros-pasos.md).

## 1. Requirements and activation

The Apps screen shows warning cards when something is missing:

| Notice | What it means | What to do |
|---|---|---|
| **inspectord** | «inspectord responde (root listo)» (inspectord responds, root ready) or «inspectord no responde» (inspectord does not respond). | If it does not respond, run `tools\start-daemon.ps1` on the PC. |
| **Permiso de superposición** (Overlay permission) | Allows «mostrarse sobre otras apps» (display over other apps). Without it the bubble and the panel cannot be drawn. | *Conceder* (Grant) button. |
| **Servicio de accesibilidad «App Inspector»** (Accessibility service) | See below. | *Abrir ajustes* (Open settings) button. |

### The accessibility service

It is the `ForegroundWatcher` service («App Inspector: burbuja sobre apps habilitadas»). It does four things:

- **Detects which app is in the foreground**, from window-change events (it ignores keyboards and the system bar).
- **Hosts the bubble**.
- **Opens the `@inspector.app` socket** through which the PC makes queries.
- **Records taps on Views and screen changes** of the app that has a session recording.

Without this service there is no bubble, and the commands that do not talk to the daemon do not respond.

!!! tip
    If the service turns off, the MCP repairs it by itself before the first request, before each `launch` and after a connection failure; `inspector_device prepare` forces it.

The bubble appears **only** when the foreground app is *enabled* and is not the Inspector itself.

## 2. The Apps screen

This is the main activity. At the top: the `inspectord` status, the permission notices, the switch «Exportar cada sesión a Documents al cerrarla» (export each session to Documents when closing it; if the Inspector is force-closed, it exports when it is opened again) and a search box «Buscar app» (by name or package). Enabled apps come first.

### Enabling an app and the three gates

Each app has **three gates**, all off by default. The phone UI calls them *Habilitada*, «Permitir llamar» and «Permitir intervenir»; in this documentation they are *Enabled*, *Allow call* and *Allow intervene* («Permitir intervenir» in the app).

| Gate | Control on the card | What it allows | PC equivalent |
|---|---|---|---|
| **Enabled** | *Habilitada / Habilitar* switch | Show the bubble and launch the app with the inspector. The rest of the card's controls only appear if it is enabled. | — |
| **Allow call** | «Permitir llamar métodos desde la PC/Claude» (Allow calling methods from the PC/Claude) | Run app code with its data from `adb`/Claude. When turning it on it asks for confirmation («Actívalo solo si confías en tu PC», turn it on only if you trust your PC). Applies at the next launch. | `inspector_permission {pkg, permission: "call", on}` · `ctl allow-call <pkg> on\|off` |
| **Allow intervene** | «Permitir intervenir (puntos de parada, cambiar valores, modificar red)» (Allow intervening: breakpoints, changing values, modifying network) | Enables the Intervenir tab and the `bp`, `rule` and `net-rule` commands. When turning it on it warns that it can change the app's behavior: use it only on your own or test apps. Applies on relaunch. | `inspector_permission {pkg, permission: "intervene", on}` · `ctl iv <pkg> allow on\|off` |

!!! note "Changing the gates from the PC"
    `inspector_permission` (MCP) or `ctl` change these gates from the PC **instantly and without confirming on the phone**; the app must be enabled and the change is recorded in the intervention log. Without permission, the corresponding tool answers `isError`. Details in [Calling and intervening](../mcp/llamar-e-intervenir.md) and in the [CLI reference](../cli/ctl-intervenir.md).

### Other card controls

- **Lanzar con inspector** (launch with inspector) and the **capturar desde el arranque** checkbox (trace from startup). If the session was left *Desconectada* (disconnected), **Reconectar** appears (same app, same pid; capture comes back off).
- **Registrar dónde se atrapan las excepciones** (record where exceptions are caught; slower, applies at the next launch).
- **R8 mapping**: status line and **Importar** button. Pick the `mapping.txt` of the **same installed version** of the app to deobfuscate names.
- **Live session status**, e.g. «Traza grabando · N eventos · N ganchos · N descartados» (trace recording · N events · N hooks · N dropped).
- **Saved sessions**: each shows name, date, version, events, drops and «abierta/cerrada» (open/closed), with **Exportar**, **Renombrar** and **Borrar**. The session being recorded cannot be deleted or exported. If the app uses native networking, it warns that this traffic does not go through the Java hooks.

## 3. The bubble

- A floating circle over the enabled app. It can be dragged and snaps to the edge; tapping it opens or closes the panel.
- **Center dot**: red = capturing trace; gray = paused or no session. The border is white with an active session.
- **Badges**:
    - Orange, top right: dropped events (up to «999+»).
    - Amber «!», bottom left: there is a warning from the automatic brake.
    - Bottom right, with intervention active: `⚡N` (rules + network rules + points) or, in red, `⏸N` (stopped threads).
- If any thread is left stopped by a breakpoint, the panel opens by itself (a stopped thread blocks the app).

## 4. The panel

It opens over the lower part of the screen (55 % of the height) with a handle at the top: drag it to change the height (between 20 % and 92 %). The Back key closes it, as does **Cerrar**. The header shows the package and the session status.

If there is no live session (never launched with the inspector, ended, failed or disconnected), the panel shows only the corresponding message and: **Reconectar** (if the connection was lost but the app is still alive) and **Relanzar con inspector**, with the checkbox «desde el arranque» (from startup). While connecting it says «Conectando con el agente…» (Connecting to the agent…).

With the session recording, these tabs appear, in this order: **Traza, Red, Eventos, Pantallas, Interfaz, Filtros, Memoria, Intervenir** (Trace, Network, Events, Screens, Interface, Filters, Memory, Intervene).

### Traza (Trace)

A live list of method entries and exits, with the thread in brackets.

- **Grabar / Pausar**: turns capture on or pauses it without restarting the app.
- **Seguir** (follow): reappears when you scroll up with your finger (following stops when you scroll up) and returns to the bottom.
- Search box «Buscar clase o método (toda la sesión)» (search class or method, whole session), with «Cargar más resultados», «Continuar la búsqueda» and **Cancelar**; **Hilo** (thread) and **Pantalla** (screen) chips.
- **R8 · nombres reales / ofuscados** chip if the app has an imported mapping.
- Tapping a row opens the **Detalle** (arguments, return value, whether it threw an exception). Long-pressing it offers to **silenciar** (mute) that prefix or class (an obfuscated prefix can cover several real packages).
- From the detail, if intervention is allowed: **Parar aquí**, **Hacer que devuelva…** and **Cambiar argumento…** (they lead to Intervenir with the form pre-filled). **Capturar objetos de este método** is always there (leads to Memoria › Capturas).
- **Seguir objeto**: from a `Class@hash` it opens a view with all appearances of that object in the session.

### Red (Network)

A list of HTTP(S), WebSocket and other exchanges, with size (↑ sent, ↓ received) and number of WebSocket messages.

- Tapping a row **copies the request**; long-pressing it **opens the detail**.
- **Seguir** and **Mostrar/Ocultar tráfico cifrado (N)** (show/hide encrypted traffic).
- Notices about dropped hook events and about native network not being visible.
- Detail: **← Volver**, **Copiar**, **Copiar como cURL (bash)**, **Petición** (request) / **Respuesta** (response) tabs and, with «Permitir intervenir» on, **Modificar esta respuesta** (opens Intervenir › Red with the response pre-filled).

### Eventos (Events)

System events grouped by category with chips (**Todos** and one per category present). **Pausar/Seguir**. Tapping a row opens the «Detalle del evento». It also indicates which hooks are unavailable or disabled by option.

### Pantallas (Screens)

«Ahora» (the open screen) and an indented timeline of Activities, Fragments, dialogs and navigation destinations; with the **Ventanas** chip, windows too. Tapping a segment filters the Trace to its events. The **Ayuda** button explains «tras clic en X» (after clicking X): only View clicks count, measured; taps in Compose cannot be attributed.

### Interfaz (Interface)

- **Señalar** (point): closes the panel; you tap an element of the app and it comes back with its detail (class, id/testTag, text, description, bounds, flags, tappable ancestors, children), which stays highlighted (**Quitar resalte**). In Compose the id only appears if the app uses `testTagsAsResourceId`.
- **Instantánea** (snapshot): saves the tree and a screenshot inside the session. It can show sensitive data; it is deleted with the session.
- **Últimos toques** (latest taps): View taps recorded in the session.

### Filtros (Filters)

Trace filter editor: «Incluir (vacío = todo)» (include, empty = everything) and «Excluir» (exclude), one dotted prefix per line. **Aplicar**, **Preset app** (loads the framework exclusions) and the list «Silenciados en esta versión» (muted in this version).

### Memoria (Memory)

Requires a recent agent and a live connection; if not, it explains why. Five sub-tabs:

| Sub-tab | What it is for |
|---|---|
| **Clases** | **Instantánea** of the histogram (which classes take up memory), filter by name, «Abrir clase…» with **Instancias** and **Estáticos**, and growth comparison between two snapshots. |
| **Objetos** | Object browser (fields, pagination, **Retenido por**). Filled from Clases, Texto or Capturas. |
| **Texto** | Searches for a text in the heap (`String`, `char[]`, `byte[]`), with its retainers. |
| **Capturas** | Configured methods («Capturas configuradas: N de M»), with **Nueva**, **Editar**, **Quitar**; depth 1–8 and maximum rate 10/100/1000 per second (applies on relaunch or reconnect). |
| **Asignaciones** | **Grabar** / **Detener** / **Cancelar** with duration 5/10/30 s and sampling 1 in 16/64/256; result **Por clase** and **Por sitio**. |

A long query shows «Consultando la app…» (querying the app) with **Cancelar**.

### Intervenir (Intervene)

Requires «Permitir intervenir» (there is a switch in the tab itself; while it is off nothing is sent to the agent). **Deshacer todo** (undo all) is always at hand. Four sub-tabs:

- **Puntos**: list and **Quitar**; «Nuevo punto de parada» (new breakpoint; class/method, «una vez» (once), «solo el hilo principal» (main thread only)).
- **Reglas**: «Hacer que devuelva» / «Cambiar argumento», with value, condition and «una vez».
- **Red**: «Nueva regla de red» with the «Respuesta falsa» (fake response) editor (status, headers, body, **Formatear JSON**, **Probar patrón** against the session's URLs). HTTP/2 is modified by forcing HTTP/1.1 on new connections; NIO connections cannot be modified.
- **Registro** (log): every returned value, changed argument and served response; tapping a row leads to Red or to Traza.

**Pause notice** (above all tabs): when a thread is left stopped it shows «⏸ …» with **Continuar**, **Paso por encima** (step over), **Entrar** (step into), **Salir** (step out), **Continuar todo (N hilos)**, the frame list (tap one to see its variables), **Ver objeto** and **Cambiar** to write a new value into a local variable. It warns if the main thread is waiting on a stopped one (the app does not respond until it continues).

## 5. Relationship with the MCP and the CLI

The bubble, `inspector_*` (MCP) and `ctl` (CLI) **query the same session**: what you see in a tab is the same thing the PC tools return. Use it to look and point with your finger; use the PC to automate.

| In the bubble | From the PC |
|---|---|
| Traza, Eventos | `inspector_trace`, `inspector_events` ([Trace and state](../mcp/traza-y-estado.md)) |
| Red | `inspector_network` ([Network](../mcp/red.md)) |
| Interfaz, Pantallas | `inspector_ui_tree`, `inspector_screen` ([Screen](../mcp/pantalla.md)) |
| Memoria | `inspector_heap_find` and related ([Java heap](../mcp/heap-java.md)) |
| Intervenir | `inspector_breakpoint`, `inspector_rule`, `inspector_undo_all` ([Calling and intervening](../mcp/llamar-e-intervenir.md)) |

!!! note "Analysis outside the bubble"
    There is no Analysis tab in the bubble. "What ran when I tapped this?" and main-thread timings or jank are queried through the CLI/MCP (`taps`, `tap`, `profile`, `jank`).

## Related

- [Install the app](../instalar-app.md)
- [Getting started with the MCP](../mcp/primeros-pasos.md)
- [MCP reference](../mcp/index.md) · [CLI reference](../cli/index.md)
- [Recipes](../recetas/index.md)
