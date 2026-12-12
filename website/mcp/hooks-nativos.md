# Ganchos nativos: native_hook y rastreo de valores

Estas dos herramientas actúan sobre código y memoria nativos (`.so`) del proceso de la app. `inspector_native_hook` engancha **cualquier** función de un `.so` y, en cada llamada, vuelca registros y la memoria que apuntan. `inspector_native_trace_value` sigue un valor en memoria para saber **quién lo lee o escribe**.

Flujo típico:

1. `inspector_modules` (ver [memoria-nativa.md](memoria-nativa.md)) para ver módulos y rutas.
2. `inspector_native_hook {action:"set", …}` sobre la función que te interesa (idealmente antes de lanzar la app).
3. Provoca el tráfico o la acción en la app.
4. Lee los disparos con `inspector_events {category:"nhook"}` (ver [traza-y-estado.md](traza-y-estado.md)) o reconstruye con `action:"reconstruct"`.
5. `inspector_native_hook {action:"clear", id:"all"}` al terminar.

## `inspector_native_hook` — Ganchos nativos arbitrarios

Para qué sirve: cuando quieres ver los argumentos (y los buffers a los que apuntan) de una función nativa: `SSL_write`/`SSL_read`, `sendto`/`recvfrom`, un `SHA256_Update`, una rutina cripto sin símbolo… Los disparos se leen con `inspector_events` y, para TLS, UDP y HMAC, `reconstruct` los convierte en mensajes legibles.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* para `set` (parchea código o arma breakpoints). `list`, `clear` y `reconstruct` no lo exigen. Para que un `set` viaje pre-armado, el permiso debe estar encendido al lanzar. |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí en modo inline (parchea `.text`; una lib anti-tamper puede detectarlo y degradar la app). Con `hw:true` no toca `.text`. |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `action` | enum `set` \| `list` \| `clear` \| `reconstruct` | sí | — | Operación a realizar. Valores: `set`, `list`, `clear`, `reconstruct`. | `"action": "set"` |
| `session` | `"live"` o id numérico | no | la viva o la última guardada | Sesión de la que `reconstruct` lee los eventos `nhook` (solo `reconstruct`). Valores: `"live"`, un id numérico positivo (`12`) o su forma en cadena (`"12"`, hasta 18 dígitos, sin `0` inicial). | `"session": "live"` |
| `module` | string | en `set` | — | Nombre de archivo del `.so` (`libcrypto.so` casa cualquier módulo con ese nombre) o ruta parcial con `/` para desambiguar (`conscrypt/lib64/libcrypto.so`). Patrón `^[A-Za-z0-9_.+/-]{1,128}$`. | `"module": "libcrypto.so"` |
| `pattern` | string | en `set` (o `insn`) | — | Solo `set`. Dónde enganchar: nombre de función exportada, `sym:NOMBRE`, patrón de bytes hex (1..64 B), `0xADDR` o `+0xOFF`. Excluyente con `insn` (indica exactamente uno). Ver [Formas de localizar](#formas-de-localizar). | `"pattern": "SSL_write"` |
| `insn` | enum `sha256` | no | — | Solo `set`, en vez de `pattern` (excluyente). Único valor: `sha256`. Localiza la rutina por su patrón de instrucciones ARMv8 (bloque `crypto/sha256.block` de Go/gomobile, sin símbolo). | `"insn": "sha256"` |
| `algo` | enum `hmac-sha256` \| `tls` \| `udp` | en `reconstruct` | — | Solo `reconstruct` (obligatorio ahí). Valores: `hmac-sha256`, `tls`, `udp`. | `"algo": "tls"` |
| `dump` | string | no | `x0..x7` sin deref | Solo `set`. Lista separada por comas de registros (`x0`..`x30`, `sp`, `pc`) y memoria a leer, con tamaños `:N` de 1..8192 y el token `ret` (solo con `hw:true`). Ver [Sintaxis de dump](#sintaxis-de-dump). | `"dump": "x0,x1:4096,x2"` |
| `maxHits` | integer 1..65535 | no | 1 | Solo `set`. Entero 1..65535 (defecto 1). Si el patrón casa en más de `maxHits` sitios, **no** engancha (ambiguo). | `"maxHits": 4` |
| `hw` | boolean | no | `false` | Solo `set`: breakpoint de hardware (perf) en vez de inline-hook. No modifica `.text`; para libs anti-tamper. | `"hw": true` |
| `allModules` | boolean | no | `false` | Solo `set`: si el símbolo/patrón/offset casa en varios módulos cargados, engancha en todos (una ranura por módulo) en vez de rechazar por ambiguo. | `"allModules": true` |
| `id` | `0`..`7` o `"all"` | en `clear` | — | Solo `clear` (obligatorio ahí). Ranura a quitar: entero `0`..`7` o la cadena `"all"`. | `"id": "all"` |

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `set` | Engancha una función y empieza a emitir eventos `nhook`. Devuelve `{sessionId, id, address, where, category:"nhook", applied:"now"}`. Sin sesión viva no falla: lo guarda y devuelve `applied:"relaunch"` con `id:null` (se arma en el próximo lanzamiento). | `pkg`, `module`, `pattern` o `insn`, `dump`, `maxHits`, `hw`, `allModules` |
| `list` | Lista los ganchos: `{sessionId, hooks:[{id, address, where, dump, hits}]}`. | `pkg` |
| `clear` | Desengancha una ranura o todas. `clear <id>` quita solo el gancho vivo; `clear all` además borra los guardados para próximos lanzamientos. | `pkg`, `id` |
| `reconstruct` | Post-proceso sin tocar el dispositivo: lee los eventos `nhook` de la sesión y arma mensajes completos. | `pkg`, `algo`, `session` |

### Formas de localizar

El campo `pattern` (con `module`) admite:

- **Nombre de función exportada** (`SHA256_Init`, `SSL_write`, `sendto`): se busca en el `.dynsym` del módulo ya cargado; no hace falta `nm`. Si el nombre son solo letras hex (p. ej. `face`), escribe `sym:face`.
- **Patrón de bytes hex** (1..64 bytes, p. ej. `0400001e`): se escanean las regiones ejecutables del módulo.
- **`0xADDR`**: dirección absoluta; debe caer en una región ejecutable. Cambia en cada arranque, así que no sirve pre-armado.
- **`+0xOFF`**: offset sobre la base de carga del módulo (para funciones internas no exportadas).
- **`insn`** (parámetro aparte, `insn:"sha256"`): para primitivas Go/gomobile sin símbolo. Busca una ventana con varias instrucciones `SHA256H`/`H2`/`SU0`/`SU1` y retrocede al prólogo para enganchar la entrada. Úsalo con `dump:"x0,x1:8192,x2"`.

Si el patrón casa en más de `maxHits` sitios, `set` no engancha y responde cuántas coincidencias hay. Si dos módulos tienen el mismo nombre (p. ej. la `libcrypto.so` de conscrypt y la del APK), usa una ruta parcial en `module` o `allModules:true`.

### Sintaxis de dump

`dump` es una lista separada por comas. Sin `dump` se vuelcan `x0..x7` sin deref; con `dump` también se pueden pedir `x8..x30`, `sp` y `pc`.

| Forma | Significado |
|---|---|
| `REG` | Solo el valor del registro (`x0`..`x30`, `sp`, `pc`). |
| `REG:N` | Valor y `N` bytes leídos en la dirección que contiene el registro. |
| `REG+OFF:N` | Lee `N` bytes en `REG+OFF` (offset base, sin deref). |
| `REG[+OFF](->\|=>)+OFF…:N` | Deref encadenado, máx. 4 saltos. Cada salto lee el valor actual y le suma `OFF`. `->` lee 8 bytes (puntero nativo); `=>` lee 4 bytes (referencia comprimida de ART). Se pueden mezclar. `:N` es obligatorio y mayor que 0. |
| `ret` | Solo con `hw:true`: captura en retorno. Los registros se leen a la entrada y `ret` es el valor devuelto (`w0`). |

- `N` va de 1 a 8192 por deref; el evento completo ≤ 16 KiB, con recorte marcado `...+N`.
- `OFF` es `+0xHEX` o `+N` decimal.
- Un salto a memoria no mapeada sale como `=[?]` y no se sigue.
- Ejemplos: `x0:32,x1:16` · `x1+16:32` · `x0+0xc10->+0:256` · `x2=>+12:256` (ref JNI a `byte[]`; verifica el offset en el dispositivo).
- En inline, el deref se resuelve dentro del gancho. Con `hw:true` lo lee un hilo lector de perf después de que el hilo siga, así que puede ver memoria ya cambiada: para datos efímeros usa inline.

### Inline frente a `hw:true`

| | Inline (por defecto) | `hw:true` |
|---|---|---|
| Mecanismo | Parchea el prólogo de la función (Dobby). | Breakpoint de hardware (`perf_event_open`). |
| `.text` | Se modifica: un chequeo de integridad (anti-tamper) lo detecta. | No se toca. |
| Token `ret` | No | Sí |
| Captura | Entrada de la función, deref dentro del gancho. | Entrada o retorno; x0–x30. |
| Límites | 8 ranuras. | Las 8 entradas de la tabla del agente se **comparten** con `inspector_state` en modo `--hw`; la CPU limita aparte: ~6 breakpoints de ejecución en arm64 (y ~4 watchpoints para `state`). |

Con `hw:true`: el breakpoint es por hilo (los hilos nuevos se rescanean cada ~250 ms); cada ranura emite como mucho 5 eventos/s (ráfaga de 16), así que lo que ves es una muestra; hace falta `perf_event_paranoid` bajo (el daemon lo baja). Si no queda ranura el aviso lo dice: libera con `clear` o con `inspector_state` `unwatch`.

### Ejemplos

**Ver lo que se hashea y la clave de un HMAC (BoringSSL, símbolos exportados):**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libcrypto.so", "pattern": "HMAC_Init_ex", "dump": "x1:64,x2" }
```

`x1` es la clave y `x2` su largo. Lee los disparos con `inspector_events {category:"nhook"}`.

**TLS en claro (request y response) de un BoringSSL estático:**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_write", "hw": true, "dump": "x0,x1:4096,x2" }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_read", "hw": true, "dump": "x0,x1:4096,ret" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "tls" }
```

`SSL_write` lleva el claro a la entrada; `SSL_read` solo al retornar (token `ret`). Con la `libssl.so` del sistema basta el símbolo exportado; si la app trae un BoringSSL estático sin símbolos, usa su `0xADDR` o `+0xOFF`. `reconstruct` empareja por conexión (`x0` = `SSL*`) y devuelve `{conns:[{ssl, request, response}]}`.

**UDP / P2P con el peer de cada paquete (`sendto` + `recvfrom`):**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "sendto", "hw": true, "dump": "x0,x1:1024,x2,x4:28" }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "recvfrom", "hw": true, "dump": "x0,x1:1024,x4:28,ret" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "udp" }
```

`x4:28` cubre `sockaddr_in` y `sockaddr_in6`. `reconstruct` agrupa por `fd` y devuelve `{flows:[{fd, messages:[{dir, peer, len, text, …}]}]}`, con `peer` como `host:port` (`null` si la familia no es IPv4/IPv6). El payload P2P suele ir cifrado: obtienes quién/cuándo/cuánto y el buffer crudo.

**Firma HMAC-SHA256 dentro de un `.so` Go sin símbolo:**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libnative.so", "insn": "sha256", "dump": "x0,x1:8192,x2" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "hmac-sha256" }
```

`x0` es el estado (`dig`, sirve para agrupar), `x1` el buffer y `x2` su largo. `reconstruct` devuelve `{digests:[{dig, messageHex, messageLen, verifiedLen}], hmac?:{keyHex, ipadDig, opadDig, crosschecked}}`: concatena los bloques de cada contexto, recorta el padding verificando la longitud y recupera la clave con el XOR del primer bloque.

**Listar y limpiar:**

```json
{ "pkg": "com.example.app", "action": "list" }
```

```json
{ "pkg": "com.example.app", "action": "clear", "id": "all" }
```

### Notas y límites

- Los disparos salen por [inspector_events](traza-y-estado.md) con `category:"nhook"` (el nombre del evento incluye `nhook#N` y el dump pedido). Cada disparo va también a `logcat`.
- Hasta **8** ganchos a la vez; los guardados para pre-armar comparten esas ranuras.
- **Pre-armado:** un `set` sin sesión viva queda guardado por app y viaja en el siguiente lanzamiento, de modo que el gancho está puesto antes de que la app use la lib. Requiere *Permitir intervenir* encendido al lanzar. Un `0xADDR` no sirve pre-armado; usa símbolo, patrón o `+0xOFF`. Con basename suelto y patrón u offset, ignora los módulos del sistema.
- **Engancha la entrada de la función**, no a mitad: un patrón a mitad de función puede caer junto a un salto relativo y corromper el flujo al reubicarlo (crash).
- **Anti-tamper:** si la app se degrada tras un gancho inline, usa `hw:true`; si ya pusiste uno inline, `clear` y relanza.
- Enganchar `malloc`/`memcpy`/`memmove` en inline puede tumbar la app de vez en cuando; prefiere `hw:true` o la función de la app que los llama.
- `ret` sin `hw:true` se rechaza. La captura en retorno es best-effort (el deref ocurre después de que el hilo sigue); localiza los `RET` por heurística, y una función enorme puede no cubrirse entera (engancha el `RET` concreto por `0xADDR`).
- `reconstruct` nunca inventa bytes: `verifiedLen:false` (HMAC) o `complete:false` (UDP/TLS) indican que faltó algún tramo (deref recortado, `...+N` o `[?]`). Una sola llamada con buffer > 8192 B satura el deref.
- Si la lib está en memoria anónima (sin módulo con nombre), localiza las funciones con [inspector_native_find](memoria-nativa.md) y engancha por `0xADDR`.
- Para orden de ejecución de ~6 funciones: ganchos `hw:true` en cada entrada y ordena los eventos por `ts`.
- Los ganchos siguen instalados al desconectar la PC; quítalos con `clear`.
- Relacionadas: [memoria-nativa.md](memoria-nativa.md) (`inspector_modules`, `inspector_native_find`), [hwbp.md](hwbp.md), [traza-y-estado.md](traza-y-estado.md).
- Manual completo: [docs/hooks-nativos.md](https://github.com/lordmacu/app-inspector/blob/main/docs/hooks-nativos.md).

## `inspector_native_trace_value` — Rastrear quién lee/escribe un valor en memoria

Para qué sirve: cuando conoces un valor (una clave, un secreto derivado) en memoria nativa y quieres saber qué código lo toca. Localiza el valor y arma un watchpoint de lectura/escritura sobre él; el `pc` de cada acceso apunta al consumidor.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No, salvo con `stop:true`, que congela el proceso hasta `inspector_native_hwbp_resume` |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer 1..4194304 | sí | — | Pid del proceso (`inspector_modules procs:true` lo lista). | `"pid": 12345` |
| `value` | string hex (≤ 256 caracteres, pares de dígitos) | uno de `value`/`address` | — | Bytes a localizar; se busca con `native_find` y se toma el **primer** match. | `"value": "a869c8b4e1f0a3d2"` |
| `address` | string `0xADDR` | uno de `value`/`address` | — | string `0xADDR` (1 a 16 dígitos hex). Uno de `value`/`address`. Dirección absoluta del valor, en vez de buscarlo. | `"address": "0x7a12345678"` |
| `module` | string | no | — | Acota la búsqueda de `value` a un módulo (basename o ruta parcial; patrón `^[A-Za-z0-9_.+/-]{1,128}$`). | `"module": "libnative.so"` |
| `len` | `1`, `2`, `4` u `8` | no | 8 | Ancho vigilado en bytes. | `"len": 8` |
| `count` | integer 1..64 | no | 4 | Accesos a juntar. | `"count": 4` |
| `timeoutMs` | integer 1..600000 | no | 60000 | Espera máxima en ms. | `"timeoutMs": 60000` |
| `stop` | boolean | no | — | Congela el proceso (SIGSTOP) en el primer acceso; reanuda con `inspector_native_hwbp_resume`. | `"stop": true` |
| `stack` | integer 1..64 | no | — | Añade la pila nativa (frame-pointer, best-effort) de cada acceso, como `stack:["0x…"]`; resuélvela con `inspector_modules`. | `"stack": 8` |

### Ejemplos

**Quién toca una dirección conocida:**

```json
{ "pkg": "com.example.app", "pid": 4321, "address": "0x7a12345678", "len": 8 }
```

**Buscar el valor por sus bytes y congelar en el primer acceso, con pila:**

```json
{ "pkg": "com.example.app", "pid": 4321, "value": "a869c8b4e1f0a3d2", "module": "libnative.so", "count": 2, "stop": true, "stack": 8 }
```

Devuelve `{address, token, matches}`. Después consulta los accesos con `inspector_native_hwbp_poll {token}` (ver [hwbp.md](hwbp.md)): el `pc` de cada sample es quien lee o escribe el valor.

### Notas y límites

- Necesita `value` o `address`; sin ninguno responde error de uso. Si `value` no aparece, devuelve `address:null`, `token:null`, `matches:0` y una nota.
- Con `value` toma solo el primer match; `matches` dice cuántos hubo (hasta 8 buscados). Acota con `module` si es ambiguo.
- Compone `inspector_native_find` + `inspector_native_hwbp_watch` (tipo `rw`, siguiendo hilos nuevos). Ver [memoria-nativa.md](memoria-nativa.md) y [hwbp.md](hwbp.md).
- Arma el watchpoint **antes** de que el valor se lea: para datos que nacen y se consumen en microsegundos puede llegar tarde.
- Con `stop:true`, `inspector_native_hwbp_stop` también reanuda el proceso: lee el estado antes de detenerlo.
