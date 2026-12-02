# Protocolo agente ↔ Inspector (v3)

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

Orden garantizado por conexión. En cada vuelta (cada 20 ms o antes si un ring se llena) el emisor manda, en este
orden: **`HELLO`** (solo en la primera vuelta de la conexión) → **`HOOK_DEF`** (en la primera vuelta todo el registro;
después, los registrados desde la vuelta anterior) → **respuestas** (`HOOKS_RESULT`, v3) → **backlog** acumulado sin
cliente (solo en la primera vuelta: ≤ 32 MiB de traza + ≤ 8 MiB de ganchos, tramas completas) → **rings** (lo
drenado en esa vuelta, en vivo). Ni los `HOOK_DEF` ni las respuestas pasan por rings ni backlog: los `HOOK_DEF` van a
un registro que se reenvía tras cada `HELLO`, y las respuestas van a una cola del cliente actual (≤ 64 KiB por trama,
256 KiB en total; sin cliente o llena se descartan; al irse el cliente se vacía, así que una respuesta nunca llega a
otro cliente). Consecuencias:
- Cada `key` tiene su `METHOD_DEF` antes de su primer `ENTER`/`EXIT` **en esa conexión**, y cada `hookId` tiene su
  `HOOK_DEF` antes de su primer `HOOK` en esa conexión.
- Todo `HOOK_DEF` que el agente registró antes de responder llega antes que la respuesta.
- Un `HOOK` de un gancho recién agregado con `HOOKS_ADD` **puede llegar antes** que su `HOOKS_RESULT`: el gancho se
  arma antes de encolar la respuesta, y si dispara, su evento se puede drenar en una vuelta anterior. Su `HOOK_DEF`
  siempre llega antes que los dos. El Inspector no debe suponer "respuesta antes que eventos".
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

Trama dorada de `HOOKS_RESULT` (reqId=7, status=0, `[(0x4000, instalado), (0x4001, no disponible)]`):

```
0e000000 09 07000000 00 0200 0040 00 0140 02
```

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
| 0x85 | HOOKS_ADD | v3: `u32 reqId` (≠ 0 por convención; el agente no lo valida y responde con el mismo `reqId`, también si es 0), `u16 n` (≤ 64; más → `HOOKS_RESULT` status 1), `str línea × n` (ver *Gramática de ganchos*). Respuesta: `HOOKS_RESULT` con el mismo `reqId`. Idempotente: una línea cuyo (clase, método, firma) ya existe devuelve el `hookId` existente. Solo a agentes que anunciaron v3. La trama entera debe caber en 64 KiB (`Commands.hooksAdd` lo exige): una más grande corta la conexión |

Trama dorada de `HOOKS_ADD` (reqId=1, líneas=`["a"]`):

```
0c000000 85 01000000 0100 01000000 61
```

El agente **ignora** los comandos que no conoce (tipo desconocido = no-op); una trama mal formada de un tipo
conocido corta la conexión.

## Archivo de arranque (`cfg=`) e `inspectord`

El archivo de arranque (`hook <línea>`, `inc <prefijo>`, `exc <prefijo>`, `#` comentario; ≤ 256 KiB, UTF-8) **viaja
dentro del pedido** a `inspectord` (socket abstracto `@inspectord`, solo uid del Inspector o 0 por `SO_PEERCRED`):

```
launch <pkg> 0|1 [exc=N] [cfg=<n>] [prefijos...]\n   seguido de exactamente n bytes (1 ≤ n ≤ 262144, UTF-8 válido)
```

Un `cfg=` fuera de rango, con menos bytes de los anunciados o con UTF-8 inválido se responde `err bad-cfg` sin tocar
nada. El daemon atiende hasta 8 clientes a la vez (el resto recibe `err ocupado`) y cada pedido tiene que llegar entero en
10 s. **Tras actualizar el Inspector hay que reiniciar el daemon** (`tools/start-daemon.ps1 -Force`): un daemon anterior a
este formato toma `cfg=<n>` como prefijo y responde `err bad-include`. El daemon escribe **su propia** copia en su carpeta de root (`/data/local/tmp/inspectord/launch-<pkg>.<único>.cfg`,
creación exclusiva, 644), pasa `cfg=<ruta>` al agente y la borra al terminar el `launch` (junto con el `wrap`; si el daemon muriera a mitad, la
borra al volver a arrancar). Nunca lee
ni mueve archivos de las carpetas del Inspector. Entre lanzamientos no queda ningún cfg en disco, así que uno viejo no
puede aplicarse a un `launch` posterior (por ejemplo, uno hecho sin el Inspector). La app lo arma en cada lanzamiento
nuevo (no al reconectar) y `InspectorCtl launch --cfg <archivo>` lo lee del archivo local (sin seguir symlinks, solo
archivo regular) y lo manda igual.

### Gancho de excepciones (`exception.throw` / `exception.catch`)

`HOOK` con `n` = 5 valores: `[STRING clase, mensaje (STRING u OBJ/NULL), STRING "a.b.c.método", INT línea, INT pc]`. `línea` es -1 si el
método no tiene LineNumberTable (release de R8). `pc` (5.º valor) es la posición dex en unidades de 16 bits (`location` de JVMTI);
los agentes antiguos mandan solo 4 valores (sin `pc`). Con R8 sin tabla de líneas los rangos del `mapping.txt` son pcs, así que el
Inspector usa `pc` únicamente cuando `línea` ≤ 0. Consulta `exceptions <pkg> <sesión|live>`: `{sessionId, exceptions:[{ts, kind, cls, message, frames, raw, pc}]}`,
con `raw` = `método:línea` (o `método@pc<N>` cuando `línea` ≤ 0 y hay pc) y `pc` = -1 si el agente no lo mandó.

## Gramática de ganchos (v3)

Una línea de texto por gancho; la usan el archivo de arranque del agente (`cfg=`) y `HOOKS_ADD`:

```
<clase>|<método>|<firma>|<categoría>|<nombre>|<pasos de entrada>|<pasos de retorno>
```

- `clase`: descriptor JVM (`Landroid/view/View;`, con `/`, sin puntos). `método`: identificador Java (admite `$` y el
  `-` de los nombres de Kotlin como `getX-impl`), `<init>` o `<clinit>`. `firma`: descriptor JNI (`(I[J)Z`).
- `categoría`: `[a-z][a-z0-9_]*`; `nombre`: `[a-z][a-z0-9_.]*` (`ui`, `ui.click`).
- Pasos separados por coma, hasta 8 por lado:
  - entrada: `this` (valor `OBJECT` de `this`: clase real + hash), `id` (objId), `argN` (N < número de parámetros, sin
    ceros a la izquierda) y **campos con ruta** `<origen>.<campo>:<tipo>[.<campo>:<tipo>]…` con origen `this`/`argN` y
    de 1 a 3 saltos; `tipo` es un descriptor JVM (`I`, `Ljava/lang/String;`, `[Ljava/lang/String;`).
  - retorno: solo `ret` (valor) e `id`. `this`, `argN` y sus campos solo en la entrada; `ret.<campo>` no existe.
- Un salto intermedio `null` → `NULL`; un campo que no existe → `UNREADABLE`.
- Siempre 7 campos separados por `|` (los de pasos pueden ir vacíos).

```
Landroid/view/View;|performClick|()Z|ui|ui.click|this,this.mListenerInfo:Landroid/view/View$ListenerInfo;.mOnClickListener:Landroid/view/View$OnClickListener;,this.mID:I|
Lx/A;|m|(I[J)Z|c|c.n|arg1|ret,id
```

Casos válidos (`ok <línea>`) e inválidos (`bad <línea>`) compartidos por los tests de C++ y de Kotlin:
`agent/test/data/hooklines.txt`.

## Filtros

- Un método coincide según el **prefijo más largo** que case con su clase, entre include y exclude; a igual largo
  gana exclude. Sin include, coincide todo lo no excluido.
- Filtro de arranque (antes de que conecte el Inspector, `trace=1`): include del launch + exclusiones del preset
  "app" (`agent/test/data/preset.txt`, compartido por los tests de C++ y Kotlin). El daemon solo transporta
  include; los **exclude del usuario** (y los silenciados) llegan con `FILTERS` en cuanto conecta el Inspector.

## Versionado y extensión

- `HELLO.version` = versión del protocolo del agente. El Inspector soporta hasta `AgentMessage.PROTOCOL_VERSION` (= 3:
  acepta agentes v1, v2 y v3); si el agente anuncia una mayor, la sesión pasa a FAILED con "protocolo vN no soportado".
- v1 → v2: tipos `HOOK_DEF`/`HOOK`, tag de valor 13 `BYTES`, `DROPPED` con desglose por canal y `LIMITS` con
  `maxBytes`. Un agente v1 no entiende el `LIMITS` de 8 bytes (corta la conexión): el Inspector solo debe mandarlo a
  agentes que anunciaron v2.
- v2 → v3: comando `HOOKS_ADD` (0x85) y su respuesta `HOOKS_RESULT` (0x09), con la gramática de ganchos. Sin tags de
  valor nuevos. Un agente v2 ignora `HOOKS_ADD` (nunca respondería): el Inspector solo lo manda si vio `HELLO ≥ 3`.
- **Tipos de mensaje nuevos** (agente → Inspector) no requieren subir la versión: el Inspector los decodifica como
  `AgentMessage.Unknown(type, payload)`, los salta y los cuenta (visible en la sesión). Por eso todo mensaje nuevo
  debe ser autocontenido (nada en él puede ser necesario para entender los demás).
- Cambiar el formato de un tipo existente o añadir **tags de valor** sí requiere subir `version` (un tag
  desconocido no se puede saltar sin conocer su tamaño).
- Comandos nuevos (Inspector → agente): el agente viejo los ignora, así que el Inspector no debe depender de su
  efecto sin haber visto la versión adecuada en `HELLO`.

### Convención `reqId`

Los comandos que esperan **respuesta** (`HOOKS_ADD` desde v3; los de inspección bajo demanda de fases futuras) llevan
como primer campo del payload un `u32 reqId` elegido por el Inspector (distinto de 0, único entre los pendientes de esa
conexión). La respuesta es un mensaje agente → Inspector cuyo primer campo es el mismo `u32 reqId`, seguido de un
`u8 status` (0 = ok) y los datos (`AgentMessage.Reply` en el Inspector). Las respuestas van por el canal de respuestas
del agente (ver el orden garantizado arriba): llegan después de los `HOOK_DEF` que el agente registró antes de
responder. Los comandos sin respuesta (0x81–0x84) no llevan `reqId`. Con un solo cliente por
agente, otras herramientas hablan con el agente **a través del servicio del Inspector**, que reescribe los `reqId`.
