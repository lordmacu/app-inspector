# Protocolo agente ↔ Inspector (v2)

Fuente de verdad del formato binario entre el agente JVMTI (`agent/src/wire.*`, `emitter.cpp`, `server.cpp`) y el
Inspector (`app/.../wire/`). Todo en **little-endian**.

## Transporte

- Socket Unix **abstracto** `@inspector.<pid>` que abre el agente en `VMInit` (solo en el proceso pedido).
- Autenticación: `SO_PEERCRED`; solo el uid del Inspector o root. Cualquier otro se cierra sin respuesta.
- **Un cliente a la vez.** La configuración es por conexión: al irse el cliente el agente apaga la captura, vuelve
  `LIMITS` a sus valores por defecto (4096 / 64 KiB) y el filtro al de arranque (ver *Filtros*). Un cliente nuevo
  recibe `HELLO` de nuevo.
- Sin timeout de envío en el agente: si el cliente no lee, el emisor sigue drenando a un búfer de envío pendiente
  (hasta 8 MiB); por encima de eso vuelve al envío bloqueante y los rings por hilo descartan y cuentan (llega en
  `DROPPED`). Un cliente muerto da EOF/EPIPE.
- **Dos canales** con presupuestos propios: *traza* (`ENTER`/`EXIT`/`THREAD`/…) y *ganchos* (`HOOK_DEF`/`HOOK`). Cada
  hilo tiene un ring por canal (traza 128 KiB, ganchos 256 KiB) y el backlog sin cliente se acota por canal (traza
  32 MiB, ganchos 8 MiB), así una traza "desde el arranque" no deja sin lugar a los ganchos. Los descartes se cuentan
  por canal.
- Una trama de ganchos de 16 KiB o más (o que no cabe en el ring de su hilo) va fuera del ring, a un búfer propio con
  presupuesto global de 8 MiB; el ring guarda un marcador en su lugar, así se conserva el orden por hilo.

## Trama

```
u32 len | u8 type | payload        (len = 1 + tamaño del payload)
```

- `str` = `u32 n` + `n` bytes UTF-8 (sin terminador).
- Tamaño máximo: el Inspector rechaza `len` < 1 o > 16 MiB; el agente rechaza comandos > 64 KiB.

## Agente → Inspector

| type | nombre | payload |
|---|---|---|
| 0x01 | HELLO | `u16 version` (=2; un agente de la fase 1 manda 1), `u32 pid`, `str proceso`, `u8 captureOn` |
| 0x02 | METHOD_DEF | `u64 key`, `str classSig` (`Lcom/x/Y;`), `str name`, `str sig` (descriptor JNI) |
| 0x03 | ENTER | `u64 ts` (ns, CLOCK_MONOTONIC), `u32 tid`, `u16 depth`, `u64 key`, `u8 argc`, `value × argc` |
| 0x04 | EXIT | `u64 ts`, `u32 tid`, `u16 depth`, `u64 key`, `u8 threw`, `value` (VOID si threw) |
| 0x05 | DROPPED | v2: `u64 total`, `u64 traza`, `u64 ganchos` (total = traza + ganchos). v1: solo `u64 total` (8 bytes; el Inspector lo lee como todo traza). Acumulados desde el arranque del proceso (no un delta). `ganchos` incluye los topes por diseño (excepciones 100/s, log/sql/prefs.get por segundo, ambiguos, ocupado): un valor > 0 no implica tráfico de red perdido. Protocolo v3 (fase 3): contador aparte solo de red (`gNetDropped` ya existe en el agente) |
| 0x06 | THREAD | `u32 tid`, `str nombre` |
| 0x07 | HOOK_DEF | `u16 hookId`, `str categoría`, `str nombre` (v2; un gancho no disponible en esta versión de Android se anuncia con nombre `"(no disponible) …"`; uno apagado por una opción del agente, p. ej. `exception.catch` con `exc=1`, con `"(desactivado) …"`, que no cambia durante la sesión) |
| 0x08 | HOOK | `u64 ts`, `u32 tid`, `u16 hookId`, `u8 fase` (0 entrada, 1 retorno), `u64 objId` (identidad del socket/objeto), `u8 n`, `value × n` (v2) |

Orden garantizado por conexión: `HELLO` primero; luego **todos los `HOOK_DEF` registrados**; luego el backlog
acumulado sin cliente (≤ 32 MiB de traza + ≤ 8 MiB de ganchos, tramas completas); luego en vivo. Cada `key` tiene su
`METHOD_DEF` antes de su primer `ENTER`/`EXIT` **en esa conexión**; cada `hookId` tiene su `HOOK_DEF` antes de su
primer `HOOK` en esa conexión (los `HOOK_DEF` no pasan por rings ni backlog: el agente los guarda en un registro y los
reenvía tras cada `HELLO`; los que se registran con el cliente ya conectado llegan antes de la siguiente tanda).
Los ganchos están siempre activos (no dependen de `START`).
Cada hilo emite su `THREAD` antes de su primer evento tras conectar un cliente y tras cada `START` (y al nacer, si la
captura está encendida). El orden de ejecución se garantiza solo **dentro de un hilo y un canal** (traza o ganchos):
cada canal tiene su propio ring y se drenan por separado, así que un `HOOK` ocurrido entre un `ENTER` y su `EXIT` puede
llegar después del `EXIT`. Entre canales y entre hilos no hay orden total: usar `ts`.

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

Trama dorada de `HOOK` (ts=1, tid=2, hookId=3, fase=1, objId=4, values=[BYTES "hi" no truncado de largo 2]):

```
25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869
```

Los valores se leen solo con JNI/JVMTI: el agente nunca ejecuta código Java de la app (ni `toString()`).

## Inspector → agente (comandos)

| type | nombre | payload |
|---|---|---|
| 0x81 | START | — enciende MethodEntry/Exit |
| 0x82 | STOP | — los apaga |
| 0x83 | FILTERS | `u16 n`, `str × n` (include), `u16 m`, `str × m` (exclude); prefijos con puntos (`com.foo.`) |
| 0x84 | LIMITS | `u32 maxStringBytes` [+ `u32 maxBytes`] — tope de STRING y de BYTES por valor; el agente acota ambos a 64 KiB. Con el payload de 4 bytes (v1) `maxBytes` queda como estaba; cualquier otro largo que no sea 4 u 8 corta la conexión |

El agente **ignora** los comandos que no conoce (tipo desconocido = no-op); una trama mal formada de un tipo
conocido corta la conexión.

## Filtros

- Un método coincide según el **prefijo más largo** que case con su clase, entre include y exclude; a igual largo
  gana exclude. Sin include, coincide todo lo no excluido.
- Filtro de arranque (antes de que conecte el Inspector, `trace=1`): include del launch + exclusiones del preset
  "app" (`agent/test/data/preset.txt`, compartido por los tests de C++ y Kotlin). El daemon solo transporta
  include; los **exclude del usuario** (y los silenciados) llegan con `FILTERS` en cuanto conecta el Inspector.

## Versionado y extensión

- `HELLO.version` = versión del protocolo del agente. El Inspector soporta hasta `AgentMessage.PROTOCOL_VERSION` (= 2:
  acepta agentes v1 y v2); si el agente anuncia una mayor, la sesión pasa a FAILED con "protocolo vN no soportado".
- v1 → v2: tipos `HOOK_DEF`/`HOOK`, tag de valor 13 `BYTES`, `DROPPED` con desglose por canal y `LIMITS` con
  `maxBytes`. Un agente v1 no entiende el `LIMITS` de 8 bytes (corta la conexión): el Inspector solo debe mandarlo a
  agentes que anunciaron v2.
- **Tipos de mensaje nuevos** (agente → Inspector) no requieren subir la versión: el Inspector los decodifica como
  `AgentMessage.Unknown(type, payload)`, los salta y los cuenta (visible en la sesión). Por eso todo mensaje nuevo
  debe ser autocontenido (nada en él puede ser necesario para entender los demás).
- Cambiar el formato de un tipo existente o añadir **tags de valor** sí requiere subir `version` (un tag
  desconocido no se puede saltar sin conocer su tamaño).
- Comandos nuevos (Inspector → agente): el agente viejo los ignora, así que el Inspector no debe depender de su
  efecto sin haber visto la versión adecuada en `HELLO`.

### Convención `reqId` (reservada; aún no hay comandos que la usen)

Los comandos que esperan **respuesta** (p. ej. los de inspección bajo demanda de fases futuras) llevan como primer
campo del payload un `u32 reqId` elegido por el Inspector (distinto de 0, único entre los pendientes de esa
conexión). La respuesta es un mensaje agente → Inspector cuyo primer campo es el mismo `u32 reqId`, seguido de un
`u8 status` (0 = ok) y los datos. Los comandos sin respuesta (0x81–0x84) no llevan `reqId`. Con un solo cliente por
agente, otras herramientas hablan con el agente **a través del servicio del Inspector**, que reescribe los `reqId`.
