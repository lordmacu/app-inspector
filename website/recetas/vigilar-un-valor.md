# Vigilar un campo en vivo y ver quién lo cambia

<small>Nivel: Intermedio · ⏱ ~10 min · Herramientas: `inspector_state`, `inspector_launch`, `inspector_find_value`</small>

Hoy vamos a responder una pregunta que aparece en cualquier app: «este valor (un token de sesión, un contador, un flag) cambia, pero ¿cuándo, de qué valor a cuál y quién lo escribe?». Lo normal sería leer código o poner breakpoints. Aquí lo resolvemos sin ninguna de las dos cosas: vigilamos el campo y dejamos que el inspector nos cuente su historia.

## Qué vamos a usar
- [`inspector_state`](../mcp/traza-y-estado.md) — vigila campos (`watch`), muestra el valor actual (`current`), la línea de tiempo anterior → nuevo (`history`) y busca un valor en todo el historial (`search`).
- [`inspector_launch`](../mcp/primeros-pasos.md) — relanza la app con el inspector para que las vigilancias guardadas se armen antes del arranque.
- [`inspector_find_value`](../mcp/traza-y-estado.md) — para cuando no sabes en qué campo vive un valor.

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector (`inspector_apps`).
- La app de prueba instalada es una build release ofuscada (`Sesion` es en realidad `p1.f`): sube antes su `mapping.txt` con `inspector_mapping {"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}`. Sin él, el `target` con nombres reales se queda en «se armará al cargar su clase» y nunca pasa a `activa` (lo comprobamos en el dispositivo).
- Vigilar **no** necesita «Permitir llamar» ni «Permitir intervenir»: solo observa.
- El escenario `estado` de la app de prueba crea una `Sesion` y cambia su `token` tres veces (`tok-0`, `tok-1`, `tok-2`, una cada 100 ms); después escribe `contador` 10 000 veces (de 1 a 10 000) y fija `Config.modo` en `fx-estado`. Lo disparamos así:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
```

## Paso 1 — Vigilar ANTES de lanzar
Si vigilamos con la app ya en marcha, nos perdemos lo que pasó antes. Por eso el orden importa: primero guardamos la vigilancia y después lanzamos. Sin sesión viva, la respuesta dice `applied:"relaunch"`: queda guardada y viaja en el archivo de arranque.

Le pedimos a Claude:
> «Vigila el campo `token` de la clase `Sesion` de la app de prueba, antes de lanzarla.»

Por debajo, Claude llama:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

Respuesta (recortada):
```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "applied": "relaunch",
  "watchId": null,
  "status": "guardada (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```
Mira `applied` y `status`: `relaunch` + «guardada (se aplica al relanzar la app)» significa que todavía no hay nadie vigilando, pero lo hará en el próximo arranque con el inspector.

Vigilemos también el contador, que cambia muchísimo:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.contador"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "applied": "relaunch",
  "watchId": null,
  "status": "guardada (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```

```bash
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
```

## Paso 2 — Lanzar con el inspector y disparar el escenario
Lanzamos con el inspector (no abriendo la app a mano) para que las vigilancias se armen antes de `Application.onCreate`.

Le pedimos a Claude:
> «Lanza la app de prueba con traza y espera a que esté lista.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"wait":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 85,
  "pid": 5568
}
```
Con `wait:true` la respuesta trae `ready:true` y el `sessionId`. Ahora disparamos el escenario desde la terminal:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
```

## Paso 3 — ¿Qué vigilamos y está activo?
`list` muestra las vigilancias y su estado. Pasan por `guardada` → `instalada` (o «se armará al cargar su clase») → `activa` (ya llegó al menos un evento).

Le pedimos a Claude:
> «¿Qué estoy vigilando y ya está activo?»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"list"}
```

```json
{
  "live": true,
  "sessionId": 85,
  "frameworks": false,
  "frameworksStatus": null,
  "watches": [
    {"id": "com.lordmacu.fixture.estado.Sesion.token", "initial": false, "watchId": 28672, "status": "activa"},
    {"id": "com.lordmacu.fixture.estado.Sesion.contador", "initial": false, "watchId": 28673, "status": "activa"}
  ]
}
```
Si ves `activa` en las dos, el escenario ya escribió. Si una sigue en «se armará al cargar su clase», la clase aún no se ha cargado.

## Paso 4 — Valor actual y quién lo escribió
`current` da, por vigilancia y por objeto, el valor de ahora, cuántas veces cambió y quién hizo el último cambio.

Le pedimos a Claude:
> «Dime el valor actual del token y del contador, cuántas veces cambiaron y quién los escribió.»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"current"}
```

```json
{
  "sessionId": 85,
  "watches": [
    {
      "id": "com.lordmacu.fixture.estado.Sesion.token",
      "hookId": 28672,
      "objects": [
        {"obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-2\"", "changes": 3, "lastTs": 1797101352742, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "tid": 5702}
      ]
    },
    {
      "id": "com.lordmacu.fixture.estado.Sesion.contador",
      "hookId": 28673,
      "objects": [
        {"obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "value": "10000", "changes": 10000, "lastTs": 1797101353044, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)", "tid": 5702}
      ]
    }
  ],
  "truncated": false
}
```
Qué mirar, por cada objeto en `objects[]`:

- `value`: según el código del escenario, el token debe terminar en `"tok-2"` y el contador en `10000`.
- `changes`: total de escrituras, contando las que el agrupador resumió (el contador debe sumar 10 000).
- `writer`: el método que hizo la escritura (`paquete.Clase.método`). Aquí será el que ejecuta el escenario.
- `obj`: identidad del objeto (una etiqueta JVMTI, no el hash).

## Paso 5 — La línea de tiempo: anterior → nuevo
Para ver cada cambio usamos `history`, con el id de la vigilancia (el mismo `target` que pasamos a `watch`).

Le pedimos a Claude:
> «Muéstrame el historial del token: cada valor anterior y el nuevo.»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

```json
{
  "sessionId": 85,
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "rows": [
    {"seq": 217, "ts": 1797101352536, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": null, "value": "\"tok-0\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"},
    {"seq": 220, "ts": 1797101352639, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": "\"tok-0\"", "value": "\"tok-1\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"},
    {"seq": 222, "ts": 1797101352743, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": "\"tok-1\"", "value": "\"tok-2\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"}
  ],
  "next": 277,
  "truncated": false,
  "cut": null
}
```
Cada fila trae `prev` → `value`, hilo y escritor. Esperamos tres cambios: `null → "tok-0"`, `"tok-0" → "tok-1"` y `"tok-1" → "tok-2"`. El primer `prev` es `null` porque el constructor no cuenta como cambio.

Con el contador pasa algo distinto:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.contador","limit":20}
```

```json
{
  "sessionId": 85,
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "rows": [
    {"seq": 224, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": null, "value": "1", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    {"seq": 225, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": "1", "value": "2", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    {"seq": 226, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": "2", "value": "3", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    "… (recortado)"
  ],
  "next": 243,
  "truncated": true,
  "cut": "limite"
}
```
Son 10 000 escrituras en una fracción de segundo. En la prueba real, las primeras 50 salen una a una y la última fila (`value:"10000"`) trae `grouped:9949`: las ~9 950 restantes quedaron agrupadas (la segunda página, `after:243`, es donde aparece). El inspector guarda como máximo 50 cambios por segundo por (vigilancia, objeto, campo): lo que sobra se cuenta en `grouped` («N cambios agrupados») en vez de listarse. Lo importante: `changes` sigue sumando todo y **el valor actual siempre es exacto**.

```bash
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}'
```

## Paso 6 — ¿Dónde nació un valor?
Si lo que tienes es un valor y no un campo, `search` lo busca en todo el historial vigilado: dice cuándo apareció y bajo qué vigilancia.

Le pedimos a Claude:
> «¿Cuándo apareció `tok-1` y quién lo puso?»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"search","text":"tok-1"}
```

```json
{
  "sessionId": 85,
  "query": "tok-1",
  "matches": [
    {"seq": 220, "ts": 1797101352639, "id": "com.lordmacu.fixture.estado.Sesion.token", "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-1\"", "prev": "\"tok-0\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "nuevo"},
    {"seq": 222, "ts": 1797101352742, "id": "com.lordmacu.fixture.estado.Sesion.token", "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-2\"", "prev": "\"tok-1\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "anterior"}
  ],
  "first": [
    {"id": "com.lordmacu.fixture.estado.Sesion.token", "seq": 220, "ts": 1797101352639, "obj": 1, "field": "token", "value": "\"tok-1\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "nuevo"}
  ],
  "total": 2,
  "truncated": false,
  "scannedTo": 277
}
```
La respuesta trae `matches`, `first` (primera aparición por vigilancia) y `total`. Si `truncated` es `true` faltan coincidencias: repite con `after` = `scannedTo`.

## Paso 7 — Limpiar
Con vigilancias de campo armadas, ART desoptimiza la app y la hace más lenta. Al terminar, quitamos lo que no usemos con `unwatch` (el `target` es el id de la vigilancia).

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "removed": true,
  "applied": "now"
}
```

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.contador"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "removed": true,
  "applied": "now"
}
```

## Qué aprendimos
- `watch` + `current` + `history` dan valor actual, historial anterior → nuevo y escritor de un campo, sin leer código ni poner breakpoints.
- Vigilar **antes** de `inspector_launch` guarda la vigilancia (`applied:"relaunch"`) y la arma antes de que arranque la app: no se pierde el arranque.
- `changes` cuenta todas las escrituras; el historial agrupa las ráfagas (más de 50/s) pero el valor actual siempre es exacto.
- `search` responde «¿dónde nació este valor?»: sirve cuando partes del valor y no del campo.
- Todo es solo lectura: no hace falta «Permitir intervenir».

## La técnica (en general)
**Problema que resuelve.** En una app release y ofuscada rara vez sabes qué código toca un estado: flags de login, sesiones, contadores de reintentos, el «modo» actual. Leer el código decompilado para seguir cada escritura es lento, y un breakpoint para el hilo y cambia el comportamiento. Lo que quieres es **observar cómo evoluciona el estado** y quedarte con tres datos: el valor ahora, el valor anterior y quién lo cambió.

**Cuándo aplicarla.** Cuando sospechas que un valor (un token, un booleano, un número) determina lo que ves en pantalla o en la red, y quieres saber cuándo se fija y por qué ruta de código. Si no sabes en qué campo vive, empieza por [`inspector_find_value`](../mcp/traza-y-estado.md) con `where:"heap"` (te dice qué objetos contienen ese texto) y vigila el campo que aparezca.

**La palanca.** `inspector_state` usa los eventos de modificación de campo de la máquina virtual: cada escritura a un campo vigilado queda registrada con el valor nuevo, el hilo y el método que la hizo, y el inspector reconstruye el valor anterior. Por eso funciona sin tocar el APK ni pausar la app. Reglas útiles:

- Para el **arranque**, `watch` antes de `inspector_launch`.
- Con una app ofuscada, sube su `mapping.txt` y escribe siempre nombres reales; las respuestas también salen con nombres reales. Sin él, vigila los nombres ofuscados que ves en el heap.
- Para un campo concreto usa `Clase.campo`; para todos los de una clase, `Clase.*`; para lo que **devuelve** un método, `Clase.método@return`.
- Para StateFlow, LiveData y Compose no vigilas un campo: enciendes `frameworks` con `on:true`.

**Límites a tener presentes.** Las escrituras hechas con `Unsafe`, `VarHandle` o `Atomic*FieldUpdater` no generan evento de campo. Hay un máximo de 32 vigilancias por app y mientras haya vigilancias de campo la app corre algo más lenta.

## Consejos
- Si la vigilancia ya existe y la app está abierta, usa `"initial":true` en `watch`: emite además el valor actual de las instancias existentes (aunque no hay historia anterior a ese momento).
- Para un campo de ráfaga (contadores, progreso) fíate de `current`, no del historial: `value` es exacto y `changes` cuenta todo.
- Pagina `history` con `next` como `after`, y filtra un objeto con `obj` cuando hay muchas instancias (un `Sesion.token` tiene una fila por `Sesion`).
- No compares `obj` entre sesiones: cambia tras reconectar.
- Vigila todos los campos de una clase con `Clase.*` (solo los declarados en ella, no los heredados), pero quita lo que no uses: son 32 máximo y cuestan rendimiento.
- Usa `search` para saber **cuándo apareció** un valor y `owner` (con el `obj` de una fila) para saber **quién lo retiene**.

## Errores típicos
- «Ya hay 32 vigilancias (máx. 32 por app)…» → demasiadas vigilancias → haz `list` y `unwatch` las que sobren.
- «el campo X no está declarado en Y (¿lo declara una superclase?)» → vigilaste una subclase → vigila la clase que declara el campo.
- «clase inválida…» / «campo inválido…» → el `target` lleva `()`, `:` o firma → usa `paquete.Clase.campo`, sin más.
- La vigilancia sale `guardada` y nunca pasa a `activa` → la app se abrió por fuera del inspector o no se relanzó → `inspector_launch`.
- No aparece el arranque del escenario → vigilaste con la app ya abierta (sin historia previa) → `watch` antes de `inspector_launch`.
- «inspector_state watch no está disponible en modo solo lectura» → el MCP corre con `--read-only` → avisa al usuario: `current`, `list`, `history` y `search` sí funcionan.

## Siguiente paso
- Vigilar StateFlow, LiveData y Compose: `inspector_state` con `action:"frameworks"` (escenario `estado-contenedores` de la app de prueba). Manual: [estado en vivo](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md).
- Referencia completa de la herramienta: [traza y estado](../mcp/traza-y-estado.md).

<!-- VERIFICAR:
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.contador"}'
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"list"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"current"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.contador","limit":20}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"search","text":"tok-1"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.contador"}'
-->
