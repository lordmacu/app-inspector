# Handoff: retención de dex in-memory en `dex.load`

**Para:** el siguiente agente que trabaje sobre esta feature (verificar en device, extender o depurar).
**Repo:** `C:\dev\app-inspector`. **Fecha:** 2026-12-15. **Estado:** implementado y compilado; **falta verificación en device**.
**Spec de origen:** `SPEC-dex-load-dump.md` (su cabecera "Estado:" resume la decisión; §4–5 describen el diseño ORIGINAL que se descartó).

---

## 1. Qué problema resuelve

Cuando una app carga un dex vía `InMemoryDexClassLoader([Ljava/nio/ByteBuffer;…)`, el agente antes sólo reportaba el
**tamaño** del buffer, no los bytes. Si la app descifra el dex en runtime y **libera/GC el `ByteBuffer`** apenas retorna
`<init>` (caso típico de un packer; motivador real: `com.imdb.mobile`, clase worker del WAF `…a.toStringG14333`), ese dex
no está en el APK ni sobrevive en memoria, así que `inspector_dex_dump` no lo encuentra.

## 2. La idea (clave para entender el fix)

El escáner de `inspector_dex_dump` **ya halla un dex en cualquier offset de cualquier región anónima legible**: busca el
magic `dex\n0`/`cdex0` byte a byte y valida cabecera + adler32 (`agent/src/dexdump.cpp:148`, `headerOk`+`checksumMatches`
en `:131`/`:133`, cobertura de región en `:24`). El dex in-memory se perdía **sólo** porque el buffer desaparecía antes de
escanear.

**Solución:** en el instante de la carga (onEntry de `<init>`), el agente **copia los bytes del buffer a una región
`mmap` anónima persistente**. Esa copia sobrevive al `<init>` y queda como una región anónima más → `inspector_dex_dump`
la rescata con su código actual. **No se tocó el MCP, el CLI ni el daemon Kotlin**: cero plumbing nuevo, cero cambios de
wire/esquema.

## 3. Cambios exactos (sólo agente C++)

| Archivo | Símbolo / sitio | Qué hace |
|---|---|---|
| `agent/src/nativemem.h` | decls | `isDexMagic`, `retainDex`, y accesores `retained*` bajo `#ifdef INSPECTOR_TESTING`. |
| `agent/src/nativemem.cpp` | `isDexMagic()` `:94` | puro: `true` si `[h,h+n)` empieza con magic dex `035..041` o `cdex`; `n<8`→`false`. |
| | `retainDex()` `:122` | `mmap` anónimo page-aligned de `len`, `memcpy`, lo guarda en una `std::deque` bajo mutex; devuelve la dirección (0 si no retuvo). Rechaza `len<8` o magic no-dex. |
| | `evictLocked()` `:113` + consts `:104` | tope **32 dex / 256 MiB**; libera el **más viejo** al pasarse, **nunca** la copia recién agregada (así la dirección devuelta sigue mapeada aunque un solo dex exceda el cap). |
| `agent/src/hooks.cpp` | `writeBufferBytes()` `:822` | por cada `ByteBuffer` del hook `dex.load`: lee los bytes reales y llama `retainDex`. **Sigue emitiendo el tamaño total** (no rompe nada). Directo: `GetDirectBufferAddress(bb)+position` `:838`. Heap (fallback): campo `hb` (`[B`) + `offset`, slice `[offset+position, +rem)` vía `GetByteArrayRegion`. |
| `agent/test/nativemem_test.cpp` | 2 `TEST_CASE` nuevos | `isDexMagic` (acepta/rechaza) y `retainDex` (retiene sólo dex, acota por cantidad, libera). |

El hook que dispara esto ya existía: `agent/src/eventhooks.inc:113` (`BUFFER_BYTES(0)`). **`BUFFER_BYTES` se usa SÓLO en
esa línea** (built-in `dex.load`); no está expuesto a `inspector_capture` de usuario, así que extender `writeBufferBytes`
es seguro. Las rutas de archivo de `BaseDexClassLoader` (`eventhooks.inc:110-111`) usan `ARG(0)` y no pasan por aquí, así
que `base.apk` y cargas desde archivo **no** se retienen.

## 4. Cómo compilar e instalar

```bash
cd C:/dev/app-inspector
./gradlew :app:installDebug    # arma el .so (CMake/NDK, arm64-v8a + x86_64) e instala la app en el device activo
```
El agente se **inyecta en el arranque**, así que tras instalar hay que **relanzar** la app objetivo con el Inspector
(`inspector_launch`) para que cargue el `.so` nuevo. El MCP que ya corre NO necesita reiniciarse.

Tests del agente (host, no device) — necesitan `cmake`+toolchain host (en este equipo se usó WSL g++ compilando sólo la
TU afectada, porque no hay cmake en WSL):
```bash
# suite completa (si hay cmake): configurar con -DINSPECTOR_TESTS=ON y correr agent_tests
# atajo usado aquí (sólo nativemem):
wsl -e bash -lc 'cd /mnt/c/dev/app-inspector/agent && g++ -std=c++17 -DINSPECTOR_TESTING=1 -Isrc -Iinclude -Ithird_party \
  test/test_main.cpp test/nativemem_test.cpp src/nativemem.cpp src/wire.cpp -o /tmp/nmtest && /tmp/nmtest'
```

## 5. Estado de verificación

- ✅ Unit `nativemem` (host g++ WSL): 8/8.
- ✅ `hooks.cpp` y `nativemem.cpp`: compile+link reales vía `./gradlew :app:installDebug` (arm64-v8a + x86_64). **BUILD SUCCESSFUL**, instalado en Redmi `985cd717`.
- ✅ CLI `npm test` (sin cambios, sanity): 950/950.
- ✅ **Device (VERIFICADO 2026-12-15, Redmi `985cd717`):** rescatado un dex real end-to-end. Tras relanzar
  `com.imdb.mobile` con el `.so` nuevo y forzar un solve del WAF (ver §6b), `inspector_dex_dump` entregó
  **dex nuevos con `region:""` (las copias `mmap` retenidas)** que antes NO aparecían: uno de **54496 B** y otro de
  13892 B. El de 54 KB (`dex-7f51e4b000.dex`, `checksumOk:true`) **contiene el núcleo completo del solver WAF**:
  `Lcom/amazonaws/waf/mobilesdk/a/toStringG14333;` (el worker objetivo), `…/e/findFromException;`, `a/e1`,
  `a/getValueK9838`, `a/WAFTokenG13672`, `b/values`, `d/*`, `publicmodel/*` — todas clases runtime que NO están en
  `base.apk`. Confirmado con `grep -a toStringG14333 dex-*.dex`. La retención es lo que lo salva.
  Conclusión de mecanismo: es un **dex companion FIJO descifrado al arranque** (no codegen por challenge) → el solver
  es finito y decompilable (paso siguiente: jadx + deofuscar para decidir si `solution_data` es emulable).

## 6. Cómo verificar en device (lo que falta)

**Dispositivo:** Redmi `985cd717` (preferido). Regla del proyecto: **nada de `pm clear`** en el Redmi; `install -r`.

### 6a. Camino fácil y determinista — el fixture
`fixture/.../dexmem/DexMemScenario.kt` ya carga `assets/payload.dex` en un `ByteBuffer` **directo** vía
`InMemoryDexClassLoader` y mantiene el loader vivo (clase `com.lordmacu.payload.Marker`). Pasos:
1. `inspector_launch {pkg: com.lordmacu.fixture, trace:true}`.
2. Disparar `DexMemScenario.run` (por la UI del fixture o `inspector_call`).
3. `inspector_dex_dump {pkg, outDir:<dir PC>}` → debe aparecer un `.dex` con la clase `com.lordmacu.payload.Marker`.
   - OJO: con el buffer vivo + la copia retenida puede salir el **mismo dex dos veces** (direcciones distintas). Es esperado.
   - Para probar que la RETENCIÓN es la que salva (no el buffer vivo), haría falta un escenario que suelte la referencia
     y fuerce GC antes del dump; hoy el fixture mantiene el loader vivo, así que este camino valida el **lado del hook**
     (lee bien el buffer directo), no el rescate-tras-liberar.

### 6b. Criterio de aceptación real — IMDb WAF
Reproducir el solve del WAF en `com.imdb.mobile` y confirmar un dex que **contenga** `toStringG14333`
(`grep -a toStringG14333 dex-*.dex`). La receta completa (breakpoint `isTokenNullOrEmpty` → `force-return:true`,
`WafTokenManager.refresh`, etc.) está en **`SPEC-dex-load-dump.md` §7**. Quirks: a veces hay que **relanzar** para que
`intervene`/`call` se adjunten; el agente puede caerse bajo presión (reintentar `launch` con `waitSeconds` alto).

## 7. Límites y riesgos conocidos

- **Glue JNI no ejecutada aún:** los nombres de campo `hb`/`offset`/`position`/`limit` y la lectura del buffer directo
  sólo se compilaron, no se corrieron en device. `scanField` (`hooks.cpp`) sube por la jerarquía hasta 12 niveles, así
  que `hb`/`offset` (declarados en `java.nio.ByteBuffer`) se resuelven aunque el objeto sea `DirectByteBuffer`/`HeapByteBuffer`.
- **Costo:** cada carga in-memory ahora hace un `mmap`+`memcpy` síncrono del dex dentro del hook. Es raro y acotado
  (32 dex / 256 MiB, libera el más viejo). No afecta cargas desde archivo.
- **Doble hallazgo** en `inspector_dex_dump` si el buffer original sigue vivo (ver 6a).
- **No valida cabecera completa** en `retainDex` — sólo el magic. Correcto a propósito: el escáner de `dex_dump`
  revalida header+adler32 al rescatar; retener de más (un buffer con magic pero basura) sólo gasta un poco de memoria.
- La copia retenida **no** se marca como self-hit del escáner (`isScanSelfHit` sólo excluye el buffer de escaneo), así
  que SÍ se descubre, que es lo que queremos.

## 8. Qué NO se hizo (y por qué)

- No se escribió el dex a un archivo del device ni se agregó entrega por el CLI (diseño original §4–5 del spec):
  innecesario, el rescate por memoria reusa `inspector_dex_dump`.
- No se relajó el guard de `<init>` en `hookspec.cpp:72` (§5 del spec): no hace falta para este caso.
- No se tocó `tools/inspector-cli` (MCP/CLI) ni el daemon Kotlin.
- No se hizo commit (el usuario no lo pidió). Identidad de commits del repo: **lordmacu**, sin pie de coautoría
  (ver `CLAUDE.md` del repo).
