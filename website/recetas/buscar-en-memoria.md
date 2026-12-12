# Buscar una clave o una palabra en memoria

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_native_find`, `inspector_native_read`, `inspector_find_value`, `inspector_modules`</small>

Hoy vamos a empezar por algo que ya conocemos (un host, un token, una clave filtrada) y a averiguar **dónde vive dentro del proceso**. Saber que «la app usa `api.ejemplo.test`» no dice nada sobre quién lo guarda ni en qué estructura; saber la dirección donde está en memoria sí: desde ahí se tira del hilo (quién lo lee, quién lo escribe, qué hay alrededor).

Lo hacemos combinando tres herramientas: **buscar** (`inspector_native_find`), **leer alrededor** (`inspector_native_read`) y **cruzar** el hallazgo con la traza, la red y el heap (`inspector_find_value`).

## Qué vamos a usar
- `inspector_modules` — da el pid del proceso para leer por root, sin agente ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_find` — busca texto o bytes hex en la memoria y devuelve las direcciones ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_read` — lee bytes crudos alrededor de una dirección ([referencia](../mcp/memoria-nativa.md)).
- `inspector_find_value` — busca el mismo texto en traza, red, heap, capturas y estado ([referencia](../mcp/traza-y-estado.md)).
- `inspector_launch` — relanza la app con sesión grabando, necesaria para la parte de heap de `find_value` ([primeros pasos](../mcp/primeros-pasos.md)).

Ninguna exige *Permitir llamar* ni *Permitir intervenir*: todo es lectura.

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector (`inspector_apps` debe listarla).
- El escenario `text` crea un contacto con el correo `correo-fx@ejemplo.test` y lo deja retenido en un campo estático: queda en memoria **dos veces**, como `String` y como `byte[]` UTF-8. Es nuestra «palabra conocida»:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario text
  ```
  (lo lanzaremos tras el Paso 1, cuando la app ya esté grabando).

## Paso 1 — Lanzar con sesión grabando
Para la parte de heap de `find_value` hace falta una sesión viva. Las búsquedas nativas por `pid` no la necesitan, pero así lo tenemos todo a mano.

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
  "sessionId": 89,
  "pid": 10642
}
```
Con `wait:true` llega `ready:true`, `sessionId` y `pid`. Ahora dispara el escenario `text` (comando de Preparación) y espera un par de segundos.

## Paso 2 — Sacar el pid
Con `pid` las lecturas van por root y no dependen del agente: son más estables. Si ya tienes el `pid` del Paso 1, sáltate este paso.

Le pedimos a Claude:
> «Lista los procesos de com.lordmacu.fixture.»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Respuesta (recortada):
```json
{
  "processes": [
    {"pid": 10642, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}
  ]
}
```
Usa el `pid` del proceso con `main:true`. En los ejemplos de abajo ponemos `10642` (el de esta ejecución); sustitúyelo por el tuyo.

## Paso 3 — Buscar una palabra (texto)
Para cadenas (URLs, JSON, correos, nombres) usamos `text:true`: el inspector codifica la palabra en UTF-8 y busca esos bytes.

Le pedimos a Claude:
> «Busca el texto correo-fx@ejemplo.test en la memoria de la app y dame hasta 10 coincidencias.»

Por debajo, Claude llama:
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10}
```

Respuesta (recortada):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x21ffd600",
  "hits": [
    {"module": null, "address": "0x24c5798", "patternOffset": 16, "hex": "10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f", "ascii": "..tp....,.......correo-fx@ejemplo.test...\"vpwm+.....co"},
    {"module": null, "address": "0x24c57bc", "patternOffset": 16, "hex": "73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 00 00 00 00 d0 0b 76 70 00 00 00 00 05 00", "ascii": "st...\"vpwm+.....correo-fx@ejemplo.test........vp......"}
  ]
}
```
Cada `hit` trae `address`, `module` (vacío o anónimo si no es una `.so`), `patternOffset` y ~16 bytes de contexto en `hex` y `ascii`. Esperamos al menos dos coincidencias: en la ejecución real salieron exactamente dos (`0x24c5798` y `0x24c57bc`), la `String` y el `byte[]` (se confirma en el paso 7). Mira `truncated`, `scannedBytes` y `scannedTo`: te dicen si el escaneo terminó o se cortó por tope.

## Paso 4 — Seguir el recorrido si se truncó
La búsqueda tiene topes (512 MiB escaneados, 15 s, `max` coincidencias). Si `truncated` es `true`, no significa «no hay más», sino «paré aquí»: se continúa con `after` = `scannedTo` de la respuesta anterior.

Le pedimos a Claude:
> «Sigue buscando desde donde te quedaste la vez anterior.»

Por debajo, Claude llama (sustituye `0x21ffd600` por el `scannedTo` real):
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10,"after":"0x21ffd600"}
```

Respuesta (recortada):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x41ffac00",
  "hits": []
}
```
En esta ejecución real el primer escaneo sí se truncó (`scannedTo` `0x21ffd600`, tras 512 MiB) y esta segunda llamada no añadió coincidencias (`hits:[]`; volvió a truncar en `0x41ffac00`): las dos copias del texto estaban en la primera ventana. Es seguro repetirla.

## Paso 5 — Buscar bytes (hex): la diferencia clave
Una clave, un IV o una cabecera binaria **no son texto**: pueden tener bytes que no son imprimibles, o no estar codificados como UTF-8. Ahí se busca por `pattern` hex, sin `text`. Para practicar, buscamos los mismos bytes de la palabra, pero escritos como hex (`636f7272656f2d667840656a656d706c6f2e74657374`); debe dar las **mismas direcciones** que el Paso 3.

Le pedimos a Claude:
> «Busca estos bytes en hex en la memoria de la app: 636f7272656f2d667840656a656d706c6f2e74657374.»

Por debajo, Claude llama:
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"636f7272656f2d667840656a656d706c6f2e74657374","max":10}
```

Respuesta (recortada):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x21ffd600",
  "hits": [
    {"module": null, "address": "0x24c5798", "patternOffset": 16, "hex": "10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f", "ascii": "..tp....,.......correo-fx@ejemplo.test...\"vpwm+.....co"},
    {"module": null, "address": "0x24c57bc", "patternOffset": 16, "hex": "73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 00 00 00 00 d0 0b 76 70 00 00 00 00 05 00", "ascii": "st...\"vpwm+.....correo-fx@ejemplo.test........vp......"}
  ]
}
```
Regla práctica: **texto** para lo que lees como palabra (host, JSON, token en ASCII); **hex** para lo que solo conoces como bytes (una clave de 16/32 bytes que te filtraron, un IV, un *magic number*). Un patrón puede medir 1..256 bytes: usa un prefijo distintivo si la clave es larga.

## Paso 6 — Leer alrededor del hallazgo
Una dirección sola no cuenta nada; lo que la rodea sí (otra cadena pegada, una longitud, un campo vecino). Tomamos el `address` de un hit y leemos unos bytes antes.

Le pedimos a Claude:
> «Lee 96 bytes de memoria desde 32 bytes antes de la primera coincidencia.»

Por debajo, Claude llama (sustituye la dirección por la tuya menos 0x20):
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":10642,"address":"0x24c5778","length":96}
```

Respuesta (recortada):
```json
{
  "sessionId": null,
  "pid": 10642,
  "address": "0x24c5778",
  "length": 96,
  "module": null,
  "hex": "88 57 4c 02 b0 57 4c 02 d0 13 40 02 00 00 00 00 10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00…",
  "ascii": ".WL..WL...@.......tp....,.......correo-fx@ejemplo.test...\"vpwm+.....correo-fx@ejemplo.test......"
}
```
Devuelve `hex` y `ascii`. En un objeto `String` de ART verás antes del texto la cabecera del objeto y la longitud; en el `byte[]`, su longitud y luego los bytes. Si el rango cae en una zona no legible, la herramienta responde error: acorta `length` o mueve la dirección.

## Paso 7 — Cruzar con traza, red y heap
Ya sabemos *dónde* está. Ahora preguntamos *quién lo produjo y quién más lo tiene*: `find_value` busca el mismo texto en la traza (origen), el heap Java vivo, las capturas y el estado.

Le pedimos a Claude:
> «¿De dónde sale correo-fx@ejemplo.test y qué objetos del heap lo contienen?»

Por debajo, Claude llama:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"correo-fx@ejemplo.test","where":"heap"}
```

Respuesta (recortada):
```json
{
  "heap": {
    "sessionId": 89,
    "pauseMs": 913.5,
    "total": 2,
    "truncated": false,
    "hits": [
      {
        "handle": 1,
        "class": "java.lang.String",
        "kind": "string",
        "offset": 0,
        "excerpt": "correo-fx@ejemplo.test",
        "retainers": [
          {"kind": "field", "handle": 3, "class": "com.lordmacu.fixture.mem.Contacto", "hash": 231144963, "hashHex": "dc6fe03", "via": "correo"}
        ]
      },
      {
        "handle": 2,
        "class": "[B",
        "kind": "byte[]",
        "offset": 0,
        "excerpt": "correo-fx@ejemplo.test",
        "retainers": [
          {"kind": "field", "handle": 3, "class": "com.lordmacu.fixture.mem.Contacto", "hash": 231144963, "hashHex": "dc6fe03", "via": "firma"}
        ]
      }
    ]
  }
}
```
En `heap` aparecen las instancias que contienen el texto (el `String` y el `byte[]` del `Contacto`, con su handle). Con ese handle puedes seguir con `inspector_heap_find`/`inspector_object` para ver qué objeto lo retiene, y con el `origin` (si el método que lo produjo está trazado) saber quién lo fabricó. Si `heap.truncated` trae `scannedTo`, repite con `after` igual que en el Paso 4.

## Qué aprendimos
- `inspector_native_find` convierte «sé que esto existe» en «está en esta dirección», sin necesitar símbolos ni código.
- **Texto vs. hex**: `text:true` para cadenas; hex para claves, IV y cualquier byte crudo.
- Una palabra Java suele estar **varias veces** en memoria (`String`, `byte[]`, copias). Cada hit es una pista distinta.
- Encontrar una dirección es solo el inicio: `native_read` da el contexto y `find_value` lo cruza con traza, red y heap.
- Paginar con `after`=`scannedTo` evita confundir «truncado» con «no existe».

## La técnica (en general)
**Problema que resuelve.** En una app release y ofuscada no puedes buscar el nombre de una clase o de un método que no conoces. Pero casi siempre conoces *algún dato*: un host que viste en la red, un token en pantalla, una clave que se filtró, un identificador. Los datos no se ofuscan igual que el código: para usarse tienen que existir, tarde o temprano, en claro en la memoria del proceso.

**Cómo reconocer cuándo aplicarla.** Cuando tienes un valor concreto y te falta el *contexto*: quién lo guarda, en qué estructura, si es una constante embebida en una `.so` o un dato que se calcula en runtime. También cuando buscas por nombre y no hay nada (clase ofuscada), pero el dato sí es legible.

**La palanca.** `inspector_native_find` es la lupa sobre la memoria; la elección texto/hex decide qué vas a encontrar:
- **Texto** (`text:true`): URLs, hosts, JSON, tokens ASCII. Fácil, pero solo ve la codificación UTF-8; un texto guardado como UTF-16 no coincidirá (busca los bytes hex equivalentes si sospechas eso).
- **Hex**: claves, IV, *magic numbers*, estructuras. Si solo sabes parte de la clave, busca un prefijo.

**Acotar.** Con `module` (el `.so` sospechoso) buscas solo en sus datos: mucho más rápido y con menos ruido. Sin `module` barres toda la memoria legible, incluido el heap de ART: sirve para ver *cuántas veces* aparece. `from`/`to` acotan por rango y `after` reanuda.

**Tirar del hilo.** Con la dirección en la mano: `inspector_native_read` para el entorno; `inspector_find_value` para el lado Java (traza, red, heap); y, si la dirección es un dato que alguien consume, vigilarla (`inspector_native_hwbp_watch` / `inspector_state watch-native`) te dice qué código la lee o la escribe.

**Cautela.** Un solo hit no prueba nada: puede ser la copia del propio inspector, un log o una caché. Fíjate en el `module` y la región, y confirma con una segunda vía (el valor aparece también en la traza o en la red).

## Consejos
- Empieza por texto con una palabra **larga y distintiva**; las cortas dan decenas de falsos positivos (`max` pequeño al principio).
- Usa `pid` (de `inspector_modules procs:true`) para que la búsqueda vaya por root y no dependa del agente.
- Si conoces la `.so`, pasa `module`: bajas de «512 MiB y 15 s» a milisegundos.
- Para una clave larga, busca un **prefijo** de 8–16 bytes; el patrón admite hasta 256 bytes.
- Repite la búsqueda tras ejecutar la acción que crea el dato: si el valor aún no existe en memoria, no aparece.
- Los hits traen ~16 B de contexto: a menudo ya te dice si es la clave, un nombre de campo o basura, sin llamar a `native_read`.

## Errores típicos
- `hits` vacío aunque el valor «debería estar» → aún no se creó, o está en otra codificación (UTF-16, base64) → ejecuta primero la acción, o busca los bytes en hex de la otra codificación.
- `truncated:true` y pocos resultados → llegaste al tope de bytes, tiempo o `max` → repite con `after` = `scannedTo`, o acota con `module`/`from`/`to`.
- Error de uso al buscar texto → el texto supera 128 caracteres (o 300 bytes UTF-8) → usa un fragmento más corto.
- `native_read` falla → parte del rango no está mapeada o no es legible → reduce `length` o mueve la dirección.
- `find_value` sin `heap` o con `unavailable` → no hay sesión viva grabando → relanza con `inspector_launch` y `wait:true`.
- Demasiados hits idénticos → el valor está copiado muchas veces (cachés, logs) → no busques «el único»: clasifica por `module`/región.

## Siguiente paso
- [Localizar criptografía en memoria nativa](cripto-en-memoria.md): cuando no conoces el dato pero sí la forma del algoritmo.
- [Averiguar de dónde salió un valor](rastrear-un-valor.md): la mitad de `find_value` en detalle.
- [Vigilar un valor](vigilar-un-valor.md): tras ubicar el campo, mira quién lo escribe.
- Referencia: [memoria nativa](../mcp/memoria-nativa.md), [heap Java](../mcp/heap-java.md) y [traza y estado](../mcp/traza-y-estado.md).

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
# esperar ~20 s
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario text
# esperar a "text-done" en logcat (-s fixture:I) y ~3 s más
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
# usar el pid con main:true en las siguientes (sustituir 10642)
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10}'
# si truncated:true, usar su scannedTo (sustituir 0x21ffd600); si no, anotar el resultado igualmente
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10,"after":"0x21ffd600"}'
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"636f7272656f2d667840656a656d706c6f2e74657374","max":10}'
# tomar address del primer hit de texto y restarle 0x20 (sustituir 0x24c5778)
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":10642,"address":"0x24c5778","length":96}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"correo-fx@ejemplo.test","where":"heap"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
-->
