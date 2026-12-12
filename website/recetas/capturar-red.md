# Capturar y leer el tráfico de red de una app

<small>Nivel: Básico · ⏱ ~10 min · Herramientas: `inspector_network`, `inspector_export_postman`, `inspector_pcap`</small>

Hoy vamos a ver qué habla una app por la red, con sus URLs, headers y cuerpos en claro, sin instalar ningún certificado ni saltarnos el pinning. Es lo primero que se quiere saber de una app ajena, y con el inspector sale de un par de llamadas. También veremos el límite de esta vía (el TLS nativo) y cómo darte cuenta de cuándo la has alcanzado.

## Qué vamos a usar
- `inspector_launch` — lanza la app con el agente puesto ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_network` — lista las peticiones, da el detalle de una y permite fijarla o guardarla completa con reglas ([Red](../mcp/red.md)).
- `inspector_export_postman` — convierte la captura en una colección Postman ([Red](../mcp/red.md)).
- `inspector_pcap` — baja un `.pcap` del transporte crudo, para contrastar ([Red](../mcp/red.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector. `inspector_network`, `inspector_export_postman` e `inspector_pcap` no piden permisos extra.
- El escenario `net` de la app de prueba levanta un servidor HTTPS local autofirmado en `127.0.0.1:9443` y le habla con varios clientes: `GET /hello` (OkHttp, HTTP/1.1, responde `{"msg":"hola-http1"}`), `POST /echo` (OkHttp, HTTP/2, cuerpo `{"n":42}`, respuesta gzip `{"echo":42}`), un WebSocket en `/ws` (`ping-ws` y respuesta `pong-ws`), `GET /big` (1 MiB), `POST /bigup` (1 MiB en un solo `write`), `GET /legacy` (`HttpsURLConnection`, responde `legacy-ok`), `GET /nio` (Ktor CIO) y un ida y vuelta UDP (`udp-hola`).
- Se dispara con:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
```

## Paso 1 — Lanzar la app con el agente
Lanzamos la app desde el inspector para que el agente esté dentro desde el principio. Con la traza apagada el ruido baja y la red se ve igual.

Le pedimos a Claude:
> «Lanza la app de prueba con el inspector.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","nativeTls":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": false,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 82,
  "pid": 31809
}
```
**Nota de este dispositivo (Redmi físico, build release de la app de prueba):** aquí los ganchos Java de TLS (`tls.read` devolvía `<?>`) no entregaban los bytes de lectura y `inspector_network` salía vacío; con `nativeTls:true` (captura en la BoringSSL del sistema, ver [hooks nativos](../mcp/hooks-nativos.md)) la lista sale completa, así que lanzamos con esa opción. Mira que la app quede arrancada y con sesión. A partir de aquí todo lo que haga por la red queda grabado.

## Paso 2 — Provocar el tráfico
Disparamos el escenario `net` con el `am start` de arriba (el flag `0x20000000` hace que el intent llegue a la actividad ya abierta). Espera unos segundos: descarga y sube 1 MiB, así que no es instantáneo.

## Paso 3 — Listar las peticiones
Sin `id` ni `action`, `inspector_network` lista lo capturado: id, método, URL, estado y milisegundos.

Le pedimos a Claude:
> «Muéstrame las peticiones de red de la app de prueba.»

Por debajo, Claude llama:
```text
inspector_network {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
{
  "requests": [
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 7.5, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 70.8, "modified": false, "cut": false},
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.9, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 67.9, "modified": false, "cut": false},
    {"id": 9, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 4.6, "modified": false, "cut": false},
    {"id": 10, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 8.6, "modified": false, "cut": false},
    {"id": 13, "method": "GET", "url": "https://127.0.0.1:9443/big", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 1048576, "ms": 517, "modified": false, "cut": false},
    {"id": 14, "method": "GET", "url": "https://127.0.0.1:9443/big", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 1048576, "ms": 574.2, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 25
}
```
Esperamos ver `/hello`, `/echo`, `/big`, `/bigup` y `/legacy`, entre otras, todas contra `127.0.0.1:9443`. Cada petición aparece dos veces (cliente y servidor local viven en el mismo proceso; ids 3 y 4 para `/hello`, 7 y 8 para `/echo`). Anota el `id` de `/echo` (aquí `7`), que es la más interesante: va por HTTP/2, con cuerpo JSON y respuesta comprimida.

## Paso 4 — Filtrar y ver el detalle de una petición
Si la lista es larga, filtra por URL. Luego pide el detalle con el `id`.

Le pedimos a Claude:
> «Solo las de /echo y dame el detalle de esa petición.»

Por debajo, Claude llama:
```text
inspector_network {"pkg":"com.lordmacu.fixture","url":"/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","id":7}
```

Respuesta (recortada):
```json
{
  "requests": [
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.9, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 67.9, "modified": false, "cut": false}
  ],
  "next": 8
}
{
  "id": 7,
  "method": "POST",
  "url": "https://127.0.0.1:9443/echo",
  "status": 200,
  "protocol": "h2",
  "ms": 9.9,
  "modified": false,
  "request": {
    "headers": [
      {"name": ":method", "value": "POST"},
      {"name": ":path", "value": "/echo"},
      {"name": ":authority", "value": "127.0.0.1:9443"},
      {"name": ":scheme", "value": "https"},
      {"name": "content-type", "value": "application/json; charset=utf-8"},
      {"name": "content-length", "value": "8"},
      {"name": "accept-encoding", "value": "gzip"},
      {"name": "user-agent", "value": "okhttp/4.12.0"}
    ],
    "body": "{\"n\":42}",
    "encoding": "utf8",
    "bodyBytes": 8,
    "truncated": false
  },
  "response": {
    "headers": [
      {"name": ":status", "value": "200"},
      {"name": "content-encoding", "value": "gzip"},
      {"name": "content-length", "value": "31"}
    ],
    "body": "{\"echo\":42}",
    "encoding": "utf8",
    "bodyBytes": 11,
    "truncated": false
  },
  "truncated": false
}
```
Usamos el `id` real de `/echo` (`7`). En el detalle ves los headers y los cuerpos de la petición (`{"n":42}`) y de la respuesta ya descomprimida (`{"echo":42}`), a pesar de ir por TLS y con gzip. Ese claro es lo que se lee de la pila Java, justo antes de cifrar.

```bash
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
```

## Paso 5 — Fijar lo importante y guardar completo lo que venga
Una petición sin fijar puede salir del búfer del dispositivo si hay mucho tráfico. `pin` la protege; `rule-add` guarda completas, de ahora en adelante, las que casen con un patrón.

Le pedimos a Claude:
> «Fija la petición de /echo y guarda completo todo lo que vaya a /echo.»

Por debajo, Claude llama:
```text
inspector_network {"pkg":"com.lordmacu.fixture","action":"pin","id":7}
inspector_network {"pkg":"com.lordmacu.fixture","action":"rule-add","pattern":"127.0.0.1:9443/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","action":"rule-list"}
```

Respuesta (recortada):
```json
{
  "id": 7,
  "session": 82,
  "pinned": true
}
{
  "captureRules": ["127.0.0.1:9443/echo"]
}
{
  "captureRules": ["127.0.0.1:9443/echo"]
}
```
`rule-list` debe mostrar la regla recién creada. Las reglas valen para las peticiones que lleguen después, así que vuelve a disparar el escenario para ver el efecto.

## Paso 6 — Llevarlo a Postman
Para repetir las llamadas fuera del teléfono, exportamos la captura a una colección Postman v2.1. Es post-proceso en tu PC y no toca el dispositivo.

Le pedimos a Claude:
> «Expórtame lo capturado a una colección de Postman.»

Por debajo, Claude llama:
```text
inspector_export_postman {"pkg":"com.lordmacu.fixture","out":"fixture-net.postman_collection.json","scheme":"https"}
```

Respuesta (recortada):
```json
{
  "pcFile": "C:\\dev\\app-inspector\\fixture-net.postman_collection.json",
  "stats": {
    "requests": 0,
    "withResponse": 0,
    "skipped": {"body": 0, "analytics": 0, "unparsed": 0, "respNoReq": 0, "truncated": 0, "dup": 0}
  }
}
```
Devuelve el archivo creado y un resumen (`requests`, `withResponse`, `skipped`). Ojo: por defecto esta exportación parte de la captura de memoria (`memcap`), la vía nativa. Con la red de esta receta salió `requests:0` (en la prueba real, aunque el paso 3 listaba las peticiones); en ese caso, la lista del paso 3 sigue siendo tu fuente. Postman es más útil con tráfico nativo capturado con `memcap`.

## Paso 7 — Contrastar con el transporte crudo
`inspector_pcap` captura paquetes del dispositivo y los baja como `.pcap`. Sirve para comprobar qué pasa de verdad en el cable, y para entender por qué no sustituye a `inspector_network`: el TLS sale cifrado.

Le pedimos a Claude:
> «Captura 10 segundos del puerto 9443 mientras repito el escenario.»

Por debajo, Claude llama:
```text
inspector_pcap {"pkg":"com.lordmacu.fixture","port":9443,"host":"127.0.0.1","iface":"lo","seconds":10,"out":"fixture-net.pcap"}
```

Respuesta (recortada):
```json
{
  "pcFile": "C:\\Users\\User\\AppData\\Local\\Temp\\claude\\345dbec9164300f6\\d086300f-1bd5-4d29-b58c-8a4e0f16f2c0\\scratchpad\\fixture-net.pcap",
  "packets": 601
}
```
En la prueba real capturó `packets:601` en `lo`. La llamada bloquea los 10 segundos: dispara el escenario `net` mientras corre. Al abrir el `.pcap` en Wireshark verás el handshake TLS y bytes opacos: nada de `{"echo":42}`. Esa diferencia, claro en `inspector_network` y cifrado en el cable, es la clave de toda la receta.

## La técnica (en general)
Una app habla por la red por capas. Para leer el tráfico en claro hay dos bordes donde mirar, antes del cifrado:

- **Borde Java.** Casi todas las apps usan OkHttp, `HttpURLConnection` o similar, que terminan en el TLS de Java (Conscrypt). El inspector engancha ese punto (la escritura de bytes en el socket SSL, la lectura al volver) y ve el claro **antes de cifrar** y **después de descifrar**. Por eso no hace falta instalar una CA ni derrotar al certificate pinning: el pinning decide si la conexión se acepta, pero el texto en claro pasa igual por ahí. Aplica a cualquier app release y ofuscada, porque no depende de los nombres de la app sino de las clases del sistema. La palanca es `inspector_network`.
- **Borde nativo.** Si la app trae su propio TLS (Cronet, BoringSSL estático, Go), el cifrado ocurre en una `.so` y por Java solo circulan bytes ya cifrados. Ahí `inspector_network` no ve nada útil. Hay que pedir otra captura: `nativeTls` en el `inspector_launch` (engancha `SSL_read` y `SSL_write` de la BoringSSL del sistema, si la app usa esa) o `memcap` (observa las copias de memoria de una librería propia cuando no exporta símbolos). Los detalles están en [hooks nativos](../mcp/hooks-nativos.md) y en la receta de [cripto en memoria](cripto-en-memoria.md).

**Cómo reconocer cuál necesitas.** Lanza con `inspector_launch` normal, haz que la app use la red y llama a `inspector_network`. Si lista peticiones, estás en el borde Java y ya está. Si sale **vacío pese a que la app claramente tiene tráfico** (carga datos, ves actividad con `inspector_pcap` en el puerto 443), el TLS es nativo: relanza con `nativeTls`. Si `nativeTls` tampoco da nada, la app lleva su BoringSSL propio sin símbolos y toca `memcap` sobre su librería. Un último chequeo, si dudas, es el logcat con la etiqueta `inspector`: una línea tipo "SSL_write enganchado" significa que el gancho nativo armó, y "no importado por <módulo>" que ese módulo no mueve el claro.

Un caso mixto que verás en la propia app de prueba: Ktor CIO hace su TLS en Kotlin sobre NIO, así que `/nio` (`nio-ok`) **no** aparece en claro en `inspector_network`. Los clientes poco comunes también pueden quedar fuera del gancho Java.

## Qué aprendimos
- La red Java (OkHttp, `HttpURLConnection`) se lee en claro sin CA ni saltar pinning, porque se engancha dentro de la capa TLS de Java.
- `inspector_network` lista, filtra por URL y da el detalle de cada petición con headers y cuerpos (descomprimidos).
- `pin` y `rule-add` evitan perder peticiones; `rule-list` muestra qué reglas hay.
- `inspector_pcap` enseña el transporte crudo y cifrado: es contraste, no sustituto.
- Si `inspector_network` sale vacío con tráfico real, el TLS es nativo y se necesita `nativeTls` o `memcap`.

## Consejos
- Lanza con el inspector desde el principio: lo que la app pide al arrancar se pierde si el agente entra tarde.
- Filtra con `url` para no saturar la respuesta; cada cuerpo se corta a 8 KB y la respuesta entera a unos 24 KB.
- Fija (`pin`) o crea una `rule-add` **antes** de provocar el tráfico que te interesa, sobre todo en apps charlatanas.
- Usa `inspector_launch` (o `app-launch` desde el CLI) y no un `ctl launch` directo: solo el primero crea la sesión que graba. Si el listado sale vacío y el logcat dice que se emite, suele ser esto.
- Con `inspector_pcap` acota siempre con `port` y `host`: no filtra por pid y bloquea durante `seconds`.
- En el emulador casi todo va por OkHttp y Conscrypt; en un teléfono físico la misma app puede usar un Cronet propio. Si cambias de dispositivo, repite el diagnóstico.

## Errores típicos
- `inspector_network` sale vacío pero la app tiene red → el TLS es nativo (Cronet, BoringSSL estático) → relanza con `nativeTls` o usa `memcap`.
- Error de uso al hacer `pin` o `unpin` → falta `id` → pásalo; igual `rule-add` sin `pattern`.
- Error al usar `pin` o `rule-add` en modo `--read-only` → solo está disponible `rule-list` → arranca el MCP sin ese modo.
- `inspector_export_postman` devuelve pocas peticiones → parte de `memcap` por defecto, no de la pila Java → úsala con tráfico capturado por la vía nativa (o `source:"crypto"` con `Cipher` capturado).
- El `.pcap` no se crea → el archivo `out` ya existe (no se pisan) → cambia el nombre.

## Siguiente paso
- [Cripto en memoria](cripto-en-memoria.md): cuando el tráfico es nativo y va cifrado.
- [Hooks nativos](../mcp/hooks-nativos.md) y [Red](../mcp/red.md) en la referencia.

<!-- VERIFICAR:
(Ejecutar en orden. Sustituir el id de /echo y de la lista según salga. Durante el pcap, repetir el am start en otra terminal.)
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","id":7}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"pin","id":7}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"rule-add","pattern":"127.0.0.1:9443/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"rule-list"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_export_postman '{"pkg":"com.lordmacu.fixture","out":"fixture-net.postman_collection.json","scheme":"https"}'
inspector tool inspector_pcap '{"pkg":"com.lordmacu.fixture","port":9443,"host":"127.0.0.1","iface":"lo","seconds":10,"out":"fixture-net.pcap"}'
(en paralelo al pcap:) adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
-->
