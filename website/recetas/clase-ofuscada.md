# Encontrar una clase ofuscada por su forma

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_classes`, `inspector_methods`, `inspector_heap_find`, `inspector_mapping`</small>

Hoy vamos a encontrar una clase cuyo nombre R8 convirtió en `a`, `b` o `l1.a`. En una app release no puedes buscar `Firma` o `Signer`: el nombre ya no existe. Lo que sí sobrevive es la **forma**: qué métodos declara, qué devuelven y a quién implementan. Y cuando dos clases terminan con el mismo nombre corto, también veremos cómo saber cuál es cuál.

## Qué vamos a usar
- `inspector_classes` — lista clases cargadas filtrando por forma: `declares`, `returns`, `implements`, `annotated`, `assignableTo`, `nameContains` (ver [heap Java](../mcp/heap-java.md)).
- `inspector_methods` — lista los métodos de una clase con su firma JNI.
- `inspector_heap_find` — busca instancias vivas de la clase ya identificada.
- `inspector_mapping` — sube el `mapping.txt` para ver los nombres reales (ver [primeros pasos](../mcp/primeros-pasos.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada con R8 activo (compilación `release`), habilitada en el Inspector.
- Ninguna de estas herramientas pide permisos: son de solo lectura.
- El escenario `colision` crea dos clases llamadas `Firma` en paquetes distintos, `colision.uno` y `colision.dos`. R8 las deja con el mismo nombre corto. Solo `dos.Firma` declara `mkSumStrings(String, String)`; `uno.Firma` declara `otro(int)`. Las dos instancias quedan retenidas en memoria. Lo lanzamos después del `inspector_launch`:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario colision --ei n 20
```

## Paso 1 — Lanzar la app con sesión viva
Estas herramientas exigen una sesión viva, así que lanzamos con el Inspector antes de disparar el escenario.

Le pedimos a Claude:
> «Lanza el fixture con el Inspector.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting"
}
```
Mira que la sesión esté activa. Después dispara el escenario `colision` con el `am start` de arriba, para que las dos clases queden cargadas.

## Paso 2 — Buscar por lo que declara
Sabemos (por la traza, por el comportamiento o por una pista) que la clase que nos interesa tiene un método llamado `mkSumStrings`. R8 renombra clases y métodos, pero en esta app ese método conserva su nombre. Preguntamos por la forma, no por el nombre de la clase.

Le pedimos a Claude:
> «¿Qué clases de la app declaran un método llamado mkSumStrings?»

Por debajo, Claude llama:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","declares":"mkSumStrings","inApp":true}
```

Respuesta (recortada):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 1,
  "scannedTo": 20472,
  "classes": [
    {
      "class": "Ll1/a;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "mkSumStrings", "sig": "(Ljava/lang/String;Ljava/lang/String;)J"}
      ]
    }
  ]
}
```
Obtuvimos `total: 1`: una sola clase, con un nombre ofuscado corto, y el método con su firma JNI completa `(Ljava/lang/String;Ljava/lang/String;)J`. Anota el nombre completo de la clase (incluido el paquete corto): lo usaremos en los pasos siguientes.

## Paso 3 — Ver la otra clase y entender la colisión
Ahora miramos a la "gemela". En el build real R8 también renombró `otro(int)` (a `a`), así que ya no se le puede buscar por `declares:"otro"` (da `total:0`, lo comprobamos); la encontramos por el nombre corto de su paquete, `m1.a`, con `nameContains`.

Le pedimos a Claude:
> «¿Y la gemela? Dime la clase `m1.a`.»

Por debajo, Claude llama:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"m1.a","inApp":true}
```

Respuesta (recortada):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 1,
  "scannedTo": 20472,
  "classes": [
    {"class": "Lm1/a;", "super": "Ljava/lang/Object;", "interfaces": [], "methods": []}
  ]
}
```
Compara los dos nombres: `l1.a` y `m1.a` terminan igual (`a`) y solo cambia el paquete (`l1` frente a `m1`). Por eso el nombre corto no basta para identificar una clase. El nombre **completo** sí, y la forma lo desambigua: la que declara `mkSumStrings` es una, la otra es `m1.a`, cuyo método `otro(int)` R8 también renombró.

## Paso 4 — Buscar por el tipo que devuelve
A veces no conoces el nombre del método (también puede estar ofuscado). Entonces filtras por el retorno. `mkSumStrings` devuelve `long`, que en JNI es `J`.

Le pedimos a Claude:
> «Lista las clases de la app con métodos que devuelvan long.»

Por debajo, Claude llama:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","returns":"J","inApp":true,"max":20}
```

Respuesta (recortada):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 11,
  "scannedTo": 20472,
  "classes": [
    {
      "class": "Lx2/g;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "F", "sig": "(Ljava/lang/String;I)J"},
        {"name": "G", "sig": "(La2/b;)J"},
        {"name": "b", "sig": "(II)J"},
        {"name": "q", "sig": "(II)J"}
      ]
    },
    {
      "class": "LA/b1;",
      "super": "Ljava/lang/Object;",
      "interfaces": ["La3/h;"],
      "methods": [
        {"name": "j", "sig": "()J"}
      ]
    },
    {
      "class": "Lw0/b;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "a", "sig": "(IIII)J"},
        {"name": "f", "sig": "(JJ)J"},
        {"name": "g", "sig": "(IIII)J"},
        {"name": "h", "sig": "(JII)J"}
      ]
    },
    {
      "class": "LR2/j;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "a", "sig": "(I)J"},
        {"name": "c", "sig": "(FF)J"},
        {"name": "y", "sig": "(J)J"}
      ]
    },
    {
      "class": "Lt2/a;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "E", "sig": "(D)J"},
        {"name": "a", "sig": "(FF)J"}
      ]
    },
    "… (recortado)"
  ]
}
```
Salen más clases que antes: `J` es un retorno común. Un filtro por retorno funciona mejor con tipos poco habituales (`[B` para `byte[]`) o combinado con lo que ya sabes de la firma: busca en el resultado el método con `(Ljava/lang/String;Ljava/lang/String;)J`. Si el filtro es muy ancho, acota con `max` y pagina con `from`.

## Paso 5 — Inspeccionar la clase encontrada
Con el nombre completo del Paso 2 (en esta ejecución real es `l1.a`; sustitúyelo por el que te dio tu respuesta) listamos sus métodos.

Le pedimos a Claude:
> «Muéstrame los métodos de esa clase.»

Por debajo, Claude llama:
```text
inspector_methods {"pkg":"com.lordmacu.fixture","class":"l1.a"}
```

Respuesta (recortada):
```json
{
  "methods": [
    {"name": "<init>", "sig": "()V", "static": false, "real": "<init>"},
    {"name": "mkSumStrings", "sig": "(Ljava/lang/String;Ljava/lang/String;)J", "static": false, "real": "mkSumStrings"}
  ],
  "truncated": false
}
```
Debe aparecer `mkSumStrings` con su firma. Si no sale `mkSumStrings`, tomaste la clase equivocada (`m1.a`): vuelve al Paso 3 y compara nombres completos.

## Paso 6 — Encontrar la instancia viva
El escenario dejó una instancia de cada clase retenida. Con el nombre completo pedimos solo la que nos interesa.

Le pedimos a Claude:
> «Busca instancias vivas de esa clase.»

Por debajo, Claude llama:
```text
inspector_heap_find {"pkg":"com.lordmacu.fixture","class":"l1.a","max":5}
```

Respuesta (recortada):
```json
{
  "sessionId": 88,
  "class": "l1.a",
  "pauseMs": 82.8,
  "total": 1,
  "truncated": false,
  "objects": [
    {"handle": 1, "class": "l1.a", "hash": 203316485, "hashHex": "c1e5d05", "size": 8, "fields": []}
  ]
}
```
Esperamos una instancia con su handle. Con ese handle puedes seguir con `inspector_object` o `inspector_call` (ver [heap Java](../mcp/heap-java.md) y [llamar e intervenir](../mcp/llamar-e-intervenir.md)).

## Paso 7 — Atajo: subir el mapping.txt
Si tienes el `mapping.txt` de esa compilación, el Inspector muestra los nombres reales en vez de los ofuscados, y el trabajo anterior es una confirmación en lugar de una investigación.

Le pedimos a Claude:
> «Sube el mapping.txt del fixture.»

Por debajo, Claude llama:
```text
inspector_mapping {"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "version": "1.0",
  "classes": 3157
}
```
Devuelve `{pkg, version, classes}`. Desde ahora, la traza, el heap y el estado muestran `com.lordmacu.fixture.colision.dos.Firma`. Pero **normalmente no lo tendrás** (APK ajeno, sin acceso al build), y por eso importa la técnica de los pasos anteriores.

## La técnica (en general)
En una app release y ofuscada **no buscas por nombre: buscas por forma y por comportamiento**. R8 puede renombrar clases, métodos y campos, pero no puede cambiar lo que el código *es*:

- **Qué implementa o extiende**: una interfaz de librería (`okhttp3.Interceptor`, `Runnable`) o una clase base del framework mantiene su nombre real. `implements` y `assignableTo` te llevan de ahí a la clase ofuscada.
- **Qué tipos devuelve**: el firmador devuelve `byte[]` o `String`; el cifrador, `byte[]`. `returns` con `[B` o `Ljava/lang/String;` acota a unas pocas clases.
- **Qué métodos declara y con qué firma**: la firma JNI (`(Ljava/lang/String;Ljava/lang/String;)J`) es una huella. Si un nombre sobrevive (`declares`), mejor aún.
- **Qué anotaciones lleva** (`annotated`), o un fragmento de nombre de clase que sobrevivió (`nameContains`).

Cuando dos clases comparten nombre corto, el identificador real es el **nombre completo con paquete**, y la forma te dice cuál es cuál. Aplica esto cuando quieras capturar, llamar o engancharte a una clase pero la traza solo te muestra `a.b.c`. Una vez nombrada, ya puedes pasársela a `inspector_capture`, `inspector_call` o `inspector_heap_find`. La palanca es `inspector_classes`: lee la forma de las clases cargadas sin ejecutar su código (salvo `annotated`, que puede correr inicializadores).

## Qué aprendimos
- El nombre corto ofuscado no identifica una clase: dos paquetes distintos pueden terminar igual.
- `declares`, `returns` e `implements` encuentran clases por lo que hacen, no por cómo se llaman.
- La firma JNI completa que devuelve `inspector_classes` sirve para fijar la sobrecarga correcta al capturar.
- Con `inspector_heap_find` pasas de la clase a la instancia viva.
- Subir el `mapping.txt` con `inspector_mapping` muestra nombres reales, pero no hace falta para trabajar.

## Consejos
- Empieza por el filtro más específico que conozcas (`declares` con un nombre raro, `implements` de una interfaz de librería) y deja `returns` para cuando no tengas más.
- Pasa siempre `"inApp": true` para excluir el framework y quedarte con el código de la app.
- Acota con `max` y pagina con `from` si el filtro devuelve muchas clases.
- Lanza el escenario (o usa la app) antes de buscar: `inspector_classes` solo ve clases **cargadas**.
- Para clases en dex descifrados en memoria, prueba `nameContains`, que no exige `inApp` (ver [heap Java](../mcp/heap-java.md)).
- Anota el nombre completo encontrado: las compilaciones siguientes pueden cambiarlo, y el nombre ofuscado vale solo para esa versión.

## Errores típicos
- Error de uso al llamar `inspector_classes` → pasaste más de un filtro (o ninguno) → da exactamente uno de `implements`, `returns`, `assignableTo`, `declares`, `annotated`, `nameContains` o `all`.
- `total: 0` con `declares` → la clase aún no se cargó, o el método está ofuscado → dispara el escenario y repite, o busca por `returns`.
- Responde que no hay sesión → la app no está lanzada con el Inspector → `inspector_launch`.
- `inspector_methods` te muestra otro método → tomaste la clase gemela → compara nombres completos (Paso 3).

## Siguiente paso
- Referencia: [heap Java](../mcp/heap-java.md) y [primeros pasos](../mcp/primeros-pasos.md).
- Con la clase nombrada, captura sus llamadas con `inspector_capture` (ver [capturas](../mcp/capturas.md)).

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario colision --ei n 20
inspector tool classes '{"pkg":"com.lordmacu.fixture","declares":"mkSumStrings","inApp":true}'
inspector tool classes '{"pkg":"com.lordmacu.fixture","nameContains":"m1.a","inApp":true}'
inspector tool classes '{"pkg":"com.lordmacu.fixture","returns":"J","inApp":true,"max":20}'
inspector tool methods '{"pkg":"com.lordmacu.fixture","class":"l1.a"}'   # sustituir l1.a por el nombre completo del primer classes
inspector tool heap_find '{"pkg":"com.lordmacu.fixture","class":"l1.a","max":5}'   # idem
inspector tool mapping '{"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}'
-->
