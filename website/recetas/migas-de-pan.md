# Seguir las migas de pan: del toque a la petición

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_launch`, `inspector_analysis`, `inspector_trace`, `inspector_find_value`, `inspector_stop`</small>

Hoy vamos a resolver una situación típica: ves un botón, lo tocas y pasa algo (una petición, un valor nuevo en pantalla), pero no tienes idea de qué parte del código lo dispara. En una app release y ofuscada, leer el código para averiguarlo es lento. Aquí hacemos lo contrario: dejamos que el inspector grabe el rastro y lo seguimos paso a paso, **combinando varias herramientas**: toque → listener → métodos que corrieron → valor → quién lo recibe.

Ninguna herramienta nos da la respuesta completa por sí sola; cada una responde una pregunta y su salida es la entrada de la siguiente. Eso es lo que practicamos.

## Qué vamos a usar
- `inspector_launch` — relanza la app con traza, incluido el hilo principal ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_analysis` — con `action:"taps"` lista los toques; con `action:"tap"` dice qué corrió tras el toque `n`; con `action:"follow"` sigue un objeto por la sesión ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_trace` — lee los eventos crudos para confirmar lo que dijo el análisis ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_find_value` — rastrea un valor concreto hasta su origen ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_stop` — cierra la sesión ([primeros pasos](../mcp/primeros-pasos.md)).

Ninguna exige *Permitir llamar* ni *Permitir intervenir*: solo observamos.

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector.
- El escenario se dispara con:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
  ```
  Con `auto:true` la pantalla «toca» sola su botón. El listener es `AlTocar`: en el hilo principal llama a `Lento.calcular()` y después lanza cuatro ramas: un `Handler` (`fx-handler`), un `Executor`, un `Thread` (`fx-hilo`) y un `GET /token` a un servidor HTTPS local (`fx-red`). Tres de ellas llaman a `Cadena.a(Origen.token())`; el valor de red acaba en el hilo principal, en `Cadena.usar` y `Pantalla.mostrar`.
- Imagina que no conoces nada de esto: partimos solo de «toqué el botón».

## Paso 1 — Lanzar con traza (incluido el hilo principal)
El listener del toque corre en el hilo principal, que no se traza por defecto; lo pedimos con `main:true`.

Le pedimos a Claude:
> «Lanza la app de prueba con traza, incluyendo el hilo principal, y espera a que esté grabando.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 87,
  "pid": 8039
}
```
Con `wait:true` la respuesta trae `ready:true` y el `sessionId`: ya hay una sesión viva grabando.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
```

## Paso 2 — Provocar el toque
Los ganchos se activan unos segundos después de conectar: espera ~20 segundos y lanza el escenario (comando de *Preparación*). Cuando termina, el logcat de la app dice `analysis-done`.

## Paso 3 — Lista de toques: elegir el que nos interesa
Primera miga: ¿qué toques y cambios de pantalla vio el inspector?

Le pedimos a Claude:
> «Lista los toques de la sesión viva.»

Por debajo, Claude llama:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}
```

Respuesta (recortada):
```json
{
  "taps": [
    {"index": 0, "kind": "screen", "ts": 158474059887670, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.MainActivity"},
    {"index": 1, "kind": "screen", "ts": 158494630417766, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.MainActivity"},
    {"index": 2, "kind": "screen", "ts": 158494756225787, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.analisis.AnalisisActivity"},
    {"index": 3, "kind": "click", "ts": 158495588789328, "text": "ANALIZAR", "viewId": "com.lordmacu.fixture:id/boton_analisis", "listener": "com.lordmacu.fixture.analisis.AlTocar", "screen": null}
  ]
}
```
Cada entrada trae un `index`, un `kind` (`click` para un toque, `screen` para un cambio de pantalla) y, en los clics, el `listener`. Esperamos un `click` cuyo listener es `com.lordmacu.fixture.analisis.AlTocar`. Anota su `index`: es el `n` del paso siguiente (en esta ejecución el `click` es el `index` 3: los índices 0 a 2 son cambios de pantalla, `screen`).

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}'
```

## Paso 4 — ¿Qué corrió tras ese toque?
Segunda miga: con el índice, pedimos lo que ocurrió después.

Le pedimos a Claude:
> «Dime qué corrió tras el toque 3.»

Por debajo, Claude llama:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}
```

Respuesta (recortada):
```json
{
  "tap": 3,
  "approximate": false,
  "truncated": true,
  "threads": [
    {
      "tid": 8039,
      "name": "main",
      "via": null,
      "hop": 0,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AlTocar.onClick", "calls": 1, "totalNs": 76260729},
        {"name": "com.lordmacu.fixture.analisis.Lento.calcular", "calls": 1, "totalNs": 59507291},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas", "calls": 1, "totalNs": 14080052},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.<clinit>", "calls": 1, "totalNs": 1253646},
        "… (recortado)"
      ]
    },
    {
      "tid": 8170,
      "name": "fx-handler",
      "via": "Thread",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 2294167},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$cv-QCBwcDhGQ_H-9smnw8Ai2N38", "calls": 1, "totalNs": 1959688},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$1", "calls": 1, "totalNs": 1762292},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 641719},
        "… (recortado)"
      ]
    },
    {
      "tid": 8170,
      "name": "fx-handler",
      "via": "Handler",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 2294167},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$cv-QCBwcDhGQ_H-9smnw8Ai2N38", "calls": 1, "totalNs": 1959688},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$1", "calls": 1, "totalNs": 1762292},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 641719},
        "… (recortado)"
      ]
    },
    {
      "tid": 8172,
      "name": "pool-3-thread-1",
      "via": "Thread",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 658125},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$tOoimtYpPYq7DSyegUrJh2LDZ10", "calls": 1, "totalNs": 582344},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$2", "calls": 1, "totalNs": 375729},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 171979},
        "… (recortado)"
      ]
    },
    "… (recortado)"
  ],
  "others": [
    {"tid": 8185, "name": "Okio Watchdog", "events": 8}
  ]
}
```
Según el código esperamos hilos agrupados por origen: `main` (el propio listener y `Lento.calcular`), `fx-handler` (vía `Handler`), uno del pool (vía `Executor`) y `fx-hilo` (vía `Thread`), con `Origen.token` y `Cadena.a` dentro de los tres últimos. Ahí vemos que **un solo toque se reparte en varios hilos**, algo que en el código fuente sería penoso de reconstruir. En la ejecución real, `approximate:false` (es un `click`) y los grupos salen así: `main` (`AlTocar.onClick`, `Lento.calcular`, `AnalisisScenario.ramas`…), `fx-handler` (vía `Handler`), `pool-3-thread-1` (vía `Executor`), `fx-hilo`, `fx-red` y `Thread-3` (vía `Thread`), más los hilos del servidor local. Si el toque es de tipo `screen` (índice 0, por ejemplo, que es el arranque de `MainActivity`), la respuesta marca `approximate:true`: el anclaje es aproximado y la lista está dominada por el ruido de arranque de MIUI.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}'
```

## Paso 5 — Confirmar en la traza cruda
No hay que creerle a ciegas a un resumen. Tercera herramienta: la traza, acotada al método que acabamos de descubrir.

Le pedimos a Claude:
> «Muéstrame las llamadas a Origen.token y a la clase Cadena.»

Por debajo, Claude llama:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}
```

Respuesta (recortada):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.analisis.Origen.token", "sig": "()Ljava/lang/String;"}
  ],
  "methodsTotal": 1,
  "events": [
    {"seq": 5758, "ts": 158495704928443, "tid": 8170, "thread": "fx-handler", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": [], "ret": null, "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5759, "ts": 158495704950213, "tid": 8170, "thread": "fx-handler", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": null, "ret": "\"fx-origen-7731\"", "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5772, "ts": 158495708068182, "tid": 8172, "thread": "pool-3-thread-1", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": [], "ret": null, "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5773, "ts": 158495708078026, "tid": 8172, "thread": "pool-3-thread-1", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": null, "ret": "\"fx-origen-7731\"", "threw": false, "sig": "()Ljava/lang/String;"},
    "… (recortado)"
  ],
  "next": 14648,
  "truncated": false
}
```
Vemos las filas de `Origen.token` con su hilo y su retorno `fx-origen-7731`. Ese retorno es el valor que viaja luego por `Cadena.a → b → c`.

```bash
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
```

## Paso 6 — Seguir el objeto hasta donde va
Cuarta miga: sabemos qué método produce el valor; ahora seguimos lo que devuelve por toda la sesión.

Le pedimos a Claude:
> «Sigue el objeto que devuelve la llamada HTTP (`RealCall.execute`) por la sesión.»

Por debajo, Claude llama:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}
```

Respuesta (recortada):
```json
{
  "error": "no se encontró un retorno de objeto de com.lordmacu.fixture.analisis.Origen.token en la sesión 87"
}
{
  "sessionId": 87,
  "class": "okhttp3.Response",
  "hash": 191307252,
  "count": 8,
  "truncated": false,
  "screens": ["com.android.internal.policy.DecorView (tipo 1)", "com.lordmacu.fixture.analisis.AnalisisActivity"],
  "occurrences": [
    {"ts": 158496266037505, "src": 0, "seq": 14292, "role": 255, "label": "← retorno de Response$Builder.build"},
    {"ts": 158496266040005, "src": 0, "seq": 14293, "role": 255, "label": "← retorno de BridgeInterceptor.a"},
    {"ts": 158496266044015, "src": 0, "seq": 14294, "role": 255, "label": "← retorno de RealInterceptorChain.proceed"},
    {"ts": 158496266058130, "src": 0, "seq": 14295, "role": 0, "label": "→ arg0 de BridgeInterceptor.b"},
    "… (recortado)"
  ]
}
```
**Importante:** `follow` sigue *objetos*. Con `method:"com.lordmacu.fixture.analisis.Origen.token"` (que devuelve un `String`) la respuesta real fue el error `no se encontró un retorno de objeto de … en la sesión 87` (primer bloque de arriba): los `String` devueltos no llevan identidad que seguir. Para ese valor usa `find_value` (paso 7). Con un método que devuelve un objeto de verdad, como `RealCall.execute` (que devuelve un `okhttp3.Response`), sí sale la lista de apariciones (segundo bloque): dónde nació (retorno de `Response$Builder.build`) y por dónde pasó. Recuerda: con `method` hay que poner `ret:true`, y no se combina con `hash`.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}'
```

## Paso 7 — De la miga al valor de red
La rama `fx-red` trae otro valor, `fx-red-5521`, que no sale de ningún método de la app: llega en la respuesta de `GET /token`. Para él usamos `find_value`, que cruza traza y red.

Le pedimos a Claude:
> «Busca fx-red-5521 en la sesión viva y dime de dónde sale.»

Por debajo, Claude llama:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}
```

Respuesta (recortada):
```json
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158496247393703, "src": 0, "seq": 13786, "role": 1, "tid": 8182, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158496247412974, "src": 0, "seq": 13787, "role": 0, "tid": 8182, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248248911, "src": 0, "seq": 13824, "role": 0, "tid": 8182, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248266619, "src": 0, "seq": 13825, "role": 0, "tid": 8182, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248284015, "src": 0, "seq": 13826, "role": 2, "tid": 8182, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496270713755, "src": 0, "seq": 14483, "role": 255, "tid": 8174, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  }
}
```
Esperamos verlo aparecer como argumento de `Cadena.usar` y `Pantalla.mostrar`, ya en el hilo principal: la cadena completa es *toque → `AlTocar` → rama `fx-red` → `GET /token` → `Cadena.usar` → `Pantalla.mostrar`*. Si necesitas el cuerpo de la respuesta, cierra la sesión (paso siguiente) para que la red quede indexada y repite con `where:"all"`.

```bash
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
```

## Paso 8 — Cerrar la sesión
Por limpieza (y para indexar la red):

```text
inspector_stop {"pkg":"com.lordmacu.fixture"}
```

## La técnica (en general)
**Problema:** quieres saber qué código dispara una acción de la UI (un toque, un cambio de pantalla) y a dónde va el resultado, pero la app es release, está ofuscada y leerla es inviable.

**Cuándo aplicarla:** siempre que la pregunta sea «¿qué hace esta pantalla cuando toco aquí?» y no tengas nombres legibles. Los nombres ofuscados no estorban: el inspector no busca por nombre, mira lo que ocurre en ejecución.

**La palanca:** `inspector_analysis` con `taps`/`tap` ancla la cadena a un hecho observable (el toque) y te da, sin leer código, los métodos y los hilos que corrieron después, incluso los que saltaron a otro hilo (`Handler`, `Executor`, `Thread`). De ahí eliges un método sospechoso y cambias de herramienta: `inspector_trace` para ver sus argumentos y retorno reales, `follow` para seguir el objeto que devuelve y `inspector_find_value` para llegar a un valor concreto (un token, un id) o a la red. El patrón es siempre el mismo: **cada herramienta te entrega el nombre o el valor que necesita la siguiente**. Deja que el inspector te dé el rastro en vez de adivinar por el código.

## Qué aprendimos
- Un toque no es un método: es un listener que reparte trabajo en varios hilos; `tap` los muestra todos.
- El flujo es encadenar: `taps` (elegir) → `tap` (qué corrió) → `trace`/`follow` (qué datos) → `find_value` (de dónde salió o a dónde llegó).
- Los índices (`n`) y los nombres de método salen de la respuesta anterior; no hace falta conocerlos de antemano.
- Para ver el listener del toque hace falta traza del hilo principal (`main:true`).

## Consejos
- Lanza siempre con `trace:true` y `main:true`: sin el hilo principal pierdes el listener y los cambios de pantalla.
- Haz el toque DESPUÉS de unos segundos de conectar; los ganchos tardan en activarse.
- En `trace`, usa `method` (subcadena, o `regex:true`) para acotar y `limit` para no saturar la respuesta.
- Si `taps` da varios toques, usa la marca de tiempo para distinguir el tuyo; toca una sola vez mientras graba.
- Para un valor que viene de la red, cierra la sesión con `inspector_stop` y busca en `where:"all"`.
- Una sesión guardada sirve igual: cambia `"live"` por el id de `inspector_sessions`.

## Errores típicos
- `taps` vacío → el toque ocurrió antes de que los ganchos estuvieran listos, o no se lanzó con `main:true` → relanza y toca pasados ~20 s.
- `inspector_analysis tap necesita n` → falta el índice → toma el `index` de la respuesta de `taps`.
- `follow necesita hash, o method con ret:true (no los dos)` → combinaste `hash` y `method`, o falta `ret:true` → usa una sola forma.
- `find_value` sin resultados en `trace` para un valor de red → la red aún no está indexada → `inspector_stop` y repite con `where:"all"`.

## Siguiente paso
- [Averiguar de dónde salió un valor](rastrear-un-valor.md)
- [Un primer vistazo a una app](primer-vistazo.md)
- Referencia: [traza y estado](../mcp/traza-y-estado.md)

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
sleep 20
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
sleep 10
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}'
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}'
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
-->
