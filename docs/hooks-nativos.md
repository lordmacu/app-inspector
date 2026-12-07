# Ganchos nativos arbitrarios (`native-hook`)

Enganchar **cualquier** función nativa de cualquier `.so` del proceso objetivo —localizada por **patrón de bytes** o por dirección— y, en cada llamada, **volcar registros (x0..x30, sp, pc) y la memoria que apuntan**. General y reutilizable: no es específico de ninguna app. El AES de BoringSSL es solo el patrón de ejemplo.

Reusa el inline-hook **Dobby** que ya va enlazado estáticamente en el agente (el mismo que usa la captura de TLS nativa) y el camino de emisión nativa pura (sin JNI, thread-safe) del canal de ganchos.

## Las tres operaciones

### `native-hook set` — enganchar
- **CLI:** `tools/ctl.ps1 native-hook <pkg> set <módulo> <loc> [--dump x0:32,x1:16] [--max-hits n] [--hw] [--all]`
- **MCP:** `inspector_native_hook({ pkg, action:"set", module, pattern, dump?, maxHits?, hw?, allModules? })` (`--hw`/`hw`: breakpoint de hardware, ver [Modo breakpoint de hardware](#modo-breakpoint-de-hardware---hw); `--all`/`allModules`: engancha en todos los módulos que casen, ver [Varios módulos con el mismo nombre](#varios-módulos-con-el-mismo-nombre))
- `<módulo>` se nombra por **basename** (`libcrypto.so`, también si va dentro del APK) o por una **ruta parcial con `/`** para desambiguar cuando hay dos con el mismo nombre (p. ej. `conscrypt/lib64/libcrypto.so` casa `/apex/com.android.conscrypt/lib64/libcrypto.so`): si el valor trae `/` se casa como **sufijo de la ruta completa**; si no, basename exacto (ver [Varios módulos con el mismo nombre](#varios-módulos-con-el-mismo-nombre)). Mira las rutas con `inspector_modules`.
- `<loc>` (`pattern` en el MCP) es uno de:
  - **nombre de una función exportada** por el `<módulo>` (p. ej. `SHA256_Init` en `libcrypto.so`): el agente la busca en el `.dynsym` del módulo ya cargado (leído de memoria, sin `dlsym`, así que vale también para libs fuera del namespace de la app) y engancha su dirección; no hace falta sacar la lib ni correr `nm`. Si el nombre es solo de letras hex (`face`), escríbelo `sym:face` (si no, es un patrón). Las funciones internas que no se exportan no están en `.dynsym`: esas van con `+0xOFF` (de `nm`/desensamblador). Un IFUNC de libc (`memcpy`, `strlen`…) se resuelve a la implementación que eligió el linker. Si dos módulos con ese nombre lo exportan, responde ambiguo (desambigua con la ruta parcial, `0xADDR`, o engancha en ambos con `--all`). El evento y `list` lo muestran como `libcrypto.so+0x1234 SHA256_Init`.
  - **patrón de bytes** hexadecimales (1..64 bytes, p. ej. `0400001e`): se escanean las regiones **ejecutables** (`x`) del `<módulo>` en `/proc/self/maps` y se engancha donde casa.
  - **`0xADDR`**: dirección absoluta (debe caer en una región ejecutable).
  - **`+0xOFF`**: offset sobre la base de carga del `<módulo>`.
  - **`insn:FAMILIA`** (MCP: `insn:"sha256"`): localiza la rutina por su **patrón de instrucciones ARMv8**, no por bytes exactos, para primitivas cripto de un binario Go/gomobile **sin símbolo** (X-Sign firmado dentro de `libmgXlib.so`). Hoy solo `sha256`: busca una ventana corta con ≥ 3 instrucciones de la familia SHA-256 (`SHA256H`/`H2`/`SU0`/`SU1`) y **retrocede al prólogo** (`stp x29,x30` / `sub sp,sp,#N`, o el `RET` anterior si es asm sin frame) para enganchar la **entrada**. Requiere un Inspector con `CAP_NHOOK_INSN` (si falta: "reinicia la app con el Inspector actual"). Para este modo usa `--dump x0,x1:8192,x2` (`x0` = `dig`, para agrupar; `x1` = `p.ptr`; `x2` = `p.len`) y luego `reconstruct` (abajo). El emulador x86_64 usa SHANI (otros encodings) y **no** ejercita esta tabla: se valida host-side y en el Redmi con un fixture `.so`.
- `--dump` = qué registros volcar y qué leer de cada uno. Sin `--dump` se vuelcan `x0..x7` sin deref. Gramática (separados por coma; la fuente es `parseDumpSpec` en `agent/src/nativehookspec.cpp`):
  - `REG`: solo el valor del registro. `REG` = `x0..x30`, `sp`, `pc` (inline y `--hw`).
  - `REG:bytes`: valor + `bytes` leídos en la dirección que contiene el registro.
  - `REG+OFF:bytes`: lee `bytes` en la dirección `REG+OFF` (offset base, sin deref).
  - `REG[+OFF](->|=>)+OFF[(->|=>)+OFF...]:bytes`: deref encadenado. El `+OFF` pegado al registro (opcional) es el **offset base**: el valor arranca en `REG+OFF` y luego se aplican los saltos. Cada salto **lee el valor actual** como puntero y **luego le suma OFF**; ese resultado es el nuevo valor. `:bytes` lee en el valor tras el último salto. `->` lee 8 bytes (puntero nativo de 64 bits); `=>` lee 4 bytes y los cero-extiende (referencia comprimida de ART: las refs de heap —handles JNI, `StackReference`, campos, elementos de arreglo— son de 32 bits y leer 8 mete basura en la mitad alta). Se pueden mezclar. `OFF` es `+0xHEX` o `+N` decimal; máx. **4 saltos en total** (el offset base no cuenta); con saltos u offset base `:bytes` es obligatorio y mayor que 0 (`x2->+8:0` y `x0+8` se rechazan).
  - Ejemplos: `x0:32,x1:16` · `x0+0xc10->+0:256` (campo puntero en `+0xc10` del struct que apunta `x0`: vuelca 256 B en `*(u64*)(x0+0xc10)`) · `x1+16:32` (32 B en `x1+16`) · `x0->+12->+0:64` (`p = *(u64*)x0 + 12; q = *(u64*)p + 0`; vuelca 64 B en `q`) · `x2->+0x10:256` (`*(u64*)x2 + 0x10`: OJO, no es el campo `+0x10` de `x2`; para eso `x2+0x10->+0:256`) · `x2=>+0x10->+0:32` (mezcla) · `x0:256,x24` (deref de x0 y el escalar de x24).
  - **Ref JNI a `byte[]`:** `x2=>+12:256`. `x2` apunta a un slot; el slot tiene la referencia (32 bits) al objeto del heap; `+12` son los datos del `byte[]` (en ART arm64: cabecera de objeto 8 B + `length` 4 B). **Verifícalo en el dispositivo** antes de fiarte del offset (si `x2 & 3 != 0` no es un slot directo, sino una ref indirecta de JNI con bits de tipo). Para punteros nativos de 64 bits usa `->`. Si la cadena no basta, un helper de jarray / `GetByteArrayElements` queda como posible Ronda 5.
  - **Topes:** `bytes` 1..**8192** por deref; el evento completo ≤ **16 KiB**. Los escalares de todos los registros se reservan primero; lo que no cabe de un deref se recorta y acaba en `...+N]` (N = bytes omitidos). El MCP ya no recorta el texto de los eventos `nhook` a 512 caracteres (sí el tope total de la respuesta, ~24 KB).
  - **Inline: se resuelve dentro del gancho**, antes de cualquier GC y sin `native_read` externo. **Con `--hw` no:** el volcado lo lee el hilo lector de perf después de que el hilo siga, así que puede ver memoria ya cambiada (slots y refs reusados o movidos); para datos efímeros usa inline. Un salto o lectura a memoria no mapeada sale como `=[?]` y no se sigue.
  - **Nombre del evento:** cada armado de una ranura estrena id de cable y, con `--dump`, el gancho se llama `nhook#N <desc> [<dump>]` (p. ej. `nhook#0 libx.so+0x1f0 [x2=>+12:256]`); `list` devuelve esa misma cadena en `dump` (sin `--dump`, `x0:0,...,x7:0`); un evento del armado anterior conserva su nombre viejo y no se mezcla con la config nueva.
  - **PowerShell:** cita el valor (`--dump 'x0:256,x24'`) o la coma lo parte en dos argumentos. Por `tools/ctl.ps1` el `--dump` viaja codificado `%XX` (por el `>` y el `=` de las flechas).
- `--max-hits` (por defecto 1): si el patrón casa en **más** de `n` sitios, **no** engancha y responde cuántas coincidencias hay (ambiguo); afina el patrón o sube `--max-hits`. (Con `--all` no aplica: engancha en todas las coincidencias que quepan.)
- Devuelve `{sessionId, id, address:"0x..", where:"módulo+0xoff", category:"nhook", applied:"now"}`. `id` es la ranura (0..7). Sin sesión viva no falla: lo guarda y devuelve `applied:"relaunch"` con `id:null` (ver [Pre-armar antes de lanzar](#pre-armar-antes-de-lanzar)).

### `native-hook list` — ver los ganchos
- **CLI:** `tools/ctl.ps1 native-hook <pkg> list` · **MCP:** `inspector_native_hook({ pkg, action:"list" })`
- Devuelve `{sessionId, hooks:[{id, address, where, dump, hits}]}` (`hits` = disparos acumulados; `dump` = la cadena `--dump` tal como se pidió, p. ej. `x2=>+12:256`, la misma del nombre del evento).

### `native-hook clear` — desenganchar
- **CLI:** `tools/ctl.ps1 native-hook <pkg> clear <id|all>` · **MCP:** `inspector_native_hook({ pkg, action:"clear", id })`
- `DobbyDestroy` restaura el código original de esa ranura (o de todas con `all`) y la libera.
- `clear <id>` solo quita el gancho vivo; `clear all` además borra los guardados para los próximos lanzamientos.

## Pre-armar antes de lanzar

Cada `set` (con o sin sesión viva) queda **guardado por app** y viaja en el archivo de arranque de cada `app-launch` (línea `nhook <módulo>|<loc>|<dump>|<hw>|<maxHits>[|<all>]`; el 6º campo `all` solo aparece cuando se pidió `--all`, así una línea sin él sigue siendo válida), así que el gancho está puesto **antes de que la app use la lib**, incluso si la usa en `onCreate`. Tanto la ruta parcial como `--all` sirven pre-armados: la ruta es estable entre arranques (a diferencia de `0xADDR`) y `--all` no depende de cuál módulo cargó primero. Así se ve la primera llamada (p. ej. el primer `SHA256_Update` del arranque).

```powershell
tools\ctl.ps1 iv <pkg> allow on
tools\ctl.ps1 native-hook <pkg> set libcrypto.so SHA256_Update --dump 'x1:64,x2'   # sin sesión: applied relaunch
tools\ctl.ps1 app-launch <pkg>
tools\ctl.ps1 events <pkg> live --category nhook
```

El agente lo arma en el primero de estos momentos en que encuentra el módulo:

1. **VMInit**: el módulo ya está cargado (libs del sistema que precarga zygote).
2. **Al volver `System.loadLibrary`/`System.load`**, en el mismo hilo de la app: la lib ya está mapeada y su `JNI_OnLoad` ya corrió, pero la app aún no recuperó el control (gancho de retorno en `Runtime.loadLibrary0`/`load0`).
3. **Sondeo** del hilo `inspector-scan` tras cada carga de librerías: cubre las libs que se cargan con `dlopen` desde nativo.

Con un basename suelto y un patrón u offset (`+0x…`), el pre-armado ignora los módulos del sistema (`/system/`, `/apex/`, `/vendor/`, `/product/`, `/system_ext/`) y espera a la lib de la app; para pre-armar un offset en una lib del sistema usa una ruta (`/system/lib64/libX.so`). Con un símbolo no cambia.

Si la lib está a medio mapear (el linker ya la lista, pero la dirección aún no es ejecutable) se reintenta hasta 50 veces. Un error definitivo (ambiguo, sin coincidencias, sin ranura) no se reintenta y queda en el log del agente como `nhook pre-armado … no armado: <motivo>`.

Límites: hace falta «Permitir intervenir» encendido **al lanzar** (si no, lo guardado no viaja); hasta 8 guardados por app y comparten las 8 ranuras con los que se ponen en vivo; no ve el `JNI_OnLoad` de su propia lib; una lib cargada con `dlopen` nativo depende del sondeo y puede perder sus primeras llamadas; `0xADDR` no sirve pre-armado (cambia en cada arranque: usa símbolo, patrón o `+0xOFF`); un módulo, `loc` o `--dump` con `|` queda guardado pero no viaja. Verificado con `tools/e2e-prearm.ps1` (emulador y Redmi: `hits=50` de 50, armado antes del primer uso).

## Dónde salen los disparos

Cada llamada a una función enganchada emite un evento de sesión de categoría **`nhook`** (por el canal de ganchos, igual que cualquier otro `HOOK`), con el id del gancho, los valores de los registros pedidos (hex) y los bytes derefeados (hex). Se consulta con:

- **CLI:** `tools/ctl.ps1 events <pkg> live --category nhook`
- **MCP:** `inspector_events({ pkg, category:"nhook" })`

Además cada disparo va a `logcat` (`LOGI`, etiqueta `inspector`, `nhook#<id> ...`).

## Cómo engancha el modo inline (DobbyInstrument)

El modo inline usa `DobbyInstrument(address, pre_handler)`: Dobby parchea el prólogo de la función con un salto a un puente que guarda el **contexto completo de registros**, llama a nuestro pre-handler (que emite el evento) y luego **reanuda la función ORIGINAL intacta** (instrucciones reubicadas). No hay *fake* ni llamada a un `orig`: la función corre con los registros (incluido `x8`, el retorno de structs grandes), `v0..v7` (float/double) y la pila de argumentos exactamente como los dejó el llamador. Por eso ya sirve para funciones que devuelven `std::string`/structs, reciben `float`/`double` o tienen más de 8 argumentos.

**Registros disponibles** (mismo formato que `--hw`): `x0..x28`, `x29` (fp), `x30` (lr), `x31` = `sp` y `x32` = `pc` (la dirección enganchada). Se vuelcan como `xN=0x…`. El pre-handler solo **lee** el contexto (no modifica registros ni retorno). Los registros de coma flotante `v0..v7` no se vuelcan. En x86_64 el agente compila pero esta función solo se valida en arm64.

**Anti-tamper:** el modo inline sigue **modificando `.text`** de la función; un chequeo de integridad del código lo detecta. Para código que se auto-verifica usa **`--hw`** (breakpoint de hardware, no toca el código).

El pre-handler busca su ranura por la dirección enganchada. Un gancho sobre `malloc`/`write`/`memcpy` que el propio registro dispara no vuelve a emitir (guardia por hilo), y tampoco emite en un hilo que el agente está usando (`inspector_call`, armado de un evento). Ojo con enganchar el **asignador o las copias de libc** (`malloc`, `memmove`, `memcpy`): el gancho funciona (no se reentra), pero el registro del disparo usa el heap; en un hilo recién creado o con mucho tráfico puede tumbar la app de vez en cuando (visto en el Redmi con `memmove`). Para esas funciones prefiere `--hw`, o engancha la función de la app que las llama. `clear` restaura el código (`DobbyDestroy`) y espera a que salgan los hilos que ya estaban dentro del pre-handler antes de liberar la ranura.

## Localización por patrón

`native-hook set` con un patrón: se leen las regiones **ejecutables** del módulo de `/proc/self/maps` (vía `process_vm_readv`, que no provoca `SIGSEGV`) y se busca la secuencia de bytes en cada una. El match debe estar en región ejecutable. Si hay más de `--max-hits` coincidencias no engancha (ambiguo). La lógica de localización (parse de patrón/dirección/símbolo —el símbolo, en `agent/test/elfsym_test.cpp`—, regiones ejecutables del módulo, búsqueda del patrón, deref-spec) es pura y está cubierta por `agent/test/nativehookspec_test.cpp`.

## Varios módulos con el mismo nombre

A veces hay **dos `.so` con el mismo basename** cargados a la vez: el clásico es `libcrypto.so`, uno en `/apex/com.android.conscrypt/lib64/` (el de Android) y otro empaquetado dentro del APK (`/data/app/.../lib/arm64/libcrypto.so`). Con solo el basename, el agente no puede elegir entre los dos ni atraparlos a ambos. Hay dos formas de resolverlo, y **las dos sirven pre-armadas**:

- **Elegir uno por su ruta (selector por ruta).** Pon en `<módulo>` una **ruta parcial con `/`**: se casa como sufijo de la ruta completa del módulo. `conscrypt/lib64/libcrypto.so` (o incluso `com.android.conscrypt/lib64/libcrypto.so`) elige el de conscrypt; `arm64/libcrypto.so` el del APK. Sin `/`, basename exacto, como siempre. La ruta es **estable entre arranques** (a diferencia de `0xADDR`), así que funciona pre-armado. Mira las rutas con `inspector_modules`. El mismo selector vale en `native-find --module`, `native-read` (`ruta/parcial.so+0xOFF`) y `state watch-native`.
- **Atrapar los dos (`--all` / `allModules`).** Si el símbolo, patrón u offset casa en **varios** módulos, `--all` engancha en **todos** (una ranura de las 8 por cada módulo) en vez de rechazar por ambiguo. El `where` de cada disparo dice en qué `.so` cayó (`libcrypto.so+0xOFF`), así distingues cuál se ejecutó. Útil cuando no sabes de antemano cuál usa la app, o quieres ver ambos.

La regla de casado (`moduleMatches`) es pura y está en `agent/test/nativehookspec_test.cpp` (y su gemela Kotlin para `native-read` en `NativeMemTest`).

## Ranuras y permiso

- Hasta **8** ganchos nativos a la vez (ranuras estáticas). *shortcut: máx 8 hooks nativos a la vez; subir `kNhookSlots` si hace falta.*
- `set` está detrás del permiso **«Permitir intervenir»** del paquete (reusa la compuerta de la fase 7: parchea código de la app → es intervención). Actívalo con `iv <pkg> allow on` **y relanza la app** (el permiso se escribe en el arranque; los ganchos guardados solo viajan si está encendido al lanzar). `list`/`clear` no requieren el permiso. El agente lo re-enfuerza (responde "no permitido" sin el permiso), no solo la PC.
- Validaciones: patrón 1..64 B, deref ≤ 8192 B por registro (máx. 4 saltos), ≤ 8 ranuras, la dirección debe caer en una región ejecutable.

## Ejemplo: capturar una clave AES de BoringSSL

El bloque `AESE`/`AESMC` de ARMv8 es idéntico en todo BoringSSL; `x0` lleva el puntero a la clave / las *round keys* al entrar a la rutina de expansión/cifrado. Con el patrón de esa secuencia (localízalo con `native-read`/un desensamblador sobre `libcrypto.so`/`libssl.so`):

```
ctl native-hook <pkg> set libcrypto.so SHA256_Update --dump 'x1:256,x2'   # por nombre: lo que se hashea (datos y largo)
ctl native-hook <pkg> set libcrypto.so <patrón-AESE/AESMC> --dump x0:32
ctl events <pkg> live --category nhook
  → nhook#0 libcrypto.so+0x..: x0=0x7f... =[<32 bytes de la clave en hex>]
```

## Cripto/hash nativo: reconstruir el mensaje y recuperar la clave HMAC

Para una firma hecha **dentro** de un `.so` (no pasa por `MessageDigest`/`Mac` de Java, la captura Java no aplica):

**Caso fácil — BoringSSL (símbolos C exportados).** La clave va directa, sin aritmética:
```
ctl native-hook <pkg> set libcrypto.so HMAC_Init_ex --dump 'x1:64,x2'   # x1=key, x2=keylen
ctl native-hook <pkg> set libcrypto.so SHA256_Update --dump 'x1:8192,x2' # lo que se hashea
```
Es el cross-check del caso difícil.

**Caso difícil — Go/gomobile sin símbolo (`crypto/sha256.block`).** Localiza por instrucción y reconstruye:
```
inspector_native_hook({ pkg, action:"set", module:"libmgXlib.so", insn:"sha256", dump:"x0,x1:8192,x2" })
# …dispara la firma en la app…
inspector_native_hook({ pkg, action:"reconstruct", algo:"hmac-sha256" })
```
`reconstruct` es **post-proceso puro en el cliente** (no toca el dispositivo): lee los eventos `nhook` de la sesión y, por cada contexto `dig` (`x0`):
- **Mensaje:** concatena `p[0 : len & ~63]` de cada llamada en orden de `ts` (`block` consume bloques completos de 64 B y deja el resto en `dig`), localiza el padding de `Sum` (`0x80`, ceros, y los 8 bytes finales = longitud en **bits** big-endian), **verifica** que la longitud cuadra y recorta. Si falta algún tramo (deref capado a 8192 B, recorte `...+N` o `[?]`) devuelve `verifiedLen:false` — **nunca** un mensaje falso.
- **Clave HMAC:** `HMAC = H(key^opad ‖ H(key^ipad ‖ msg))`; el **primer bloque de 64 B** de cada `dig` es `key_padded ^ byte` (ipad `0x36`, opad `0x5c`). XOR del primer bloque interno con `0x36` → la clave (cero-padding a la derecha recortado; si `key>64 B`, es `H(key)`). Cross-check: el bloque externo XOR `0x5c` da la misma clave. Agrupar por `x0` separa interno/externo.

Salida: `{ digests:[{dig, messageHex, messageLen, verifiedLen}], hmac?:{ keyHex, ipadDig, opadDig, crosschecked } }`. Mensajes > 8 KiB se reconstruyen si llegan repartidos en varias llamadas de ≤ 8192 B cada una; una sola llamada con buffer > 8192 B satura el deref de ese evento y sale como `verifiedLen:false` (señal clara, sin basura). Lógica pura en `tools/inspector-cli/lib/hmacreconstruct.js` (tests `test/hmacreconstruct.test.js`, vectores de `node:crypto`) y en `agent/test/nativehookspec_test.cpp` (`isSha256Insn`/`findInsnRoutine`).

**Símbolos Go por `.gopclntab`.** Aunque el `.symtab` ELF esté strippeado, un binario Go conserva el `pclntab` (mapa PC→función del runtime). El agente lo parsea (Go 1.16+; `agent/src/golang_symtab.{h,cpp}`) y el `where` del evento pasa de `libmgXlib.so+0xOFF` a `libmgXlib.so+0xOFF crypto/sha256.block` cuando resuelve (si no, cae a `+0xOFF`). Automático, sin flag.

## Modo breakpoint de hardware (`--hw`)

Observa con un breakpoint de **hardware** (`perf_event_open`) en vez de parchear código: **no modifica `.text`**, así que no lo detecta el chequeo de integridad de las libs anti-tamper (p. ej. `libprotection.so`).

```
ctl native-hook <pkg> set <módulo> <loc> --hw [--dump x1:32]
MCP: inspector_native_hook({..., hw:true})
```

- **Cuándo usarlo:** libs que verifican su propio código (el inline degrada la app).
- **Registros:** captura **x0–x30** (+ sp, pc), igual que el inline (el defecto sin `--dump` son x0–x7).
- **Requisito:** `perf_event_paranoid` bajo: el Inspector le pide al daemon (root) que lo baje a `-1` al poner el gancho, y queda así hasta que el daemon o el Inspector se reinicien.
- **Hilos:** el breakpoint es **por hilo**; se rescanean hilos nuevos cada ~250 ms, así que un hilo recién creado puede perder sus primeros instantes.
- **Solo observa:** no reemplaza la función (no hay «orig») ni altera el flujo.
- **Tope de tasa (control de ruido):** cada ranura emite como mucho **5 eventos/s** (ráfaga de 16), igual que el inline. Un gancho inundado (p. ej. `recvfrom` del live P2P) **tira el exceso antes del deref caro** en vez de ahogar el canal; los `nhook` que ves son una muestra, no todos los paquetes (para contarlos usa el `fd`/`len` del `reconstruct`).
- **Límite de hardware:** hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU). Si no queda ranura el aviso lo dice; quita alguno con `native-hook clear` o `state unwatch`.

### Traza nativa ordenada (orden de ejecución de funciones de un `.so`)

No hay un «Stalker» (recompilación dinámica), pero con `--hw` se obtiene el **orden exacto de unas ~6 funciones (según la CPU)** sin tocar `.text`: pon un gancho `--hw` en la entrada de cada función que te interese (unas 6) y lee los eventos — cada disparo `nhook` trae **timestamp en ns**, así que ordenándolos por tiempo sale la secuencia real de llamadas (+ sus args x0–x30).

```
ctl native-hook <pkg> set libprotection.so <funcA> --hw
ctl native-hook <pkg> set libprotection.so <funcB> --hw   # unas 6, según la CPU
ctl events <pkg> live --category nhook    # ordena por ts → orden de ejecución
```

Para una vista amplia y aproximada de todo el `.so` (sin el límite de 6) haría falta un perfilador por muestreo (`perf` con callchains); no está implementado.

## Captura EN EL RETORNO (`ret`) — leer el buffer de salida de una función

Algunas funciones rellenan un buffer de salida **durante** la llamada y el largo real es el **valor que devuelven** (`w0`): el caso clásico es `int SSL_read(SSL *ssl, void *buf, int num)`, donde el texto plano queda en `buf` **solo al retornar** y `ret` = bytes leídos. Un gancho de entrada no lo ve.

Añade el token **`ret`** al `--dump` (solo con `--hw`): el gancho se arma como **captura-en-retorno**. El agente pone un breakpoint de hardware en la **entrada** (guarda los registros del `--dump` por hilo) y otro en **cada `RET`** de la función (los localiza escaneando el prólogo→RET), donde lee `w0` y **derefea el buffer con los registros guardados en la entrada**, emitiendo `x0=… x1=…=[hex] ret=0x<w0>`.

```
# SSL_write: el claro está en la ENTRADA (x1=buf, x2=num) → basta hw de entrada normal
ctl native-hook <pkg> set <módulo> <SSL_write> --hw --dump 'x0,x1:4096,x2'
# SSL_read: el claro está AL RETORNAR (x1=buf, largo=w0) → token ret (captura-en-retorno)
ctl native-hook <pkg> set <módulo> <SSL_read>  --hw --dump 'x0,x1:4096,ret'
```

- Solo con `--hw` (el inline solo ve la entrada y tocaría `.text`, que el anti-tamper detecta). Sin `--hw` se rechaza.
- `x0` se captura siempre (es el `w0` devuelto en el `RET`). Pon en el `--dump` los registros de **entrada** que quieras (típico `x0,x1:N`); el buffer `x1` se lee **al retornar**.
- **Best-effort (carrera):** el deref lo hace el hilo lector de `perf` **después** de que el hilo de la app siga; si el llamador pisa el buffer enseguida puedes ver datos parciales/pisados. Para la ENTRADA (`SSL_write`) no hay carrera (el buffer está estable). Para datos muy efímeros no hay salida limpia sin tocar `.text`.
- Localiza los `RET` por una heurística (prólogo de la siguiente función corta el escaneo); una función enorme o con muchas salidas puede no cubrirse entera — engancha entonces el `RET` concreto por `0xADDR`.

### Recipe: TLS en claro (request + response) de un BoringSSL estático

Con `SSL_write` (request) + `SSL_read` (response, `ret`) enganchados, `reconstruct algo:"tls"` empareja por conexión (`x0` = `SSL*`) sin tocar el dispositivo:

```
inspector_native_hook({ pkg, action:"set", module:"<mod>", pattern:"<SSL_write>", hw:true, dump:"x0,x1:4096,x2" })
inspector_native_hook({ pkg, action:"set", module:"<mod>", pattern:"<SSL_read>",  hw:true, dump:"x0,x1:4096,ret" })
# …provoca el tráfico en la app…
inspector_native_hook({ pkg, action:"reconstruct", algo:"tls" })
# → { conns:[{ ssl, request:{text,hex,len,complete}, response:{…} }], … }
```

Si el `.so` está en **memoria anónima** (sin módulo con nombre), localiza `SSL_write`/`SSL_read` con `inspector_native_find` (busca en memoria anónima) o un desensamblador y engancha por `0xADDR`.

### Recipe: live P2P / UDP (`sendto` + `recvfrom`) con el peer de cada paquete

Un stream P2P puro va por **UDP** (`sendto` sale, `recvfrom` entra); el *con quién* está en el `sockaddr` que esas llamadas llevan como argumento. ABI arm64: `sendto(fd, buf, len, flags, dest, addrlen)` → `x0`=fd, `x1`=buf, `x2`=len, `x4`=dest (lleno a la **entrada**); `recvfrom(fd, buf, len, flags, src, addrlen)` → `x0`=fd, `x1`=buf, `x4`=src y largo = `ret` (todo lleno **al retornar** → token `ret`, solo `--hw`). Volcá el `sockaddr` con `x4:28` (cubre `sockaddr_in` 16 B y `sockaddr_in6` 28 B).

```
inspector_native_hook({ pkg, action:"set", module:"libc.so", pattern:"sendto",   hw:true, dump:"x0,x1:1024,x2,x4:28" })
inspector_native_hook({ pkg, action:"set", module:"libc.so", pattern:"recvfrom", hw:true, dump:"x0,x1:1024,x4:28,ret" })
# …provoca el tráfico (reproduce el live)…
inspector_native_hook({ pkg, action:"reconstruct", algo:"udp" })
# → { flows:[{ fd, messages:[{ dir:"send"|"recv", peer:"10.0.0.5:18084", len, text, hex, complete }] }], … }
```

`reconstruct algo:"udp"` es **post-proceso puro en el cliente**: agrupa los datagramas por `fd` (`x0`), recorta cada payload a su largo (`x2` en send, `ret` en recv, nunca inventa bytes → `complete:false` si el deref quedó corto) y **decodifica el `sockaddr` de `x4`** a `host:port` (`peer`; `null` si la familia no es `AF_INET`/`AF_INET6` o faltan bytes). Lógica en `tools/inspector-cli/lib/udpreconstruct.js` (tests `test/udpreconstruct.test.js`). Capturar ≠ descifrar: el payload P2P suele ir **cifrado** con clave de contenido propia; esto te da el *quién/cuándo/cuánto* y el *buffer crudo*, no el claro.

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
- Valor de retorno: se devuelve **intacto** (el gancho solo observa). Con el token `ret` del `--dump` (solo `--hw`) se **vuelca** el `w0` devuelto y el buffer de salida al retornar (captura-en-retorno; ver arriba).
- Al desconectar la PC los ganchos **siguen instalados** (como la captura de TLS nativa); quítalos con `native-hook clear`.
