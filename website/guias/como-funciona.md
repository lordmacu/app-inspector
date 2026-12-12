# Cómo funciona por dentro

Esta guía explica qué piezas intervienen cuando inspeccionas una app Android con App Inspector, cómo se hablan entre sí y qué significan conceptos que verás en las respuestas del MCP: sesión, protocolo, recortes y handles. Está pensada para quien quiere entender qué pasa debajo, no solo qué herramienta llamar.

## Las piezas

```text
 PC                                      Dispositivo con root
┌───────────────────────┐   adb   ┌────────────────────────────────────────────────┐
│ Claude                │  forward│  App Inspector (Kotlin/Compose)                │
│   ↕ MCP (stdio)       │ ───────▶│   · pantalla Apps, burbuja                     │
│ CLI / servidor MCP    │ @inspec-│   · servicio de accesibilidad → @inspector.app │
│ (Node)                │ tor.app │   · almacén SQLite por app                     │
└───────────────────────┘         │        ↕ socket abstracto @inspector.<pid>     │
                                  │  Agente C++ JVMTI (libinspector.so)            │
                                  │   dentro del proceso de la app objetivo        │
                                  │                                                │
                                  │  Daemon root inspectord (InspectorDaemon)      │
                                  │   lanza/detiene apps con el agente             │
                                  └────────────────────────────────────────────────┘
```

| Pieza | Qué es y qué hace |
|---|---|
| **Agente** (`libinspector.so`) | Código C/C++ con JVMTI que se carga **dentro** de la app objetivo. Observa métodos, red, heap y memoria, y expone un socket abstracto `@inspector.<pid>`. No modifica ni re-firma el APK. |
| **Daemon `inspectord`** | No es un binario aparte: es la clase `InspectorDaemon` ejecutada como root con `app_process` desde el APK. Lanza y detiene apps con el agente, mantiene el `wrap` y atiende `launch`, `stop` y `agents`. |
| **App Inspector** | App Kotlin/Compose: pantalla *Apps* (qué apps inspeccionar y sus permisos), burbuja flotante con panel, y un **servicio de accesibilidad** que detecta la app en primer plano y sirve el socket de consultas `@inspector.app`. Guarda las sesiones en SQLite. |
| **CLI y servidor MCP** | Programa en Node en la PC. Habla con el Inspector por `adb forward tcp:0 localabstract:inspector.app`. Nunca habla con la app directamente: siempre pasa por el Inspector. |
| **Claude** | Usa las herramientas `inspector_*` del servidor MCP ([referencia](../mcp/index.md)). |

!!! note "Por qué hace falta el servicio de accesibilidad"
    Sin él no existe `@inspector.app`, y sin ese socket no hay pantalla, árbol de vistas ni consultas desde la PC. El MCP lo comprueba y lo enciende solo cuando hace falta (igual que arranca `inspectord` si no responde).

### Quién habla con quién

1. Claude llama una herramienta; el servidor MCP la traduce a una consulta por `@inspector.app` (vía `adb forward`).
2. El Inspector responde con lo que ya guardó en SQLite o, si hace falta algo en vivo (heap, llamar un método), se lo pide al agente por `@inspector.<pid>`.
3. Para lanzar o relanzar una app con el agente, el Inspector se apoya en el daemon root.

Antes del primer pedido, el MCP compara el uid de `@inspector.app` con el de la app Inspector, para asegurarse de que habla con el par correcto.

## Cómo entra el agente

Hay dos caminos para que `libinspector.so` quede dentro de la app:

| Modo | Cómo | Cuándo |
|---|---|---|
| **wrap** (desde el arranque) | El daemon prepara el lanzamiento vía `wrap.<pkg>`; el agente se carga con la app desde cero. `inspector_launch` sin `late`. | Necesitas ver el arranque en frío: el primer request, una inicialización que solo ocurre una vez. |
| **late-attach** (proceso vivo) | El agente se adjunta a un proceso ya en marcha, sin relanzarlo ni cambiar su pid. `inspector_launch {late:true}`. | La app tiene anti-tamper que se cuelga con el agente presente desde el inicio, o ya está en un estado que no quieres perder. |

Un tercer gesto, `inspector_reconnect {pid}`, no inyecta nada: reconecta a un agente **ya inyectado** cuya conexión se cayó. Detalle y ejemplos en la receta [Entrar a una app con anti-tamper](../recetas/anti-tamper-late.md).

!!! tip "Trazar el hilo principal"
    Por defecto el agente descarta la traza del hilo principal (UI): engancharlo satura el dibujo por frame y puede provocar un ANR. Se enciende con `main:true` en `inspector_launch`.

### Los dos sockets

| Socket | Quién lo abre | Para qué |
|---|---|---|
| `@inspector.<pid>` | El agente, en el proceso objetivo (`VMInit`) | Canal binario agente ↔ Inspector (traza, ganchos, memoria, comandos). |
| `@inspector.app` | El servicio de accesibilidad del Inspector | Consultas desde la PC (CLI/MCP). |
| `@inspectord` | El daemon root | Pedidos `launch`, `stop`, `agents`. |

Los tres son sockets abstractos de Unix con autenticación por `SO_PEERCRED`: el del agente acepta solo al uid del Inspector o a root, y el del daemon igual.

## Qué es una sesión

Una **sesión** es una grabación: se crea cuando lanzas (o te adjuntas a) una app con grabación, y agrupa todo lo que el agente reporta hasta que la cierras.

- **Dónde se guarda:** cada app tiene su propia base SQLite en el almacenamiento privado del Inspector (`databases/<paquete>.db`).
- **Qué guarda:** eventos, red, pantallas, memoria, capturas y el registro de intervención. El esquema actual es la **versión 9** (`SessionStore.SCHEMA_VERSION`).
- **Cómo termina:** se cierra (por ejemplo con `inspector_stop`) y puede exportarse como archivo `.inspector` a `Documents/AppInspector/<paquete>/`.

`inspector_sessions` lista la sesión viva y las guardadas con su id; casi todas las herramientas de lectura aceptan `session` y, si lo omites, usan la última.

### Por qué hay que cerrar la sesión para consultar la red

Los intercambios HTTP de una sesión viva **se indexan al cerrarla**. Mientras sigue grabando, `inspector_find_value` no encuentra en la red un valor que sí circuló; cierra la sesión (`inspector_stop`), espera unos segundos a que termine la indexación y vuelve a consultar con `where:"all"`. Lo verás en acción en [Rastrear un valor](../recetas/rastrear-un-valor.md).

## El protocolo agente ↔ Inspector

El formato binario entre el agente y el Inspector está documentado en [`docs/protocol.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/protocol.md) (fuente de verdad, versión 3). Resumen de lo esencial:

- **Todo little-endian**, tramas `u32 len | u8 type | payload`. El Inspector rechaza tramas de 0 bytes o de más de 16 MiB; el agente rechaza comandos de más de 64 KiB (salvo uno concreto, las reglas de red, que admite hasta 4 MiB + 64 KiB).
- **Un cliente a la vez.** La configuración es por conexión: al irse el cliente, el agente apaga la captura y vuelve a sus valores por defecto. Un cliente nuevo recibe `HELLO` de nuevo.
- **Autenticación** por `SO_PEERCRED`: solo el uid del Inspector o root.
- **Dos canales** con presupuestos propios: *traza* (`ENTER`/`EXIT`/`THREAD`) y *ganchos* (`HOOK_DEF`/`HOOK`). Así una traza desde el arranque no deja sin lugar a los ganchos. Lo que no cabe se descarta y se cuenta (mensaje `DROPPED`).

| Sentido | Ejemplos |
|---|---|
| **Agente → Inspector** (eventos y respuestas) | `HELLO`, `AGENT_CAPS`, `METHOD_DEF`, `ENTER`/`EXIT`, `HOOK`, `REPLY_STATUS`, `HEAP_OBJECT`, `CALL_RESULT`, `IV_PARKED` |
| **Inspector → agente** (comandos) | `START`/`STOP`, `FILTERS`, `LIMITS`, `HOOKS_ADD`, `HEAP_FIND`, `OBJ_OPEN`, `CALL`, `IV_BP_SET`, `IV_RULE_SET` |

`AGENT_CAPS` anuncia qué sabe hacer el agente (heap, capturas, intervención, llamadas…) y el Inspector solo manda los comandos cuyo bit se anunció. Los comandos que intervienen (breakpoints, reglas) o ejecutan código de la app (`CALL`) solo se aceptan si el permiso correspondiente (`allow intervene`, `allow call`) estaba en el arranque; si no, el agente responde con estado 9, "no permitido". Los valores se leen solo con JNI/JVMTI: el agente nunca ejecuta código Java de la app para leerlos (ni `toString()`).

### Límites que verás en las respuestas

| Límite | Efecto |
|---|---|
| Respuestas del MCP recortadas a **~24 KB** | Llega `truncated:true`. Pide menos, filtra, o lee por rangos (`inspector_object action:"read"`). |
| `inspector_trace` / `inspector_events` | Paginan con `next` → `after`: pasa el `next` de una respuesta como `after` de la siguiente. |
| Cadenas y bytes por valor | Se cortan en `LIMITS` (tope 64 KiB en el agente) y el valor marca `truncated`. |
| Consultas de memoria | Una a la vez: otra llegada mientras hay una en curso recibe estado 1, "ocupado". |

## Handles de objetos

Cuando miras el heap (`inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_call`) cada objeto vivo se identifica con un **handle**:

- `#n` (o solo `n`): un número que el agente asigna al etiquetar el objeto.
- `Clase@hash`: la clase más el *identity hash* del objeto, como alternativa legible.

Un handle **no es una dirección**: es una etiqueta de JVMTI sobre un objeto vivo. Por eso **caduca**:

- Si el recolector de basura (GC) libera el objeto, el handle deja de existir y leerlo da `ya no existe (GC)` (en el protocolo, estado 3).
- Los handles que vio un cliente se borran cuando ese cliente se va.
- Hay un tope de 100 000 handles por conexión; al llegar, hay que cerrar y volver a abrir la sesión.

### Fijar con `inspector_pin`

`inspector_pin {action:"pin", ref:"#n"}` mantiene vivo un objeto para que el GC no lo recolecte entre llamadas, útil si vas a abrirlo o llamarlo varias veces. También puedes fijar al llamar: `inspector_call` con `pin:true` fija el objeto devuelto. Se admiten hasta 256 fijados (cuestan memoria de la app, así que suéltalos con `unpin`, o `ref:"all"`) y se sueltan solos al cerrar la sesión.

!!! warning "No guardes handles de una sesión a otra"
    Un `#n` solo tiene sentido en la conexión y el momento en que lo obtuviste. Tras relanzar la app o reconectar, vuelve a buscarlo con `inspector_heap_find`.

## Siguientes pasos

- [Referencia del MCP](../mcp/index.md): todas las herramientas por área.
- [Instalar el MCP](../instalar-mcp.md): conectar Claude con el Inspector.
- [Recetas](../recetas/index.md): casos completos sobre una app de prueba.
- Protocolo completo: [`docs/protocol.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/protocol.md).
