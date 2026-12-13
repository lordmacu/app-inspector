# Protocolo binario (agente ↔ Inspector)

Especificación completa del formato binario entre el agente JVMTI (`agent/src/wire.*`, `emitter.cpp`, `server.cpp`) y el Inspector (`app/.../wire/`). Versión del protocolo: **3**. Todo en **little-endian**.

!!! info "Resumen y herramientas"
    Para una visión general del protocolo, mira [Cómo funciona por dentro](../guias/como-funciona.md). Las herramientas que lo usan (sin que tengas que hablarlo a mano) están en el [MCP](../mcp/index.md).

## Transporte

- Socket Unix **abstracto** `@inspector.<pid>` que abre el agente en `VMInit` (solo en el proceso pedido).
- Autenticación: `SO_PEERCRED`; solo el uid del Inspector o root. Cualquier otro se cierra sin respuesta.
- **Un cliente a la vez.** La configuración es por conexión: al irse el cliente el agente apaga la captura, vuelve `LIMITS` a sus valores por defecto (4096 / 64 KiB) y el filtro al de arranque (ver [Filtros](#filtros)). Un cliente nuevo recibe `HELLO` de nuevo.
- Sin timeout de envío en el agente: si el cliente no lee, el emisor sigue drenando a un búfer de envío pendiente (hasta 8 MiB); por encima de eso vuelve al envío bloqueante y los rings por hilo descartan y cuentan (llega en `DROPPED`). Un cliente muerto da EOF/EPIPE.
- **Dos canales** con presupuestos propios: *traza* (`ENTER`/`EXIT`/`THREAD`/…) y *ganchos* (`HOOK_DEF`/`HOOK`). Cada hilo tiene un ring por canal (traza 128 KiB, ganchos 256 KiB) y el backlog sin cliente se acota por canal (traza 32 MiB, ganchos 8 MiB), así una traza "desde el arranque" no deja sin lugar a los ganchos. Los descartes se cuentan por canal.
- Una trama de ganchos de 16 KiB o más (o que no cabe en el ring de su hilo) va fuera del ring, a un búfer propio con presupuesto global de 8 MiB; el ring guarda un marcador en su lugar, así se conserva el orden por hilo.

## Trama

```
u32 len | u8 type | payload        (len = 1 + tamaño del payload)
```

- `str` = `u32 n` + `n` bytes UTF-8 (sin terminador).
- Tamaño máximo: el Inspector rechaza `len` < 1 o > 16 MiB; el agente rechaza comandos > 64 KiB.

## Agente → Inspector

| type | nombre | payload |
|---|---|---|
| 0x01 | HELLO | `u16 version` (=3; un agente de la fase 1 manda 1 y uno de la fase 2, 2), `u32 pid`, `str proceso`, `u8 captureOn` |
| 0x02 | METHOD_DEF | `u64 key`, `str classSig` (`Lcom/x/Y;`), `str name`, `str sig` (descriptor JNI) |
| 0x03 | ENTER | `u64 ts` (ns, CLOCK_MONOTONIC), `u32 tid`, `u16 depth`, `u64 key`, `u8 argc`, `value × argc` |
| 0x04 | EXIT | `u64 ts`, `u32 tid`, `u16 depth`, `u64 key`, `u8 threw`, `value` (VOID si threw) |
| 0x05 | DROPPED | v2: `u64 total`, `u64 traza`, `u64 ganchos` (total = traza + ganchos). v1: solo `u64 total` (8 bytes; el Inspector lo lee como todo traza). Acumulados desde el arranque del proceso (no un delta). `ganchos` incluye los topes por diseño (excepciones 100/s, log/sql/prefs.get por segundo, ambiguos, ocupado): un valor > 0 no implica tráfico de red perdido. Sin cambios en v3; pendiente para una versión futura: contador aparte solo de red (`gNetDropped` ya existe en el agente) |
| 0x06 | THREAD | `u32 tid`, `str nombre` |
| 0x07 | HOOK_DEF | `u16 hookId`, `str categoría`, `str nombre` (v2; un gancho no disponible en esta versión de Android se anuncia con nombre `"(no disponible) …"`; uno apagado por una opción del agente, p. ej. `exception.catch` con `exc=1`, con `"(desactivado) …"`, que no cambia durante la sesión) |
| 0x08 | HOOK | `u64 ts`, `u32 tid`, `u16 hookId`, `u8 fase` (0 entrada, 1 retorno), `u64 objId` (identidad del socket/objeto), `u8 n`, `value × n` (v2) |
| 0x09 | HOOKS_RESULT | v3, respuesta a `HOOKS_ADD`: `u32 reqId`, `u8 status` (0 ok; 1 rechazado: más de 64 líneas, no se instala nada; 2 sin capacidades de breakpoint o con `hooks=0`), `u16 n`, `(u16 hookId, u8 estado) × n` en el orden pedido; estado 0 instalado, 1 pendiente (clase aún no cargada), 2 no disponible, 3 línea inválida (`hookId` = `0xFFFF`); un 2 sin `HOOK_DEF` (tope de 256 dinámicos, almacén de cadenas lleno o registro de `HOOK_DEF` lleno) también lleva `0xFFFF`. Cada `hookId` distinto de `0xFFFF` tiene su `HOOK_DEF`. Un `HOOK_DEF` sin prefijo **no** implica gancho armado: los fijos pendientes no mandan `HOOK_DEF` (sale al armarse), pero los dinámicos sí (uno al quedar pendiente y otro al armarse o quedar "(no disponible)"); el estado real de un dinámico lo da `HOOKS_RESULT`. Los ganchos dinámicos usan ids desde `0x4000` |
| 0x0A | NATIVE_LIBS | v3 (sin subir la versión): `u16 n`, `(u8 tipo, str nombre, str ruta) × n` — **siempre el conjunto completo** y nunca vacío de librerías de red nativa (1 flutter, 2 dart-aot, 3 cronet, 4 ssl-propio, 5 unity, 6 webview). Sale por el canal de ganchos desde el hilo `inspector-scan` (al arrancar, tras un `lib.load`, cada 30 s y al conectar un cliente; solo si el conjunto cambió o hay cliente nuevo). Una librería cargada por `dlopen` desde código nativo aparece en el respaldo de 30 s o al reconectar. Un Inspector sin soporte lo salta y lo cuenta como cualquier tipo desconocido. Trama dorada `[(3,"a","b")]`: `0e000000 0a 0100 03 01000000 61 01000000 62` |

### Mensajes de la fase 5 (memoria)

| type | nombre | payload |
|---|---|---|
| 0x0B | AGENT_CAPS | v3 (fase 5): `u32 bits`. Se manda justo después de `HELLO` en **cada** conexión (y otra vez si cambian). Bits: 1 heap (histograma, instancias, objetos, retenido por, estáticos), 2 asignaciones, **64 capturas** (el agente entiende la categoría `capture`), **128 búsqueda de texto**, **4 intervención**, **8 pasos**, **16 devolver antes** (los tres de la fase 7: solo con `allow intervene`, ver [Intervención](#intervencion-fase-7); el 32 es de la fase 9), **256 estado en vivo** (el agente vigila campos con `can_generate_field_modification_events`; solo se anuncia si el dispositivo da la capacidad), **512 comandos de estado** (acepta `STATE_WATCH`/`STATE_UNWATCH`, ver [Estado en vivo](#estado-en-vivo)), **1024 contenedores** (acepta `STATE_FRAMEWORKS`; solo con el motor de ganchos dinámicos listo y `can_access_local_variables`, sin la cual no se lee `this` y todos los contenedores caerían en `objId` 0). Un agente sin este mensaje es viejo: el Inspector no manda comandos de memoria. **`AGENT_CAPS` habilita los comandos de memoria**: solo se mandan los del bit anunciado |
| 0x0C | REPLY_STATUS | `u32 reqId`, `u8 status`, `u32 count`, `u64 pausaNs`, `str mensaje`. `status`: 0 ok, 1 ocupado, 2 no soportado, 3 no existe (handle vencido), 4 error de JVMTI (`mensaje` con el código), 5 truncado (límite, presupuesto de tiempo o de la cola de respuestas), 6 argumento inválido, **7 no está en pausa**, **8 tipo incompatible**, **9 no permitido** (fase 7, ver [Intervención](#intervencion-fase-7)), **10 firma de clase ambigua**, **11 la app lanzó una excepción**, **12 venció el tiempo** (fase 9, ver [API](#api-fase-9)) |
| 0x0D | HEAP_HISTO_RESULT | `u32 reqId`, `u64 pausaNs`, `u64 objetos`, `u64 bytes`, `u16 n`, `(str classSig, u64 count, u64 bytes) × n` |
| 0x0E | HEAP_OBJECT | `u32 reqId`, `u64 handle`, `str classSig`, `u32 hash`, `u64 tamaño`, `u32 largoArreglo` (`0xFFFFFFFF` no es arreglo; **`0xFFFFFFFE` vista de estáticos** de una clase, con `tamaño` = estado de la clase y `handle` de clase = `1<<62 \| id`), `u32 desde`, `u16 n`, `(str nombre, str tipo, value) × n` |
| 0x0F | HEAP_REFS | `u32 reqId`, `u8 status`, `u16 n`, `(u8 tipo, u64 handle, str classSig, u32 hash, str vía) × n`. `tipo`: 0 campo de objeto (`vía` = nombre o `[i]`), 1 raíz JNI global, 2 clase del sistema, 3 hilo, 4 local de pila, 5 monitor, 6 otra raíz (`handle` 0) |
| 0x10 | ALLOC_STATS | `u32 reqId`, `u8 status`, `u64 duraciónNs`, `u32 cadaN`, `u64 totalObjetos`, `u64 totalBytes`, `u64 muestreados`, `u64 perdidos`, `u16 nc`, `(str classSig, u64 count, u64 bytes) × nc`, `u16 ns`, `(str classSig, u64 count, u64 bytes, u8 nf, (str clase, str método, i32 línea, i32 pc) × nf) × ns`. `pc` = `jlocation` del marco (índice de código en unidades de 16 bits, igual que el pc de las excepciones); `-1` en nativos o si se desconoce. Con `línea ≤ 0` (APK release sin tabla de líneas) el Inspector la recupera con los rangos de pc de R8 |

Tramas doradas (`memwire_test` y `WireDecoderTest`):

- `REPLY_STATUS` (reqId 7, status 0, count 3, pausa 16, `"ok"`) = `18000000 0c 07000000 00 03000000 1000000000000000 02000000 6f6b`
- `AGENT_CAPS` (bits 3) = `05000000 0b 03000000`
- `HEAP_OBJECT` (reqId 2, handle 5, `"La;"`, hash 9, tamaño 16, no arreglo, desde 0, campo `x:I = 7`) = `39000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 01000000 78 01000000 49 02 07000000`

**Camino de respuestas (v3, fase 5)**: las respuestas de memoria no pasan por los rings: van a la misma cola del cliente actual que `HOOKS_RESULT`, con su propio presupuesto (trama ≤ 1 MiB, cola ≤ 4 MiB, de los cuales 64 KiB son solo para `REPLY_STATUS`; los 256 KiB de `HOOKS_RESULT` no se tocan). Salen después de `HELLO`, `AGENT_CAPS` y los `HOOK_DEF`, antes de lo drenado de los rings. Un hilo del agente que responde guarda la generación del cliente al recibir el comando y se descarta si cambió: nada pasa a la conexión siguiente. Un cliente que no lee hace que la cola quede llena y el productor reciba "no cabe" (contrapresión): el agente cierra con `REPLY_STATUS` 5 y no manda más tramas de datos de ese pedido.

**Vista de estáticos** (`HEAP_OBJECT` con `largoArreglo = 0xFFFFFFFE`): `tamaño` lleva **los bits crudos de `GetClassStatus`** de JVMTI (1 verificada, 2 preparada, **4 inicializada** = `JVMTI_CLASS_STATUS_INITIALIZED`, 8 error, 16 arreglo, 32 primitiva). Sin el bit 4 la clase está cargada pero sin inicializar: el agente no lee ningún estático (nunca corre su `<clinit>`) y cada campo va `UNREADABLE`. `handle` = tag de la clase (`1<<62 | id`); los campos son solo los estáticos declarados en esa clase, en el orden de `GetClassFields`, y `OBJ_OPEN` con ese handle e `índice = i` abre el estático `i` (objeto o arreglo; primitivo, `String`, `null` o clase sin inicializar → status 6). La vista se pagina como un objeto: tope 512 estáticos desde `desde` (`OBJ_OPEN` con `índice = 0xFFFFFFFF` y `desde = n`); si quedaron sin mandar, el `REPLY_STATUS` final es 5 ("hay más estáticos").

**Cola de dueños (opcional, sin subir la versión)**: un `HEAP_OBJECT` de objeto (no arreglo, no estáticos, no extracto de texto) puede terminar con `u16 k`, `str clase × k` (firmas distintas) y `u16 índice × n` (una por campo, en orden): la clase que **declara** cada campo, necesaria porque el mapping de R8 lista un campo renombrado solo bajo su clase declarante. Un Inspector viejo ignora los bytes de sobra; un agente viejo no la manda y el Inspector traduce contra la clase real (`HeapField.owner = null`). Las copias de `capture` (`CopyCodec`) aún no la llevan.

**Handles e índices**: un `HEAP_OBJECT` de objeto lista los campos de instancia de la clase real hacia arriba (cada clase en el orden de `GetClassFields`, sin estáticos, tope 512 desde `desde`); un arreglo, una página de 100 elementos desde `desde` (`"[i]"`). `OBJ_OPEN.índice` es la posición en esa lista. Los handles de objeto que vio un cliente se borran cuando se va (antes de atender el primer pedido del cliente siguiente); un objeto que ya tenía handle lo conserva. Tope: 100 000 handles por conexión, sin LRU; al llegar, todo lo que etiquetaría objetos nuevos contesta 5 con "tope de 100 000 handles en esta conexión: cerrá y volvé a abrir la sesión". Un objeto con más de 512 campos desde `desde` (o que no cabe en la trama) cierra con `REPLY_STATUS` 5. `HEAP_REFS.vía` de un campo se resuelve con la numeración de `FollowReferences` (spec de JVMTI); si no se puede, `"campo #n"`.

!!! warning "Efecto lateral"
    El `hash` de cada `HEAP_OBJECT`/`HEAP_REFS` sale de `GetObjectHashCode`, que **instala** el hash de identidad del objeto si todavía no lo tenía (en ART puede inflar el lock word de un objeto bloqueado a un monitor). No cambia el comportamiento de la app, pero es lo único que la consulta escribe en un objeto además de su tag de JVMTI.

**Códigos de estado** (iguales en `REPLY_STATUS.status` y `HEAP_REFS.status`):

| status | significado |
|---|---|
| 0 | ok |
| 1 | ocupado (otra consulta de memoria en curso; lo contesta el hilo servidor al instante) |
| 2 | no soportado (agente sin la capacidad o función de otra tarea, p. ej. texto o asignaciones en un agente que no las anuncia) |
| 3 | no existe (handle vencido: el recolector liberó el objeto; o ninguna clase cargada con esa firma) |
| 4 | error de JVMTI (`mensaje` con el código) |
| 5 | truncado (había más que `max`, se agotó el tiempo —10 s por recorrido del heap, 5 s para retenidos— o la cola de respuestas se llenó) |
| 6 | argumento inválido (banderas incompatibles, índice fuera de rango, abrir un primitivo, `String`, `null` o un estático de una clase sin inicializar) |

El registro de clases lleno (64 Ki) también da 5, con su mensaje.

**`REPLY_STATUS` con la cola llena**: `inspector-mem` reintenta mandarlo cada 10 ms mientras el mismo cliente siga conectado sin leer (sin límite de tiempo; una respuesta de otra generación se descarta). Un cliente que no lee deja ese hilo girando durante toda la conexión.

**`OBJ_REFERRERS` termina siempre en `REPLY_STATUS`**: `HEAP_REFS` (status 0, o 5 si se cortó por `max`, por tiempo o por el tope de la trama) y enseguida `REPLY_STATUS` con el mismo status, `count` = referentes enviados y `pausaNs` = lo que duró `FollowReferences` (para avisar la pausa). Handle vencido → solo `REPLY_STATUS` 3, sin `HEAP_REFS`. Handle de clase → solo `REPLY_STATUS` 6 ("retenido por de una clase: no disponible": ART no informa quién referencia un objeto `Class`). Si el `HEAP_REFS` no entró en la cola, llega solo el `REPLY_STATUS` 5.

### Búsqueda de texto (`HEAP_FIND` bandera 4)

Por cada coincidencia, un `HEAP_OBJECT` y enseguida su `HEAP_REFS` (mismo `reqId`), en orden de handle; después `REPLY_STATUS`. El `HEAP_OBJECT` es el String, `char[]` o `byte[]` que coincidió y lleva cuatro campos sintéticos, en este orden:

| campo | tipo | valor |
|---|---|---|
| `(texto)` (String y `char[]`) o `(bytes)` (`byte[]`) | `Ljava/lang/String;` / `[B` | el **extracto**: ventana de hasta 400 unidades que arranca 48 antes de la coincidencia; `desde` = su inicio. El `STRING` va en UTF-8 modificado; marca `truncated` si el extracto no llega al final del texto o se pasa de `LIMITS`. El `BYTES` lleva `totalLen` = lo que queda del arreglo desde `desde` (`truncated` si hay más que el extracto) |
| `(posición)` | `I` | dónde coincidió, en el texto entero: unidades UTF-16 (String, `char[]`) o **bytes** (`byte[]`). El índice dentro del extracto es `posición - desde` |
| `(codificación)` | `Ljava/lang/String;` | `utf8`, `utf16le`, `utf16be` o `raw` (`byte[]`: la que coincidió; si UTF-16LE y BE caen a un byte de distancia es el mismo texto desalineado y se queda la posición par, si no la menor) o `utf16` (String y `char[]`) |
| `(largo)` | `I` | largo de la coincidencia en las mismas unidades que `(posición)` (en `byte[]` UTF-16 son 2 bytes por carácter) |

Los arreglos llevan `largoArreglo` real; el String, `0xFFFFFFFF`. Topes: `max` ≤ 1000 coincidencias (por defecto 100) y además `handles libres / 9` (cada coincidencia puede etiquetar hasta 8 retenedores). Cada `HEAP_REFS` trae hasta 8 retenedores; su `status` es 5 si hubo más de 8, si se agotaron los 5 s de `FollowReferences` o si éste falló (en ese caso sin retenedores): solo marca los retenedores de **esa** coincidencia, no recorta la búsqueda. Las raíces de pila y JNI local llevan como `vía` el método. `REPLY_STATUS.count` = coincidencias halladas (puede ser mayor que los pares enviados si el recolector liberó alguna antes del envío); `pausaNs` = recorrido del heap + `FollowReferences`; status 5 si había más que `max`, 10 s agotados (el tope se mide entre objetos y también dentro de los arreglos grandes cada 64 Ki posiciones) o la cola se llenó. Que `FollowReferences` falle o agote sus 5 s **no** pone 5 aquí (cada `HEAP_REFS` ya lo dice). `ci` pliega ASCII y Latin-1 (`A-Z`, `À-Þ` salvo `×`) en String, `char[]` y UTF-16 dentro de `byte[]`; en `byte[]` UTF-8 solo ASCII (con la cola llena no salen más pares y el objeto sin su `HEAP_REFS` se descarta).

**Sin cancelación**: no hay comando para cancelar un recorrido. Un pedido ya tomado por el hilo de memoria sigue hasta terminar o agotar su tiempo (10 s / 5 s); mientras tanto cualquier otro comando de memoria recibe `REPLY_STATUS` 1 (ocupado). Si el cliente se va, lo que ese pedido conteste se descarta (generación del cliente), un pedido todavía no tomado se salta sin ejecutarse, y al quedar libre el hilo borra los handles de objeto de ese cliente.

### Orden garantizado

Por conexión. En cada vuelta (cada 20 ms o antes si un ring se llena) el emisor manda, en este orden:

1. **`HELLO`** (solo en la primera vuelta de la conexión).
2. **`HOOK_DEF`** (en la primera vuelta todo el registro; después, los registrados desde la vuelta anterior).
3. **Respuestas** (`HOOKS_RESULT`, v3).
4. **Backlog** acumulado sin cliente (solo en la primera vuelta: ≤ 32 MiB de traza + ≤ 8 MiB de ganchos, tramas completas).
5. **Rings** (lo drenado en esa vuelta, en vivo).

Ni los `HOOK_DEF` ni las respuestas pasan por rings ni backlog: los `HOOK_DEF` van a un registro que se reenvía tras cada `HELLO`, y las respuestas van a una cola del cliente actual (≤ 64 KiB por trama, 256 KiB en total; sin cliente o llena se descartan; al irse el cliente se vacía, así que una respuesta nunca llega a otro cliente). Consecuencias:

- Cada `key` tiene su `METHOD_DEF` antes de su primer `ENTER`/`EXIT` **en esa conexión**, y cada `hookId` tiene su `HOOK_DEF` antes de su primer `HOOK` en esa conexión.
- Todo `HOOK_DEF` que el agente registró antes de responder llega antes que la respuesta.
- Un `HOOK` de un gancho recién agregado con `HOOKS_ADD` **puede llegar antes** que su `HOOKS_RESULT`: el gancho se arma antes de encolar la respuesta, y si dispara, su evento se puede drenar en una vuelta anterior. Su `HOOK_DEF` siempre llega antes que los dos. El Inspector no debe suponer "respuesta antes que eventos".

Los ganchos están siempre activos (no dependen de `START`). Cada hilo emite su `THREAD` antes de su primer evento tras conectar un cliente y tras cada `START` (y al nacer, si la captura está encendida). El orden de ejecución se garantiza solo **dentro de un hilo y un canal** (traza o ganchos): cada canal tiene su propio ring y se drenan por separado, así que un `HOOK` ocurrido entre un `ENTER` y su `EXIT` puede llegar después del `EXIT`. Entre canales y entre hilos no hay orden total: usar `ts`.

### Valores (`value` = `u8 tag` + datos)

| tag | tipo | datos |
|---|---|---|
| 0 | VOID | — |
| 1 | NULL | — |
| 2 | INT | `i32` |
| 3 | LONG | `i64` |
| 4 | FLOAT | `f32` |
| 5 | DOUBLE | `f64` |
| 6 | BOOL | `u8` |
| 7 | CHAR | `u16` (UTF-16) |
| 8 | STRING | `u8 truncated`, `str` (cortado en `LIMITS` bytes sin partir un carácter UTF-8) |
| 9 | OBJECT | `str classSig`, `u32 identityHash` |
| 10 | ARRAY | `str classSig`, `u32 length`, `u32 identityHash` |
| 11 | BOXED | `str classSig`, `value` (anidado, profundidad ≤ 8) |
| 12 | UNREADABLE | — (no se pudo leer sin ejecutar código de la app) |
| 13 | BYTES | `u8 truncated`, `u32 totalLen` (largo original, sin signo), `u32 n`, `n` bytes (n = min(totalLen, maxBytes); el lector rechaza n > totalLen; v2) |

Trama dorada de `HOOKS_RESULT` (reqId=7, status=0, `[(0x4000, instalado), (0x4001, no disponible)]`):

```
0e000000 09 07000000 00 0200 0040 00 0140 02
```

Trama dorada de `HOOK` (ts=1, tid=2, hookId=3, fase=1, objId=4, values=[BYTES "hi" no truncado de largo 2]):

```
25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869
```

!!! note "El agente no ejecuta código de la app"
    Los valores se leen solo con JNI/JVMTI: el agente nunca ejecuta código Java de la app (ni `toString()`).

## Inspector → agente (comandos)

| type | nombre | payload |
|---|---|---|
| 0x81 | START | — enciende MethodEntry/Exit |
| 0x82 | STOP | — los apaga |
| 0x83 | FILTERS | `u16 n`, `str × n` (include), `u16 m`, `str × m` (exclude); prefijos con puntos (`com.foo.`) |
| 0x84 | LIMITS | `u32 maxStringBytes` [+ `u32 maxBytes`] — tope de STRING y de BYTES por valor; el agente acota ambos a 64 KiB. Con el payload de 4 bytes (v1) `maxBytes` queda como estaba; cualquier otro largo que no sea 4 u 8 corta la conexión |
| 0x85 | HOOKS_ADD | v3: `u32 reqId` (≠ 0 por convención; el agente no lo valida y responde con el mismo `reqId`, también si es 0), `u16 n` (≤ 64; más → `HOOKS_RESULT` status 1), `str línea × n` (ver [Gramática de ganchos](#gramatica-de-ganchos-v3)). Respuesta: `HOOKS_RESULT` con el mismo `reqId`. Idempotente: una línea cuyo (clase, método, firma) ya existe devuelve el `hookId` existente. Solo a agentes que anunciaron v3. La trama entera debe caber en 64 KiB (`Commands.hooksAdd` lo exige): una más grande corta la conexión |

Trama dorada de `HOOKS_ADD` (reqId=1, líneas=`["a"]`):

```
0c000000 85 01000000 0100 01000000 61
```

### Comandos de la fase 5 (memoria)

| type | nombre | payload |
|---|---|---|
| 0x86 | HEAP_HISTO | fase 5: `u32 reqId`, `u16 top`. Respuesta: `HEAP_HISTO_RESULT` (o `REPLY_STATUS` si falla) |
| 0x87 | HEAP_FIND | `u32 reqId`, `str classSig`, `u32 max`, `u8 flags` (1 subclases, 2 filtrar por hash, **4 texto**, **8 clases**), `u32 hash`; **solo con la bandera 4** siguen `u8 dónde` (1 `String`, 2 `char[]`, 4 `byte[]`), `u8 modo` (1 sin distinguir mayúsculas, 2 patrón en bytes crudos), `u32 n` (1–256), `n` bytes de patrón. 4 y 8 son excluyentes entre sí y con 1/2 (si no, status 6) y con 4 la `classSig` va vacía. Un `HEAP_OBJECT` por objeto y al final `REPLY_STATUS` (count = total; 5 si había más que `max`). Con la bandera 4 cada coincidencia llega como **un par** del mismo `reqId`: `HEAP_OBJECT` y `HEAP_REFS` de quién la retiene. Con la 8, un `HEAP_OBJECT` "vista de clase" (`largoArreglo = 0xFFFFFFFE`) por clase cargada con esa firma |
| 0x88 | OBJ_OPEN | `u32 reqId`, `u64 handle` (de objeto, o **de clase** con el bit 62: estáticos), `u32 índice` (`0xFFFFFFFF` = el propio objeto o la vista de la clase), `u32 desde`. Termina en `REPLY_STATUS` |
| 0x89 | OBJ_REFERRERS | `u32 reqId`, `u64 handle`, `u16 max`. Respuesta: `HEAP_REFS` y después siempre `REPLY_STATUS` (con `pausaNs`); handle vencido → solo `REPLY_STATUS` 3; handle de clase → solo `REPLY_STATUS` 6 |
| 0x8A | ALLOC_START | `u32 reqId`, `u32 cadaN`, `u32 maxMs`. `REPLY_STATUS` al empezar y `ALLOC_STATS` al terminar, ambos con su `reqId` |
| 0x8B | ALLOC_STOP | `u32 reqId`. Termina en `REPLY_STATUS` |

Tramas doradas de `HEAP_FIND`:

- (reqId 1, `"La;"`, max 200, flags 3, hash 42): `15000000 87 01000000 03000000 4c613b c8000000 03 2a000000`
- de texto (reqId 4, `""`, max 100, flags 4, hash 0, dónde 7, modo 1, patrón `"fx"`): `1a000000 87 04000000 00000000 64000000 04 00000000 07 01 02000000 6678`

Todos los comandos de memoria llevan `reqId ≠ 0` y uno mal formado (o con `reqId` 0) corta la conexión.

El agente **ignora** los comandos que no conoce (tipo desconocido = no-op); una trama mal formada de un tipo conocido corta la conexión.

## Intervención (fase 7)

La versión del protocolo **sigue en 3**. Mensajes `0x11-0x14` y comandos `0x8C-0x95`, los siguientes libres tras los de la fase 5 (la fase 9 usa `0x16-0x17` y `0x97-0x98` y deja `0x15` / `0x96` sin uso; hay pruebas en C++ y Kotlin que fallan si dos constantes chocan).

!!! warning "Solo con `allow intervene`"
    Los comandos de intervención solo se aceptan con `allow intervene` en el archivo de arranque (`cfg=`): sin esa línea el agente contesta `REPLY_STATUS` 9 "no permitido", no pide las capacidades extra y `AGENT_CAPS` no anuncia los bits 4/8/16. El Inspector tampoco manda nada de esto sin el ajuste de la app.

Todos los comandos llevan `u32 reqId ≠ 0`; uno mal formado (reqId 0, bytes de sobra, valor fuera de rango) corta la conexión, como los de memoria.

### `ivalue` (valor de entrada)

`u8 kind` + datos. **Los `kind` son un espacio propio: no son los tags de valor de `HOOK`.**

| kind | tipo | datos |
|---|---|---|
| 0 | null | — |
| 1 | int | `i32` |
| 2 | long | `i64` |
| 3 | float | `f32` |
| 4 | double | `f64` |
| 5 | boolean | `u8` 0/1 |
| 6 | char | `u16` |
| 7 | byte | `i8` |
| 8 | short | `i16` |
| 9 | String | `str` |
| 10 | handle | `u64` (objeto ya etiquetado) |
| 11 | boxed | `str classSig` + un `ivalue` **primitivo** de un solo nivel; la clase tiene que ser la `java.lang` que corresponde: `Integer` con int, etc. |

Un boxed dentro de otro boxed, o con interior no primitivo o que no cuadra, está mal formado. Tramas doradas: String `"hi"` = `09 02000000 6869`, int 42 = `01 2a000000`, handle 5 = `0a 0500000000000000`.

`local` = `str nombre`, `str firma`, `u16 slot`, `u64 handle` (0 si no es objeto o es null), `value` (el de `HOOK`).

### Mensajes agente → Inspector

| type | nombre | payload |
|---|---|---|
| 0x11 | IV_PARKED | `u32 parkId`, `u16 bpId`, `u8 motivo` (0 punto, 1 paso), `u64 ts`, `u32 tid`, `u32 timeoutMs`, `u64 thisHandle` (0 si estático), `u16 nf`, `(str clase, str método, str firma, i64 location, i32 línea) × nf`, `u16 nl`, `local × nl` (marco 0) |
| 0x12 | IV_RESUMED | `u32 parkId`, `u8 motivo` (0 orden, 1 tiempo agotado, 2 deshacer todo, 3 cliente desconectado), `u64 pausaNs` |
| 0x13 | IV_FRAME | `u32 reqId`, `u32 parkId`, `u16 depth`, `u16 nl`, `local × nl` — respuesta de `IV_INSPECT` (es un `Reply`) |
| 0x14 | IV_EVENT | `u64 ts`, `u32 tid`, `u8 tipo`, `u16 ruleId`, `u64 objId`, `str detalle` |

`IV_EVENT.tipo`:

| tipo | significado |
|---|---|
| 0 | devolvió |
| 1 | argumento cambiado |
| 2 | local cambiado |
| 3 | respuesta de red servida |
| 4 | ALPN degradado |
| 5 | hilo principal bloqueado por un hilo en pausa |
| 6 | disparo sin pausa (límite de 4 hilos en pausa) |
| 7 | llamada externa (fase 9) |
| 8 | regla no aplicada (`detalle` = motivo; también "conexión ambigua" si dos conexiones vivas comparten `objId`) |

Caminos de salida: `IV_PARKED`, `IV_RESUMED` e `IV_FRAME` salen por la cola de respuestas (`emitterReply(gen, …)`, también desde el hilo en pausa; si el cliente que lo pausó ya se fue, se descartan). `IV_EVENT` sale por los rings, **canal de ganchos** (`channelOf(0x14) = Hooks`; los descartes se cuentan). Una trama de respuesta cabe en 64 KiB.

Trama dorada de `IV_EVENT` (ts 1, tid 2, tipo 3, ruleId 4, objId 5, `"ok"`): `1e000000 14 0100000000000000 02000000 03 0400 0500000000000000 02000000 6f6b`.

### Comandos Inspector → agente

| type | nombre | payload |
|---|---|---|
| 0x8C | IV_BP_SET | `u32 reqId`, `u16 bpId`, `str classSig`, `str método`, `str firma`, `i32 línea` (−1 = entrada), `u8 flags` (1 una vez, 2 solo hilo principal; 0..3), `u32 timeoutMs` (0 = por defecto), `str condición`. `count` = 1 instalado / 0 pendiente |
| 0x8D | IV_BP_CLEAR | `u32 reqId`, `u16 bpId` |
| 0x8E | IV_RESUME | `u32 reqId`, `u32 parkId` (`0xFFFFFFFF` = todos), `u8 modo` (0 continuar, 1 paso dentro, 2 paso por encima, 3 salir del método) |
| 0x8F | IV_INSPECT | `u32 reqId`, `u32 parkId`, `u16 depth`. Responde `IV_FRAME` |
| 0x90 | IV_SET_LOCAL | `u32 reqId`, `u32 parkId`, `u16 depth`, `u16 slot`, `ivalue` |
| 0x91 | IV_RULE_SET | `u32 reqId`, `u16 ruleId`, `str classSig`, `str método`, `str firma`, `u8 acción` (0 devolver, 1 argumento), `u8 argIndex`, `ivalue`, `str condición`, `u8 flags` (1 una vez) |
| 0x92 | IV_RULE_CLEAR | `u32 reqId`, `u16 ruleId` |
| 0x93 | IV_NET_RULE_SET | `u32 reqId`, `u16 ruleId`, `str método` (≤ 16 bytes; vacío = cualquiera), `str patrón` (≤ 512 bytes), `u8 flags` (1 una vez), `u32 n`, `n` bytes (respuesta HTTP/1.1 completa, ≤ 4 MiB) |
| 0x94 | IV_NET_RULE_CLEAR | `u32 reqId`, `u16 ruleId` |
| 0x95 | IV_CLEAR_ALL | `u32 reqId` |

Todos terminan en un `REPLY_STATUS` salvo `IV_INSPECT` (`IV_FRAME`). **Tope propio de `0x93`**: el agente compara el largo de la trama contra un tope por tipo (lee primero el byte de tipo): `0x93` admite hasta 4 MiB + 64 KiB, el resto de los comandos 64 KiB (`kMaxCommand`), y pasarse corta la conexión. En el Inspector, `Commands.MAX_COMMAND_BYTES` sigue en 64 KiB y `Commands.MAX_NET_RULE_COMMAND_BYTES` (4 MiB + 64 KiB) vale solo para `ivNetRuleSet`.

Tramas doradas:

- `IV_RESUME` (reqId 7, todos, continuar) = `0a000000 8e 07000000 ffffffff 00`
- `IV_RULE_SET` (reqId 1, regla 2, `"La;"`, `"m"`, `"()I"`, devolver, arg 0, int 99, sin condición, flags 0) = `26000000 91 01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 01 63000000 00000000 00`

## API (fase 9)

La versión del protocolo **sigue en 3**. Mensajes `0x16-0x17` y comandos `0x97-0x98`. **`0x15` y `0x96` (`GET` / `GET_RESULT`) quedan reservados sin uso**: el Inspector resuelve `GET` con la vista de estáticos y `OBJ_OPEN` de la fase 5; el agente trata `0x96` como un tipo desconocido (se ignora). Bit **32** de `AGENT_CAPS` = `CAP_CALL` (`allow call` en el archivo de arranque).

!!! warning "CALL ejecuta código de la app"
    `CALL` ejecuta código de la app: solo con el permiso `allow call` (sin él, `REPLY_STATUS` 9).

Los argumentos usan el `ivalue` de la fase 7. Todos los comandos llevan `u32 reqId ≠ 0`; uno mal formado (reqId 0, bytes de sobra, más de 32 argumentos, cadena > 4096 bytes o UTF-8 inválido, banderas o `timeoutMs` > 60000 fuera de rango) corta la conexión. Un comando que el agente no puede atender (sin hook, p. ej. antes de que exista la ejecución) recibe `REPLY_STATUS` 2, nunca silencio.

### Mensajes agente → Inspector

| type | nombre | payload |
|---|---|---|
| 0x16 | CALL_RESULT | `u32 reqId`, `u8 status`, `u64 duraciónNs`, `u64 handle` (objeto devuelto, 0 si no), `value`, `str excClase`, `str excMensaje`. `status`: 0 ok, 11 la app lanzó (clase y mensaje en `exc*`), 12 venció el tiempo, 10 firma ambigua, 3 no existe, 8 tipo incompatible, 9 no permitido, 1 ocupado, 6 argumento inválido. Es un `Reply` |
| 0x17 | METHODS | `u32 reqId`, `u8 status` (0 ok, 3 la clase no existe, **5 lista truncada**: no cupo en la trama de 64 KiB y se cortó, 10 ambigua), `u16 n`, `(str clase, str nombre, str firma, u32 modificadores) × n`. Es un `Reply` |

### Comandos Inspector → agente

| type | nombre | payload |
|---|---|---|
| 0x97 | CALL | `u32 reqId`, `u8 flags` (1 en el hilo principal, 2 estático; otros bits → mal formado), `str classSig`, `str método`, `str firma`, `u64 handle` (receptor; 0 si estático), `u32 timeoutMs` (0 = el del agente; ≤ 60000), `u8 n` (≤ 32), `ivalue × n`. Payload ≤ 64 KiB |
| 0x98 | CLASS_METHODS | `u32 reqId`, `str classSig`, `u8 flags` (1 incluir heredados). Llega al hilo de memoria; no pide `allow call`. Payload ≤ 4105 bytes |

Las tres cadenas de `CALL` y la de `CLASS_METHODS` miden ≤ 4096 bytes, son UTF-8 válido (sin sobrelargos ni sustitutos) y no llevan NUL. El tope de tamaño se compara con el byte de tipo leído, antes de guardar el cuerpo.

Tramas doradas (`apiwire_test`, `WireDecoderTest`, `CommandsTest`):

- `CALL` (reqId 3, estático, `"La;"`, `"s"`, `"(II)I"`, handle 0, timeout 0, int 2 e int 3) = `32000000 97 03000000 02 03000000 4c613b 01000000 73 05000000 2849492949 0000000000000000 00000000 02 01 02000000 01 03000000`
- `CALL_RESULT` (reqId 3, status 0, 1 ns, handle 0, `INT 5`, sin excepción) = `23000000 16 03000000 00 0100000000000000 0000000000000000 02 05000000 00000000 00000000`
- `METHODS` (reqId 2, status 0, `("La;", "s", "(II)I", 9)`) = `21000000 17 02000000 00 0100 03000000 4c613b 01000000 73 05000000 2849492949 09000000`

## Archivo de arranque (`cfg=`) e `inspectord`

El archivo de arranque (`hook <línea>`, `watch <línea>` (ver [Estado en vivo](#estado-en-vivo)), `inc <prefijo>`, `exc <prefijo>`, `#` comentario; ≤ 256 KiB, UTF-8) **viaja dentro del pedido** a `inspectord` (socket abstracto `@inspectord`, solo uid del Inspector o 0 por `SO_PEERCRED`):

```
launch <pkg> 0|1 [exc=N] [cfg=<n>] [prefijos...]\n   seguido de exactamente n bytes (1 ≤ n ≤ 262144, UTF-8 válido)
```

Un `cfg=` fuera de rango, con menos bytes de los anunciados o con UTF-8 inválido se responde `err bad-cfg` sin tocar nada. El daemon atiende hasta 8 clientes a la vez (el resto recibe `err ocupado`) y cada pedido tiene que llegar entero en 10 s.

!!! warning "Reinicia el daemon tras actualizar"
    Tras actualizar el Inspector hay que reiniciar el daemon (`tools/start-daemon.ps1 -Force`): un daemon anterior a este formato toma `cfg=<n>` como prefijo y responde `err bad-include`.

El daemon escribe **su propia** copia en su carpeta de root (`/data/local/tmp/inspectord/launch-<pkg>.<único>.cfg`, creación exclusiva, 644), pasa `cfg=<ruta>` al agente y la borra al terminar el `launch` (junto con el `wrap`; si el daemon muriera a mitad, la borra al volver a arrancar). Nunca lee ni mueve archivos de las carpetas del Inspector. Entre lanzamientos no queda ningún cfg en disco, así que uno viejo no puede aplicarse a un `launch` posterior (por ejemplo, uno hecho sin el Inspector). La app lo arma en cada lanzamiento nuevo (no al reconectar) y `InspectorCtl launch --cfg <archivo>` lo lee del archivo local (sin seguir symlinks, solo archivo regular) y lo manda igual.

### Gancho de excepciones (`exception.throw` / `exception.catch`)

`HOOK` con `n` = 5 valores: `[STRING clase, mensaje (STRING u OBJ/NULL), STRING "a.b.c.método", INT línea, INT pc]`. `línea` es -1 si el método no tiene LineNumberTable (release de R8). `pc` (5.º valor) es la posición dex en unidades de 16 bits (`location` de JVMTI); los agentes antiguos mandan solo 4 valores (sin `pc`). Con R8 sin tabla de líneas los rangos del `mapping.txt` son pcs, así que el Inspector usa `pc` únicamente cuando `línea` ≤ 0. Consulta `exceptions <pkg> <sesión|live>`: `{sessionId, exceptions:[{ts, kind, cls, message, frames, raw, pc}]}`, con `raw` = `método:línea` (o `método@pc<N>` cuando `línea` ≤ 0 y hay pc) y `pc` = -1 si el agente no lo mandó.

## Gramática de ganchos (v3)

Una línea de texto por gancho; la usan el archivo de arranque del agente (`cfg=`) y `HOOKS_ADD`:

```
<clase>|<método>|<firma>|<categoría>|<nombre>|<pasos de entrada>|<pasos de retorno>
```

- `clase`: descriptor JVM (`Landroid/view/View;`, con `/`, sin puntos). `método`: identificador Java (admite `$` y el `-` de los nombres de Kotlin como `getX-impl`), `<init>` o `<clinit>`. `firma`: descriptor JNI (`(I[J)Z`).
- `categoría`: `[a-z][a-z0-9_]*`; `nombre`: `[a-z][a-z0-9_.]*` (`ui`, `ui.click`).
- Pasos separados por coma, hasta 8 por lado:
    - entrada: `this` (valor `OBJECT` de `this`: clase real + hash), `id` (objId), `argN` (N < número de parámetros, sin ceros a la izquierda) y **campos con ruta** `<origen>.<campo>:<tipo>[.<campo>:<tipo>]…` con origen `this`/`argN` y de 1 a 3 saltos; `tipo` es un descriptor JVM (`I`, `Ljava/lang/String;`, `[Ljava/lang/String;`).
    - retorno: solo `ret` (valor) e `id`. `this`, `argN` y sus campos solo en la entrada; `ret.<campo>` no existe.
- Un salto intermedio `null` → `NULL`; un campo que no existe → `UNREADABLE`.
- Siempre 7 campos separados por `|` (los de pasos pueden ir vacíos); 8 solo en una línea `capture`.

```
Landroid/view/View;|performClick|()Z|ui|ui.click|this,this.mListenerInfo:Landroid/view/View$ListenerInfo;.mOnClickListener:Landroid/view/View$OnClickListener;,this.mID:I|
Lx/A;|m|(I[J)Z|c|c.n|arg1|ret,id
```

### Categoría `capture` (fase 5)

```
<clase>|<método>|<firma o *>|capture|<nombre>|<pasos de entrada>|<pasos de retorno>[|<opciones>]
Lcom/example/fixture/Sesion;|iniciar|*|capture|cap.Sesion.iniciar|this*1,args*3|ret*3|nodos=128,ms=2,porSeg=20
```

- Solo pasos de copia profunda `<origen>*<n>` con `n` de 1 a 8 (un solo dígito): `this*n`, `argN*n` y `args*n` (todos los argumentos) en la entrada (se copian en el instante de la llamada) y `ret*n` en el retorno. Sin pasos comunes (`id`, `argN` sin `*n`, campos).
- Firma `*` (solo en `capture`): todas las sobrecargas del nombre con el mismo `hookId`. Un `argN` que una sobrecarga no tiene → `UNREADABLE`. El `nombre` de una captura admite mayúsculas (`[A-Za-z][A-Za-z0-9_.]*`).
- 8.ª columna opcional (nunca vacía; si no hay opciones, 7 columnas), separadas por coma (valores por defecto / máximo):

    | opción | por defecto / máx. | significado |
    |---|---|---|
    | `nodos=` | 128 / 1024 | nodos por copia |
    | `campos=` | 64 / 512 | campos por objeto |
    | `elems=` | 32 / 256 | elementos por arreglo |
    | `bytes=` | 16 384 / 60 000 | por copia |
    | `ms=` | 2 / 20 | por disparo: todas las copias de una llamada comparten ese tiempo; de la raíz de cada copia salen siempre la cabecera y sus primeros 32 campos/elementos |
    | `porSeg=` | 1000 / 1000 | freno por llamadas |
    | `rafaga=` | 1000 / 1000 | freno por llamadas |
    | `off` | — | pausada |

    Cada una ≥ 1. Opción desconocida o fuera de rango → línea inválida. `porSeg`/`rafaga` son solo un freno por llamadas (un método caliente de copias vacías); el límite real es el **presupuesto de bytes** de cada gancho capture, fijo en el agente: 32 KiB/s sostenidos y 1 MiB de ráfaga (se cobra el tamaño real de cada `HOOK`). El tiempo de preparar una clase nueva (registro y layout de campos, una vez por clase) no cuenta para `ms`.
- Un `HOOK` de captura lleva como valores `INT omitidas`, `INT recortadas`, `STRING firma` y `BYTES copia…`; el resumen por segundo lleva solo los dos `INT`. La copia es el formato siguiente.
- Identidad de una línea `capture`: (clase, método, firma, nombre). Repetirla (archivo de arranque o `HOOKS_ADD`) con otros pasos u opciones **actualiza** el gancho (mismo `hookId`; el agente publica la especificación nueva, tope 1024 distintas por proceso); con otro nombre es otra captura. Una captura nunca coincide con un gancho común del mismo método: los dos disparan. Si la actualización no se puede aplicar (tope de 1024 especificaciones o almacén lleno), esa línea responde estado 2 (no disponible) con `hookId` 0xFFFF, pero la captura **sigue activa con la especificación anterior**.
- En el agente, por disparo con pasos: presupuesto de bytes, una ficha de la cubeta (`porSeg`/`rafaga`) y lugar para la trama (32 KiB de reserva en el ring de ganchos del hilo, o a lo sumo 2 MiB pendientes fuera del ring); sin presupuesto, sin ficha, sin lugar, con una excepción Java ajena pendiente o con la trama descartada → `omitidas` +1 (acumulado por gancho, nunca en silencio); una copia con banderas → `recortadas` +1. Firma `*`: no se arman las sobrecargas nativas, abstractas ni los puentes/sintéticos. Un `BYTES` por objeto copiado, en el orden de los pasos: pasos `"this"`, `"arg0"`… (`args*n` = uno por argumento de la sobrecarga que corrió, hasta 8) y `"ret"`; un primitivo es una copia sin nodos con la raíz por valor; un `argN` que la sobrecarga no tiene, o `this` de un método estático, es una raíz `UNREADABLE`. `HOOK.objId` = 0. El resumen sale (fase 0, `objId` 0) a lo sumo una vez por segundo y gancho, solo si los contadores cambiaron desde el último `HOOK` de ese gancho.

**Copia** (contenido del `BYTES`): `u8 versión` (=1), `u8 banderas` (2 = se cortó algo por el tope de bytes; las demás las pone el agente según lo recortado), `str paso` (`"ret"`, `"this"`…), `u16 hijoRaíz` (índice de nodo de la raíz; `0xFFFF` = ninguno), `value raíz`, `u16 nNodos`, y por cada nodo: `str classSig`, `u32 hash`, `u32 largoArreglo` (`0xFFFFFFFF` no es arreglo), `u16 nCampos`, `(str nombre, str tipo, u16 hijo, value) × nCampos` (`hijo` = índice de nodo, `0xFFFF` = no copiado; un índice ≥ `nNodos` también es "no copiado"). Cualquier prefijo es decodificable: los nodos incompletos se descartan.

Banderas: 1 tiempo (`ms`), 2 bytes (`bytes`), 4 nodos (`nodos`), 8 campos/elementos (`campos`/`elems`), 16 error JNI (excepción limpiada o clase sin layout).

Profundidad `n`: la raíz es el nivel 1 y se copian nodos hasta el nivel `n` (más abajo el campo sale con su `value` `OBJECT`/`ARRAY` y `hijo` 0xFFFF). Campos de un objeto: los de instancia de la clase real hacia arriba (el orden de `OBJ_OPEN`; un campo sombreado repite el nombre, sin la clase que lo declara); `tipo` = descriptor declarado. Elementos de un arreglo: nombre `"[i]"` y `tipo` = descriptor del componente. `String` y `char[]` → `STRING` (UTF-8 modificado), `byte[]` → `BYTES`, boxed → `BOXED` (todos sin nodo); los demás arreglos primitivos son nodos con hasta `elems` elementos.

Trama dorada (paso `"ret"`, raíz `La;@1` → nodo 0 con `x:I = 7`, `s:Ljava/lang/String; = "k"` y `yo:La;` → nodo 0, el ciclo; 122 bytes):

```
01 00 03000000 726574 0000 09 03000000 4c613b 01000000 0100 03000000 4c613b 01000000 ffffffff 0300
01000000 78 01000000 49 ffff 02 07000000 01000000 73 12000000 4c6a6176612f6c616e672f537472696e673b ffff 08 00 01000000 6b
02000000 796f 03000000 4c613b 0000 09 03000000 4c613b 01000000
```

Casos válidos (`ok <línea>`) e inválidos (`bad <línea>`) compartidos por los tests de C++ y de Kotlin: `agent/test/data/hooklines.txt`.

## Filtros

- Un método coincide según el **prefijo más largo** que case con su clase, entre include y exclude; a igual largo gana exclude. Sin include, coincide todo lo no excluido.
- Filtro de arranque (antes de que conecte el Inspector, `trace=1`): include del launch + exclusiones del preset "app" (`agent/test/data/preset.txt`, compartido por los tests de C++ y Kotlin). El daemon solo transporta include; los **exclude del usuario** (y los silenciados) llegan con `FILTERS` en cuanto conecta el Inspector.

## Versionado y extensión

- `HELLO.version` = versión del protocolo del agente. El Inspector soporta hasta `AgentMessage.PROTOCOL_VERSION` (= 3: acepta agentes v1, v2 y v3); si el agente anuncia una mayor, la sesión pasa a FAILED con "protocolo vN no soportado".
- v1 → v2: tipos `HOOK_DEF`/`HOOK`, tag de valor 13 `BYTES`, `DROPPED` con desglose por canal y `LIMITS` con `maxBytes`. Un agente v1 no entiende el `LIMITS` de 8 bytes (corta la conexión): el Inspector solo debe mandarlo a agentes que anunciaron v2.
- v2 → v3: comando `HOOKS_ADD` (0x85) y su respuesta `HOOKS_RESULT` (0x09), con la gramática de ganchos. Sin tags de valor nuevos. Un agente v2 ignora `HOOKS_ADD` (nunca respondería): el Inspector solo lo manda si vio `HELLO ≥ 3`.
- **Tipos de mensaje nuevos** (agente → Inspector) no requieren subir la versión: el Inspector los decodifica como `AgentMessage.Unknown(type, payload)`, los salta y los cuenta (visible en la sesión). Por eso todo mensaje nuevo debe ser autocontenido (nada en él puede ser necesario para entender los demás).
- Cambiar el formato de un tipo existente o añadir **tags de valor** sí requiere subir `version` (un tag desconocido no se puede saltar sin conocer su tamaño).
- Comandos nuevos (Inspector → agente): el agente viejo los ignora, así que el Inspector no debe depender de su efecto sin haber visto la versión adecuada en `HELLO`.

### Convención `reqId`

Los comandos que esperan **respuesta** (`HOOKS_ADD` desde v3; los de inspección bajo demanda de fases futuras) llevan como primer campo del payload un `u32 reqId` elegido por el Inspector (distinto de 0, único entre los pendientes de esa conexión). La respuesta es un mensaje agente → Inspector cuyo primer campo es el mismo `u32 reqId`, seguido de un `u8 status` (0 = ok) y los datos (`AgentMessage.Reply` en el Inspector). Las respuestas van por el canal de respuestas del agente (ver [Orden garantizado](#orden-garantizado)): llegan después de los `HOOK_DEF` que el agente registró antes de responder. Los comandos sin respuesta (0x81–0x84) no llevan `reqId`. Con un solo cliente por agente, otras herramientas hablan con el agente **a través del servicio del Inspector**, que reescribe los `reqId`.

## Consultas de memoria desde la PC

Socket `@inspector.app` (fase 5, Task 10). `heap-histo|heap|object|referrers|alloc|statics|heap-text` (más `capture|captures|capture-get`, pendientes de 7b/8b) responden `ok <n>` + JSON con `sessionId` y `pauseMs`.

- Texto libre (patrón de `heap-text`, `--sig`, `--text`) y clases de arreglo (`[I`, `[Ljava/lang/String;`) viajan con `%XX` (UTF-8 / ASCII imprimible); `tools/ctl.ps1` los codifica solo. Patrón máx. 128 caracteres.
- `object`/`statics --field` devuelven `{"sessionId","pauseMs","truncated","object":{"handle","class","hash","hashHex","size","arrayLen"?,"from"?,"fields":[…]}}` (el objeto va envuelto; es el mismo formato que un elemento de `heap`).
- Todo `hash` (con signo) trae `hashHex`, que es lo que acepta `object <Clase>@<hashHex>`.
- Los handles valen mientras dure la conexión con el agente (no se reutilizan entre conexiones); si no, `err El objeto ya no existe (GC)…`. Un handle sin fijar puede recolectarlo el GC: `pin <pkg> <handle>` / `unpin <pkg> <handle|all>` (y `call … --pin`) lo mantienen vivo hasta que se suelta o el cliente se va (máx. 256 por app).
- Si la PC cierra el socket a mitad de una consulta, esta sigue hasta su fin (máx. ~65 s; alloc, su ventana + 65 s) y retiene la ranura y el agente.

## Memoria nativa (solo lectura)

Sin subir la versión (sigue en 3). Comandos `0x99-0x9A` (llegan al hilo de memoria, mismo `reqId != 0` y las mismas capacidades que el heap) y mensajes `0x18-0x19`.

| Tipo | Nombre | Payload |
|---|---|---|
| 0x99 | MODULES | `u32 reqId` |
| 0x9A | NATIVE_READ | `u32 reqId`, `u64 dirección`, `u32 largo` (1..65536) |
| 0x18 | MODULES (respuesta) | `u32 reqId`, `u16 n`, `(str nombre, str ruta, u64 base, u64 tamaño) × n` (`dl_iterate_phdr`; tamaño = extensión de los PT_LOAD). Es un `Reply` |
| 0x1A | NATIVE_HITS | `u32 reqId`, `u8 truncated`, `u64 escaneados`, `u16 n`, n x (`u64 dirección`, `u8 offsetPatrón`, `u8 nCtx`, `nCtx` bytes). Respuesta de NATIVE_FIND (0x9B: `u32 reqId`, `u16 max`, `str módulo` ("" = todo), `u16 largo` 1..256, bytes) |
| 0x1E | DEX_HITS | `u32 reqId`, `u8 truncated`, `u64 escaneados`, `u64 nextFrom`, `u16 n`, n x (`u64 dirección`, `u32 size`, `u8 ver` (0 = cdex), `u8 flags` (bit0 checksumOk, bit1 fileBacked), `str región`). Respuesta de DEX_SCAN (0xA5: `u32 reqId`, `u16 max` 1..64, `u8 flags` (bit0 all), `u64 from`, `u64 to` (0 = sin límite)); solo con `CAP_DEX_SCAN` (65536) |
| 0x19 | NATIVE_BYTES | `u32 reqId`, `u64 dirección`, `u32 n`, `n` bytes. Es un `Reply`; un error llega como `REPLY_STATUS` 6 |

`NATIVE_READ` solo copia si TODO `[dirección, dirección+largo)` cae dentro de UNA región de `/proc/self/maps` con permiso `r` (`rangeReadable`); si no, `REPLY_STATUS` 6 sin leer. La resolución `módulo+offset` -> dirección la hace la PC con `MODULES`.

## Estado en vivo

Sin subir la versión (sigue en 3). Comandos `0x9F-0xA1` y los bits `256`/`512`/`1024` de `AGENT_CAPS`. Vigilar no exige `allow intervene`. Un agente viejo ignora el comando; el Inspector solo lo manda si vio el bit 512.

| Tipo | Nombre | Payload |
|---|---|---|
| 0x9F | STATE_WATCH | `u32 reqId` (≠ 0), `u8 tipo`; tipo 0 (campo): `str clase` (`Lpaquete/Clase;` en forma interna, ≤ 4096; cada tramo entre `/` es un nombre válido), `str campo` (1..256 bytes, nombre no calificado de la JVM —sin `.` `;` `[` `/` `<` `>`, ni `\|` ni espacios o controles; `$`, `_`, dígitos y unicode valen— o `*` = todos), `str firma` (≤ 4096; `""` = cualquiera), `u8 flags` (0, o 1 = leer el valor actual de los objetos vivos al armar). Sin bytes de sobra; tipos 1 (watchpoint de hardware) y 2 (sondeo de región): `str módulo` (≤ 128, `""` = `valor` es una dirección absoluta), `u64 valor` (offset en el módulo o dirección), `u32 largo`, `u32 periodoMs`. Tipo 1: largo 1, 2, 4 u 8 y periodo 0; tipo 2: largo 1..4096 y periodo 20..60000. Fuera de rango = `REPLY_STATUS` 6 con el motivo (la alineación se comprueba al instalar) |
| 0xA0 | STATE_UNWATCH | `u32 reqId` (≠ 0), `u16 watchId` |
| 0xA1 | STATE_FRAMEWORKS | `u32 reqId` (≠ 0), `u8 on` (0 o 1; otro valor = `REPLY_STATUS` 6; bytes de sobra cortan la conexión). Enciende o apaga los ganchos de categoría `state` (contenedores estándar); responde `REPLY_STATUS` 0 con `count = on`. Solo si se vio el bit 1024 |

`0xA2` PIN (sin subir versión; llega al hilo de memoria; exige el bit `CAP_HEAP`): `u32 reqId` (≠ 0), `u8 modo` (1 fijar, 2 soltar, 3 soltar todos), `u64 handle` (se ignora con modo 3). Responde `REPLY_STATUS`: 0 con `count` = objetos afectados, 3 el objeto ya no existe (GC), 5 tope de 256 fijados por app, 6 una clase no se fija. El agente guarda una global ref por handle fijado; se sueltan con `unpin`, `unpin all` o al irse el cliente (generación distinta). `CALL` admite además el bit 8 de `flags` (fijar el objeto devuelto); si el fijado falla, la llamada ya corrió y el `CALL_RESULT` status 0 trae el motivo en `excMessage`.

- Los ids de vigilancia empiezan en `0x7000` (`kStateWireBase`); tope de 256 vigilancias (`kStateMaxWatches`). Las nativas (tipos 1 y 2) usan ids desde `0x7100` (`kStateNativeWireBase`), tope 32 (`kStateMaxNative`).
- Un `tipo` que el agente no conoce se acepta sin leer el resto y se contesta `REPLY_STATUS` 2 (no soportado). Solo corta la conexión una trama mal enmarcada: `reqId` 0, largos que no cuadran, bytes de sobra o faltantes. Una trama bien enmarcada con contenido inválido (clase o campo con caracteres no válidos, campo de más de 256 bytes, módulo de más de 128, largo o periodo fuera de rango, `flags` > 1) se contesta `REPLY_STATUS` 6 con el motivo en español y la conexión sigue: una vigilancia guardada mala no puede tumbar la sesión en cada arranque.
- Idempotente: la misma (clase, campo, firma) devuelve el mismo id, no una vigilancia nueva. Los eventos de un mismo campo y objeto por encima de 50/s (tope por vigilancia, objeto y campo: en una vigilancia `Clase.*` cada campo tiene el suyo) se agrupan (`agrupados=N`; el valor actual sigue exacto).
- Las vigilancias sobreviven a la desconexión del cliente: sus eventos van al backlog y, al reconectar, no se duplica ninguna.
- Cada escritura de un campo vigilado sale como `HOOK` (categoría `state`): `hookId` = id de la vigilancia, fase 1, `objId` = etiqueta JVMTI del objeto (0 si el campo es estático), valores `[nuevo, STRING campo, OBJECT dueño | NULL (estático), STRING escritor, INT agrupados]`. El nuevo usa el codificador de los ganchos con `STRING` acotado a `min(límite vigente, 4096)`; el escritor es el método que hizo el `putfield` (`paquete.Clase.método`). Si dos vigilancias miran el mismo campo, sale un `HOOK` por cada una. Con `flags` 1 en un alta nueva (o reactivada) con la clase ya cargada, el agente lee el valor actual (estáticos de una clase inicializada y hasta 256 instancias por clase, 1024 valores en total; lo que sobra se omite y se cuenta en el log del agente) y lo emite con la misma forma en fase 0 y escritor `""`. Límite conocido: la lectura inicial solo ve instancias de la clase exacta de la vigilancia (`IterateThroughHeap` con clase, comprobado en ART: una vigilancia sobre `Landroid/app/Activity;` no lee la `MainActivity` viva); las escrituras en vivo sí llegan desde las subclases. Recorre el heap entero (con la app en pausa) una vez por clase.
- Efecto lateral: vigilar etiqueta con JVMTI los objetos que escriben el campo (y los que recorre la lectura inicial). Esa etiqueta es su identidad (`objId`) y **no** se borra al irse el cliente, a diferencia de los handles de *Memoria*; si el objeto ya tenía etiqueta (un handle o un tag de clase) se usa esa; un handle de *Memoria* sí se borra al irse su cliente, y desde ahí el objeto sale con una etiqueta nueva.
- Tramas doradas:
    - `STATE_WATCH` campo `("La;", "x", "", flags 1)` = `17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01`
    - `STATE_UNWATCH` (reqId 2, id `0x7000`) = `07000000 a0 02000000 0070`
    - nativo hw (`"libx.so"`, `0x10`, largo 4, periodo 0, reqId 1) = `21000000 9f 01000000 01 07000000 6c6962782e736f 1000000000000000 04000000 00000000`
    - sondeo (módulo `""`, valor `0xfffffff700001000`, largo 64, 100 ms, reqId 2) = `1a000000 9f 02000000 02 00000000 00100000f7ffffff 40000000 64000000`
- Contenedores estándar (StateFlow, LiveData, Compose `MutableState`): ganchos dinámicos (`hook` del cfg o `HOOKS_ADD`) de categoría `state`, que **solo admite pasos de entrada** (7.ª columna vacía; si no, `"la categoria state solo admite pasos de entrada"`). Ej.: `Lkotlinx/coroutines/flow/StateFlowImpl;|setValue|(Ljava/lang/Object;)V|state|state.flow|arg0,this|`. La categoría arranca **apagada** (sus ganchos se arman sin breakpoints) hasta `STATE_FRAMEWORKS` 1. Cada disparo sale como `HOOK` con el `hookId` del gancho, **fase 1**, `objId` = etiqueta JVMTI de `this` (0 en un método estático), valores `[valores de los pasos (p. ej. nuevo, OBJECT dueño), STRING escritor, INT agrupados]`; el escritor es el llamador real: el primer marco de la pila (de los 8 sobre el método enganchado) cuya clase no es la del método enganchado, o el último de esos 8 si todos lo son (`paquete.Clase.método`); así `StateFlowImpl.updateState` llamado por `setValue`/`compareAndSet` da el código de la app, también ofuscado. `STRING`/`BYTES` acotados a `min(límite vigente, 4096)` como en los campos. Pasa por el mismo agrupador (50/s por gancho y objeto); los ganchos `state` con el mismo nombre (p. ej. `setValue` y `compareAndSet` de un `StateFlow`, ambos `state.flow`) comparten tope y última escritura.
- Trama dorada: `STATE_FRAMEWORKS` (reqId 3, on 1) = `06000000 a1 03000000 01`.
- Línea `watch` del cfg (una por línea, tope 256; lo que sobra cuenta como línea mala): `watch Lcls;|campo|firma|`, siempre con 3 barras y la última columna vacía. Ejemplos: `watch Lcom/x/Y;|token||` (cualquier firma), `watch Lcom/x/Y;|*||` (todos los campos), `watch Lx;|a|I|`. Las líneas inválidas no frenan el arranque. El cfg no pide lectura inicial.
- Línea `frameworks on` del cfg: la categoría `state` nace **encendida** (el agente la enciende en VMInit antes de armar los ganchos, así los presets `hook` del mismo cfg se arman con breakpoints antes de `Application.onCreate`). Sin ella arranca apagada hasta `STATE_FRAMEWORKS` 1. El Inspector la escribe cuando el interruptor de contenedores de la app está encendido.
