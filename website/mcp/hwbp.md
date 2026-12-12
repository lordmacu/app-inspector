# Breakpoints de hardware sin agente (hwbp)

Estas herramientas ponen **breakpoints de hardware** (ejecución, lectura o escritura) en una dirección absoluta de otro proceso de la app. Un ayudante nativo lanzado por el daemon root abre un `perf_event_open` sobre los hilos del proceso objetivo y vuelca los registros (`x0..x30`, `sp`, `pc`) de cada hit. **No inyecta ningún agente, no necesita sesión y no usa `ptrace`**, así que no cambia `TracerPid` y un anti-tamper tipo ptrace no lo ve. Solo lee registros y memoria: no escribe en el proceso.

**¿`hwbp` o `native_hook` con `hw`?**

- Usa `hwbp` cuando el agente JVMTI no entra (apps empacadas o con anti-tamper), cuando no tienes sesión, o para mirar **otro proceso** de la app por su `pid`.
- Usa [inspector_native_hook](hooks-nativos.md) cuando tienes sesión con agente y quieres hooks por nombre o patrón de instrucciones, con volcado integrado en los eventos.

La dirección es absoluta: base del módulo + offset, que sacas de [inspector_modules](memoria-nativa.md) (con `procs:true` lista los pids de la app).

Flujo típico:

1. `inspector_modules` → pid y base del `.so`.
2. `inspector_native_hwbp` (espera corta) o `inspector_native_hwbp_watch` (espera larga) → `{token}`.
3. Ejercitar la app y `inspector_native_hwbp_poll` cuantas veces haga falta.
4. `inspector_native_hwbp_stop` para limpiar (o `inspector_native_hwbp_resume` si congelaste el proceso).

!!! note "Best-effort"
    `perf` no detiene el hilo en el instante del hit: los registros y los `deref` se leen un instante después y la memoria puede haber cambiado. Es fiable para estado persistente, no para buffers efímeros de pila.

## `inspector_native_hwbp` — HW breakpoint en otro proceso (sin agente)

Para qué sirve: poner un breakpoint de hardware en una dirección de otro proceso y recoger los registros de los primeros hits, de forma síncrona. Típico para sacar claves: pones el bp en la función KDF o de cifrado y lees los punteros de sus argumentos (`x0..x7`).

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No (solo lee registros) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | sí | — | Pid de otro proceso de la app (`inspector_modules` con `procs:true` lo lista). | `"pid": 12345` |
| `address` | string | sí | — | string `0xADDR` (1 a 16 dígitos hex): base del módulo + offset. | `"address": "0x7a1b2c3d40"` |
| `type` | string | no | `x` | Valores: `x` = ejecución (defecto), `w` = escritura, `rw` = lectura/escritura. | `"type": "w"` |
| `count` | integer (1..64) | no | 1 | Hits a juntar (de cualquier hilo). | `"count": 3` |
| `timeoutMs` | integer (1..30000) | no | 5000 | Espera máxima en ms. La llamada bloquea hasta entonces. | `"timeoutMs": 10000` |
| `deref` | string | no | — | `reg:off:len[,…]` (hasta 16 entradas): `reg` = `x0`..`x30`/`sp`/`pc`, `off` hex con signo (con o sin `0x`), `len` 1..256. Vuelca esa memoria en cada hit. Chase: `reg:off:8@off2:len2` (p. ej. `x0:0x10:8@0:64`) lee un puntero en `reg+off` y luego `len2` bytes desde `*ptr+off2`. | `"deref": "x0:0:32,sp:0:16"` |
| `ret` | boolean | no | — | boolean. Añade un sample al **retornar** la función: `x[]` trae los registros de retorno (`x0` = valor devuelto) pero el `deref` usa los registros de la **entrada**, así vuelca el buffer de salida ya relleno. | `"ret": true` |
| `len` | 1 · 2 · 4 · 8 | no | 4 | Valores: `1`, `2`, `4` u `8` (defecto 4). Largo vigilado en bytes. Para `x` usa 4. | `"len": 8` |
| `stack` | integer (1..64) | no | — | Desenrolla la pila nativa por frame-pointer (arm64) y añade `stack:["0x..",…]` con las direcciones de retorno de los llamadores. | `"stack": 8` |

### Ejemplos

**Ver quién llama a una función y con qué argumentos (3 hits):**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "count": 3, "timeoutMs": 10000 }
```

Devuelve `{pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], hits, timedout, alive}`. Si `opened` es 0 no se pudo poner el bp y `errno` dice por qué.

**Volcar el argumento de una función de cifrado (clave de 32 bytes en `x0`):**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "deref": "x0:0:32,sp:0:16" }
```

Cada sample trae `deref:[{at, hex}]` con los bytes leídos (hex vacío si no se pudo leer).

**Leer el claro de un `SSL_read` al retornar:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "ret": true, "deref": "x1:0:256", "count": 2 }
```

Obtienes un sample de entrada y otro de retorno; en este último `x[0]` es el largo leído y el `deref` es el buffer ya relleno.

**Quién escribe una dirección de datos, con pila de llamadores:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c9000", "type": "w", "len": 8, "stack": 8 }
```

Resuelve cada dirección de `stack` a módulo+offset con [inspector_modules](memoria-nativa.md).

### Notas y límites

- `ret` arma un bp de hardware por cada dirección de retorno distinta (call-site). Una función con muchos call-sites llena el banco de bps HW (unos 6 a 16 según la CPU) y faltan samples; la respuesta lo avisa con `"retBankFull":true`. Reduce el alcance o engancha un punto con menos call-sites.
- `stack` exige frame pointers; en código sin ellos la pila sale corta. Funciona mejor con un bp `x` en la **entrada** de la función.
- Para esperas más largas que 30 s, o para no bloquear, usa `inspector_native_hwbp_watch`.
- Para leer los punteros que obtengas en los registros usa `inspector_native_read` con `pid` ([memoria-nativa.md](memoria-nativa.md)).

## `inspector_native_hwbp_watch` — HW breakpoint persistente (watch)

Para qué sirve: lo mismo que `inspector_native_hwbp`, pero **desatendido**. El breakpoint corre en segundo plano en el daemon (hasta 10 minutos) y devuelve enseguida un `token` para consultarlo con `inspector_native_hwbp_poll`. Úsalo cuando la función se ejecuta cuando tú actúas en la app, o para congelar el proceso en el primer hit.

| | |
|---|---|
| **Permiso** | Ninguno; con `stop:true` (congelar el proceso) exige *Permitir intervenir* |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No (con `stop:true` congela el proceso con `SIGSTOP` hasta que lo reanudes) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | sí | — | Pid de otro proceso de la app. | `"pid": 12345` |
| `address` | string | sí | — | string `0xADDR` (1 a 16 dígitos hex): base del módulo + offset. | `"address": "0x7a1b2c3d40"` |
| `type` | string | no | `x` | Valores: `x` = ejecución (defecto), `w` = escritura, `rw` = lectura/escritura. | `"type": "rw"` |
| `count` | integer (1..64) | no | 1 | Hits a juntar. | `"count": 5` |
| `timeoutMs` | integer (1..600000) | no | 5000 | Espera máxima en ms (máximo 10 min). | `"timeoutMs": 120000` |
| `deref` | string | no | — | Igual que en `inspector_native_hwbp`: `reg:off:len[,…]`, `len` 1..256, hasta 16 entradas (incluye chase `reg:off:8@off2:len2`). | `"deref": "x1:0:32"` |
| `ret` | boolean | no | — | Igual que en `inspector_native_hwbp`. | `"ret": true` |
| `followThreads` | boolean | no | — | Re-arma el bp sobre los hilos que nazcan después (cada ~40 ms). `perf` es por hilo: imprescindible para cripto que corre en un hilo creado al conectar (p. ej. el ECDH del handshake). | `"followThreads": true` |
| `stop` | boolean | no | — | boolean. Congela el proceso (`SIGSTOP`) en el primer hit contado para inspeccionarlo estable. Se reanuda con `inspector_native_hwbp_resume`. No usa ptrace. | `"stop": true` |
| `len` | 1 · 2 · 4 · 8 | no | 4 | Valores: `1`, `2`, `4` u `8` (defecto 4). Largo vigilado en bytes. | `"len": 4` |
| `filter` | string | no | — | `src:cmp:hexval[,…]` (AND; `hexval` en hex). `src` = `x0..x30`/`sp`/`pc` o `dK` (bytes del K-ésimo `deref`, empezando en `d0`). `cmp` de registro: `eq ne lt le gt ge mask`; de deref: `pre` (prefijo) o `has` (contiene). Solo cuenta y emite el hit si pasan todas. | `"filter": "x2:eq:20"` |
| `chain` | string | no | — | `reg:off:chase:off2:wtype:wlen:oneshot`. Al primer hit base que pasa el filtro calcula `target = chase ? *(reg+off)+off2 : reg+off` (`chase` = `0` o `1`) y arma ahí un watchpoint (`wtype` `w`/`rw`/`x`, `wlen` 1/2/4/8). Sus hits salen con `"chain":true` y `"watch":"0x.."`. `oneshot=1` desarma los bps base. | `"chain": "x0:0:0:0:w:8:1"` |
| `stack` | integer (1..64) | no | — | Pila nativa por frame-pointer en cada hit. | `"stack": 8` |

### Ejemplos

**Capturar el ECDH de un hilo que nace al conectar:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "followThreads": true, "timeoutMs": 120000, "deref": "x1:0:32" }
```

Devuelve `{token}`. Después abre la conexión en la app y consulta con `inspector_native_hwbp_poll`.

**Función caliente: quedarte solo con los hits que importan:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "count": 5, "timeoutMs": 60000, "deref": "x1:0:16", "filter": "x2:eq:20" }
```

Aquí `x2:eq:20` cuenta solo las llamadas con longitud 32 (`0x20`). Con `deref` también puedes filtrar por contenido: `d0:pre:<hex>` exige que el primer deref empiece por esos bytes.

**Congelar el proceso en el primer hit:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "stop": true, "timeoutMs": 60000 }
```

Cuando el poll muestre el hit, el proceso queda parado: inspecciona el heap con `inspector_native_read` o `inspector_modules` y luego llama a `inspector_native_hwbp_resume`.

**Hallar quién escribe un buffer cuya dirección solo se conoce en runtime:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "chain": "x0:0:0:0:w:8:1", "timeoutMs": 60000 }
```

Al primer hit base calcula `x0 + 0` (sin chase) y arma un watchpoint de escritura de 8 bytes ahí; los samples con `"chain":true` traen el `pc` de quien escribe.

### Notas y límites

- Congelar es best-effort: el `SIGSTOP` cae µs a ms después del hit. Sirve para estado persistente (heap, estructuras vivas), no para un buffer efímero de pila.
- `chain`: el watchpoint se arma unos ms después del hit (perf es asíncrono). No sirve si la escritura ocurre µs después del ancla (cripto inline).
- Consulta con `inspector_native_hwbp_poll`. Para armar un watchpoint `rw` sobre un valor concreto en un solo paso, mira `inspector_native_trace_value` en [hooks-nativos.md](hooks-nativos.md).

## `inspector_native_hwbp_poll` — Consultar un hwbp persistente

Para qué sirve: leer lo capturado hasta ahora por un `inspector_native_hwbp_watch`, sin detenerlo.

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `token` | string | sí | — | Token devuelto por `inspector_native_hwbp_watch` (cadena con forma `<n>:hwbp-<n>.ndjson`, `<n>` = dígitos). | `"token": "123:hwbp-456.ndjson"` |

### Ejemplos

**Ver el avance del watch:**

```json
{ "pkg": "com.example.app", "token": "123:hwbp-456.ndjson" }
```

Devuelve `{done, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], retBankFull?}`. `done:true` indica que terminó (se juntaron `count` hits o venció el timeout). Puedes repetir la consulta: `samples` es **acumulado**.

### Notas y límites

- `retBankFull:true` (al terminar) significa que con `ret` faltaron samples porque se llenó el banco de bps HW.
- El `pc` de cada sample es la instrucción que disparó el bp; resuélvelo con [inspector_modules](memoria-nativa.md).

## `inspector_native_hwbp_stop` — Detener un hwbp persistente

Para qué sirve: parar el breakpoint persistente y borrar su archivo de captura en el dispositivo. Haz siempre este paso al terminar.

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | Solo si el watch congeló el proceso: `stop` lo reanuda |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `token` | string | sí | — | Token de `inspector_native_hwbp_watch` (forma `<n>:hwbp-<n>.ndjson`). | `"token": "123:hwbp-456.ndjson"` |

### Ejemplos

**Cerrar y limpiar el watch:**

```json
{ "pkg": "com.example.app", "token": "123:hwbp-456.ndjson" }
```

Devuelve `{stopped:true}`.

### Notas y límites

!!! warning "Lee antes de parar"
    Si el watch congeló el proceso (`stop:true`), `inspector_native_hwbp_stop` **también lo reanuda** (`SIGCONT`) para no dejar la app colgada hasta un ANR. Lee el heap y el estado **antes** de llamar a stop. Para mantenerlo congelado, no llames a stop: usa `inspector_native_hwbp_resume` cuando termines.

## `inspector_native_hwbp_resume` — Reanudar un proceso congelado (freeze-on-hit)

Para qué sirve: reanudar (`SIGCONT`) el proceso que un `inspector_native_hwbp_watch` con `stop:true` dejó congelado, una vez que leíste el estado estable.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | Reanuda un proceso que estaba parado |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app (cadena, p. ej. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | sí | — | integer 1..4194304. Pid del proceso congelado. | `"pid": 12345` |

### Ejemplos

**Reanudar tras inspeccionar:**

```json
{ "pkg": "com.example.app", "pid": 12345 }
```

Devuelve `{resumed:true}`.

### Notas y límites

- Se identifica por `pid`, no por `token`.
- Después de reanudar, llama a `inspector_native_hwbp_stop` con el token para limpiar el archivo del watch.
