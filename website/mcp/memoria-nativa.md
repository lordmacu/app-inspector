# Memoria nativa: módulos, lectura, búsqueda, cripto y volcados

Estas herramientas miran la memoria nativa (C/C++, `.so`) del proceso de la app: el equivalente nativo de lo que el heap hace con Java. Todas son de **solo lectura** y no piden permiso. Sirven para ubicar librerías, leer estructuras, buscar bytes o texto, localizar cripto sin símbolos y bajar regiones enteras al PC.

Conceptos comunes:

- **Direcciones.** Hay dos formas: `module` + `offset` (p. ej. `libfoo.so` + `0x1a2c`, relativo a la base del módulo) o una dirección absoluta `0xADDR`. Las direcciones siempre van en hexadecimal con prefijo `0x`. Si dos módulos comparten nombre, pasa una ruta parcial con `/` (`conscrypt/lib64/libcrypto.so`) o usa `0xADDR`.
- **`pid`.** Sin `pid` se lee el proceso del agente (hace falta sesión viva). Con `pid` se lee **otro proceso de la app** (p. ej. un fork hijo) vía root, **sin agente ni sesión**; basta con que la app esté habilitada. El pid sale de `inspector_modules` con `procs:true`.
- **Topes.** `inspector_native_read` lee 1..4096 bytes por llamada en el MCP (el CLI `native-read` admite hasta 64 KiB). Para regiones grandes usa `inspector_native_dump`.
- **Paginación.** `inspector_modules` con `regions:true` pagina con `from` = `nextFrom`. `inspector_native_find` pagina con `after` = `scannedTo`.

Flujo típico:

1. `inspector_modules` → base y tamaño de la librería (y `procs:true` para el pid).
2. `inspector_native_read` / `inspector_native_find` → leer o buscar.
3. `inspector_native_crypto_scan` → localizar la cripto; luego engánchala con [hooks-nativos](hooks-nativos.md) o [hwbp](hwbp.md).
4. `inspector_native_dump` → bajar una región grande al PC para análisis offline.

Manuales de apoyo: [memoria nativa](https://github.com/lordmacu/app-inspector/blob/main/docs/memoria-nativa.md), [referencia del CLI](https://github.com/lordmacu/app-inspector/blob/main/docs/cli-referencia.md) y [red nativa BoringSSL/Go](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md).

## `inspector_modules` — Módulos nativos cargados

Para qué sirve: lista los `.so` cargados en el proceso con su base y tamaño, para resolver `módulo+offset`. También lista los procesos de la app (para obtener un `pid`) y las regiones de memoria de un proceso (para acotar búsquedas y volcados).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `pid` | entero 1..4194304 | no | — | Pid de otro proceso de la app; se lee vía root sin agente ni sesión. Excluyente con `procs`. | `"pid": 12345` |
| `procs` | booleano | no | — | Lista los procesos de la app (`{pid, ppid, name, main}`) en vez de módulos. | `"procs": true` |
| `regions` | booleano | no | — | Con `pid`: lista las regiones de memoria `{address, size, perms, label}` (incluye heap anónimo). Exige `pid`; excluyente con `procs`. | `"regions": true` |
| `all` | booleano | no | — | Con `regions`: incluye todas las regiones, no solo las escribibles. | `"all": true` |
| `from` | string `0xADDR` | no | — | Con `regions`: dirección inicial; reanuda con el `nextFrom` de la respuesta. | `"from": "0x7a00000000"` |
| `to` | string `0xADDR` | no | — | Con `regions`: dirección final (exclusiva). | `"to": "0x7b00000000"` |

### Ejemplos

**Listar los módulos del proceso:**

```json
{ "pkg": "com.example.app" }
```

Devuelve los módulos `{name, base, size, path}`. Usa `base` para calcular direcciones absolutas.

**Obtener el pid de un proceso hijo:**

```json
{ "pkg": "com.example.app", "procs": true }
```

Devuelve los procesos `{pid, ppid, name, main}`.

**Regiones de memoria de ese proceso:**

```json
{ "pkg": "com.example.app", "pid": 12345, "regions": true, "all": true, "from": "0x7a00000000" }
```

Cada región trae `address`, `size`, `perms` y `label` (ruta o `[anon:…]`).

### Notas y límites

- `all`, `from` y `to` solo valen con `regions`; `regions` exige `pid`. Si no, la herramienta responde con error de uso.
- Por defecto `regions` solo lista las regiones escribibles. Si la respuesta viene `truncated`, repite con `from` = `nextFrom` (el manual indica un tope de 200 regiones por llamada).
- Una `.so` que carga bajo demanda no aparece hasta que la app la use.
- Siguiente paso: `inspector_native_read`, `inspector_native_find` o `inspector_native_dump`.

## `inspector_native_read` — Leer memoria nativa

Para qué sirve: lees bytes crudos de la memoria nativa para ver una estructura, una constante o un dato embebido en una librería.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `length` | entero 1..4096 | sí | — | Bytes a leer. Hex y ascii deben caber en la respuesta de 24 KB. | `"length": 64` |
| `address` | string `0xADDR` | no* | — | Dirección absoluta. Excluyente con `module`/`offset`. | `"address": "0x7f12345000"` |
| `module` | string | no* | — | Nombre del módulo (`libfoo.so`) o ruta parcial con `/` para desambiguar. Va junto con `offset`. | `"module": "libfoo.so"` |
| `offset` | string `0xOFF` | no* | — | Offset hex dentro del módulo. | `"offset": "0x1a2c"` |
| `pid` | entero 1..4194304 | no | — | Lee otro proceso de la app vía root, sin agente ni sesión. | `"pid": 12345` |

\* Indica `address`, **o bien** `module` y `offset`. Cualquier otra combinación da error de uso.

### Ejemplos

**Leer 64 bytes en un offset de un módulo:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so", "offset": "0x1a2c", "length": 64 }
```

Devuelve `{address, module, hex, ascii}`; `module` indica en qué `módulo+offset` cayó la lectura.

**Leer en una dirección absoluta de otro proceso:**

```json
{ "pkg": "com.example.app", "address": "0x7f12345000", "length": 256, "pid": 12345 }
```

### Notas y límites

- Solo lee si **todo** el rango cae en una región mapeada y legible; si no, devuelve error y no lee nada.
- El tope del MCP es 4096 bytes por llamada. Para más, usa varias lecturas o `inspector_native_dump`.
- Con agente (sin `pid`) la consulta usa el hilo de memoria: si hay otra consulta de memoria en curso puede responder "ocupado".
- Para ver el valor usable de un secreto ofuscado en reposo, lee el buffer ya descifrado en runtime (ubícalo con `inspector_native_find`) o engancha la primitiva con [hooks-nativos](hooks-nativos.md).

## `inspector_native_find` — Buscar bytes/texto en memoria nativa

Para qué sirve: busca un patrón (hex o texto) en las regiones legibles de la memoria nativa, p. ej. una clave, una cadena o una cabecera, y te da la dirección de cada coincidencia.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `pattern` | string (1..600 caracteres) | sí | — | Hex (con o sin `0x`) o, con `text:true`, texto. | `"pattern": "deadbeef"` |
| `text` | booleano | no | — | El patrón es texto UTF-8 (máx. 128 caracteres). | `"text": true` |
| `module` | string | no | — | Acota al `.so` indicado (mucho más rápido). Acepta ruta parcial con `/`. | `"module": "libfoo.so"` |
| `max` | entero 1..200 | no | 100 en el CLI (ver notas) | Máximo de coincidencias. | `"max": 50` |
| `from` | string `0xADDR` | no | — | Escanea solo `[from, to)`. | `"from": "0x7a00000000"` |
| `to` | string `0xADDR` | no | — | Dirección final (exclusiva). | `"to": "0x7b00000000"` |
| `after` | string `0xADDR` | no | — | Reanuda: pasa el `scannedTo` de la respuesta anterior. | `"after": "0x7a40000000"` |
| `pid` | entero 1..4194304 | no | — | Busca en otro proceso de la app vía root, sin agente ni sesión. | `"pid": 12345` |

### Ejemplos

**Buscar un texto dentro de una librería:**

```json
{ "pkg": "com.example.app", "pattern": "api_key", "text": true, "module": "libfoo.so" }
```

**Buscar bytes en una región acotada:**

```json
{ "pkg": "com.example.app", "pattern": "deadbeef", "from": "0x7a00000000", "to": "0x7b00000000", "max": 20 }
```

**Seguir tras un truncado:**

```json
{ "pkg": "com.example.app", "pattern": "deadbeef", "after": "0x7a40000000" }
```

Pasa en `after` el `scannedTo` de la respuesta anterior.

### Notas y límites

- Devuelve `{truncated, scannedBytes, scannedTo, hits:[{module, address, patternOffset, hex, ascii}]}`, con unos 16 B de contexto por lado.
- Límites por llamada: patrón de 1 a 256 B, 512 MiB escaneados, 15 s y `max` coincidencias. Si se alcanza alguno, `truncated:true`: repite con `after` = `scannedTo`. Es la forma de llegar a memoria anónima alta (dex en RAM, rodata de Go).
- Para acotar el rango usa `inspector_modules` (módulos o `regions:true`). Si el mapa cambia entre llamadas, la paginación es best-effort.
- Otras copias transitorias del patrón (buffers de recepción) pueden aparecer como coincidencias.
- El valor por defecto de `max` no figura en la ficha del MCP; el manual del CLI indica 100.
- Con `pid` el uso es el mismo: busca en otro proceso sin sesión.

## `inspector_native_crypto_scan` — Localizar cripto por sus constantes

Para qué sirve: encuentra dónde está la criptografía de una librería (incluso stripped u ofuscada) buscando las constantes características de SHA-256, SHA-1, SHA-512, MD5 y AES. Es el primer paso para llegar a la función que cifra o firma.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `module` | string | no | — | `.so` al que acotar (recomendado; sin él escanea toda la memoria). | `"module": "libfoo.so"` |
| `pid` | entero 1..4194304 | no | — | Otro proceso de la app, vía root. **Obligatorio con `watch`.** | `"pid": 12345` |
| `max` | entero 1..50 | no | 4 | Máximo de coincidencias por patrón. | `"max": 4` |
| `watch` | booleano | no | — | Tras localizar, arma un watchpoint `rw`+follow sobre la primera tabla hallada. Necesita `pid`. | `"watch": true` |
| `count` | entero 1..64 | no | 8 | Con `watch`: accesos a juntar. | `"count": 8` |
| `timeoutMs` | entero 1..600000 | no | 60000 | Con `watch`: espera máxima en ms. | `"timeoutMs": 60000` |

### Ejemplos

**Escanear un módulo:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so" }
```

Devuelve `{found:[{algo, module, address, patternOffset}]}`. Si no hay nada, `found` viene vacío con una nota (¿cripto por hardware, no estándar o fuera del rango?).

**Localizar y vigilar la función en un paso:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so", "pid": 12345, "watch": true, "count": 8, "timeoutMs": 60000 }
```

Además de `found`, devuelve `armed:{algo, address, token}`. Mientras ejercitas la app (login, sincronización…), consulta con `inspector_native_hwbp_poll {token}` ([hwbp](hwbp.md)): el `pc` de cada muestra es la función cripto y los registros traen su contexto.

### Notas y límites

- Constantes buscadas: tabla K y estado inicial de SHA-256/SHA-1/SHA-512, tabla T de MD5, S-box y Rcon de AES. Compone `inspector_native_find` por cada una.
- Tope total de ~45 s: si no alcanza, devuelve lo hallado más `incomplete:[algos sin escanear]` y una pista. Acota con `module` (o `pid`) y repite.
- La función que usa la tabla está cerca: engánchala con `inspector_native_hook` ([hooks-nativos](hooks-nativos.md)) o `inspector_native_hwbp` ([hwbp](hwbp.md)).
- Con `watch`, la cripto debe ejecutarse durante la ventana; si no, no habrá muestras.

## `inspector_native_dump` — Volcar una región de memoria nativa al PC

Para qué sirve: baja de una sola vez una región grande (un `.so` mapeado, el stack de un hilo, un heap anónimo) a un archivo del PC, para emulación o análisis offline. Evita decenas de `inspector_native_read`.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `pid` | entero 1..4194304 | sí | — | Pid del proceso (`inspector_modules` con `procs:true` lo lista). | `"pid": 12345` |
| `address` | string `0xADDR` | sí | — | Dirección absoluta de inicio (base del módulo + offset). | `"address": "0x721c78c000"` |
| `length` | entero 1..536870912 | sí | — | Bytes a volcar. | `"length": 411784` |
| `out` | string | sí | — | Archivo `.bin` del PC, ruta relativa al directorio actual. | `"out": "libfoo.bin"` |

### Ejemplos

**Volcar un módulo completo:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x721c78c000", "length": 411784, "out": "libfoo.bin" }
```

Toma `address` y `length` de `base` y `size` en `inspector_modules`. Devuelve `{pcFile, bytes}`.

### Notas y límites

- Volcado best-effort: si el rango cruza una zona no mapeada, corta ahí y `bytes` será menor que `length`.
- Tope de 512 MiB. `out` es una ruta relativa y no se pisa un archivo existente.
- Puede tardar en regiones grandes. Funciona vía root, sin agente ni sesión (por eso exige `pid`).
- Para regiones anónimas (heap, stack) saca `address` y `size` de `inspector_modules` con `regions:true`.
