# Grabación de traza/cripto de procesos hijo — Plan de implementación

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Que cada proceso hijo inyectado por `procs=` tenga su propia sesión con traza/eventos/red/cripto grabada y consultable desde el MCP, sin tocar la interactividad en vivo del principal.

**Architecture:** En `main`, `procs=` ya inyecta el agente (con traza) en el hijo y abre su `@inspector.<pid>`, pero nadie lo escucha. Añadimos (1) el cableado de `procs` por la capa de app hasta el daemon, y (2) un poller por-pid que conecta cada hijo y lo graba con el MISMO armado de ganchos (captura/preset/cripto) que el principal, mediante una función de armado extraída de `SessionController.run()`. Las sesiones hijas son solo-store (no tocan `_live`/`rpcs`).

**Tech Stack:** Kotlin (app + daemon), Node (CLI/MCP), kotlinx.coroutines, JUnit (Kotlin) y `node --test`.

**Spec:** `docs/superpowers/specs/2026-12-13-grabacion-traza-procesos-hijo-design.md`

## Global Constraints

- Identidad git del repo: `lordmacu` (`user.name=lordmacu`, `user.email=10134930+lordmacu@users.noreply.github.com`). Sin pie de coautoría salvo el que indique el system-reminder del momento.
- Un solo build de Gradle a la vez, detrás del lock `mkdir` compartido; **el build del APK va al final, coordinado con la otra sesión** (de la que depende `inspector_permission enable`).
- El trabajo va en un **git worktree nuevo desde `main`**: no tocar el working tree principal (tiene cambios sin commitear míos y de otra sesión).
- Procesos aislados (otro uid) **fuera de alcance**. Arranque en frío del hijo: **post-conexión** (no plumbing el `cfg` al hijo todavía).
- Exponer en el MCP solo `procs` (lista explícita), **no** el flag `children` de la rama.
- Nombre de proceso hijo = completo (`paquete`, `paquete:sufijo` o `paquete.algo`); lo valida `PackageGuard.isValidProcessName` / `ProcPlan`.
- `processName` del hijo **en memoria** (sin migración del esquema SQLite).

## Review Focus

- **Hijo que nunca spawnea** (la app no arranca ese proceso): el poller no debe fallar ni dejar la sesión del principal en error → test en Task 4 (poller con `childrenOf` vacío indefinido no afecta al principal).
- **Hijo que muere y revive con otro pid**: el poller debe cerrar la sesión del pid viejo y abrir una nueva, sin duplicar ni filtrar Jobs → test en Task 4.
- **Relanzar/stop del principal con hijos vivos**: cancelar el poller y todas las sesiones hijas (no dejar grabaciones zombi sobre el store del pkg) → test en Task 4.
- **`procs=` con nombre inválido** (otra app, sufijo mal formado): la capa de app lo rechaza con error claro, no lo pasa al daemon → test en Task 1.
- **Hijo aislado (otro uid)**: `connectApp` lanza `IOException`/`PeerMismatch`; el poller lo traga y sigue (no rompe el principal; queda fuera de alcance, pero no debe tumbar nada) → test en Task 4.

---

### Task 1: Cablear `procs` por la capa de app

**Files:**
- Modify: `app/src/main/java/com/lordmacu/inspector/query/QueryProtocol.kt` (`QueryRequest.Launch` data class :14; `parse` del comando `launch` :915-926)
- Modify: `app/src/main/java/com/lordmacu/inspector/query/QueryServer.kt:105`
- Modify: `app/src/main/java/com/lordmacu/inspector/query/QueryHandlers.kt` (`launch(...)`)
- Modify: `app/src/main/java/com/lordmacu/inspector/service/SessionController.kt:65` (tipo funcional `daemonLaunch`) y la cadena `launch`/`start`/`run` que lo invoca (:265 aprox.)
- Modify: `app/src/main/java/com/lordmacu/inspector/service/InspectorService.kt:86` (lambda `daemonLaunch`)
- Test: `app/src/test/java/com/lordmacu/inspector/query/QueryProtocolTest.kt`

**Interfaces:**
- Consumes: `DaemonClient.launchLine(... procs: List<String> ...)` (ya emite `procs=a,b`).
- Produces:
  - `QueryRequest.Launch(..., val procs: List<String> = emptyList())`.
  - `daemonLaunch` pasa de 9 a 10 parámetros: `(String, Boolean, List<String>, Int, String?, Boolean, Boolean, String, Boolean, List<String>) -> Result<Int>` (el nuevo `List<String>` = procs, al final).
  - `SessionController.launch(pkg, traceFromStart, traceMain, nativeTls, procs: List<String> = emptyList())`.

- [ ] **Step 1: Escribir el test que falla** en `QueryProtocolTest.kt`:

```kotlin
@Test fun `launch acepta procs y lista procesos hijo`() {
    val r = QueryProtocol.parse("launch com.x.app 1 procs=com.x.app:catalog,com.x.app:player") as QueryRequest.Launch
    assertEquals(listOf("com.x.app:catalog", "com.x.app:player"), r.procs)
}
@Test fun `launch sin procs deja la lista vacia`() {
    assertEquals(emptyList<String>(), (QueryProtocol.parse("launch com.x.app 1") as QueryRequest.Launch).procs)
}
@Test fun `launch con procs y late a la vez`() {
    val r = QueryProtocol.parse("launch com.x.app 1 procs=com.x.app:catalog late=1") as QueryRequest.Launch
    assertEquals(listOf("com.x.app:catalog"), r.procs); assertTrue(r.late)
}
```

- [ ] **Step 2: Correr el test y ver que falla** — `./gradlew :app:testDebugUnitTest --tests "*QueryProtocolTest*"` → FALLA (procs no existe).

- [ ] **Step 3: Implementar.** Añadir `procs` a `QueryRequest.Launch`. En `parse` del `launch` (:915-926): reconocer el token `procs=<csv>` (separar por coma, descartar vacíos), y **contarlo en la validación de tokens** (`rest.size == tls + mains.size + memcaps.size + late + (procs?1:0)`), igual que los demás opcionales. Propagar `procs` por `QueryServer.kt:105` → `QueryHandlers.launch` → `SessionController.launch/start/run` → el funcional `daemonLaunch`. En `InspectorService.kt:86` añadir el parámetro y pasarlo: `daemon.launch(..., procs = procs)`. Validar nombres con `PackageGuard.isValidProcessName` (si alguno es inválido, `QueryRequest.Invalid`), coherente con `ProcPlan`.

- [ ] **Step 4: Correr los tests y ver que pasan.**

- [ ] **Step 5: Commit** — `feat(procs): acepta procs= en la capa de app y lo propaga al daemon`.

---

### Task 2: Extraer el armado de ganchos de una conexión

**Files:**
- Modify: `app/src/main/java/com/lordmacu/inspector/service/SessionController.kt` (extraer de `run()` :196-289 el armado de ganchos de captura/preset/nativeHook y el `onControl` que graba sus resultados)
- Test: `app/src/test/java/com/lordmacu/inspector/service/SessionControllerTest.kt`

**Interfaces:**
- Produces: una función privada
  `suspend fun armConnection(pkg: String, pid: Int, version: String, link: AgentLink, filters: FilterSet, names: NameResolver, live: Boolean): (AgentMessage) -> Unit`
  que: manda por el `link` los `HOOKS_ADD` de `captureConfigs(pkg)`/`nativeHookConfigs(pkg)`/`bpConfigs(pkg)` (el armado de cripto/captura que hoy está inline), y devuelve el `onControl` que procesa `HOOKS_RESULT`/`Hello`/`AgentCaps` para la grabación.
  - Con `live=true` (principal): además registra los adders por-pkg (`capAdders[pkg]`, `stateAdders[pkg]`, `rpcs[pkg]`) y actualiza `_live` — comportamiento ACTUAL, sin cambios observables.
  - Con `live=false` (hijo): NO toca `_live` ni los mapas por-pkg; solo arma ganchos y graba.
- Consumes: nada nuevo.

- [ ] **Step 1: Test de regresión del principal** en `SessionControllerTest.kt`: un test existente (o nuevo) que lance el principal con un `captureConfig`/preset y verifique que el agente recibe el `HOOKS_ADD` correspondiente y que `_live[pkg]` refleja `memCaps`/estado como hoy. (Si ya existe un test equivalente, reutilizarlo como red de seguridad.)

```kotlin
@Test fun `el principal arma sus ganchos de captura como antes`() {
    // arranca una sesión con un captureConfig; el fake AgentLink registra los HOOKS_ADD recibidos
    // assert: el link recibió el HOOKS_ADD del captureConfig; _live[pkg].memCaps > 0
}
```

- [ ] **Step 2: Correr y ver verde** (es regresión: debe pasar con el código actual antes de refactorizar).

- [ ] **Step 3: Refactor.** Extraer el bloque de armado inline de `run()` a `armConnection(...)` con la firma de Interfaces. `run()` llama `armConnection(pkg, pid, version, link, filters, names, live=true)` y usa el `onControl` devuelto en su `recorder.record(...)`. **Sin cambios de comportamiento para el principal.** Mantener el registro de adders por-pkg bajo `if (live)`.

- [ ] **Step 4: Correr el test de regresión y ver que sigue verde.**

- [ ] **Step 5: Commit** — `refactor(session): extrae armConnection de run() (sin cambio de comportamiento)`.

---

### Task 3: Inyectar `childrenOf` y portar el poller (armado completo)

**Files:**
- Modify: `app/src/main/java/com/lordmacu/inspector/service/SessionController.kt` (añadir `childrenOf` al constructor; portar `pollChildren` del commit `9d8fbd1f` pero usando `armConnection(..., live=false)`; disparar el poller cuando `procs` no esté vacío; cancelarlo en `finally`)
- Modify: `app/src/main/java/com/lordmacu/inspector/service/InspectorService.kt` (cablear `childrenOf` desde el comando daemon `agents <pkg>`, que devuelve `pid:pkg:sufijo`; ver commit `9d8fbd1f` de InspectorService como referencia)
- Modify: `app/src/main/java/com/lordmacu/inspector/service/SessionRecorder.kt` (añadir `processName: String = pkg` a `record(...)`, guardado en memoria; ver el diff de `9d8fbd1f`)
- Test: `app/src/test/java/com/lordmacu/inspector/service/SessionControllerTest.kt`

**Interfaces:**
- Consumes: `armConnection(..., live=false)` (Task 2); `QueryRequest.Launch.procs` (Task 1).
- Produces:
  - Constructor gana `childrenOf: (String) -> List<Pair<Int,String>> = { emptyList() }`.
  - `SessionRecorder.record(..., processName: String = pkg, ...)` (en memoria; sin columna SQLite).
  - `pollChildren(pkg, version, mainPid, filters, names)` que por cada pid hijo nuevo: `connectApp(pkg, cpid)`, `armConnection(pkg, cpid, version, link, filters, names, live=false)`, `recorder.record(pkg, version, cpid, link.messages(), onControl, names, processName=proc){}`. Estado local pid→Job; cancelado con el poller.

- [ ] **Step 1: Tests que fallan** en `SessionControllerTest.kt` (fakes: `childrenOf` devuelve una lista controlable; `connectApp` da un `AgentLink` fake por pid que registra los comandos recibidos):

```kotlin
@Test fun `el hijo graba traza y capturas, no solo red`() {
    // childrenOf -> [(1002,"com.x.app:catalog")]; launch con procs
    // assert: el link del pid 1002 recibió filters+start Y el HOOKS_ADD del captureConfig (cripto); el store abrió una sesión con pid=1002 y processName="com.x.app:catalog"
}
@Test fun `hijo que cambia de pid cierra la sesion vieja y abre otra`() { /* childrenOf pasa de 1002 a 1003 */ }
@Test fun `relanzar el principal cancela el poller y las sesiones hijas`() { /* segundo launch: no quedan Jobs hijos del gen viejo */ }
@Test fun `childrenOf vacio no afecta al principal`() { /* el principal graba normal; sin sesiones hijas */ }
@Test fun `hijo que rechaza la conexion (uid distinto) no tumba al principal`() { /* connectApp lanza IOException para el cpid; el principal sigue grabando */ }
```

- [ ] **Step 2: Correr y ver que fallan.**

- [ ] **Step 3: Implementar.** Portar `pollChildren` del commit `9d8fbd1f` (misma estructura: `coroutineScope`, `open: HashMap<Int,Job>`, filtra `mainPid`, cierra pids que ya no están, abre los nuevos, `delay(childPollMs)`), con DOS cambios respecto a la rama: (a) usar `armConnection(..., live=false)` y su `onControl` en vez de `onControl={}` + solo filters/start, para que el hijo capture cripto; (b) disparar el poller cuando `procs.isNotEmpty()` (no por el flag `children`). Cancelar `childPoller` en el `finally` de `run()` (igual que la rama). `processName` en memoria en `SessionRecorder`.

- [ ] **Step 4: Correr los tests y ver verde.**

- [ ] **Step 5: Commit** — `feat(procs): graba traza/cripto de cada proceso hijo como sesión propia`.

---

### Task 4: Exponer las sesiones hijas en el MCP

**Files:**
- Modify (si hace falta): `tools/inspector-cli/lib/ops.js` / `lib/tools.js` (que `inspector_sessions` devuelva `processName`/`pid` de cada sesión; `--session <id>` ya existe)
- Test: `tools/inspector-cli/test/mcp.test.js`

**Interfaces:**
- Consumes: el store ya guarda la sesión del hijo con su `pid` y `processName` (Task 3).
- Produces: `inspector_sessions` lista cada sesión con `{id, pid, processName}`; `inspector_trace`/`network`/`capture` aceptan `session=<id-hijo>` (ya soportado, `ops.js:163-186`).

- [ ] **Step 1: Test que falla** en `mcp.test.js`: `inspector_sessions` sobre un pkg con una sesión hija (mock del servidor) devuelve la entrada con `processName` y `pid` del hijo.

- [ ] **Step 2: Correr y ver que falla.**

- [ ] **Step 3: Implementar** el mínimo para que `inspector_sessions` exponga `processName`/`pid` (si el servidor ya los manda, solo mapearlos en el Node). Verificar que `inspector_trace {session:<id-hijo>}` arma la línea correcta.

- [ ] **Step 4: Correr `npm test` y ver verde.**

- [ ] **Step 5: Commit** — `feat(mcp): inspector_sessions expone processName/pid de las sesiones hijas`.

---

### Task 5: Reconciliar docs/receta con la realidad

**Files:**
- Modify: `website/mcp/primeros-pasos.md` + `.en.md` (la nota de `procs`: ahora SÍ graba traza/cripto del hijo)
- Modify: `website/recetas/traza-proceso-hijo.md` + `.en.md` (la promesa "una sesión por proceso con traza/cripto" ya es cierta; ajustar "Errores típicos" y "Qué aprendimos")
- Test: `tools/inspector-cli/test/recetas.test.js` + `docs-coverage.test.js`

- [ ] **Step 1:** Ajustar el texto para que describa el comportamiento real (traza/cripto del hijo observable por `inspector_sessions`+`session=<id>`), manteniendo los límites (no interactivo en vivo; aislados y arranque en frío fuera).
- [ ] **Step 2:** `node --test test/recetas.test.js test/docs-coverage.test.js` → verde (secciones, paridad ES/EN, ejemplos por parámetro).
- [ ] **Step 3: Commit** — `docs(procs): la traza/cripto del hijo ya es real; ajusta nota y receta`.

---

### Task 6: Build y validación en el Redmi (coordinada, sin test automático)

> No es una tarea TDD: es validación manual al final, tras aprobar las tareas 1-5.

- [ ] **Step 1:** Coordinar con la otra sesión (dueña de los cambios de `query/*` sin commitear de los que depende `inspector_permission enable`) para que committee lo suyo, de modo que el APK se compile desde un estado que no rompa `enable`.
- [ ] **Step 2:** Un solo build detrás del lock `mkdir`: `./gradlew :app:assembleDebug`.
- [ ] **Step 3:** Desplegar respetando el módulo Magisk (firma = `cert.sha256`): `adb install -r` + `tools/start-daemon.ps1 -Force` (service.sh recopia y verifica el APK). Tomar el lock `~/.claude/redmi-985cd717.lock` antes de tocar el device.
- [ ] **Step 4:** Probar con FYLMOTV: `inspector_launch {pkg:"com.fylmotv2", trace:true, procs:"com.fylmotv2:catalog", preset:"crypto", wait:true, waitSeconds:60}`; navegar/dar Play; `inspector_sessions` → hay una sesión con `processName="com.fylmotv2:catalog"`; `inspector_trace {session:<id-hijo>}` y `inspector_capture` muestran traza/cripto del `:catalog`.
- [ ] **Step 5:** Si falta cripto del arranque del `:catalog` (la passphrase se deriva antes de conectar), escalar al plumbing del `cfg` hasta la inyección del hijo (nueva iteración; ver non-goal del spec).

---

## Notas de ejecución (preparación antes de la Task 1)

- Preservar mis cambios sin commitear (cableado `procs` en `tools/inspector-cli/lib/{ops,tools,webserver}.js`, `test/cli.test.js`, `website/mcp/primeros-pasos.*`, `website/recetas/*`) en una rama propia `feat/procs-mcp` (git add SOLO esos archivos por nombre; los cambios ajenos quedan intactos en el working tree principal).
- Crear el worktree con la skill `superpowers:using-git-worktrees` desde `main`. El cableado Node de `procs` (ya hecho) se lleva al worktree (cherry-pick de `feat/procs-mcp` o rehacerlo); es la vía del MCP y se conserva.
