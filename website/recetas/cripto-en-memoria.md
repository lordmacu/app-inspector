# Localizar criptografía en memoria nativa

<small>Nivel: Avanzado · ⏱ ~20 min · Herramientas: `inspector_modules`, `inspector_native_crypto_scan`, `inspector_native_find`, `inspector_native_read`, `inspector_native_hwbp_watch`</small>

Hoy vamos a resolver un problema clásico: la app firma o cifra algo dentro de una `.so` sin símbolos (BoringSSL estático, stripped, a veces ofuscado) y por Java no se ve nada. Si no sabemos qué función es, no podemos engancharla. La salida es buscar la cripto por lo que no se puede esconder: sus **constantes** (tablas de SHA, S-box de AES…), y después observar la memoria sin tocar la app.

Lo practicamos con la app de prueba del repo. Ojo: su `.so` (`libcronet_fx.so`) **no contiene cripto**; solo expone una variable nativa, `fx_estado`. Por eso la receta enseña el flujo completo con dos caras: lo que ves cuando una librería *no* tiene cripto (el resultado vacío también es información) y lo que ves en una que sí la tiene (la de la propia plataforma), más cómo vigilar una dirección concreta con un watchpoint de hardware.

## Qué vamos a usar
- `inspector_modules` — lista las `.so` con base y tamaño, y los pids de la app ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_crypto_scan` — localiza SHA/MD5/AES por sus constantes ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_find` y `inspector_native_read` — buscan y leen bytes en memoria nativa ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_watch` / `inspector_native_hwbp_poll` / `inspector_native_hwbp_stop` — breakpoint/watchpoint de hardware sin ptrace, para apps con anti-tamper ([referencia](../mcp/hwbp.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector. Estas herramientas son de solo lectura: no piden "Permitir llamar" ni "Permitir intervenir".
- Dispara el escenario (carga `libcronet_fx.so`, loguea la dirección de `fx_estado` y le escribe 1..50 cada 100 ms):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

- El escenario dura unos 5 s. Para repetirlo (el watchpoint del Paso 5 necesita una segunda corrida) lánzalo otra vez con el mismo comando.

## Paso 1 — Sacar el pid y los módulos
Con `pid` las lecturas van por root, sin agente ni sesión: es lo que usaremos siempre. Primero el pid de la app.

Le pedimos a Claude:
> «Lista los procesos de com.lordmacu.fixture.»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_modules procs -->
```
Busca el proceso con `main:true`: su `pid` es el que pasaremos a las demás herramientas (en los ejemplos de esta receta usamos `12345`; sustitúyelo por el tuyo).

Ahora los módulos de ese proceso:

```text
inspector_modules {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
<!-- SALIDA-REAL: inspector_modules -->
```
Anota `base` y `size` de `libcronet_fx.so`. Si una `.so` "no aparece", todavía no se cargó: este escenario la carga al arrancar (`System.loadLibrary`).

## Paso 2 — Escanear la librería de la app
Acotamos con `module`: es mucho más rápido que escanear toda la memoria.

Le pedimos a Claude:
> «Busca criptografía dentro de libcronet_fx.so.»

Por debajo, Claude llama:
```text
inspector_native_crypto_scan {"pkg":"com.lordmacu.fixture","pid":12345,"module":"libcronet_fx.so"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_native_crypto_scan fx -->
```
Se espera `found: []` con una nota (sin constantes cripto conocidas): esta `.so` solo tiene una variable. Un resultado vacío descarta esa librería y te ahorra horas de ingeniería inversa; si en tu app real pasa con la `.so` sospechosa, la cripto está en otra o es por hardware/no estándar.

## Paso 3 — Ver cómo se ve una librería con cripto
La plataforma trae su propia cripto en el proceso (el proveedor de seguridad de Android). Escaneamos ese módulo para ver una respuesta positiva. El nombre exacto sale del Paso 1 (aquí `libjavacrypto.so`).

Le pedimos a Claude:
> «Escanea libjavacrypto.so en busca de constantes SHA y AES.»

Por debajo, Claude llama:
```text
inspector_native_crypto_scan {"pkg":"com.lordmacu.fixture","pid":12345,"module":"libjavacrypto.so","max":2}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_native_crypto_scan javacrypto -->
```
Cada elemento de `found` trae `algo` (SHA-256, AES…), `module`, `address` y `patternOffset`. Esa dirección es la **tabla de constantes**; la función que la lee está cerca en el mismo `.so`. Si la respuesta trae `incomplete`, se agotó el tiempo (~45 s): acota con `module` y repite.

## Paso 4 — Leer lo que hay en esa dirección
Comprobamos que la dirección es de verdad la tabla: leemos unos bytes. Tomamos la `address` de un hallazgo del Paso 3 (aquí un valor de ejemplo).

Le pedimos a Claude:
> «Lee 32 bytes en la dirección que encontraste.»

Por debajo, Claude llama:
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":32}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_native_read -->
```
Reconocerás los valores iniciales de la primitiva (p. ej. `67452301 efcdab89…` para MD5/SHA-1). También puedes buscar una constante a mano con `inspector_native_find` (aquí, el primer valor de SHA-256 `6a09e667` en little-endian, acotado a una librería):

```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":12345,"pattern":"67e6096a","module":"libjavacrypto.so","max":5}
```

```json
<!-- SALIDA-REAL: inspector_native_find -->
```

## Paso 5 — Vigilar la memoria con un watchpoint de hardware
Ya sabemos dónde mirar; ahora queremos ver **quién** toca un dato y cuándo. En el fixture, ese dato es `fx_estado`, cuya dirección el escenario escribe en el log (`estado-nativo dir=0x…`). En una app con anti-tamper no podemos usar ptrace (cambia `TracerPid` y la app se cierra): `inspector_native_hwbp_watch` usa `perf` desde root y no lo toca.

Primero conseguimos la dirección del log:

```bash
adb logcat -d | grep "estado-nativo dir="
```

Armamos un watchpoint de escritura (`w`) de 4 bytes sobre esa dirección. El watch va en segundo plano y devuelve un `token`.

Le pedimos a Claude:
> «Vigila las escrituras en esa dirección y avísame de quién escribe.»

Por debajo, Claude llama:
```text
inspector_native_hwbp_watch {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","type":"w","len":4,"count":5,"timeoutMs":60000,"followThreads":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_native_hwbp_watch -->
```
Con el watch armado, **relanza el escenario** (el comando de Preparación): el hilo nuevo que escribe `fx_estado` se engancha en el siguiente rescaneo (`followThreads`, ≤ ~250 ms). Después consulta:

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"1:hwbp-1.ndjson"}
```

```json
<!-- SALIDA-REAL: inspector_native_hwbp_poll -->
```
Cada `sample` trae `tid`, `pc` (la instrucción que escribió: resuélvela a módulo+offset con la lista del Paso 1) y los registros `x0..x30`. Con una función cripto real, el `pc` apunta a su código y los registros contienen punteros a clave, datos y salida. Termina limpiando:

```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"1:hwbp-1.ndjson"}
```

```json
<!-- SALIDA-REAL: inspector_native_hwbp_stop -->
```
El `token` real (con su pid y nombre de archivo) es el que devolvió `inspector_native_hwbp_watch`.

## La técnica (en general)
**Problema.** En una app release, la firma o el cifrado vive en código nativo stripped u ofuscado: sin nombres, sin símbolos exportados, a veces con BoringSSL/OpenSSL enlazado estático dentro de la propia `.so`. Los ganchos Java no ven nada y buscar por nombre de función no sirve.

**Cuándo aplicarla.** Cuando el tráfico o el dato sale ya cifrado/firmado pero en Java solo ves un `native` que recibe bytes y devuelve bytes; o cuando una librería de red propia (no la del sistema) cifra por dentro.

**La palanca.** Los algoritmos estándar tienen constantes imposibles de omitir: la tabla K y el estado inicial de SHA-256/SHA-1/SHA-512, la tabla T de MD5, la S-box y Rcon de AES. `inspector_native_crypto_scan` las busca por ti (compone `inspector_native_find`) y te da la dirección de cada tabla; la función de compresión o de ronda está justo al lado, en el mismo módulo. Eso reduce "¿dónde está la cripto?" a un puñado de direcciones.

**Cómo continuar.**
1. Acota con `module` (y `pid` para leer otro proceso de la app sin agente): el escaneo completo es lento.
2. Si la tabla es `rw`-observable, `inspector_native_crypto_scan` con `watch:true` arma un watchpoint sobre ella y el `pc` de las muestras es la función cripto, con el contexto en los registros (ejercita la app dentro de la ventana).
3. Con la función localizada, engánchala: `inspector_native_hook` (si la app tolera el agente) o `inspector_native_hwbp` / `_watch` (sin ptrace, ver [hwbp](../mcp/hwbp.md)) y usa `deref` sobre `x0..x7` para volcar claves y buffers; con `ret:true` ves el buffer de salida ya relleno.
4. Si la cripto es por hardware (instrucciones `sha256h`/`aese`) o no estándar, el escaneo da vacío: pasa a buscar el buffer en memoria con `inspector_native_find`.

El fixture es solo el ejemplo reproducible: la técnica es la misma en cualquier `.so`.

## Qué aprendimos
- Una cripto sin símbolos se localiza por sus constantes, no por su nombre.
- `inspector_modules` da el pid y la base; con `pid` todo va por root, sin agente ni sesión.
- Un `found: []` sobre un módulo también es un resultado útil: descarta esa librería.
- El watchpoint de hardware observa quién toca un dato sin ptrace ni cambiar `TracerPid`.

## Consejos
- Siempre acota con `module`: sin él el escaneo recorre toda la memoria (512 MiB por patrón) y puede truncarse (`incomplete`).
- Si hay varios módulos con el mismo nombre, pasa una ruta parcial con `/` o usa `0xADDR`.
- Tras un `truncated:true` en `inspector_native_find`, repite con `after` = `scannedTo`.
- Para una función "caliente" usa `filter` (p. ej. `x2:eq:20`) y `deref` en `inspector_native_hwbp_watch` y quédate solo con las llamadas que importan.
- Para volcar un módulo entero y analizarlo offline usa `inspector_native_dump` (base y tamaño salen de `inspector_modules`).
- `perf` es por hilo: si la cripto corre en un hilo que nace después (handshake), añade `followThreads:true`.

## Errores típicos
- `found` vacío con nota → la librería no tiene cripto software estándar (o es por hardware) → prueba otro `module` o busca el buffer con `inspector_native_find`.
- `incomplete:[…]` en el escaneo → se agotó el tope de ~45 s → acota con `module` o `pid` y repite.
- Error de uso al leer → mezclaste `address` con `module`/`offset`, o el rango no está mapeado/legible → usa una sola forma y valida el rango con `inspector_modules` (`regions:true`).
- `opened:0` / watch sin muestras → no se pudo poner el breakpoint, o la escritura ocurrió antes de armar → mira `errno` y relanza el escenario con el watch ya armado.
- La dirección del log ya no vale → el proceso se reinició (ASLR) → vuelve a leer el pid y la dirección tras cada arranque.

## Siguiente paso
- [Memoria nativa: referencia](../mcp/memoria-nativa.md)
- [HW breakpoints sin ptrace](../mcp/hwbp.md)
- [Ganchos nativos](../mcp/hooks-nativos.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid main, <DIR> por la dirección del log (estado-nativo dir=0x...), <TABLA> por una address de found del scan y <TOKEN> por el token devuelto.
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
inspector tool inspector_native_crypto_scan '{"pkg":"com.lordmacu.fixture","pid":<PID>,"module":"libcronet_fx.so"}'
inspector tool inspector_native_crypto_scan '{"pkg":"com.lordmacu.fixture","pid":<PID>,"module":"libjavacrypto.so","max":2}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<TABLA>","length":32}'
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":<PID>,"pattern":"67e6096a","module":"libjavacrypto.so","max":5}'
adb logcat -d | grep "estado-nativo dir="
inspector tool inspector_native_hwbp_watch '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","type":"w","len":4,"count":5,"timeoutMs":60000,"followThreads":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
Nota: el escenario termina a los ~5 s; si el pid cambia al relanzar (no debería, misma app viva), reobtén pid/dir. Si libjavacrypto.so no está en el módulo list, usa el nombre real de la cripto de plataforma que aparezca (p. ej. libcrypto.so) y ajusta el texto del Paso 3.
-->
