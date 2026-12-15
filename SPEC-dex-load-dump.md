# Spec: volcar a disco el dex in-memory en `dex.load`

**Repo:** `C:\dev\app-inspector` (agente JVMTI en C++ bajo `agent/`, CLI MCP en Node bajo `tools/inspector-cli/`).
**Identidad git (CLAUDE.md del repo):** commits como **lordmacu** (`user.name=lordmacu`, `user.email=10134930+lordmacu@users.noreply.github.com`). **NO** agregar `Co-Authored-By: Claude` ni ningún pie de coautoría. Verificar la identidad del repo antes de commitear.

---

## 1. Problema

El agente ya detecta cuándo una app carga un dex en memoria vía `InMemoryDexClassLoader`, pero el evento **solo reporta el TAMAÑO del dex, no sus bytes**. Resultado: no podemos recuperar clases que se **generan/descifran en runtime** y que **nunca están en el APK** (ni en splits).

Caso real que motiva esto (`com.imdb.mobile`, AWS WAF Mobile SDK): la clase worker
`com.amazonaws.waf.mobilesdk.a.toStringG14333`, con el método
`SDKError(Ljava/io/OutputStream;ILcom/amazonaws/waf/mobilesdk/e/findFromException;)V`,
produce el blob `solution_data` (base64 de 1024 bytes) del POST a `/mp_verify`. Esa clase:
- NO está en `base.apk` (ni hay splits: `pm path` da solo `base.apk`).
- NO aparece en el escaneo de memoria (`inspector_dex_dump` solo encuentra un dex ajeno de JUCE).
- SÍ existe en runtime (se le pueden listar métodos y poner breakpoints).

Conclusión: su dex se carga vía `InMemoryDexClassLoader` desde un `ByteBuffer` y el buffer se libera/GC tras definir las clases, así que para recuperarlo hay que **capturar los bytes en el instante de la carga**.

## Estado: IMPLEMENTADO (enfoque "retención en memoria", reusa `inspector_dex_dump`)

Decidido con el usuario: en vez de escribir el dex a un archivo del device + nueva entrega (sección 4.2 literal),
el hook **retiene una copia persistente** de los bytes y `inspector_dex_dump` la rescata como ya hace hoy. Motivo:
el escáner de `inspector_dex_dump` halla un dex **en cualquier offset** de una región anónima legible (busca el magic
byte a byte, valida cabecera + adler32: `agent/src/dexdump.cpp`). El dex in-memory se pierde hoy sólo porque el
`ByteBuffer` se libera/GC antes de escanear; si el agente conserva una copia, el escáner la encuentra. Cero plumbing
nuevo en daemon/CLI.

Cambios hechos:
- `agent/src/nativemem.{h,cpp}`: `isDexMagic()` (valida magic dex/cdex) y `retainDex()` (copia a `mmap` anónimo
  persistente, acotado a 32 dex / 256 MiB, libera el más viejo; `#ifdef INSPECTOR_TESTING` expone contadores).
- `agent/src/hooks.cpp` `writeBufferBytes`: por cada `ByteBuffer` del `dex.load`, lee los bytes reales (directo vía
  `GetDirectBufferAddress`+`position`; heap vía `hb`/`offset`) y llama `retainDex`. Sigue emitiendo el tamaño (no rompe
  el e2e existente, cuyo caso de 8 bytes no es dex → no se retiene).
- `agent/test/nativemem_test.cpp`: cubre `isDexMagic` + `retainDex` (retiene sólo dex, acota por cantidad, libera).

Verificado: unit `nativemem` (host g++), `hooks.cpp`/`nativemem.cpp` syntax-only con NDK aarch64, CLI `npm test` (950).
**Falta** (verificación en device): rescatar un dex real — `DexMemScenario` (fixture, buffer directo `payload.dex`) y
el criterio de aceptación de §6/§7 (IMDb WAF → `toStringG14333`). Secciones 4-5 abajo = diseño original (device-file),
ya NO vigente; se conservan como referencia.

## 2. Objetivo

Que el agente, al interceptar la carga de un dex in-memory, **vuelque los bytes reales del dex a un archivo en el dispositivo** y exponga la(s) ruta(s) para poder `adb pull` + abrir en jadx. Criterio de éxito concreto: recuperar un `.dex` que contenga `toStringG14333` durante un solve del WAF de IMDb.

## 3. Estado actual del código (ya investigado — usar como punto de partida)

- **Hook ya existente** en `agent/src/eventhooks.inc`:
  - Línea ~113: `{BDCL, "<init>", "([Ljava/nio/ByteBuffer;" STR "Ljava/lang/ClassLoader;)V", "dex", "dex.load", {BUFFER_BYTES(0)}, {}}`
  - Líneas ~110-111: las otras dos sobrecargas de `BaseDexClassLoader.<init>` (rutas de archivo) etiquetadas `dex.load` con `{ARG(0)}`.
  - `BDCL` = `BaseDexClassLoader` (las subclases DexClassLoader/PathClassLoader/InMemoryDexClassLoader terminan en uno de estos ctors).
- **`BUFFER_BYTES` solo emite el tamaño**: `agent/src/hooks.cpp` función `writeBufferBytes()` (~línea 819) recorre el `ByteBuffer`/`ByteBuffer[]`, suma `limit - position` y hace `w.valueLong(total)`. NO lee los bytes.
  - Confirmado por el e2e `tools/e2e-events.ps1` (~línea 123): aserta `...dex.load ... obj=\w+ 8$` = reporta tamaño 8.
  - Definición del step: `agent/src/hooktable.h:67` y `:117` (`BUFFER_BYTES(i)`).
- **Infra de volcado de dex a disco ya existe**: `agent/src/dexdump.cpp` / `agent/src/dexscan.cpp` (`DEX_SCAN`, `dexScanInto`) y el comando MCP `inspector_dex_dump` (en `tools/inspector-cli/`) ya baja dex de memoria a archivos `dex-<addr>.dex` en el PC y devuelve `files[].path`. **Reusar esa ruta de escritura/entrega**, no inventar otra.
- **Guard que bloquea hookear constructores desde la API de usuario**: `agent/src/hookspec.cpp:72` → `if (m == "<init>" || m == "<clinit>") return true;` (esto hace que `inspector_capture`/`inspector_breakpoint` de usuario **rechacen** `<init>`). Ver punto 5.

## 4. Cambio pedido (mínimo y acotado)

En el hook `dex.load` de `InMemoryDexClassLoader([Ljava/nio/ByteBuffer;…)`:

1. **Leer los bytes reales de cada `ByteBuffer`** del arreglo (hoy solo se cuenta `limit-position`):
   - **Buffer directo:** `jni->GetDirectBufferAddress(bb)` + `jni->GetDirectBufferCapacity(bb)` (o `limit-position`) → copiar esa región nativa.
   - **Buffer de heap (fallback):** campo `hb` (byte[]) + `offset`/`position`/`limit` → `GetByteArrayRegion` sobre el slice `[position, limit)`.
   - Hacerlo **síncrono dentro del hook (onEntry)**: el buffer puede liberarse/GC apenas retorna `<init>`, por eso NO sirve emitir solo la dirección y leer después con `native_read`.
2. **Escribir cada dex a disco del dispositivo** (p. ej. `dex-load-<addr>.dex`), en el mismo directorio/mecanismo que ya usa `inspector_dex_dump`, y **exponer la(s) ruta(s)** para que el CLI las entregue (que aparezcan en la respuesta MCP, ya sea reusando la salida de `inspector_dex_dump` o un campo nuevo en el evento `dex.load`).
3. Mantener el tamaño en el evento (no romper el e2e existente); agregar el/los path(s).

Validar la cabecera dex (magic `dex\n035..041` o `cdex`) antes de escribir, para no volcar basura si un `ByteBuffer` del arreglo no es un dex.

## 5. Opcional (solo si se quiere además habilitar hooks de usuario en constructores)

Relajar `agent/src/hookspec.cpp:72` para permitir que `inspector_capture`/`inspector_breakpoint` acepten `<init>`. **No es suficiente por sí solo** para este caso (los bytes de un buffer directo no son campos legibles por la copia de args), así que el fix real es el punto 4. Tocar esto solo si se decide exponer hooking de constructores en general (cuidar que instrumentar `<init>` antes de `super()` no rompa; JVMTI SetBreakpoint en ctor es legal, la instrumentación de entrada hay que probarla).

## 6. Tests y criterio de aceptación

- **Unit:** ajustar `agent/test/hooktable_test.cpp` (y los que cubran `BUFFER_BYTES`/`dex.load`) para el nuevo comportamiento. Añadir caso: dado un `ByteBuffer` directo y uno de heap, se obtienen los bytes correctos.
- **E2E:** actualizar `tools/e2e-events.ps1` (hoy solo verifica el tamaño) para verificar que se escribió el archivo dex.
- **Build:** compilar el agente (CMake/NDK vía gradle; ver `agent/CMakeLists.txt` y `build.gradle.kts`) y correr la suite de `agent/test/`.
- **Criterio de aceptación (E2E real, el que importa):** en `com.imdb.mobile`, forzar un solve del WAF y confirmar que se vuelca un dex que **contiene** `toStringG14333` (`grep -a toStringG14333 dex-load-*.dex` → match). Receta para forzar el solve, abajo.

## 7. Receta para reproducir el solve del WAF (para el E2E)

Dispositivo con root; `com.imdb.mobile` habilitada en el Inspector. Quirks observados: hay que **relanzar** la app para que `intervene`/`call` se adjunten (el toggle a veces reporta `relaunch:false` pero el hook igual necesita relaunch); el agente puede caerse bajo presión (reintentar launch con `waitSeconds` alto).

1. `inspector_permission` enable `call` y `intervene` (on). Relanzar: `inspector_launch {pkg, trace:true, wait:true}`.
2. Breakpoint que fuerza "no hay token" (dispara re-solve):
   `inspector_breakpoint set` method `com.amazonaws.waf.mobilesdk.i.e1.isTokenNullOrEmpty` sig `()Z` con `bpAction:"force-return:true"`.
3. Encontrar el singleton: `inspector_heap_find com.imdb.mobile.net.WafTokenManager` y llamar
   `inspector_call com.imdb.mobile.net.WafTokenManager.refresh` sobre esa instancia.
4. El solve corre en un hilo de fondo (DefaultDispatcher-worker-*). El dex con `toStringG14333` se carga al generar el worker (ocurre ~1 vez por proceso, cerca del primer solve; si ya ocurrió al arrancar, relanzar con el hook de volcado ya activo). El worker real es
   `com.amazonaws.waf.mobilesdk.a.toStringG14333.SDKError(Ljava/io/OutputStream;ILcom/amazonaws/waf/mobilesdk/e/findFromException;)V`.
5. Limpiar al terminar: `inspector_undo_all`, `inspector_capture clear`, y `inspector_permission` call/intervene off.

Dato útil para validar que el volcado sirvió: el POST multipart a `/mp_verify` lleva
`solution_data` (base64 de 1024 bytes, opaco) y `solution_metadata` (JSON en claro, con `solution:null`,
`checksum` = sha256 de los 56 signals Present unidos por `,`, y `existing_token`). El objetivo de recuperar
el dex es poder leer/deofuscar `toStringG14333.SDKError` y decidir si `solution_data` es emulable.

## 8. Fuera de alcance

- Deofuscar o reimplementar el algoritmo del solver (eso es un paso posterior, con el dex ya en mano).
- Cualquier cambio en el cliente Python de IMDb (vive en otro repo).
