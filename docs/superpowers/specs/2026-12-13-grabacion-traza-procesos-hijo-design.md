# Diseño: grabación de traza/cripto de procesos hijo en App Inspector

Fecha: 2026-12-13
Estado: aprobado (2026-12-13). Alcance confirmado: procesos aislados fuera; arranque en frío del hijo empieza por post-conexión y se amplía a plumbing del `cfg` solo si la prueba con FYLMOTV muestra pérdida de cripto temprana.

## Intención y por qué

Muchas apps Android (reproductores, agregadores, clientes de streaming) corren su motor de red/contenido en un **proceso hijo** aparte (`paquete:sufijo`, p. ej. `com.fylmotv2:catalog`). Ahí vive lo que interesa reversar: la firma de peticiones, la cripto, los endpoints. Hoy el Inspector solo graba el proceso principal, así que ese motor es **invisible**: el agente puede llegar al hijo, pero nadie escucha.

El caso que lo motivó es FYLMOTV (`com.fylmotv2`): su motor está en `catalog-runtime.jar`, cargado en el proceso `:catalog`, con un endpoint cifrado `GET /api/?q=<AES-OpenSSL(json)>`. Para sacar la passphrase y los hosts hace falta ver la **traza/cripto** de ese hijo, no solo su red.

Objetivo: que cada proceso hijo inyectado por `procs=` tenga su **sesión propia** con traza, eventos, red y capturas/cripto, grabada y observable desde el MCP.

## Estado actual (main)

- `procs=` (Task 2b, ya en el daemon de main) inyecta el agente **con traza** en el hijo y abre su socket `@inspector.<pid-hijo>`.
- Pero la app **no se conecta a ese socket**: `SessionController` solo conecta el pid principal (`pids[pkg]`). El hijo queda inyectado y mudo → cero sesión (por eso `inspector_sessions` sale vacío tras lanzar con `--procs`).
- La capa de app **rechaza** el token `procs=` que viene del MCP: `QueryProtocol.parse` (`app/.../query/QueryProtocol.kt:915-926`) no lo contempla, así que `inspector_launch {procs}` por MCP da "pedido no válido". Solo `ctl.ps1` (directo al daemon) lo pasa hoy.
- El canal agente↔app es un socket **multiplexado** (`AgentClient.kt:29`, `WireDecoder`): traza, red, capturas/cripto, eventos — todo por el mismo socket. El agente del hijo es **idéntico** al del principal.
- `SessionRecorder.record` (`SessionRecorder.kt:55`) ya persiste **todo el stream** en SQLite, asociado a un pid. No distingue "red" de "traza": graba lo que llega.
- La rama `fix/auto-hijos-merge` (sin fusionar, 521 commits atrás) añadió `pollChildren()` (commit `9d8fbd1f`) que conecta cada hijo y lo graba — pero **solo red**, por dos decisiones suyas: inyectaba con `children=1` (sin cfg de traza) y conectaba con `onControl={}` (sin armar ganchos/capturas). El andamiaje de grabación por-pid ya es correcto; lo "solo red" es accidental, no de fondo.

## Goals

- Cada hijo de `procs=` → su sesión propia en SQLite con el stream completo (traza, eventos, red, capturas/cripto), etiquetada por `processName`/pid.
- `preset:crypto` y las `captures` del `launch` se arman **también** en cada hijo.
- Observable desde el MCP: `inspector_sessions` lista las sesiones hijas; `inspector_trace`/`inspector_network`/`inspector_capture` pueden seleccionar la del hijo (por su `session` id o pid/processName).
- Cablear `procs` en la capa de app (QueryProtocol → QueryServer → QueryHandlers → SessionController → daemon) para que `inspector_launch {procs}` funcione por el MCP (la capa Node ya está cableada).

## Non-goals

- **Interacción en vivo** con el hijo (`inspector_call`, `capture add` al vuelo, `state watch` sobre el hijo). Esas siguen solo en el principal. El hijo es "grabado y consultable", no interactivo. (Es el Enfoque B, descartado.)
- Fusionar o rebasar la rama `fix/auto-hijos-merge` (inviable por divergencia).
- El flag `children` de la rama (booleano, todos los subprocesos). Usamos `procs=` (lista explícita), que ya está en main y da control fino.
- **Procesos aislados** (`android:process` con `isolatedProcess="true"`, p. ej. algunos sandboxes de ExoPlayer/WebView): corren con otro uid y el chequeo estricto de peer (`AgentClient.peerMatches`, `AgentClient.kt:51`) los rechazaría. Fuera de esta iteración. El caso motivador (`com.fylmotv2:catalog`) comparte el uid de la app (confirmado: pid 16829, uid `u0_a535`), así que no aplica. Soportar aislados exigiría relajar el chequeo de peer de forma segura — otra iteración.
- **Arranque en frío del hijo.** Los ganchos del hijo se arman tras conectar su socket (post-conexión), no desde su `Application.onCreate`. Se pierde la cripto/traza que ocurra entre el spawn del hijo y la conexión del poller. Aceptable para el objetivo (la passphrase de FYLMOTV se dispara al navegar/dar Play, no en el arranque del `:catalog`). Plumbing el `cfg` hasta la inyección del hijo sería otra iteración.

## Anti-goals

- Romper la grabación del proceso principal.
- Tocar o arrastrar los cambios sin commitear de otra sesión en el working tree.
- Más de un build de Gradle a la vez.

## Constraints

- Merge/rebase/cherry-pick de la rama es inviable: los ~19 archivos que toca fueron reescritos en main desde diciembre. Es **port/diseño manual** sobre main, usando la rama como referencia.
- Working tree de `main` sucio: cambios míos (cableado `procs` en Node + docs/receta) y de **otra sesión** (`agent/src/*`, `query/*.kt`, `hmacreconstruct.js`). La implementación va en un **git worktree aparte** desde el HEAD de main; mis cambios se preservan en una rama propia antes.
- Build del APK **coordinado** con la otra sesión: `inspector_permission enable` depende de sus cambios sin commitear; compilar desde un commit limpio lo rompería.
- Device Redmi (985cd717) **compartido**: tomar `~/.claude/redmi-985cd717.lock` antes de probar.
- Tope `kLaunchMaxHooks` por proceso (no global) en el agente: armar cripto en N hijos debería escalar, pero hay que verificarlo.

## Approaches considerados

- **A — Hijo grabado, no interactivo (ELEGIDO).** Cada hijo de `procs=` obtiene su sesión con el stream completo (traza/eventos/red/cripto) grabada y consultable desde el MCP. Reutiliza el poller de la rama + `SessionRecorder`, conectando el canal **completo** y armando los ganchos (incl. `preset:crypto`). Lo vivo/interactivo queda solo en el principal. Trabajo medio. Cumple el objetivo (ver la cripto del `:catalog`) sin el refactor profundo de `_live`.
- **B — Hijo de primera clase (interactivo en vivo).** Re-cuñar `_live`/`rpcs`/`capAdders` de "por paquete" a "por (paquete,pid)" para que el hijo acepte `inspector_call`, capturas al vuelo y `state` en vivo. Refactor profundo y arriesgado de `SessionController`. Descartado: no hace falta para reversar el motor del hijo.
- **C — Variante mínima de A.** Solo que el `preset:crypto`/capturas del launch alcancen a los hijos, sin generalizar toda la traza. Descartado: deja la feature a medias y A no cuesta mucho más.

## El cómo (decidido)

1. **Extraer el armado de una conexión.** La lógica de `SessionController.run()` (`SessionController.kt:196-524`) que arma UNA conexión —mandar `filters`+`start`, montar ganchos de pantalla/captura/estado vía `onControl` sobre `AgentCaps`, llamar `recorder.record(pkg, version, pid, messages, onControl, names){onState}`— se extrae a una función parametrizada por `(pid, link, processName?)`. El principal la usa con su pid; cada hijo con el suyo.
2. **Portar `pollChildren` con ganchos completos.** Del commit `9d8fbd1f`: un poller que lee `childrenOf(pkg)` (pid, processName; el comando daemon `agents <pkg>` ya devuelve `pid:pkg:sufijo`, `InspectorDaemon.kt:665`) y por cada pid nuevo hace `connectApp(pkg, childPid)` + la función extraída del paso 1 (NO el `onControl={}` de la rama), incluyendo el `preset:crypto`/`captures` del launch. Estado local pid→Job; **no toca `_live` ni los mapas por-pkg**.
   - **Ciclo de vida (invariante):** el poller y los Jobs por-pid del hijo se atan al `gen` de la sesión principal. Arrancan cuando el principal queda vivo y se **cancelan** cuando el principal se relanza (nuevo `gen`), se detiene (`stop`), se desconecta (DISCONNECTED) o en `shutdown`. Nunca debe quedar un Job de hijo grabando sobre el store del pkg después de que su sesión principal murió (evita grabaciones zombi y fugas de sockets/Jobs).
3. **Inyección con traza.** El hijo se inyecta con `procs=` (ya en main, con cfg de traza). No usar `children=1`.
4. **Cablear `procs` en la capa de app.** Añadir `procs: List<String>` a `QueryRequest.Launch` (`QueryProtocol.kt:14`) y aceptar el token `procs=a,b` en `parse` (`:915-926`, contarlo en la validación de tokens que exige `rest.size == tls + mains + memcaps + late`); propagarlo en `QueryServer.kt:105`, `QueryHandlers.launch` y `SessionController.daemonLaunch` (`:265`). **Hueco detectado en el check:** el lambda `daemonLaunch` en `InspectorService.kt:86` hoy NO pasa `procs` a `daemon.launch`, y el tipo funcional `daemonLaunch` de `SessionController` (`:65`, 9 params) no tiene slot para `procs`; ambos deben ganarlo. `DaemonClient.launchLine` ya emite `procs=`.
5. **MCP Node.** El parámetro `procs` ya está cableado (`ops.js`, `tools.js`, `webserver.js`). Verificar que `inspector_sessions` devuelve las sesiones hijas (con `processName`/pid) y que `inspector_trace`/`network`/`capture` aceptan seleccionar una por su `session` id. Si falta, exponerlo.
6. **Sesiones hijas solo-store**, etiquetadas con `processName`. **Sin migración de esquema SQLite** (`SessionStore.processNames`/`SessionInfo.processName` NO existen en main y crear una columna obligaría a subir la versión del store y arriesgar `SessionStoreTooNewException` en stores viejos): el `processName` se mantiene en **memoria** (mapa pid→processName en `SessionController`/servicio), como hacía la rama, y se pierde si el Inspector reinicia (aceptable — las sesiones siguen en el store, identificables por su `session` id y su `pid`). `_live`/`rpcs` siguen apuntando al principal.
   - **Selección desde el MCP (confirmado):** `--session <id>` ya existe en el protocolo y en el Node (`ops.js:163-186`), así que `inspector_trace`/`network`/`capture` pueden apuntar a la sesión del hijo por su id numérico sin cambios de fondo. `--session live` resuelve al principal (`QueryHandlers.kt:186` vía `_live`), que es lo deseado. Queda al builder verificar que `inspector_sessions` liste las sesiones hijas con su pid/processName para que el usuario sepa qué id pedir.

## Qué queda al builder

- Firma exacta de la función extraída en el paso 1 y cómo reconciliarla con el cierre de sesión/limpieza del principal.
- Verificar cómo el MCP selecciona la sesión del hijo: ¿`inspector_sessions` ya trae `processName`? ¿`inspector_trace`/`network`/`capture` aceptan `session=<id-hijo>`? Exponer lo que falte (y documentarlo).
- Tests: adaptar `SessionControllerTest`/`NetMergeTest` para un hijo que grabe **traza** (no solo red); un test de que el token `procs=` se parsea en `QueryProtocol`.
- Verificar el tope `kLaunchMaxHooks` con N hijos armando cripto.
- Reconciliar `procs` vs `children` en el MCP: si solo exponemos `procs`, confirmar que no queda referencia al flag `children`.
- Rehacer la doc/receta (`website/mcp/primeros-pasos.*`, `recetas/traza-proceso-hijo.*`): ahora la promesa "una sesión por proceso con traza/cripto" es cierta; ajustar el texto.
- Estrategia de worktree y commits: preservar mis cambios de `procs`+docs en una rama propia antes de abrir el worktree; decidir si el cableado Node de `procs` se conserva tal cual (sí: es la vía del MCP).

## Plan de ejecución (resumen, va al plan detallado)

1. Commitear mis cambios (`procs` Node + docs) a una rama propia.
2. `git worktree` nuevo desde `main`.
3. Implementar pasos 1-6 del "cómo" en el worktree.
4. Tests Node + Kotlin en el worktree.
5. Coordinar con la otra sesión para el build del APK (un solo build).
6. Probar en el Redmi tomando el lock, con FYLMOTV (`com.fylmotv2:catalog`).
