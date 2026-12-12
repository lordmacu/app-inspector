# ctl: memoria nativa, ganchos nativos y hwbp

Comandos de `ctl` para mirar el código y la memoria nativos (`.so`) de la app: listar módulos, leer y buscar bytes, enganchar funciones, poner breakpoints de hardware sin agente y bajar capturas de red o regiones de memoria. Todos se invocan desde Windows con `tools\ctl.ps1 <comando> …` (ver la [portada del CLI](index.md)).

Conceptos comunes:

- **Direcciones.** Siempre en hexadecimal con prefijo `0x`, o `módulo+0xOFF`. El `<módulo>` es el nombre de archivo (`libfoo.so`) o una **ruta parcial con `/`** (`conscrypt/lib64/libcrypto.so`) que casa por sufijo de la ruta completa y desambigua dos módulos con el mismo nombre.
- **`--pid N`.** Lee o vigila **otro proceso de la app** vía root, sin agente ni sesión (rango 1..4194304). En `modules`, `native-read` y `native-find` es opcional: sin él se consulta el proceso del agente y hace falta sesión viva. `native-hwbp*` (salvo `poll`/`stop`), `pcap` no, y `pdump` lo exigen. El pid sale de `modules <pkg> --procs`.
- **Validación.** `ctl` solo reenvía la línea al socket de la app (espera hasta 90 s); la sintaxis, los flags y los rangos los valida el servidor. Un flag desconocido, repetido o sin valor da error de uso.
- **Argumentos permitidos.** `tools\ctl.ps1` solo deja pasar `A-Z a-z 0-9 _ . : / = , @ % + $ [ ] -`; no admite espacios, `>`, comillas ni `*`.
- Conceptos de fondo en la referencia del MCP: [memoria nativa](../mcp/memoria-nativa.md), [ganchos nativos](../mcp/hooks-nativos.md) y [hwbp](../mcp/hwbp.md).

## `ctl modules` — Módulos, procesos y regiones de memoria

Para qué sirve: lista los `.so` cargados (con su base y tamaño, para resolver `módulo+offset`), los procesos de la app (para obtener un `pid`) o las regiones de memoria de un proceso.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 modules <pkg> [--pid N \| --procs]` · `tools\ctl.ps1 modules <pkg> --pid N --regions [--all] [--from 0xA] [--to 0xB]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_modules`](../mcp/memoria-nativa.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (habilitada). | `com.example.app` |
| `--pid N` | no | proceso del agente | Pid de otro proceso de la app (1..4194304), vía root y sin sesión. Sin `--pid` ni `--procs` se listan los módulos del proceso del agente (exige sesión viva). Excluyente con `--procs`. | `--pid 12345` |
| `--procs` | no | — | Lista los procesos de la app como `{pid, ppid, name, main}` en vez de módulos. Excluyente con `--pid` y `--regions`. | `--procs` |
| `--regions` | no | — | Con `--pid`: lista regiones `{address, size, perms, label}` (incluye heap anónimo). Exige `--pid`. | `--regions` |
| `--all` | no | solo escribibles | Con `--regions`: incluye todas las regiones, no solo las escribibles. | `--all` |
| `--from 0xA` | no | 0 | Con `--regions`: dirección inicial; reanuda con el `nextFrom` de la respuesta. | `--from 0x7a00000000` |
| `--to 0xB` | no | sin tope | Con `--regions`: dirección final (exclusiva); debe ser mayor que `--from`. | `--to 0x7a40000000` |

### Ejemplos

```powershell
tools\ctl.ps1 modules com.example.app --procs
tools\ctl.ps1 modules com.example.app --pid 12345
tools\ctl.ps1 modules com.example.app --pid 12345 --regions --all --from 0x7a00000000
```

La primera lista los procesos y su `pid`; la segunda, los módulos `{name, base, size, path}` de ese proceso; la tercera, regiones con `address`, `size`, `perms` y `label`. Si la respuesta de regiones viene `truncated`, repite con `--from` = `nextFrom`.

### Notas y límites

- `--all`, `--from` y `--to` fuera de `--regions` se rechazan (no se ignoran); `--regions` exige `--pid`; `--procs` y `--pid` son excluyentes.
- Las regiones salen en páginas de hasta 200 (según el manual).
- Siguiente paso: [`ctl native-read`](#ctl-native-read-leer-memoria-nativa), [`ctl native-find`](#ctl-native-find-buscar-bytes-o-texto-en-memoria-nativa), [`ctl native-hwbp`](#ctl-native-hwbp-breakpoint-de-hardware-sin-agente).

## `ctl native-read` — Leer memoria nativa

Para qué sirve: lee bytes crudos de la memoria nativa de un proceso de la app para ver una estructura, una constante o un buffer.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-read <pkg> <módulo+0xOFF \| 0xADDR> <len> [--pid N] [--b64]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_read`](../mcp/memoria-nativa.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<módulo+0xOFF \| 0xADDR>` | sí | — | `libfoo.so+0x1a2c` (relativo a la base; el módulo admite ruta parcial con `/`) o dirección absoluta `0xADDR` (1 a 16 dígitos hex). | `libfoo.so+0x1a2c` |
| `<len>` | sí | — | Bytes a leer, entero 1..65536. | `64` |
| `--pid N` | no | proceso del agente | Otro proceso de la app, vía root y sin sesión. Sin él se lee el proceso del agente (exige sesión viva). | `--pid 12345` |
| `--b64` | no | — | La salida trae solo `{address, length, b64}` (sin hex ni ascii). | `--b64` |

### Ejemplos

```powershell
tools\ctl.ps1 native-read com.example.app libfoo.so+0x1a2c 64 --pid 12345
tools\ctl.ps1 native-read com.example.app 0x7f12345000 4096 --pid 12345 --b64
```

La primera devuelve `{address, module, hex, ascii}`; `module` indica en qué `módulo+offset` cayó la lectura. La segunda, los bytes en base64.

### Notas y límites

- El tope del CLI es 64 KiB por lectura (el MCP limita a 4096). Para regiones enormes usa [`ctl pdump`](#ctl-pdump-volcar-una-region-de-memoria-a-archivo).
- Solo lee si todo el rango cae en memoria mapeada y legible; si no, responde error.
- La dirección se normaliza sin la etiqueta TBI/MTE del byte alto.

## `ctl native-find` — Buscar bytes o texto en memoria nativa

Para qué sirve: busca un patrón (hex o texto) en las regiones legibles y devuelve la dirección de cada coincidencia con unos 16 B de contexto por lado. Sirve para hallar claves, cadenas o cabeceras en memoria.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-find <pkg> <patrón> [--text] [--module <lib.so>] [--max n] [--from 0xA] [--to 0xB] [--after 0xC] [--pid N]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_find`](../mcp/memoria-nativa.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<patrón>` | sí | — | Hex en pares de dígitos (con o sin `0x`; 1..256 bytes). Con `--text`, el texto (hasta 128 caracteres; `ctl.ps1` lo codifica `%XX`). | `deadbeef` |
| `--text` | no | — | El patrón es texto UTF-8. `tools\ctl.ps1` lo codifica `%XX` por ti: escríbelo normal, con espacios o acentos (un `%XX` ya puesto se codifica otra vez). | `--text` |
| `--module <lib.so>` | no | todo | Acota al módulo (mucho más rápido); admite ruta parcial con `/`. | `--module libfoo.so` |
| `--max n` | no | 100 | Máximo de coincidencias, 1..200 (un valor fuera de rango se recorta). | `--max 50` |
| `--from 0xA` | no | 0 | Escanea solo desde esa dirección. | `--from 0x7a00000000` |
| `--to 0xB` | no | sin tope | Dirección final (exclusiva); `0` explícito o menor/igual que `--from`/`--after` se rechaza. | `--to 0x7a40000000` |
| `--after 0xC` | no | 0 | Reanuda: pasa el `scannedTo` de la respuesta anterior. | `--after 0x7a40000000` |
| `--pid N` | no | proceso del agente | Busca en otro proceso de la app, vía root y sin sesión. Sin él, usa el agente (sesión viva). | `--pid 12345` |

### Ejemplos

```powershell
tools\ctl.ps1 native-find com.example.app deadbeef --module libfoo.so --pid 12345
tools\ctl.ps1 native-find com.example.app api_key --text --module libfoo.so --pid 12345
tools\ctl.ps1 native-find com.example.app deadbeef --pid 12345 --after 0x7a40000000
```

La respuesta trae `{truncated, scannedBytes, scannedTo, hits:[{module, address, patternOffset, hex, ascii}]}`. Con `truncated:true`, repite con `--after` = `scannedTo`.

### Notas y límites

- Límites por llamada (según el manual): 512 MiB escaneados, 15 s y `--max` coincidencias; al alcanzar uno, `truncated:true`.
- Un patrón inválido responde «Patrón inválido: hex en pares de dígitos (1..256 bytes) o --text con texto %XX».
- Otras copias transitorias del patrón (buffers de recepción) pueden aparecer como coincidencias.

## `ctl native-hook` — Ganchos nativos arbitrarios

Para qué sirve: engancha **cualquier** función de un `.so` y vuelca registros y la memoria a la que apuntan en cada llamada (inline-hook, o breakpoint de hardware con `--hw`). Los disparos salen con `ctl events <pkg> <sesión|live> --category nhook` (ver [observar](ctl-observar.md)).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hook <pkg> set <módulo> <loc> [--dump <spec>] [--max-hits n] [--hw] [--all]` · `tools\ctl.ps1 native-hook <pkg> list` · `tools\ctl.ps1 native-hook <pkg> clear <id\|all>` |
| **Permiso** | `set`: *Permitir intervenir* · `list`, `clear`: ninguno |
| **Equivalente MCP** | [`inspector_native_hook`](../mcp/hooks-nativos.md) |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| `set` | Engancha una función. Con sesión viva se arma ya (devuelve `id`, `address`, `where`); sin sesión no falla: queda guardado y se arma en el próximo lanzamiento (`applied:"relaunch"`, `id:null`). | `native-hook <pkg> set <módulo> <loc> [flags]` |
| `list` | Lista los ganchos vivos: `{sessionId, hooks:[{id, address, where, dump, hits}]}`. | `native-hook <pkg> list` |
| `clear` | Quita un gancho vivo por `id` (0..7) o todos con `all` (esto además borra los guardados para próximos lanzamientos). | `native-hook <pkg> clear <id\|all>` |
| `reconstruct` | **No existe en `ctl`.** Armar mensajes (HMAC, TLS en claro, UDP) desde los eventos `nhook` solo está en el MCP: [`inspector_native_hook` con `action:"reconstruct"`](../mcp/hooks-nativos.md). | — |

### Argumentos y opciones (`set`)

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<módulo>` | sí | — | Nombre del `.so` (`libcrypto.so`) o ruta parcial con `/`. Patrón `^[A-Za-z0-9_.+/-]{1,128}$`. | `libcrypto.so` |
| `<loc>` | sí | — | Dónde enganchar; ver la tabla siguiente. | `SSL_write` |
| `--dump <spec>` | no | `x0..x7` sin deref | Registros y memoria a volcar; ver la gramática más abajo. | `--dump x0,x1:4096,x2` |
| `--max-hits n` | no | 1 | Entero 1..65535 (se recorta). Si el patrón casa en más de `n` sitios, **no** engancha (ambiguo). | `--max-hits 2` |
| `--hw` | no | inline | Breakpoint de hardware (`perf`) en lugar de inline-hook: no modifica `.text`, invisible a un chequeo de integridad anti-tamper. | `--hw` |
| `--all` | no | — | Si el símbolo/patrón/offset casa en varios módulos cargados, engancha en todos (una ranura por módulo) en vez de rechazar por ambiguo; el `where` de cada disparo dice en qué `.so` cayó. | `--all` |

### Formas de `<loc>`

`<loc>` debe cumplir el regex `HOOK_LOC` del servidor:

| Forma | Significado |
|---|---|
| `NOMBRE` | Función exportada por el módulo (`SHA256_Init`, `SSL_write`, `sendto`). Debe empezar por letra o `_` y admite letras, dígitos, `_` y `.` (hasta 255 caracteres). |
| `sym:NOMBRE` | Igual, con prefijo explícito; necesario si el nombre son solo letras hex (p. ej. `sym:face`, que sin prefijo se leería como patrón de bytes). |
| `aabbccdd…` | Patrón de bytes en hex (2 a 128 dígitos = 1..64 bytes); se busca en las regiones ejecutables del módulo. |
| `0xADDR` | Dirección absoluta (1 a 16 dígitos hex); debe caer en una región ejecutable. Cambia en cada arranque: no sirve pre-armado. |
| `+0xOFF` (o `+OFF` hex) | Offset sobre la base de carga del módulo, para funciones internas no exportadas. |
| `insn:FAMILIA` | Localiza la rutina por su patrón de instrucciones (minúsculas y dígitos, hasta 32 caracteres, p. ej. `insn:sha256` para el bloque SHA-256 de Go/gomobile sin símbolo). Úsalo con `--dump x0,x1:8192,x2`. |

### Gramática de `--dump`

Lista separada por comas de elementos (`x0..x30`, `sp`, `pc`):

| Forma | Significado |
|---|---|
| `REG` | Solo el valor del registro. |
| `REG:N` | Valor y `N` bytes leídos en la dirección que contiene el registro. |
| `REG+OFF:N` | `N` bytes en `REG+OFF` (sin deref). |
| `REG[+OFF](->\|=>)+OFF…:N` | Deref encadenado, hasta 4 saltos: `->` lee 8 B (puntero nativo), `=>` lee 4 B (referencia comprimida de ART). `:N` es obligatorio y mayor que 0. Ej.: `x0+0xc10->+0:256`, `x2=>+12:256`. |
| `ret` | Solo con `--hw`: captura en retorno. Los registros se leen a la entrada y `ret` es el valor devuelto (`w0`); p. ej. `--dump x0,x1:4096,ret` para `SSL_read`. |

`OFF` es `+0xHEX` o `+N` decimal. Cada `N` va hasta 8192 B (el servidor admite 1 a 4 dígitos y el agente aplica el tope); el evento completo ≤ 16 KiB, con recorte `...+N`.

**Cómo viaja en PowerShell.** `tools\ctl.ps1` codifica `%XX` el valor de `--dump` (porque `->` sería una redirección y `=` ensucia el `sh`) y `InspectorCtl` lo decodifica y lo vuelve a validar contra la gramática; si no cuadra, responde `err el valor de --dump no es válido (usa x0:32,x0+0xc10->+0:256,x2=>+12:16)`. No hace falta que lo codifiques tú; **sí** cítalo en PowerShell si lleva `->` o `>`: `--dump 'x0+0xc10->+0:256'`.

### Ejemplos

```powershell
# clave y largo de un HMAC (BoringSSL, símbolo exportado)
tools\ctl.ps1 native-hook com.example.app set libcrypto.so HMAC_Init_ex --dump x1:64,x2

# TLS en claro con breakpoint de hardware (no toca .text); SSL_read solo tiene el claro al retornar
tools\ctl.ps1 native-hook com.example.app set libssl.so SSL_write --hw --dump x0,x1:4096,x2
tools\ctl.ps1 native-hook com.example.app set libssl.so SSL_read --hw --dump x0,x1:4096,ret

# función interna sin símbolo, por offset, en todos los módulos que casen
tools\ctl.ps1 native-hook com.example.app set libfoo.so +0x1a2c --all --dump x0:32

# primitiva Go sin símbolo
tools\ctl.ps1 native-hook com.example.app set libgojni.so insn:sha256 --dump x0,x1:8192,x2

tools\ctl.ps1 native-hook com.example.app list
tools\ctl.ps1 native-hook com.example.app clear all
```

Lee los disparos con `tools\ctl.ps1 events com.example.app live --category nhook`.

### Notas y límites

- `set` sin «Permitir intervenir» responde «Esta app no tiene permiso de intervenir: actívalo con `iv <pkg> allow on` y relánzala». Enciéndelo con [`ctl iv allow`](ctl-intervenir.md).
- **Pre-armado.** Los `set` quedan guardados por app (máximo 8; al pasar el tope responde que quites uno con `clear`) y se arman en cada `app-launch` antes de que la app use la lib. `clear <id>` solo quita el gancho vivo; `clear all` también borra los guardados.
- **Solo ranuras vivas.** `clear <id>` y `list` necesitan sesión viva (usan el agente); `clear all` funciona sin sesión y devuelve `{sessionId:null, cleared:0}`.
- **Hardware.** Con `--hw`, la tabla del agente tiene 8 entradas compartidas con `state … --hw`; la CPU limita aparte (~6 breakpoints de ejecución en arm64). Con `--hw` el breakpoint es por hilo y cada ranura emite como mucho 5 eventos/s (ráfaga de 16): lo que ves es una muestra; para datos efímeros usa inline.
- El modo inline parchea `.text`: una lib anti-tamper puede detectarlo; con `--hw` no.
- Módulo, `<loc>` y `--dump` no pueden llevar tabulador ni saltos de línea.
- Detalle y trampas en [hooks-nativos.md](https://github.com/lordmacu/app-inspector/blob/main/docs/hooks-nativos.md).

## `ctl native-hwbp` — Breakpoint de hardware sin agente

Para qué sirve: pone un breakpoint de hardware (ejecución, lectura o escritura) en una dirección absoluta de **otro proceso** de la app y devuelve de forma síncrona los registros de los primeros hits. No inyecta agente, no necesita sesión y no usa `ptrace`, así que no cambia `TracerPid`. Típico para sacar claves: pones el bp en la función KDF o de cifrado y lees los punteros de sus argumentos.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hwbp <pkg> <0xADDR> --pid N [--type x\|w\|rw] [--count n] [--timeout ms] [--len n] [--deref spec] [--ret] [--filter spec] [--chain spec] [--stack n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_hwbp`](../mcp/hwbp.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<0xADDR>` | sí | — | Dirección absoluta (base del módulo + offset; la base sale de [`ctl modules`](#ctl-modules-modulos-procesos-y-regiones-de-memoria)). | `0x7a1b2c3d40` |
| `--pid N` | sí | — | Pid de otro proceso de la app. Sin él: «native-hwbp exige --pid». | `--pid 12345` |
| `--type x\|w\|rw` | no | `x` | Ejecución, escritura o lectura/escritura. | `--type w` |
| `--count n` | no | 1 | Hits a juntar (de cualquier hilo), 1..64. Fuera de rango se rechaza. | `--count 3` |
| `--timeout ms` | no | 5000 | Espera máxima en ms, 1..30000. La llamada bloquea hasta entonces. | `--timeout 10000` |
| `--len n` | no | 4 | Largo vigilado: 1, 2, 4 u 8 bytes. Para `x` usa 4. | `--len 8` |
| `--deref spec` | no | — | `reg:off:len[,…]` (hasta 16 entradas): `reg` = `x0..x30`/`sp`/`pc`, `off` hex con signo, `len` 1..256. Vuelca esa memoria en cada hit. **Chase:** `reg:off:8@off2:len2` lee un puntero en `reg+off` y luego `len2` bytes desde `*ptr+off2` (p. ej. `x0:0x10:8@0:64` para una `std::string` larga). | `--deref x0:0:32,sp:0:16` |
| `--ret` | no | — | Añade un sample al **retornar** la función: `x[]` trae los registros de retorno (`x0` = valor devuelto), pero `--deref` usa los registros de la **entrada**, así vuelca el buffer de salida ya relleno. | `--ret` |
| `--filter spec` | no | — | `src:cmp:hexval[,…]` (AND; solo letras, dígitos, `:` y `,`, hasta 256 caracteres). `src` = registro o `dK` (K-ésimo `--deref`); `cmp` de registro: `eq ne lt le gt ge mask`; de deref: `pre` (prefijo) o `has` (contiene). Solo cuenta y emite el hit si pasan todos. | `--filter x2:eq:20` |
| `--chain spec` | no | — | `reg:off:chase:off2:wtype:wlen:oneshot` (hasta 128 caracteres de `A-Za-z0-9:_-`). Al primer hit base que pasa el filtro arma un watchpoint en el objetivo calculado; ver el MCP. | `--chain x0:0:0:0:w:8:1` |
| `--stack n` | no | 0 | Pila nativa por frame-pointer, 1..64 (se recorta a 0..64): añade `stack:["0x..",…]` con las direcciones de retorno de los llamadores. | `--stack 8` |

### Ejemplos

```powershell
# quién llama a una función y con qué argumentos (3 hits)
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --count 3 --timeout 10000

# argumento de una función de cifrado (clave de 32 bytes en x0)
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --deref x0:0:32,sp:0:16

# el claro de un SSL_read al retornar
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --ret --deref x1:0:256 --count 2

# quién escribe una dirección de datos, con pila de llamadores
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c9000 --pid 12345 --type w --len 8 --stack 8
```

Devuelve `{pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], hits, timedout, alive}`. Si `opened` es 0 no se pudo poner el bp y `errno` dice por qué (no es un error del comando).

### Notas y límites

- **Best-effort.** `perf` no detiene el hilo en el instante del hit: registros y `deref` se leen un instante después y la memoria puede haber cambiado. Fiable para estado persistente, no para buffers efímeros de pila.
- `--ret` arma un bp por cada dirección de retorno distinta; con muchos call-sites se llena el banco de bps HW y la respuesta trae `"retBankFull":true`.
- `--stack` exige frame pointers; funciona mejor con un bp `x` en la entrada de la función.
- Para esperas largas o para no bloquear, usa [`ctl native-hwbp-watch`](#ctl-native-hwbp-watch-breakpoint-de-hardware-persistente).
- Los flags `--filter`, `--chain` y `--stack` existen en el parser pero `docs/cli-referencia.md` aún no los lista.

## `ctl native-hwbp-watch` — Breakpoint de hardware persistente

Para qué sirve: lo mismo que `native-hwbp`, pero desatendido: corre en segundo plano en el daemon (hasta 10 minutos) y devuelve enseguida un `{token}` que se consulta con [`native-hwbp-poll`](#ctl-native-hwbp-poll-consultar-un-hwbp-persistente). Úsalo cuando la función se ejecuta cuando tú actúas en la app, o para congelar el proceso en el primer hit.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hwbp-watch <pkg> <0xADDR> --pid N [flags de native-hwbp] [--follow-threads] [--stop]` |
| **Permiso** | Ninguno; con `--stop` (congela el proceso) exige *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_native_hwbp_watch`](../mcp/hwbp.md) |

### Argumentos y opciones

Acepta los mismos argumentos y flags que [`ctl native-hwbp`](#ctl-native-hwbp-breakpoint-de-hardware-sin-agente) (`--pid` obligatorio, `--type`, `--count`, `--len`, `--deref`, `--ret`, `--filter`, `--chain`, `--stack`) con estas diferencias y añadidos:

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `--timeout ms` | no | 5000 | Aquí el rango es 1..600000 (10 min). | `--timeout 120000` |
| `--follow-threads` | no | — | Re-arma el bp sobre los hilos que nazcan después (cada ~40 ms). `perf` es por hilo: imprescindible para cripto que corre en un hilo creado al conectar (p. ej. el ECDH del handshake). | `--follow-threads` |
| `--stop` | no | — | Congela el proceso (`SIGSTOP`) en el primer hit contado, para inspeccionarlo estable. Se reanuda con [`ctl native-hwbp-resume`](#ctl-native-hwbp-resume-reanudar-un-proceso-congelado). No usa ptrace. | `--stop` |

### Ejemplos

```powershell
# ECDH de un hilo que nace al conectar; abre la conexión en la app y consulta con poll
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --follow-threads --timeout 120000 --deref x1:0:32

# solo los hits con longitud 32 (x2 = 0x20)
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --count 5 --timeout 60000 --deref x1:0:16 --filter x2:eq:20

# congelar el proceso en el primer hit
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --stop --timeout 60000
```

Devuelve `{token}` (forma `<n>:hwbp-<n>.ndjson`). Guarda el token: lo piden `poll` y `stop`.

### Notas y límites

- `--stop` es best-effort: el `SIGSTOP` cae µs a ms después del hit; sirve para estado persistente (heap, estructuras vivas), no para un buffer efímero de pila.
- `--chain`: el watchpoint se arma unos ms después del hit (perf es asíncrono); no sirve si la escritura ocurre µs después del ancla.
- Sin «Permitir intervenir», `--stop` responde con el error de permiso; sin `--stop` no hace falta.
- Termina siempre con [`native-hwbp-stop`](#ctl-native-hwbp-stop-detener-un-hwbp-persistente).

## `ctl native-hwbp-poll` — Consultar un hwbp persistente

Para qué sirve: lee lo capturado hasta ahora por un `native-hwbp-watch`, sin detenerlo.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hwbp-poll <pkg> --token t` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_hwbp_poll`](../mcp/hwbp.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--token t` | sí | — | Token devuelto por `native-hwbp-watch`. | `--token 123:hwbp-456.ndjson` |

### Ejemplos

```powershell
tools\ctl.ps1 native-hwbp-poll com.example.app --token 123:hwbp-456.ndjson
```

Devuelve `{done, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], retBankFull?}`. `done:true` indica que terminó (se juntaron `--count` hits o venció el timeout). Puedes repetir la consulta: `samples` es **acumulado**.

### Notas y límites

- `retBankFull:true` (al terminar) significa que con `--ret` faltaron samples porque se llenó el banco de bps HW.
- El `pc` de cada sample es la instrucción que disparó el bp; resuélvelo a módulo+offset con [`ctl modules`](#ctl-modules-modulos-procesos-y-regiones-de-memoria).

## `ctl native-hwbp-stop` — Detener un hwbp persistente

Para qué sirve: para el breakpoint persistente y borra su archivo de captura en el dispositivo. Haz siempre este paso al terminar.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hwbp-stop <pkg> --token t` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_hwbp_stop`](../mcp/hwbp.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--token t` | sí | — | Token de `native-hwbp-watch`. | `--token 123:hwbp-456.ndjson` |

### Ejemplos

```powershell
tools\ctl.ps1 native-hwbp-stop com.example.app --token 123:hwbp-456.ndjson
```

Devuelve `{stopped:true}`.

### Notas y límites

- Si el watch congeló el proceso (`--stop`), `native-hwbp-stop` **también lo reanuda** (`SIGCONT`) para no dejar la app colgada hasta un ANR. Lee el heap y el estado **antes** de llamarlo; para mantenerlo congelado, no lo llames y usa `native-hwbp-resume` cuando termines.
- No exige «Permitir intervenir» aunque pueda reanudar un proceso.

## `ctl native-hwbp-resume` — Reanudar un proceso congelado

Para qué sirve: reanuda (`SIGCONT`) el proceso que un `native-hwbp-watch --stop` dejó congelado, una vez que leíste el estado estable.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 native-hwbp-resume <pkg> --pid N` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_native_hwbp_resume`](../mcp/hwbp.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--pid N` | sí | — | Pid del proceso congelado (1..4194304). Sin él: «native-hwbp-resume exige --pid». | `--pid 12345` |

### Ejemplos

```powershell
tools\ctl.ps1 native-hwbp-resume com.example.app --pid 12345
```

Devuelve `{resumed:true}`.

### Notas y límites

- Se identifica por `--pid`, no por token.
- Tras reanudar, llama a [`ctl native-hwbp-stop`](#ctl-native-hwbp-stop-detener-un-hwbp-persistente) con el token para limpiar el archivo del watch.

## `ctl pcap` — Captura de red a archivo

Para qué sirve: captura paquetes del dispositivo (root) filtrando por puerto y, si quieres, por host, y deja un `.pcap` en el dispositivo para abrirlo en Wireshark. Útil cuando la pila Java no ve el tráfico y necesitas el transporte crudo.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 pcap <pkg> --port n [--host ip] [--iface i] [--seconds s] [--max n] [--out archivo]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pcap`](../mcp/red.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (la captura **no** filtra por pid). | `com.example.app` |
| `--port n` | sí | — | Puerto, 1..65535. Sin él: «pcap exige --port». | `--port 443` |
| `--host ip` | no | todos | Host IPv4 `a.b.c.d`. | `--host 192.0.2.10` |
| `--iface i` | no | `any` | Interfaz (`A-Za-z0-9_.-`, hasta 16 caracteres), p. ej. `wlan0`. | `--iface wlan0` |
| `--seconds s` | no | 20 | Duración, 1..120. | `--seconds 30` |
| `--max n` | no | 2000 | Paquetes máximos, 1..4000. | `--max 200` |
| `--out archivo` | no | no baja nada | Archivo `.pcap` **en la PC** donde `ctl.ps1` baja la captura (con `adb pull`, sobrescribe si existe). Sin él, solo se informa `devicePath`. Lo trata el wrapper, no el servidor. | `--out captura.pcap` |

### Ejemplos

```powershell
tools\ctl.ps1 pcap com.example.app --port 443 --seconds 30
tools\ctl.ps1 pcap com.example.app --port 8080 --host 192.0.2.10 --iface wlan0 --max 200
tools\ctl.ps1 pcap com.example.app --port 443 --seconds 30 --out captura.pcap
```

Devuelve `{devicePath, packets}`: la ruta del `.pcap` **en el dispositivo** y el número de paquetes. El comando bloquea hasta `--seconds` (o hasta `--max` paquetes).

### Notas y límites

- Sin `--out`, `ctl` **no baja el archivo**: queda en el dispositivo (`devicePath`). Con `--out <archivo>`, `tools\ctl.ps1` lo baja al PC y escribe `archivo -> <ruta> (<n> bytes)`; el original se queda en el dispositivo.
- El cliente `ctl` espera la respuesta hasta 90 s: con `--seconds` cercano o superior a 90 puede salir «err tiempo de espera agotado» aunque la captura siga (deducido del código: tope de lectura del socket de 90 000 ms).
- El tráfico TLS sale cifrado; para el claro usa la captura nativa ([`ctl native-hook`](#ctl-native-hook-ganchos-nativos-arbitrarios)) o [net](ctl-observar.md).

## `ctl pdump` — Volcar una región de memoria a archivo

Para qué sirve: vuelca de una sola vez una región grande (un `.so` mapeado, un stack, un heap anónimo) a un archivo del dispositivo, para emulación o análisis offline. Evita decenas de `native-read`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 pdump <pkg> <0xADDR> <len> --pid N [--out archivo]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_dump`](../mcp/memoria-nativa.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<0xADDR>` | sí | — | Dirección absoluta de inicio (base del módulo + offset; saca `base` y `size` de `ctl modules`). | `0x721c78c000` |
| `<len>` | sí | — | Bytes a volcar, decimal o `0x` hex, 1..536870912 (512 MiB). | `411784` |
| `--pid N` | sí | — | Pid del proceso. Sin él: «pdump exige --pid». | `--pid 12345` |
| `--out archivo` | no | no baja nada | Archivo `.bin` **en la PC** donde `ctl.ps1` baja el volcado (`adb pull`, sobrescribe si existe). Sin él, solo se informa `devicePath`. | `--out region.bin` |

### Ejemplos

```powershell
tools\ctl.ps1 pdump com.example.app 0x721c78c000 411784 --pid 12345
tools\ctl.ps1 pdump com.example.app 0x721c78c000 411784 --pid 12345 --out region.bin
```

Devuelve `{devicePath, bytes}`: el archivo queda **en el dispositivo**.

### Notas y límites

- Volcado best-effort: si el rango cruza una zona no mapeada corta ahí y `bytes` será menor que `<len>`.
- Funciona vía root, sin agente ni sesión (por eso exige `--pid`). Puede tardar en regiones grandes; el cliente `ctl` espera hasta 90 s.
- Como en `pcap`, sin `--out` el archivo queda en el dispositivo (`devicePath`); con `--out <archivo>` `tools\ctl.ps1` lo baja al PC.
- Para regiones anónimas (heap, stack) saca `<0xADDR>` y el tamaño de `ctl modules … --regions`.
