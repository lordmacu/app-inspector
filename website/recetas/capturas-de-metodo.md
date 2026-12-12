# Leer this, argumentos, retorno y pila de un método (capturas)

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_launch`, `inspector_capture`, `inspector_permission`, `inspector_call`</small>

Hoy vamos a observar un método **por dentro, sin editarlo**: cada vez que se ejecuta, el inspector guarda una copia de `this`, de sus argumentos, de lo que devuelve y de la pila de quién lo llamó. Es la forma más directa de leer un valor intermedio (el string que se va a firmar, un token recién armado) y de ver quién llama a quién, incluso en una app release y ofuscada.

A diferencia de [recuperar la clave HMAC](recuperar-clave-hmac.md), que usa el preset de cripto para cazar *cualquier* primitiva JCA, aquí partimos de **un método concreto**. Y a diferencia de [seguir las migas de pan](migas-de-pan.md), que arranca de un toque de UI, no necesitamos ninguna interacción: elegimos el método y esperamos a que lo llamen.

## Qué vamos a usar
- `inspector_launch` con `captures` — arma las capturas **antes** de arrancar, para no perder las primeras llamadas ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_capture` — `set`, `list`, `get`, `diff`, `clear` ([capturas](../mcp/capturas.md); el contexto de heap y objetos está en [heap Java](../mcp/heap-java.md)).
- `inspector_permission` e `inspector_call` — solo para provocar nosotros una llamada; **observar no exige permiso**, llamar sí ("Permitir llamar").

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector.
- Escenario `estado-retorno`, que carga `Firmada`, le pone `campo = "c"` y llama una vez a `firmar("d")`; y escenario `api`, que carga `Calculadora`:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
  ```
- Métodos que usaremos, todos del paquete `com.lordmacu.fixture.api`: `Firmada.firmar(String)` (devuelve `dato + campo`) y `Calculadora.sumar` (sobrecargado: `(II)I` y `(JJ)J`). Ojo: `Reloj.tic` (el método que el escenario `api` llama cada segundo) no se puede capturar en este build release: no está en el mapping subido ("Método no encontrado en el mapping"), así que la receta usa `firmar`.

## Paso 1 — Lanzar con las capturas ya armadas
Un método que ya corrió no se puede capturar hacia atrás. Por eso las pasamos en el propio `inspector_launch`: se arman, se relanza y recién entonces corre la app. `depth` es cuánto se copia de cada objeto (1 a 8); `rate` limita capturas por segundo.

Le pedimos a Claude:
> «Lanza la app de prueba con traza y captura Firmada.firmar con this, argumentos y retorno, y Calculadora.sumar (II)I con argumentos y retorno.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}
```

Respuesta (recortada):
```json
{
  "steps": [
    {"method": "com.lordmacu.fixture.api.Firmada.firmar", "applied": "relaunch", "state": "se armará al cargar su clase", "reason": null},
    {"method": "com.lordmacu.fixture.api.Calculadora.sumar", "applied": "relaunch", "state": "se armará al cargar su clase", "reason": null}
  ],
  "launched": true,
  "launch": {"ready": true, "sessionId": 100, "pid": 28930}
}
```
Mira `steps`: cada método debe salir con `applied:true`. Si una clase no existe o está mal escrita, el lanzamiento se detiene en el primer error sin relanzar.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}'
```

## Paso 2 — Disparar el escenario y listar las capturas
Los ganchos tardan unos segundos tras conectar: espera ~20 s y lanza el escenario `estado-retorno` (comando de *Preparación*). Luego listamos lo capturado de `Firmada.firmar`.

Le pedimos a Claude:
> «Lista las últimas capturas de Firmada.firmar.»

Por debajo, Claude llama:
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","limit":5}
```

Respuesta (recortada):
```json
{
  "sessionId": 99,
  "count": 2,
  "captures": [
    {"id": 637, "tid": 27523, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "sig": "(Ljava/lang/String;)Ljava/lang/String;", "phase": "entry", "summary": "entrada · Firmada{campo=\"c\"}"},
    {"id": 638, "tid": 27523, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "sig": "(Ljava/lang/String;)Ljava/lang/String;", "phase": "return", "summary": "retorno · \"dc\""}
  ]
}
```
Hay una fila de entrada (con `this`: `campo="c"`) y otra de retorno (`"dc"` = `"d"` + `"c"`). Anota el `id` de la entrada.

## Paso 3 — Una captura completa, con su pila
`list` es un resumen; `get` trae la captura entera y, con ella, los 16 llamadores más recientes.

Por debajo, Claude llama (sustituye `637` por el id de la entrada del paso anterior):
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"get","id":637}
```

Respuesta (recortada):
```json
{
  "sessionId": 99,
  "id": 637,
  "phase": "entry",
  "stack": [
    "com.lordmacu.fixture.estado.RetornoScenario.correr(ILq2/c;)V:-1",
    "com.lordmacu.fixture.MainActivity$$ExternalSyntheticLambda1.run()V:-1",
    "java.lang.Thread.run()V:1571"
  ],
  "copies": [
    {"step": "this", "root": {"class": "com.lordmacu.fixture.api.Firmada", "hash": 117287276, "fields": {"campo": "c"}}},
    {"step": "arg0", "root": "d"}
  ]
}
```
En `stack` el marco 0 es **quien llamó** al método. Aquí aparece `RetornoScenario.correr` (el código del escenario): así sabes quién produce el valor sin haber leído su código.

## Paso 4 — Provocar una llamada y leer `this` + retorno
`Firmada.firmar` no la llama el escenario solo; la llamamos nosotros. Es el patrón de un firmador real: el método recibe el dato, lo combina con estado de la instancia (`this.campo`) y devuelve el resultado. Primero el permiso (si responde `relaunch:true`, relanza la app con `inspector_launch` antes de llamar: una app abierta sin el permiso responde "Relanza la app"), luego la llamada sobre una instancia nueva.

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":true}
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","onNew":true,"args":["hola"],"observe":true}
```

Respuesta (recortada):
```json
{
  "status": "ok",
  "value": "hola",
  "handle": null,
  "exception": null,
  "ms": 108.8,
  "filtered": true,
  "capturesComplete": true,
  "captures": [
    {"id": 639, "phase": "entry", "summary": "entrada · Firmada{campo=\"\"}"},
    {"id": 640, "phase": "return", "summary": "retorno · \"hola\""}
  ],
  "ops": {"count": 1, "ops": [{"class": "com.lordmacu.fixture.api.Firmada", "steps": [{"method": "firmar", "args": ["hola"], "ret": "hola"}]}]}
}
```
`value` es `hola` (porque `campo` está vacío). Con `observe:true` las capturas de esa llamada vienen en la propia respuesta (`captures` y `ops`); sin él la llamada de prueba no dejó filas en el almacén. Ahora buscamos esa misma llamada en las capturas por su contenido:

```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","text":"hola","limit":5}
```

Respuesta (recortada):
```json
{
  "sessionId": 99,
  "count": 2,
  "captures": [
    {"id": 640, "tid": 27186, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "phase": "return", "summary": "retorno · \"hola\""},
    {"id": 639, "tid": 27186, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "phase": "entry", "summary": "entrada · Firmada{campo=\"\"}"}
  ]
}
```
La entrada trae `this` (con `campo`), el argumento `hola` y, en la fase de retorno, el valor devuelto: las tres piezas para reconstruir qué se firma.

## Paso 5 — Un método sobrecargado y ajustar una captura
`Calculadora.sumar` tiene dos versiones. Con `sig` elegimos la de `Int`; por eso la armamos en el `inspector_launch` del Paso 1. Arma una captura nueva con `inspector_capture set` y, en este build, queda "guardada (se aplica al relanzar la app)": lo normal es incluirla en `captures` del lanzamiento. Lanza el escenario `api` (carga `Calculadora`) y llama:

Por debajo, Claude llama:
```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Calculadora.sumar","args":[2,3],"sig":"(II)I","observe":true}
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Calculadora.sumar","limit":4}
```

Respuesta (recortada):
```json
{
  "sessionId": 100,
  "count": 2,
  "captures": [
    {"id": 637, "method": "cap.Calculadora.sumar.h0afd3f7ca7eacc61", "sig": "(II)I", "phase": "entry", "summary": "entrada · \"<estático>\""},
    {"id": 638, "method": "cap.Calculadora.sumar.h0afd3f7ca7eacc61", "sig": "(II)I", "phase": "return", "summary": "retorno · 5"}
  ]
}
```
Entrada y retorno `5` (la entrada es `<estático>` porque no hay `this`; los argumentos `2` y `3` van en la copia completa con `get`).

## Paso 6 — Limpiar
`clear` vacía todas las capturas guardadas (no toca datos de la app).

```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"clear"}
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":false}
```

## La técnica (en general)
**Problema:** en una app ofuscada no sabes qué hace un método ni qué datos pasan por él, y leer el código es lento. Lo que sí puedes saber (por el nombre de un método de red, por una anotación, por la clase que lo contiene) es *cuál* método sospechoso es.

**Técnica:** engancha ese método y copia, en cada invocación, `this` (estado de la instancia), los argumentos, el **valor de retorno** y la **pila de llamadores**. Es una "miga de pan" a nivel de método:
- El **retorno** te da el valor intermedio ya construido: típicamente el *string canónico* que luego se hashea o firma. Si el método que lo devuelve es otro que el que lo hashea, lo ves directamente.
- La **pila** te da el árbol de llamadas: quién llama al que devuelve el canónico, y quién lo hashea después (p. ej. `interceptor → armar → canónico`). Así separas getters de constructores de valor sin leer código.
- `this` te da el estado (claves, campos de configuración) que el método combina con los argumentos.

**Cuándo aplicarla:** cuando conoces *un* método pero no el flujo que lo rodea, o cuando necesitas el valor *antes* de que se transforme (hash, cifrado, serialización). Si no sabes ni qué método, hay dos atajos: la captura por predicado (`where.returns` o `where.declares`, primero en dry-run) y el preset de cripto de [recuperar la clave HMAC](recuperar-clave-hmac.md).

**Por qué esta palanca:** `inspector_capture` solo observa (no exige "Permitir intervenir"), no modifica el APK ni cambia el comportamiento, y las capturas se guardan por sesión para releerlas con `list`/`get` o compararlas con `diff`. Si el valor canónico es largo, `get` entrega los `byte[]` enteros en base64, sin el recorte del resumen.

## Qué aprendimos
- `inspector_capture` copia `this`, argumentos, retorno y pila por cada llamada, sin editar el método.
- Para capturar el arranque hay que armar las capturas en `inspector_launch {captures}`.
- `list` resume; `get` trae la pila completa (marco 0 = quien llamó).
- `sig` desambigua sobrecargas; `text` busca dentro de las capturas.
- Observar no pide permiso; provocar la llamada con `inspector_call` sí.

## Consejos
- Acota con `rate` los métodos calientes y con `depth` bajo los objetos grandes; apaga lo que no necesitas con `this:false`, `args:false`, `ret:false` o `stack:false`.
- Usa `diff` sobre N llamadas del mismo método: te dice qué columnas varían y prueba hipótesis de hash/HMAC sobre sus argumentos.
- Con `inspector_call {observe:true}` las capturas armadas se disparan *dentro* de tu llamada y vienen en la respuesta, sin ruido del resto de la app.
- Con código ofuscado, empieza por `set` con `where` sin `arm` (dry-run) para ver qué métodos coinciden; arma solo si son pocos (máx. 64).
- Los nombres cortos de R8 se repiten entre clases: si el set queda "no disponible", la respuesta trae `candidates`.

## Errores típicos
- `capture set: method es Clase.método (con el punto)` → escribiste solo el nombre → usa el nombre completo de la clase.
- Una captura apagada o cambiada no deja de grabar → los cambios sobre un método ya armado se aplican al relanzar; relanza con `inspector_launch`.
- `inspector_capture set no está disponible en modo solo lectura` → el MCP está en solo lectura → arranca sin `--read-only`.
- No aparecen capturas del arranque → armaste después de que corriera → usa `captures` en `inspector_launch`.
- `inspector_call` responde error de permiso → "Permitir llamar" apagado → `inspector_permission` con `permission:"call"`.

## Siguiente paso
- [Seguir las migas de pan](migas-de-pan.md): lo mismo, partiendo de un toque de UI.
- [Recuperar la clave HMAC](recuperar-clave-hmac.md): el preset de cripto cuando no sabes qué método firma.
- Referencia: [capturas](../mcp/capturas.md) y [heap Java](../mcp/heap-java.md).

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}'
(esperar ~20 s; am start ... --es scenario estado-retorno)
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","limit":5}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"get","id":637}'
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":true}'
inspector tool inspector_call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","onNew":true,"args":["hola"],"observe":true}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","text":"hola","limit":5}'
(esperar; am start ... --es scenario api)
inspector tool inspector_call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Calculadora.sumar","args":[2,3],"sig":"(II)I","observe":true}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Calculadora.sumar","limit":4}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"clear"}'
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":false}'
-->
