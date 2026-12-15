# Entrar a una app con anti-tamper sin colgarla (late-attach)

<small>Nivel: Avanzado · ⏱ ~10 min · Herramientas: `inspector_apps`, `inspector_launch`, `inspector_reconnect`, `inspector_trace`</small>

Hoy vamos a resolver un problema clásico de inspección dinámica: muchas apps release traen una capa anti-tamper que al arrancar escanea el proceso (sus propios módulos cargados, `TracerPid`, etc.) y, si detecta algo raro, aborta o se cuelga en el splash. Si el agente entra desde el arranque (`wrap`), es justo el momento en que ese chequeo lo pesca. La solución no es esconderse mejor en ese instante: es **no estar ahí** — dejamos que la app arranque sola, pase su propio chequeo, y recién entonces nos adjuntamos.

## Qué vamos a usar
- `inspector_apps` — para ver el pid de la app ya corriendo ([referencia](../mcp/primeros-pasos.md)).
- `inspector_launch` con `late:true` — se adjunta a la app YA abierta, sin relanzarla ([referencia](../mcp/primeros-pasos.md)).
- `inspector_reconnect` — recupera una sesión ya inyectada sin relanzar ni reatachar ([referencia](../mcp/primeros-pasos.md)).
- `inspector_trace` — confirma que, tras adjuntarnos, la traza está viva ([referencia](../mcp/traza-y-estado.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector.
- No necesitamos ninguna puerta de permiso: adjuntarse y trazar son observación, no intervención.
- El fixture (`fixture/`) **no trae anti-tamper**: no hay forma de reproducir aquí la detección en sí (el cuelgue en el splash, el abort al ver el agente). Lo que SÍ reproducimos tal cual es el mecanismo que la evita: lanzar la app por fuera del inspector y adjuntarnos después, con `late:true`, al proceso ya vivo.

## ¿Atachar al vuelo o reiniciar la app?

Esta es la decisión que importa antes de tocar nada:

| Vía | Cuándo usarla |
|---|---|
| **Reiniciar** — `inspector_launch` sin `late` (con `trace`/`captures`/`preset`: *wrap*, sesión desde el arranque) | Necesitas ver el **arranque en frío**: el primer request, un enrollment/onboarding, una inicialización que solo pasa una vez. También cuando la app simplemente **no tiene anti-tamper**: ahí no hay riesgo y conviene grabar desde el primer instante. |
| **Atachar al vuelo** — `inspector_launch {"late":true}` | (a) la app se cuelga o aborta si el agente está presente desde el arranque (anti-tamper de arranque); (b) la app ya está en un estado que **no quieres perder** (una sesión iniciada, una pantalla concreta) y relanzar te lo tira; (c) hay que dejar que la app **se asiente** primero — navegarla a mano hasta pasar su propio gate (splash, login, el chequeo anti-tamper) y **solo entonces** adjuntarse, porque adjuntarse antes de pasar el gate dispara la misma defensa. |
| **Reconectar** — `inspector_reconnect {"pid":...}` | Ya tenías una sesión inyectada (por *wrap* o por `late`) y se cayó la conexión del agente con el MCP: la recuperas **sin relanzar ni reatachar**. No sirve si la app nunca tuvo el agente inyectado — para eso usa `late:true`, no `reconnect`. |

El patrón que de verdad evita la defensa es siempre el mismo: **entrar primero a mano, dejar que se asiente, luego atachar.** Tú (o quien tenga el teléfono) abres la app y navegas hasta el estado que te interesa; sacas su pid (`inspector_apps` o `inspector_modules {procs:true}`); y recién ahí llamas `inspector_launch {late:true}` (o `inspector_reconnect` si ya estaba inyectada y solo se cortó la conexión).

El contraste importa: si lo que necesitas es justo el arranque en frío de una app con anti-tamper, atachar al vuelo **no te sirve** — para cuando te adjuntas ya te perdiste ese arranque. Ahí no queda otra que reiniciar y asumir el riesgo de que la defensa dispare; para eso están las otras vías de esta receta (el *maps cloak* del agente, o breakpoints de hardware sin agente, que no inyectan nada en el proceso).

## Paso 1 — Arrancar la app por fuera del inspector
Simulamos lo que haría cualquier usuario (o, en una app real, lo que haría el propio chequeo anti-tamper al arrancar): lanzamos el fixture con `am start`, sin pasar por el agente. La app queda viva y asentada.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity
```

Dale un segundo para que termine `onCreate`/`onResume`. En una app real con anti-tamper, este es el momento en que ya pasó su propio chequeo de arranque: el agente todavía no existe, así que no hay nada que detectar.

## Paso 2 — Sacar el pid de la app ya viva
Le pedimos a Claude:
> «¿Qué apps ve el inspector, y com.lordmacu.fixture está corriendo?»

Por debajo, Claude llama:
```text
inspector_apps {}
```

Respuesta (recortada):
```json
{
  "inspectorUid": 10506,
  "apps": [
    {"pkg": "com.lordmacu.fixture", "enabled": true, "live": true, "pid": 31030, "versionName": "1.0", "allowCall": false, "intervene": false},
    "… (recortado: el resto de apps)"
  ]
}
```
Busca la entrada de `com.lordmacu.fixture`: si está `live`, trae su `pid`. Ojo: el `pid` de `inspector_apps` puede ir atrasado si la app se reinició hace instantes (aquí marcó un pid anterior); confírmalo con `adb shell pidof com.lordmacu.fixture` o `inspector_modules {procs:true}`.

## Paso 3 — Adjuntarse sin relanzar (`late:true`)
Ahora sí entra el agente, pero al proceso **que ya estaba corriendo**: no hay relanzamiento, así que no hay un nuevo arranque que un anti-tamper pueda vigilar.

Le pedimos a Claude:
> «Adjúntate a com.lordmacu.fixture con traza, sin relanzarla.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"late":true,"wait":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 102,
  "pid": 32748
}
```
Qué mirar: con `wait:true` llega `ready:true`, `sessionId` y `pid`, y ese `pid` es el del proceso que ya estaba vivo (aquí 32748, el de `pidof`; no hubo relanzamiento). La respuesta no repite `late:true`. A partir de aquí la sesión está grabando.

## Paso 4 — Comprobar que la traza está viva
Disparamos algo de actividad en la app ya adjuntada y miramos si queda en la traza.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
```

Le pedimos a Claude:
> «Muéstrame la traza reciente de com.lordmacu.fixture.»

```text
inspector_trace {"pkg":"com.lordmacu.fixture"}
```

```json
{
  "events": [
    {"seq": 1, "thread": "fx-iv", "kind": "enter", "depth": 0, "method": "com.lordmacu.fixture.MainActivity$$ExternalSyntheticLambda1.run", "args": []},
    {"seq": 2, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.<clinit>", "args": []},
    {"seq": 8, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.<init>", "args": ["10"]},
    {"seq": 10, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.run", "args": []},
    "… (recortado)"
  ]
}
```
Deberías ver métodos de `com.lordmacu.fixture.iv.IvScenario` (lo que dispara el escenario `intervene`): la prueba de que, aunque el agente llegó tarde (después del `onCreate`/`onResume` iniciales), captura todo lo que pasa desde que se adjunta.

## La técnica (en general)

**Problema.** Una app release puede traer anti-tamper: código que, al arrancar, escanea el proceso (módulos cargados, `/proc/self/maps`, `TracerPid`, timing) buscando un agente, un depurador o un hook. Si el agente JVMTI entra con la app desde cero (`wrap.<pkg>`), ese escaneo lo encuentra en el peor momento: durante su propia inicialización. El resultado típico es un cuelgue silencioso en el splash o un `abort()`.

**Cómo reconocerlo.** La app se cierra o se congela justo al lanzarla con traza/agente, pero funciona normal sin él; el logcat muestra un hilo o SDK con nombre propio que corre justo en ese instante y luego nada más; a veces el síntoma es más sutil (la app funciona pero una función concreta deja de responder) cuando el chequeo es más tardío.

**El árbol de vías, de menos a más invasiva:**

1. **`late`-attach** (`inspector_launch {late:true}`). Deja que la app arranque y pase su propio chequeo SIN el agente; te adjuntas al proceso ya asentado. Es la vía por defecto en teléfono físico con Magisk para apps empacadas (el Inspector lo activa solo si detecta un packer). No evita un escaneo que se repita periódicamente, solo el del arranque.
2. **`inspector_reconnect {pid}`**. Si el agente ya estaba inyectado (por `late` o por `wrap` en una app sin anti-tamper) y se cayó la conexión con el MCP, reconectas sin relanzar ni reatachar: recuperas la sesión tal como estaba.
3. **Maps cloak del agente** (si el anti-tamper sigue escaneando *después* de adjuntarse). El agente puede ocultar sus propias librerías (y la máquina JVMTI) de `/proc/self/maps`: intercepta la lectura de ese archivo (tanto por `fopen` como, de forma específica al módulo del anti-tamper, por `open`/`openat`/`syscall` crudo) y devuelve una copia filtrada sin esas líneas. Así, aunque el anti-tamper lea sus propios maps buscando señales del agente, no las encuentra — sin tocar el resto de la memoria ni afectar a nada más del proceso. Es un complemento a `late`, no un sustituto: sirve para escaneos post-arranque, no para el chequeo inicial (contra ese, la defensa es simplemente no estar presente todavía, que es lo que hace `late`).
4. **Breakpoints de hardware sin agente** (cuando ni siquiera quieres inyectar nada). Si el anti-tamper es tan agresivo que cualquier agente JVMTI lo dispara, puedes observar el proceso desde **afuera**, por `pid`, sin inyectar un agente y sin `ptrace` (así `TracerPid` no cambia). Ve [Congelar un proceso en el primer hit](congelar-proceso.md) y la referencia de [hwbp](../mcp/hwbp.md).

**La palanca.** `late:true` en `inspector_launch` es la decisión de diseño que hace esto posible: separa "cargar el agente" de "arrancar la app". El punto débil de un anti-tamper de arranque es justo ese: solo mira una vez, al principio; si el agente no estaba ahí, no tiene nada que ver.

## Qué aprendimos
- `wrap`/relanzar mete el agente desde el `Application.onCreate`: es el momento exacto que vigila un anti-tamper de arranque.
- `late:true` adjunta el agente a un proceso que ya pasó ese chequeo, sin relanzar ni cambiar el pid.
- `inspector_reconnect` no es lo mismo que `late`: solo sirve si el agente YA estaba inyectado y se perdió la conexión.
- El patrón que evita la defensa es "entrar primero a mano, dejar que se asiente, luego atachar" — nunca al revés.
- Si necesitas el arranque en frío de una app con anti-tamper, atachar al vuelo no alcanza: hay que reiniciar y usar maps cloak o hwbp para sobrevivir al chequeo.

## Consejos
- Antes de `late:true`, deja la app quieta en la pantalla que te interesa (login, un formulario): `late` no re-arranca nada, parte de donde esté.
- `late` es automático si el Inspector detecta un packer conocido; aun así puedes forzarlo a mano con `"late":true`.
- Con `captures` en `inspector_launch`, `late` NO graba el arranque (ya pasó): úsalo solo para capturar lo que ocurre después de adjuntarte.
- Saca el pid con `inspector_apps` antes de atachar; si cambió entre medio (la app se reinició sola), vuelve a sacarlo.
- Si el agente se cae tras adjuntarse, prueba `inspector_reconnect {pid}` antes de repetir todo el flujo de `late`.
- No asumas que `late` resuelve escaneos periódicos: si el anti-tamper revisa `/proc/self/maps` cada pocos segundos, necesitas además el maps cloak del agente.

## Errores típicos
- La app se cuelga o aborta justo al lanzar con traza → el agente entró con `wrap` y un anti-tamper lo vio al arrancar → relanza SIN agente (`am start` normal) y usa `late:true`.
- `inspector_launch {late:true}` no encuentra nada que adjuntar → la app no estaba corriendo → lánzala primero a mano y confirma el pid con `inspector_apps`.
- Tras `late`, la traza no muestra nada del arranque → es esperado: `late` no ve lo que pasó antes de adjuntarse, solo lo que viene después.
- `inspector_reconnect` falla con pid desconocido → ese pid nunca tuvo el agente inyectado → usa `inspector_launch {late:true}`, no `reconnect`.
- El anti-tamper sigue disparando después de adjuntarte con `late` → está escaneando en bucle, no solo al arrancar → necesitas el maps cloak del agente (o, si inyectar nada es inaceptable, hwbp sin agente).

## Siguiente paso
- [Congelar un proceso en el primer hit (freeze-on-hit)](congelar-proceso.md)
- [Trazar el motor en un proceso hijo (`:catalog`)](traza-proceso-hijo.md)
- [Breakpoints de hardware sin agente: referencia](../mcp/hwbp.md)
- [inspector_launch, late, inspector_reconnect: referencia](../mcp/primeros-pasos.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid real de com.lordmacu.fixture (de inspector_apps).
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity
inspector tool inspector_apps '{}'
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"late":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture"}'
Nota: el pid del Paso 2 (inspector_apps) y el pid devuelto por inspector_launch con late:true deben coincidir (no hubo relanzamiento). Si el pid cambió, la app se reinició sola entre medio: repite desde el am start inicial.
-->
