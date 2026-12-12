# Averiguar de dónde salió un valor que ves en pantalla

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_launch`, `inspector_find_value`, `inspector_trace`, `inspector_stop`</small>

Hoy vamos a resolver una pregunta que aparece en casi cualquier análisis: «veo este token en pantalla (o en una request), ¿quién lo fabricó?». En una app release y ofuscada leer el código para averiguarlo es lento y a menudo imposible. Con App Inspector hacemos lo contrario: buscamos el valor mientras la app corre y el inspector nos dice qué método lo devolvió, por qué capas pasó y en qué respuesta de red llegó.

Usaremos el escenario `analysis` de la app de prueba, que mueve dos valores conocidos: uno que nace en un método (`fx-origen-7731`) y otro que llega por HTTPS (`fx-red-5521`).

## Qué vamos a usar
- `inspector_launch` — relanza la app con la traza activada, incluido el hilo principal ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_find_value` — busca un texto en la traza, la red, el heap, las capturas y el estado, y devuelve su origen ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_trace` — lee los eventos crudos de la traza para confirmar lo que dijo `find_value` ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_stop` — cierra la sesión para que la red quede indexada ([primeros pasos](../mcp/primeros-pasos.md)).

Ninguna exige *Permitir llamar* ni *Permitir intervenir*: solo observamos.

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector (`inspector_apps` debe listarla como habilitada).
- El escenario se dispara con:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
  ```
  Al abrirse, la pantalla de análisis «toca» sola el botón y lanza cuatro ramas: tres hilos llaman a `Cadena.a(Origen.token())` y un cuarto hace `GET /token` a un servidor HTTPS local (gzip). El valor de red acaba en el hilo principal, en `Cadena.usar(t)` y `Pantalla.mostrar(t)`.

## Paso 1 — Lanzar con traza, incluido el hilo principal
El valor de red llega a pantalla por el hilo principal. Ese hilo no se traza por defecto (satura la app), así que aquí lo pedimos con `main:true`.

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
  "sessionId": 86,
  "pid": 6907
}
```
Con `wait:true` la respuesta trae `ready:true` y el `sessionId`: ya hay una sesión viva grabando.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
```

## Paso 2 — Provocar el valor
Los ganchos de traza y red se activan unos segundos después de conectar. Espera ~20 segundos y dispara el escenario (comando de *Preparación*). Cuando termine, el logcat de la app dice `analysis-done`.

## Paso 3 — Preguntar «¿de dónde sale `fx-origen-7731`?»
Imagina que ese texto es el token que ves en una request. No sabemos nada del código: solo el valor.

Le pedimos a Claude:
> «Busca en la sesión viva el valor fx-origen-7731 y dime de dónde sale.»

Por debajo, Claude llama:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}
```

Respuesta (recortada):
```json
{
  "origin": {
    "query": "fx-origen-7731",
    "first": {"ts": 158398069226344, "src": 0, "seq": 5763, "role": 255, "tid": 7118, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
    "origin": {"ts": 158398069226344, "src": 0, "seq": 5763, "role": 255, "tid": 7118, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
    "outsideTrace": false,
    "path": [
      {"ts": 158398069297907, "src": 0, "seq": 5764, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.a", "value": "fx-origen-7731"},
      {"ts": 158398069450303, "src": 0, "seq": 5765, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.b", "value": "fx-origen-7731"},
      {"ts": 158398069572021, "src": 0, "seq": 5766, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.c", "value": "fx-origen-7731"},
      {"ts": 158398071830615, "src": 0, "seq": 5779, "role": 255, "tid": 7120, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
      "… (recortado)"
    ],
    "total": 12,
    "truncated": false
  },
  "heap": {"sessionId": 86, "pauseMs": 140.5, "total": 0, "truncated": false, "hits": []},
  "captures": {"sessionId": 86, "count": 0, "truncated": false, "next": null, "captures": []},
  "state": {"sessionId": 86, "query": "fx-origen-7731", "matches": [], "first": [], "total": 0, "truncated": false, "scannedTo": 0}
}
```
La respuesta tiene la forma `{ origin, heap, captures, state }`. Lo que importa es `origin`: según el código del escenario esperamos que su etiqueta apunte al **retorno de `Origen.token`** (ahí nace el valor) y que el recorrido incluya `Cadena.a`, `Cadena.b` y `Cadena.c`, donde el valor viaja como primer argumento. Si aparece `cryptoArg:true` el valor entró como clave o dato de una operación crypto; aquí no debería.

```bash
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}'
```

## Paso 4 — Confirmar en la traza cruda
No hay que creerle a ciegas a un resumen. Pedimos los eventos de `Cadena` y vemos el valor en `args` y `ret` de cada nivel.

Le pedimos a Claude:
> «Muéstrame las llamadas a la clase Cadena de la sesión viva.»

Por debajo, Claude llama:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","session":"live","method":"Cadena.","limit":50}
```

Respuesta (recortada):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "sig": "()V"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.<init>", "sig": "()V"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.a", "sig": "(Ljava/lang/String;)I"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.b", "sig": "(Ljava/lang/String;)I"},
    "… (recortado)"
  ],
  "methodsTotal": 6,
  "events": [
    {"seq": 5754, "ts": 158398068726136, "tid": 7118, "thread": "fx-handler", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "args": [], "ret": null, "threw": false, "sig": "()V"},
    {"seq": 5755, "ts": 158398068777751, "tid": 7118, "thread": "fx-handler", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.analisis.Cadena.<init>", "args": [], "ret": null, "threw": false, "sig": "()V"},
    {"seq": 5756, "ts": 158398068811449, "tid": 7118, "thread": "fx-handler", "kind": "exit", "depth": 4, "method": "com.lordmacu.fixture.analisis.Cadena.<init>", "args": null, "ret": "", "threw": false, "sig": "()V"},
    {"seq": 5757, "ts": 158398068829313, "tid": 7118, "thread": "fx-handler", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "args": null, "ret": "", "threw": false, "sig": "()V"},
    "… (recortado)"
  ],
  "next": 14652,
  "truncated": false
}
```
Esperamos filas de `Cadena.a`, `Cadena.b`, `Cadena.c` con `fx-origen-7731` como argumento, en varios hilos (el handler, el executor y `fx-hilo`), cada una más profunda que la anterior. Es la cadena `a → b → c` del código.
## Paso 5 — Un valor que viene de la red
`fx-red-5521` no lo produce un método de la app: llega en la respuesta de `GET /token`. Primero lo buscamos mientras la sesión sigue viva.

Le pedimos a Claude:
> «Busca fx-red-5521 en la traza de la sesión viva.»

Por debajo, Claude llama:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}
```

Respuesta (recortada):
```json
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158398645807282, "src": 0, "seq": 13659, "role": 1, "tid": 7124, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158398645829365, "src": 0, "seq": 13660, "role": 0, "tid": 7124, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646761969, "src": 0, "seq": 13697, "role": 0, "tid": 7124, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646787178, "src": 0, "seq": 13698, "role": 0, "tid": 7124, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646809157, "src": 0, "seq": 13699, "role": 2, "tid": 7124, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398669046969, "src": 0, "seq": 14484, "role": 255, "tid": 7121, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  }
}
```
Aquí lo que se ve es que el valor aparece como argumento de `Cadena.usar` y de `Pantalla.mostrar` en el hilo principal (hilo `6907`, el pid de la app). Pero el servidor de la fixture corre en el mismo proceso, y su propio argumento (`TokenServer.gz`) es anterior a la lectura TLS, así que la regla puede responder «fuera de la traza» en lugar de un origen limpio. Falta la pieza de red.

## Paso 6 — Cerrar la sesión para que la red quede indexada
Los intercambios HTTP de una sesión viva se indexan al cerrarla. Detenemos la app y volvemos a preguntar sobre la sesión guardada (sin `session`, usa la última).

Le pedimos a Claude:
> «Detén la app y vuelve a buscar fx-red-5521 en la última sesión guardada.»

Por debajo, Claude llama:
```text
inspector_stop {"pkg":"com.lordmacu.fixture"}
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}
```
Espera unos ocho segundos entre ambas llamadas para que termine la indexación.

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "stopped": true
}
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158398645807282, "src": 0, "seq": 13659, "role": 1, "tid": 7124, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158398645829365, "src": 0, "seq": 13660, "role": 0, "tid": 7124, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646761969, "src": 0, "seq": 13697, "role": 0, "tid": 7124, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646787178, "src": 0, "seq": 13698, "role": 0, "tid": 7124, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646809157, "src": 0, "seq": 13699, "role": 2, "tid": 7124, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398669046969, "src": 0, "seq": 14484, "role": 255, "tid": 7121, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  },
  "heap": {"error": "la sesión de com.lordmacu.fixture terminó (pid 6907 ya no responde; la app pudo reiniciarse sola): relánzala con app-launch para reengancharla"},
  "captures": {"sessionId": 86, "count": 0, "truncated": false, "next": null, "captures": []},
  "state": {"sessionId": 86, "query": "fx-red-5521", "matches": [], "first": [], "total": 0, "truncated": false, "scannedTo": 0}
}
```
En la prueba real, sobre el dispositivo físico, `origin` sigue siendo `null` con `outsideTrace:true` (el primer salto visible es `TokenServer.gz`, el servidor local del propio proceso), así que `find_value` no etiquetó la respuesta de red como origen. Lo que sí entrega es el recorrido completo en `path`: `TokenServer.gz` → `RealBufferedSink.writeUtf8` → … → `ResponseBody.string` → `TokenServer.get` → `AnalisisScenario…` → `Cadena.usar` → `Pantalla.mostrar` (13 saltos): «lo escribió el servidor, lo leyó OkHttp como cuerpo de respuesta y acabó en la UI». Con eso ya sabes de dónde viene el token sin haber abierto un solo archivo de código. (El campo `heap` sale con error porque la sesión ya estaba cerrada, como esperábamos tras `inspector_stop`.)

```bash
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}'
```

## Qué aprendimos
- `inspector_find_value` responde «¿de dónde salió esto?» con solo el texto: distingue el valor que nace en un método (retorno) del que llega por red.
- El valor suele viajar por varias capas; la traza muestra cada salto como argumento de método.
- Para ver la UI hay que trazar el hilo principal (`main:true`).
- Una sesión viva aún no tiene la red indexada: cierra la sesión y consulta la guardada.

## La técnica (en general)
**Problema:** ves un valor (token, ID de sesión, firma, parámetro) en pantalla o en una request, y quieres el código que lo produce. En una app release y ofuscada los nombres no ayudan y el código puede ser enorme.

**Cuándo aplicarla:** siempre que tengas el valor *concreto* y no sepas su productor. Es la técnica de «seguir la procedencia»: en un análisis real se repite para cada endpoint y cada parámetro de una request (de dónde sale cada uno: constante, retorno de un método, respuesta de otro endpoint, entrada del usuario), y así se arma el mapa del flujo.

**Palanca:** `inspector_find_value`. Los valores no se esconden bien de un observador dinámico: en algún momento son un `String` argumento o retorno de un método, un cuerpo de respuesta o un objeto del heap, y el inspector los indexa en todas esas capas a la vez. No hace falta saber cómo se llaman las clases: da igual que se llamen `a.b.c`.

Receta general:
1. Lanza con traza (`main:true` si el valor llega a la UI) y provoca el valor.
2. Busca el texto con `inspector_find_value`; el `origin` te da el método productor o la respuesta de red.
3. Si el origen es una respuesta de red, repite el proceso con ese endpoint: sus propios parámetros también vienen de algún lado. Así se encadena la procedencia hacia atrás hasta llegar a una constante o a un input del usuario.
4. Confirma el método con `inspector_trace` (filtrando por su nombre, aunque sea ofuscado) y, si hace falta, con `inspector_state` vigila el campo donde se guarda.

Límites a tener en cuenta: busca el valor tal cual, así que si la app lo transforma (base64, hash, cifrado) hay que buscar el valor antes o después de la transformación; y un valor muy efímero puede no estar ya en el heap.

## Consejos
- Busca un fragmento largo y distintivo (un token completo o su prefijo), no un número corto: evitas falsos positivos.
- Si buscas solo en una parte, usa `where`: `trace`, `heap`, `captures` o `state`. Es más rápido y la respuesta es más corta.
- En `where:"heap"` la respuesta puede venir `truncated` con `scannedTo`: repite con `after` igual a ese `scannedTo` para seguir el recorrido.
- Si el valor está en el heap pero nadie aparece como productor, la respuesta trae un `hint`: amplía el `include` del lanzamiento.
- Para no saturar la traza, filtra `inspector_trace` con `include` (prefijo de tu paquete) o `sinceSeconds`.
- Si no sabes en qué campo vive el valor: encuéntralo con `where:"heap"` y luego vigílalo con `inspector_state`.

## Errores típicos
- `origin` vacío o sin la llamada de UI → no trazaste el hilo principal → relanza con `main:true`.
- La red no aparece en la sesión viva → los intercambios se indexan al cerrarla → `inspector_stop` y consulta la sesión guardada.
- Nada de nada justo tras el arranque → los ganchos tardan unos segundos tras conectar → espera ~20 s antes de disparar el escenario.
- «Fuera de traza» para un valor de red → el valor lo produjo código que corre antes de la lectura TLS (aquí, el servidor local) → busca también en la parte de red y usa la sesión cerrada.
- La app no está habilitada → la herramienta responde con error → habilítala (ver `inspector_apps` y `inspector_permission`).

## Siguiente paso
- Referencia: [traza y estado](../mcp/traza-y-estado.md) (`inspector_find_value`, `inspector_trace`, `inspector_state`) y [red](../mcp/red.md).
- Si el valor es un campo que cambia con el tiempo, vigílalo con `inspector_state` para ver quién lo escribe.

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
# esperar ~20 s
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
# esperar a "analysis-done" en logcat (-s fixture:I) y ~8 s más
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}'
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Cadena.","limit":50}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
# esperar ~8 s
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}'
-->
