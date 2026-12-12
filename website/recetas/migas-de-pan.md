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
<!-- SALIDA-REAL: inspector_launch -->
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
<!-- SALIDA-REAL: inspector_analysis -->
```
Cada entrada trae un `index`, un `kind` (`click` para un toque, `screen` para un cambio de pantalla) y, en los clics, el `listener`. Esperamos un `click` cuyo listener es `com.lordmacu.fixture.analisis.AlTocar`. Anota su `index`: es el `n` del paso siguiente (en esta receta asumimos 0).

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}'
```

## Paso 4 — ¿Qué corrió tras ese toque?
Segunda miga: con el índice, pedimos lo que ocurrió después.

Le pedimos a Claude:
> «Dime qué corrió tras el toque 0.»

Por debajo, Claude llama:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":0}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_analysis -->
```
Según el código esperamos hilos agrupados por origen: `main` (el propio listener y `Lento.calcular`), `fx-handler` (vía `Handler`), uno del pool (vía `Executor`) y `fx-hilo` (vía `Thread`), con `Origen.token` y `Cadena.a` dentro de los tres últimos. Ahí vemos que **un solo toque se reparte en varios hilos**, algo que en el código fuente sería penoso de reconstruir. Si el toque es de tipo `screen`, la respuesta marca `approximate:true`: el anclaje es aproximado.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":0}'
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
<!-- SALIDA-REAL: inspector_trace -->
```
Vemos las filas de `Origen.token` con su hilo y su retorno `fx-origen-7731`. Ese retorno es el valor que viaja luego por `Cadena.a → b → c`.

```bash
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
```

## Paso 6 — Seguir el objeto hasta donde va
Cuarta miga: sabemos qué método produce el valor; ahora seguimos lo que devuelve por toda la sesión.

Le pedimos a Claude:
> «Sigue el objeto que devuelve Origen.token por la sesión.»

Por debajo, Claude llama:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"com.lordmacu.fixture.analisis.Origen.token","ret":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_analysis -->
```
`follow` lista las apariciones del objeto: dónde nació (retorno de `Origen.token`) y por dónde pasó. Recuerda: con `method` hay que poner `ret:true`, y no se combina con `hash`.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"com.lordmacu.fixture.analisis.Origen.token","ret":true}'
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
<!-- SALIDA-REAL: inspector_find_value -->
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
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":0}'
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"com.lordmacu.fixture.analisis.Origen.token","ret":true}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
-->
