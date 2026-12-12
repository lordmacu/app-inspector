# Ver qué hace una app nada más arrancar

<small>Nivel: Básico · ⏱ ~10 min · Herramientas: `inspector_launch`, `inspector_trace`, `inspector_methods_live`, `inspector_screen`</small>

Hoy vamos a hacer lo más básico y más útil con el inspector: abrir una app «bajo el agente» y leer, método a método, qué ejecuta desde que arranca. Es el primer vistazo que conviene echar a cualquier app que no conoces (o a la tuya en versión release, ofuscada): te dice qué clases propias se activan, en qué hilo y con qué argumentos, antes de que decidas dónde mirar con más detalle.

Usaremos la app de prueba del repo (`com.lordmacu.fixture`), así puedes repetir cada paso tal cual.

## Qué vamos a usar
- `inspector_launch` — relanza la app con traza y crea la sesión que graba ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_trace` — lee la traza: método, hilo, argumentos y retorno ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_methods_live` — feed sin repetidos de los métodos distintos vistos ([traza y estado](../mcp/traza-y-estado.md)).
- `inspector_screen` — en qué pantalla está la app ([pantalla](../mcp/pantalla.md)).

## Preparación
- App de prueba instalada y habilitada en el Inspector (`inspector_apps` debe listar `com.lordmacu.fixture` como habilitada). Observar no exige «Permitir llamar» ni «Permitir intervenir».
- El escenario `api` se dispara con:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
```

Qué hace el escenario: carga unas clases del paquete `com.lordmacu.fixture.api` (`Config`, `Calculadora`, `Falla`, `Lento`, `Hilo`), pone en marcha un servidor HTTPS local y lanza un hilo llamado `fx-api` que cada segundo llama a `Reloj.tic(n)` (con `n` = 1, 2, 3…) y, en los segundos impares, hace un GET a `/hello`. Ese `tic` repetido es nuestra «huella» para reconocer la traza.

## Paso 1 — Comprobar que la app está habilitada
Antes de lanzar, confirmamos que el Inspector ve la app.

Le pedimos a Claude:
> «¿Está habilitada la app de prueba del inspector?»

Por debajo, Claude llama:
```text
inspector_apps {}
```

Respuesta (recortada):
```json
{
  "inspectorUid": 10506,
  "apps": [
    {"pkg": "com.example.otraapp", "enabled": true, "live": false, "pid": 0, "versionName": "2.1.0", "allowCall": false, "intervene": false},
    {"pkg": "com.lordmacu.fixture", "enabled": true, "live": true, "pid": 17849, "versionName": "1.0", "allowCall": false, "intervene": true}
  ]
}
```
Busca `com.lordmacu.fixture` con la puerta «habilitada» encendida. Si no aparece o está apagada, habilítala en el teléfono (o con `inspector_permission` según tu flujo) antes de seguir.

## Paso 2 — Lanzar con traza (y esperar a que grabe)
Aquí está la clave de la receta: `inspector_launch` no es un simple «abrir la app». Cierra la app y la vuelve a abrir **bajo el agente**, y crea la **sesión que graba**. Un lanzamiento directo (`am start` a pelo, o `ctl launch`) abre la app pero no graba nada: la traza, la red y los eventos salen vacíos. Por eso lanzamos con `trace:true` y `wait:true`.

Le pedimos a Claude:
> «Lanza la app de prueba con traza y espera a que esté grabando.»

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
  "sessionId": 76,
  "pid": 24087
}
```
Con `wait:true` la respuesta trae además `ready:true`, `sessionId` y `pid`: esa es tu sesión viva. Sin `wait` solo verías `state:"starting"` y la app tardaría unos 10 s en quedar grabando.

```bash
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
```

## Paso 3 — Disparar el escenario y ver la pantalla
Con la app ya grabando, dispara el escenario `api` (el `am start` de arriba). La app ya está abierta, así que solo recibe la orden. Luego preguntamos en qué pantalla estamos.

Le pedimos a Claude:
> «¿Qué pantalla tiene abierta la app ahora?»

Por debajo, Claude llama:
```text
inspector_screen {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "sessionId": 76,
  "droppedMarks": 0,
  "current": [
    {"kind": "window", "name": "com.android.internal.policy.DecorView (tipo 1)", "realName": "com.android.internal.policy.DecorView (tipo 1)", "since": 157316385572799},
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "since": 157335017338677}
  ],
  "spans": [
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "start": 157316376231497, "end": 157334530898417},
    {"kind": "window", "name": "com.android.internal.policy.DecorView (tipo 1)", "realName": "com.android.internal.policy.DecorView (tipo 1)", "start": 157316385572799, "end": null},
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "start": 157335017338677, "end": null}
  ],
  "taps": []
}
```
Verás la actividad actual (`MainActivity`) y los spans recientes. Necesita el servicio de accesibilidad del Inspector activo y la app en primer plano.

## Paso 4 — Descubrir qué métodos corre
Antes de leer la traza completa, pedimos el feed de métodos distintos: es la forma más rápida de saber «qué hay aquí dentro» sin repeticiones.

Le pedimos a Claude:
> «Dame los métodos distintos que ha ejecutado la app hasta ahora.»

Por debajo, Claude llama:
```text
inspector_methods_live {"pkg":"com.lordmacu.fixture","limit":100}
```

Respuesta (recortada):
```json
{
  "sessionId": 76,
  "live": true,
  "next": 3637,
  "methods": [
    {"id": 3538, "class": "Lmiui/content/res/ThemeZipFile$MyZipFile$1;", "name": "run", "sig": "()V"},
    {"id": 3539, "class": "Lmiui/content/res/ThemeZipFile$MyZipFile;", "name": "access$000", "sig": "(Lmiui/content/res/ThemeZipFile$MyZipFile;)V"},
    {"id": 3620, "class": "Lcom/lordmacu/fixture/api/ApiScenario;", "name": "a", "sig": "(LY2/a;IILX2/f;)V"},
    {"id": 3621, "class": "Lcom/lordmacu/fixture/api/ApiScenario;", "name": "run$lambda$1", "sig": "(LY2/a;IILX2/f;)V"},
    "… (recortado)"
  ]
}
```
La respuesta trae `next` y `methods:[{class,name,sig}]`. Con `limit:100` salen primero los métodos de arranque del framework y de las librerías (aquí `miui.*` y clases con nombres cortos como `P0/j`); los de la app de prueba van después: en esta ejecución `ApiScenario.a` y `ApiScenario.run$lambda$1` (la app de prueba instalada es una build release, por eso algunos nombres vienen ofuscados). `Reloj.tic` con firma `(I)I` aparece en las páginas siguientes y en la traza del paso 5. Guarda el `next`: la próxima vez que llames con `after` = ese valor solo recibirás métodos nuevos.

## Paso 5 — Leer la traza acotada a las clases propias
Una traza completa incluye mucho ruido de framework. Con `include` nos quedamos solo con los prefijos de paquete que nos interesan.

Le pedimos a Claude:
> «Muéstrame la traza de las clases de la app, solo las propias.»

Por debajo, Claude llama:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20}
```

Respuesta (recortada):
```json
{
  "events": [
    {"seq": 239012, "ts": 157335018084042, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.api.ApiScenario.a", "args": ["a@b1e3445", "120", "9444", "f@227779a"], "ret": null, "threw": false},
    {"seq": 239013, "ts": 157335018242792, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 2, "method": "com.lordmacu.fixture.api.ApiScenario.run$lambda$1", "args": ["a@b1e3445", "120", "9444", "f@227779a"], "ret": null, "threw": false},
    {"seq": 239700, "ts": 157335070161958, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.<clinit>", "args": [], "ret": null, "threw": false},
    {"seq": 239701, "ts": 157335070170917, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.api.Reloj.<init>", "args": [], "ret": null, "threw": false},
    "… (recortado)"
  ],
  "next": 239702,
  "truncated": true
}
```
(Aquí recortada a 4 filas por claridad; en esta ejecución la primera página fue `ApiScenario.a`, `ApiScenario.run$lambda$1` y el arranque de `Reloj`.) Cada fila trae `seq`, `ts`, el hilo, `kind`, la profundidad, el método, los argumentos, el retorno y `threw`. Aquí deberías ver llamadas a `Reloj.tic` en el hilo `fx-api` con el argumento `n` creciendo y devolviendo el mismo valor. Mira también `next` y `truncated` al final.

## Paso 6 — Paginar: `next` → `after`
Si hay más eventos que el `limit`, la respuesta trae `next`. Se lo pasamos como `after` para continuar justo donde nos quedamos, sin repetir ni perder nada.

Le pedimos a Claude:
> «Sigue leyendo la traza desde donde lo dejaste.»

Por debajo, Claude llama (aquí `239702`, el `next` real de la respuesta anterior):
```text
inspector_trace {"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20,"after":239702}
```

Respuesta (recortada):
```json
{
  "events": [
    {"seq": 239703, "ts": 157335070177427, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.<clinit>", "args": null, "ret": "", "threw": false},
    {"seq": 239704, "ts": 157335070184354, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["1"], "ret": null, "threw": false},
    {"seq": 239705, "ts": 157335070309406, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "1", "threw": false},
    {"seq": 254994, "ts": 157335452020552, "tid": 24192, "thread": "MockWebServer TaskRunner", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.api.ApiScenario$run$2.dispatch", "args": ["h@9309d4c"], "ret": null, "threw": false},
    "… (recortado)"
  ],
  "next": 255091,
  "truncated": true
}
```
Repite hasta que no lleguen más eventos. Es el mismo patrón en `inspector_events` y `inspector_methods_live`.

## Paso 7 — Buscar un método concreto
Si ya sabes qué método te interesa (o solo un trozo de su nombre, útil en apps ofuscadas), filtra por `method`.

Le pedimos a Claude:
> «¿Quién llama a `Reloj.tic` y con qué valores?»

Por debajo, Claude llama:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}
```

Respuesta (recortada):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.api.Reloj.tic", "sig": "(I)I"}
  ],
  "methodsTotal": 1,
  "events": [
    {"seq": 239704, "ts": 157335070184354, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["1"], "ret": null, "threw": false, "sig": "(I)I"},
    {"seq": 239705, "ts": 157335070309406, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "1", "threw": false, "sig": "(I)I"},
    {"seq": 257920, "ts": 157336497188781, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["2"], "ret": null, "threw": false, "sig": "(I)I"},
    {"seq": 257921, "ts": 157336497220187, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "2", "threw": false, "sig": "(I)I"}
  ],
  "next": 257921,
  "truncated": true
}
```
La respuesta añade `methods:[{method,sig}]` con la firma completa de cada coincidencia, y las filas llevan `sig`. Un `tic` por segundo, con `n` = 1, 2, 3…

```bash
inspector tool trace '{"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}'
```

## Qué aprendimos
- `inspector_launch {trace:true}` es lo que crea la sesión que graba; un lanzamiento directo no graba.
- `inspector_methods_live` da el panorama (métodos distintos) y `inspector_trace` el detalle (cada llamada con argumentos y retorno).
- La paginación es siempre `next` de la respuesta → `after` de la siguiente.
- `include` recorta la traza a tus paquetes; `method` busca por texto o regex.
- La traza del hilo UI está apagada por defecto, a propósito.

## La técnica (en general)
**El problema.** Tienes una app (a menudo release, ofuscada, sin código fuente) y quieres saber qué hace sin leer su APK a ciegas. Los nombres de clase pueden ser `a.b.c`, pero el comportamiento en ejecución no se puede ofuscar: los métodos se ejecutan, con argumentos y retornos reales.

**Cuándo aplicarla.** Siempre como primer paso, y de nuevo cada vez que cambies de hipótesis: «¿qué corre al arrancar?», «¿qué corre cuando toco esto?», «¿qué método produce este valor?». Es la base de casi todas las demás técnicas (red, cripto, estado, intervención).

**La palanca.** `inspector_launch {trace:true}` pone el agente JVMTI desde el arranque y deja una sesión viva que registra la entrada de cada método. `inspector_methods_live` es el «mapa» (lees, tocas la app, lees solo lo nuevo con `after`), `inspector_trace` es la «lupa» (`include` por paquete, `method` por nombre, `sinceSeconds` por ventana de tiempo). En una app ofuscada filtra por el paquete raíz de la app (suele conservarse el `applicationId`) o por el método que ya conoces, y mira qué nombres crudos aparecen.

**Por qué el hilo UI no se traza por defecto.** Trazar cada método del hilo principal lo satura: la app se ralentiza hasta el punto de disparar un ANR. Por eso `inspector_launch` lo omite; si de verdad lo necesitas, añade `main:true` sabiendo que es más ruido y más riesgo. Detalle y razones en [traza sin hilo principal](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md).

**Reglas de oro.** (1) Lanza con `inspector_launch`, no con un `am start` suelto, o no grabará. (2) Acota siempre con `include` o `method`: una traza sin filtro se llena de framework. (3) Observar no exige permisos; solo cuando quieras intervenir (llamar, cambiar valores) necesitarás «Permitir llamar» o «Permitir intervenir».

## Consejos
- Pon `wait:true` en el launch: así tu siguiente llamada ya encuentra la sesión viva y no tienes que adivinar los 10 s de arranque.
- Empieza por `inspector_methods_live` (barato, sin repetidos) y baja a `inspector_trace` solo con un prefijo en la mano.
- Usa `sinceSeconds` justo después de tocar algo en la app para ver solo lo que esa acción disparó.
- Si la respuesta sale `truncated:true`, no subas el `limit` sin más: pagina con `after` = `next` o estrecha el `include`.
- Si necesitas ver el arranque temprano (antes de `Application.onCreate`), arma las capturas o vigilancias antes de relanzar con `inspector_launch` (parámetros `captures`/`preset`).
- Apps con anti-tamper o packer que se caen en el splash: lanza con `late:true` (ábrela, déjala quieta y adjunta) en lugar de `trace` desde el arranque.

## Errores típicos
- `inspector_trace` o `inspector_methods_live` salen vacíos → la app no se lanzó con traza o con el launch del inspector (un lanzamiento directo no graba) → relanza con `inspector_launch {trace:true,wait:true}`.
- `inspector_launch` da error al esperar → la app no quedó grabando en `waitSeconds` → sube el plazo (máx. 120) y revisa con `inspector_sessions`.
- No aparecen las llamadas del hilo UI → el hilo principal no se traza por defecto → relanza con `main:true` solo si lo necesitas.
- `inspector_screen` no devuelve nada útil → falta el servicio de accesibilidad del Inspector o la app no está en pantalla → actívalo / trae la app al frente.
- La respuesta se corta (`truncated:true`) → se recorta a ~24 KB → continúa con `after` = `next`.

## Siguiente paso
- Referencia: [traza y estado](../mcp/traza-y-estado.md), [primeros pasos](../mcp/primeros-pasos.md) y [pantalla](../mcp/pantalla.md).
- Cuando sepas qué método te interesa, sigue con las demás recetas de la sección (red, capturas de método, estado en vivo).

<!-- VERIFICAR:
inspector tool apps '{}'
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
inspector tool screen '{"pkg":"com.lordmacu.fixture"}'
inspector tool methods_live '{"pkg":"com.lordmacu.fixture","limit":100}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20,"after":<next de la respuesta anterior>}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}'
-->
