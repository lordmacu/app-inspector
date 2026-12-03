# Ganchos nativos arbitrarios (`native-hook`)

Enganchar **cualquier** función nativa de cualquier `.so` del proceso objetivo —localizada por **patrón de bytes** o por dirección— y, en cada llamada, **volcar los registros de argumentos (x0..x7) y la memoria que apuntan**. General y reutilizable: no es específico de ninguna app. El AES de BoringSSL es solo el patrón de ejemplo.

Reusa el inline-hook **Dobby** que ya va enlazado estáticamente en el agente (el mismo que usa la captura de TLS nativa) y el camino de emisión nativa pura (sin JNI, thread-safe) del canal de ganchos.

## Las tres operaciones

### `native-hook set` — enganchar
- **CLI:** `tools/ctl.ps1 native-hook <pkg> set <módulo> <loc> [--dump x0:32,x1:16] [--max-hits n]`
- **MCP:** `inspector_native_hook({ pkg, action:"set", module, pattern, dump?, maxHits? })`
- `<loc>` (`pattern` en el MCP) es uno de:
  - **patrón de bytes** hexadecimales (1..64 bytes, p. ej. `0400001e`): se escanean las regiones **ejecutables** (`x`) del `<módulo>` en `/proc/self/maps` y se engancha donde casa.
  - **`0xADDR`**: dirección absoluta (debe caer en una región ejecutable).
  - **`+0xOFF`**: offset sobre la base de carga del `<módulo>`.
- `--dump` = qué registros volcar y cuántos bytes derefear de cada uno: `reg:bytes` separados por coma, p. ej. `x0:32,x1:16` (deref tope **256 B** por registro; `x0` sin `:n` vuelca solo el valor del registro). Sin `--dump` se vuelcan `x0..x7` sin deref.
- `--max-hits` (por defecto 1): si el patrón casa en **más** de `n` sitios, **no** engancha y responde cuántas coincidencias hay (ambiguo); afina el patrón o sube `--max-hits`.
- Devuelve `{sessionId, id, address:"0x..", where:"módulo+0xoff", category:"nhook"}`. `id` es la ranura (0..7).

### `native-hook list` — ver los ganchos
- **CLI:** `tools/ctl.ps1 native-hook <pkg> list` · **MCP:** `inspector_native_hook({ pkg, action:"list" })`
- Devuelve `{sessionId, hooks:[{id, address, where, dump, hits}]}` (`hits` = disparos acumulados).

### `native-hook clear` — desenganchar
- **CLI:** `tools/ctl.ps1 native-hook <pkg> clear <id|all>` · **MCP:** `inspector_native_hook({ pkg, action:"clear", id })`
- `DobbyDestroy` restaura el código original de esa ranura (o de todas con `all`) y la libera.

## Dónde salen los disparos

Cada llamada a una función enganchada emite un evento de sesión de categoría **`nhook`** (por el canal de ganchos, igual que cualquier otro `HOOK`), con el id del gancho, los valores de los registros pedidos (hex) y los bytes derefeados (hex). Se consulta con:

- **CLI:** `tools/ctl.ps1 events <pkg> live --category nhook`
- **MCP:** `inspector_events({ pkg, category:"nhook" })`

Además cada disparo va a `logcat` (`LOGI`, etiqueta `inspector`, `nhook#<id> ...`).

## El truco del trampolín (sin ensamblador) y su límite

El *fake* de cada ranura se declara como `uintptr_t fake(uintptr_t a0, …, uintptr_t a7)`. Por la convención de llamada de ARM64 (AAPCS), esos 8 parámetros **son** los registros `x0..x7` tal cual los pasó el llamador: no hace falta ensamblador para capturarlos. El fake (a) emite el evento con los registros pedidos y el deref opcional y (b) llama al original `orig(a0..a7)` y devuelve su valor (los registros que la función real no use se ignoran; para `x0..x7` no hay argumentos en pila que limpiar).

**Límite:** solo se capturan **x0..x7** (los registros de argumentos; cubren los args de casi toda función). `x8..x30` **no** se capturan: harían falta un trampolín en ensamblador. El truco es correcto en **arm64** (el dispositivo); en x86_64 el agente compila pero esta función solo se valida en arm64.

**Qué funciones NO se deben enganchar en modo inline** (el original recibe solo `x0..x7` reconstruidos, y el registro del evento pisa todo lo demás antes de llamarlo):
- las que devuelven una **estructura grande** por `x8` (p. ej. C++ que devuelve `std::string` o un struct > 16 bytes): el original escribe en una dirección basura → **SIGSEGV**;
- las que reciben **`float`/`double`** (`v0..v7`, típico en Unity/juegos): reciben basura;
- las que tienen **más de 8 argumentos enteros** (el 9.º va en la pila y la pila del fake es otra).

Para esas usa **`--hw`**: el breakpoint de hardware no reemplaza la función, así que no altera nada de lo anterior.

Los fakes no se reenganchan a sí mismos: un gancho sobre `malloc`/`write`/`memcpy` que el propio registro dispara no vuelve a emitir (guardia por hilo), y tampoco emite en un hilo que el agente está usando (`inspector_call`, armado de un evento). `clear` espera a que salgan los hilos que ya estaban dentro del fake antes de liberar la ranura.

## Localización por patrón

`native-hook set` con un patrón: se leen las regiones **ejecutables** del módulo de `/proc/self/maps` (vía `process_vm_readv`, que no provoca `SIGSEGV`) y se busca la secuencia de bytes en cada una. El match debe estar en región ejecutable. Si hay más de `--max-hits` coincidencias no engancha (ambiguo). La lógica de localización (parse de patrón/dirección, regiones ejecutables del módulo, búsqueda del patrón, deref-spec) es pura y está cubierta por `agent/test/nativehookspec_test.cpp`.

## Ranuras y permiso

- Hasta **8** ganchos nativos a la vez (ranuras estáticas `fake_0..fake_7`; Dobby necesita un fake distinto por dirección). *shortcut: máx 8 hooks nativos a la vez; subir `kNhookSlots` si hace falta.*
- `set` está detrás del permiso **«Permitir intervenir»** del paquete (reusa la compuerta de la fase 7: parchea código de la app → es intervención). Actívalo con `iv <pkg> allow on` **y relanza la app** (el permiso se escribe en el arranque). `list`/`clear` no requieren el permiso. El agente lo re-enfuerza (responde "no permitido" sin el permiso), no solo la PC.
- Validaciones: patrón 1..64 B, deref ≤ 256 B por registro, ≤ 8 ranuras, la dirección debe caer en una región ejecutable.

## Ejemplo: capturar una clave AES de BoringSSL

El bloque `AESE`/`AESMC` de ARMv8 es idéntico en todo BoringSSL; `x0` lleva el puntero a la clave / las *round keys* al entrar a la rutina de expansión/cifrado. Con el patrón de esa secuencia (localízalo con `native-read`/un desensamblador sobre `libcrypto.so`/`libssl.so`):

```
ctl native-hook <pkg> set libcrypto.so <patrón-AESE/AESMC> --dump x0:32
ctl events <pkg> live --category nhook
  → nhook#0 libcrypto.so+0x..: x0=0x7f... =[<32 bytes de la clave en hex>]
```

## Modo breakpoint de hardware (`--hw`)

Observa con un breakpoint de **hardware** (`perf_event_open`) en vez de parchear código: **no modifica `.text`**, así que no lo detecta el chequeo de integridad de las libs anti-tamper (p. ej. `libprotection.so`).

```
ctl native-hook <pkg> set <módulo> <loc> --hw [--dump x1:32]
MCP: inspector_native_hook({..., hw:true})
```

- **Cuándo usarlo:** libs que verifican su propio código (el inline degrada la app).
- **Registros:** captura **x0–x30** (+ sp, pc); el inline solo x0–x7.
- **Requisito:** `perf_event_paranoid` bajo; el daemon (root) lo baja a `-1` al arrancar.
- **Hilos:** el breakpoint es **por hilo**; se rescanean hilos nuevos cada ~250 ms, así que un hilo recién creado puede perder sus primeros instantes.
- **Solo observa:** no reemplaza la función (no hay «orig») ni altera el flujo.
- **Límite de hardware:** el CPU arm64 permite **~6 breakpoints de hardware a la vez** (el 7º `set --hw` falla con ese aviso); quita alguno con `native-hook clear`.

### Traza nativa ordenada (orden de ejecución de funciones de un `.so`)

No hay un «Stalker» (recompilación dinámica), pero con `--hw` se obtiene el **orden exacto de hasta ~6 funciones** sin tocar `.text`: pon un gancho `--hw` en la entrada de cada función que te interese (hasta 6) y lee los eventos — cada disparo `nhook` trae **timestamp en ns**, así que ordenándolos por tiempo sale la secuencia real de llamadas (+ sus args x0–x30).

```
ctl native-hook <pkg> set libprotection.so <funcA> --hw
ctl native-hook <pkg> set libprotection.so <funcB> --hw   # hasta 6
ctl events <pkg> live --category nhook    # ordena por ts → orden de ejecución
```

Para una vista amplia y aproximada de todo el `.so` (sin el límite de 6) haría falta un perfilador por muestreo (`perf` con callchains); no está implementado.

## Trampas (validadas en dispositivo, caso example/libprotection)
- **Engancha la ENTRADA de la función, no a mitad.** Un patrón que casa a mitad de función suele caer junto a un salto relativo (`b.eq`/`b.ne`); al reubicar esas instrucciones el inline-hook corrompe el control de flujo → la función produce basura y la app **crashea** al usar el resultado. Usa un patrón que empiece en el prólogo (`stp x29,x30,…`) para que el match sea la entrada; ahí los registros de argumentos siguen intactos.
- **Enganchar una lib anti-tamper se detecta.** Si el `.so` comprueba la integridad de su propio código (p. ej. `libprotection.so`), el parche se nota y la app **degrada** (en example: "servidores no disponibles"). El hook inline igual **lee** los registros, pero la app deja de funcionar mientras esté puesto. **Solución: usa `--hw`** (breakpoint de hardware, no toca `.text`; ver abajo). Si ya pusiste uno inline, `native-hook clear` + relanzar la restaura.
- **La clave capturada puede ser por-arranque, no la maestra.** En example, `set_encrypt_key` se llama con una clave de sesión **constante dentro de un arranque pero distinta entre arranques** (derivada al inicio), no la maestra fija embebida. Captura en ≥2 arranques para distinguir clave de sesión de constante global.

## Requisitos
- App **habilitada** en el Inspector, **sesión viva** y «Permitir intervenir» activado antes de lanzarla.
- La lib objetivo debe estar **cargada** (aparece en `modules`).
- En dispositivo físico, SELinux permisivo (ver `despliegue-redmi-runbook.md`).

## Seguridad y límites
- `set` parchea código (inline-hook): solo con permiso de intervenir, opt-in.
- El deref usa `process_vm_readv` sobre la propia memoria: un puntero no mapeado no provoca `SIGSEGV` (se marca `[?...]`).
- `x8..x30` no se capturan (ver arriba). Valor de retorno: se devuelve intacto; hoy no se vuelca el retorno.
- Al desconectar la PC los ganchos **siguen instalados** (como la captura de TLS nativa); quítalos con `native-hook clear`.
