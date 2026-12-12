# Capturar TLS nativo (Cronet/BoringSSL del sistema)

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_launch`, `inspector_network`, `inspector_events`</small>

Hoy vamos a resolver un caso clásico: la app claramente habla por la red, pero `inspector_network` sale vacío. Casi siempre significa que el TLS se hace en código nativo (Cronet, un cliente NDK) y por Java solo pasan bytes ya cifrados. Veremos cómo pedirle al agente que se enganche a `SSL_write` y `SSL_read` de la `libssl` del sistema para recuperar el claro, y cómo distinguir este caso del de una librería propia con BoringSSL oculto (`memcap`).

## Qué vamos a usar
- `inspector_launch` — lanza la app con el agente; el parámetro `nativeTls` activa el gancho nativo ([primeros pasos](../mcp/primeros-pasos.md)).
- `inspector_network` — lista las peticiones reensambladas ([Red](../mcp/red.md)).
- `inspector_events` — eventos crudos por categoría; con `category:"net"` vemos los `tls.native.*` ([Traza y estado](../mcp/traza-y-estado.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector. Ninguna de estas herramientas pide permisos extra.
- En un dispositivo físico, SELinux en permisivo para que el Inspector consuma la sesión.
- Matiz honesto: la app de prueba no usa Cronet. Su escenario `net` levanta un servidor HTTPS local en `127.0.0.1:9443` y le habla con OkHttp y otros clientes (`GET /hello` responde `{"msg":"hola-http1"}`, `POST /echo` por HTTP/2 con cuerpo `{"n":42}` y respuesta `{"echo":42}`, `GET /big` de 1 MiB, etc.). Pero ese TLS lo hace la Conscrypt de la plataforma, que usa la **`libssl` del sistema**: exactamente el punto donde engancha `nativeTls`. Así que aquí no reproducimos el "vacío", sino la vía que lo arregla en una app con Cronet, y comprobamos que el claro sale por el gancho nativo.
- Se dispara con:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
```

## Paso 1 — Lanzar con `nativeTls`, sin traza
La captura nativa es opt-in. Y conviene lanzar **sin** `trace`: la traza de métodos genera tanto volumen que el búfer de ganchos se satura y se pierden las respuestas (quedan peticiones con `status:0`). El modo liviano, solo `nativeTls`, es el bueno.

Le pedimos a Claude:
> «Lanza la app de prueba con el inspector y captura el TLS nativo, sin traza.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","nativeTls":true,"wait":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": false,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 83,
  "pid": 2224
}
```
Comprueba que la app queda arrancada y con sesión viva. `wait:true` espera a que empiece a grabar antes de responder.

## Paso 2 — Provocar el tráfico
Disparamos el escenario `net` con el `am start` de arriba y esperamos unos segundos: sube y baja 1 MiB, no es instantáneo.

## Paso 3 — Ver las peticiones reensambladas
El claro capturado en nativo entra por el mismo canal de red que el de Java: el PC reensambla HTTP/2, HPACK y gzip y lo muestra como peticiones normales.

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
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 8.3, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 72.4, "modified": false, "cut": false},
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.4, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 63.9, "modified": false, "cut": false},
    {"id": 10, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 4.9, "modified": false, "cut": false},
    {"id": 11, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 9, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 25
}
```
Esperamos `/hello`, `/echo` y `/big` contra `127.0.0.1:9443`, con su estado y tiempo. Cada petición sale dos veces (cliente y servidor local, mismo proceso). Anota el `id` de `/echo` (aquí `7`).

## Paso 4 — Detalle de una petición
Pedimos el detalle con el `id` para ver headers y cuerpos ya descifrados.

Le pedimos a Claude:
> «Dame el detalle de la petición /echo.»

Por debajo, Claude llama:
```text
inspector_network {"pkg":"com.lordmacu.fixture","url":"/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","id":7}
```

Respuesta (recortada):
```json
{
  "requests": [
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.4, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 63.9, "modified": false, "cut": false}
  ],
  "next": 8
}
{
  "id": 7,
  "method": "POST",
  "url": "https://127.0.0.1:9443/echo",
  "status": 200,
  "protocol": "h2",
  "ms": 9.4,
  "modified": false,
  "request": {
    "headers": [
      {"name": ":method", "value": "POST"},
      {"name": ":path", "value": "/echo"},
      {"name": ":authority", "value": "127.0.0.1:9443"},
      {"name": ":scheme", "value": "https"},
      {"name": "content-type", "value": "application/json; charset=utf-8"},
      {"name": "content-length", "value": "8"},
      "… (recortado)"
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
Aquí el `id` real de `/echo` es `7` (el `8` es la misma petición vista desde el servidor local, que vive en el mismo proceso). Debe verse el cuerpo `{"n":42}` de la petición y `{"echo":42}` en la respuesta, aunque por el cable todo vaya cifrado.

## Paso 5 — Confirmar que vino del gancho nativo
Para estar seguros de **por dónde** salió el claro, miramos los eventos crudos de la categoría `net`. Los del gancho nativo se llaman `tls.native.write` y `tls.native.read`, y su id de conexión es el puntero `SSL*`.

Le pedimos a Claude:
> «Enséñame los eventos crudos de red.»

Por debajo, Claude llama:
```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"net","limit":20}
```

Respuesta (recortada):
```json
{
  "events": [
    {"seq": 8732, "ts": 158106972675726, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 false"},
    {"seq": 8733, "ts": 158106972686299, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[248] 16030100f3010000ef0303c3bdac9d58037e8b3ce53ed767335dea21a7d9b9ea…"},
    {"seq": 8735, "ts": 158106982311403, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 false"},
    {"seq": 8736, "ts": 158106982556716, "tid": 2505, "category": "net", "name": "tcp.read", "text": "bytes[248] 16030100f3010000ef0303c3bdac9d58037e8b3ce53ed767335dea21a7d9b9ea…"},
    {"seq": 8737, "ts": 158106983970414, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 true"},
    {"seq": 8738, "ts": 158106991326039, "tid": 2503, "category": "net", "name": "tcp.read", "text": "bytes[620] 160303007a02000076030381b91f8373ceb2ac4a7420dd0393730585bd580b1f…"},
    {"seq": 8739, "ts": 158106991641872, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 true"},
    {"seq": 8740, "ts": 158106990686768, "tid": 2505, "category": "net", "name": "tcp.write", "text": "bytes[620] 160303007a02000076030381b91f8373ceb2ac4a7420dd0393730585bd580b1f…"},
    {"seq": 8789, "ts": 158107012041664, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[64] 14030300010117030300355972b7876cba37c73996cb93018471c5a3ed2a1bd5…"},
    {"seq": 8790, "ts": 158107017845987, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 true"},
    {"seq": 8791, "ts": 158107018010153, "tid": 2503, "category": "net", "name": "tls.native.write", "text": "bytes[119] 474554202f68656c6c6f20485454502f312e310d0a486f73743a203132372e30…"},
    {"seq": 8792, "ts": 158107012957653, "tid": 2505, "category": "net", "name": "tcp.read", "text": "bytes[64] 14030300010117030300355972b7876cba37c73996cb93018471c5a3ed2a1bd5…"},
    {"seq": 8793, "ts": 158107014870310, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 true"},
    {"seq": 8794, "ts": 158107058481143, "tid": 2503, "category": "net", "name": "tls.native.read", "text": "bytes[39] 485454502f312e3120323030204f4b0d0a436f6e74656e742d4c656e6774683a…"},
    {"seq": 8795, "ts": 158107050457445, "tid": 2505, "category": "net", "name": "tls.native.read", "text": "bytes[119] 474554202f68656c6c6f20485454502f312e310d0a486f73743a203132372e30…"},
    {"seq": 8798, "ts": 158107056794112, "tid": 2505, "category": "net", "name": "tls.native.write", "text": "bytes[39] 485454502f312e3120323030204f4b0d0a436f6e74656e742d4c656e6774683a…"},
    {"seq": 8799, "ts": 158107058740518, "tid": 2505, "category": "net", "name": "tls.native.write", "text": "bytes[20] 7b226d7367223a22686f6c612d6874747031227d"},
    {"seq": 8800, "ts": 158107090414685, "tid": 2503, "category": "net", "name": "tls.native.read", "text": "bytes[20] 7b226d7367223a22686f6c612d6874747031227d"},
    {"seq": 8803, "ts": 158107099447445, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 false"},
    {"seq": 8804, "ts": 158107099452289, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[251] 16030100f6010000f2030367563cd5e9b2b05669eda02da3ee9198b7f308ebb6…"}
  ],
  "next": 8804
}
```
Busca nombres `tls.native.write` / `tls.native.read`. Si en cambio ves `tls.*` de Java, el claro vino del gancho Java y no del nativo. En esta ejecución real, en un Redmi físico con la app de prueba en release, los eventos con el claro son todos `tls.native.*` (sin ningún `tls.write` de Java; `tcp.*` es el cable cifrado y `net.conn` marca las conexiones): el claro salió del gancho nativo.

```bash
inspector tool inspector_events '{"pkg":"com.lordmacu.fixture","category":"net","limit":20}'
```

## La técnica (en general)
Cuando una app release hace red, hay tres sitios donde se puede leer el claro, y se prueban **en orden**, del más barato al más caro:

1. **Red Java (`inspector_network` normal).** OkHttp, `HttpURLConnection` y similares terminan en la Conscrypt de Java. El inspector engancha ahí y ve el texto antes de cifrar y después de descifrar ([receta de red](capturar-red.md)). Si `inspector_network` lista peticiones, ya está.
2. **TLS del sistema (`nativeTls`).** Si la app usa Cronet, o un cliente NDK que enlaza la BoringSSL del sistema/apex, el cifrado ocurre en nativo pero llama a las funciones públicas `SSL_write` y `SSL_read` de la `libssl` compartida. El agente las engancha por inline hook, resolviéndolas por la tabla ELF de los módulos mapeados (porque desde Android 7 la `libssl` del apex vive en un namespace del linker que `dlsym` no ve). `SSL_write` entrega el claro **antes** de cifrar y `SSL_read` **al retornar**. La palanca es `inspector_launch {nativeTls:true}`, y el resultado vuelve a verse en `inspector_network`.
3. **Librería propia (`memcap`).** Si la app lleva su BoringSSL dentro de su propio `.so`, estático y sin exportar símbolos, no hay `SSL_write` que enganchar. Ahí se observan las copias de memoria que esa librería hace con el claro. Es otra técnica: ver [cripto en memoria](cripto-en-memoria.md) y [hooks nativos](../mcp/hooks-nativos.md). Importante: `memcap` no alimenta `inspector_network` (son fragmentos sueltos sin identidad de conexión), se lee con eventos y búsqueda de valores.

**Cómo reconocer cuál necesitas, en cualquier app.** Lanza normal, haz que la app use la red y llama a `inspector_network`. Si sale **vacío pese a haber tráfico** (la app carga datos, o `inspector_pcap` ve conexiones al 443), el TLS no es de Java. Relanza con `nativeTls:true`, sin traza. Si ahora sí aparecen peticiones, estabas en el caso 2. Si sigue vacío, mira el logcat con la etiqueta `inspector`: una línea "SSL_read enganchado en .../libssl.so" dice que el gancho armó y que el problema es que la app **no** pasa por esa libssl, o sea caso 3. Dos señales útiles más: `claros emitidos=N` subiendo con `net` vacío apunta a que usaste un `launch` sin sesión, y `descartados` alto suele ser traza activa saturando el búfer.

**Límites que conviene conocer.** Solo se engancha la primera copia resuelta de cada símbolo; no se cubren `SSL_read_ex`, `SSL_peek` ni BIO; el inline hook parchea la `.text` de la `libssl` del sistema en ese proceso, así que un anti-tamper que haga checksum de esa librería podría notarlo; y funciona en arm64 y x86_64. En la práctica, el emulador suele resolverse con `nativeTls` y en un teléfono físico la misma app a veces lleva su Cronet propio y toca `memcap`.

## Qué aprendimos
- Un `inspector_network` vacío con tráfico real significa TLS fuera de Java.
- `inspector_launch {nativeTls:true}` engancha `SSL_write`/`SSL_read` de la `libssl` del sistema y devuelve el claro al mismo canal de red.
- Los eventos del gancho se llaman `tls.native.write` y `tls.native.read` y se ven con `inspector_events`.
- El orden de diagnóstico es: red Java, luego `nativeTls`, luego `memcap`.

## Consejos
- Usa `nativeTls` **sin** `trace`: con traza pesada el búfer de ganchos se satura y se pierden respuestas (peticiones con `status:0`).
- Lanza siempre con `inspector_launch` (o `app-launch` en el CLI), no con un `ctl launch` directo: solo el primero crea la sesión que graba.
- Crea un `rule-add` o un `pin` en `inspector_network` **antes** de provocar el tráfico que te importa, para que no salga del búfer ([receta de red](capturar-red.md)).
- Si la app carga su librería de red tarde, el agente reintenta al cargar librerías; da tiempo y vuelve a mirar.
- Para ver el arranque de la app, lanza con `nativeTls` desde el principio: lo anterior al gancho no se recupera.
- Si dudas de qué vía te dio el claro, mira los nombres en `inspector_events`: `tls.native.*` es esta receta.

## Errores típicos
- `inspector_network` sigue vacío con `nativeTls` y el logcat dice que se emiten claros → lanzaste sin sesión (`ctl launch` directo) o en físico sin SELinux permisivo → usa `inspector_launch`.
- Peticiones con `status:0` o respuestas que faltan → el búfer de ganchos se saturó, casi siempre por usar `trace` a la vez → relanza sin `trace`.
- Sigue vacío y no hay "SSL_read enganchado" en el logcat → la app lleva su BoringSSL propio y stripped → pasa a `memcap` ([cripto en memoria](cripto-en-memoria.md)).
- Ves eventos `tls.*` de Java en vez de `tls.native.*` → ese tráfico lo captura el gancho Java (por ejemplo una Conscrypt empaquetada en la app) → no necesitas `nativeTls` para eso.

## Siguiente paso
- [Capturar y leer el tráfico de red](capturar-red.md): la vía Java, el punto de partida.
- [Cripto en memoria](cripto-en-memoria.md): cuando el cifrado va en una librería propia (`memcap`).
- [Hooks nativos](../mcp/hooks-nativos.md) y [Red](../mcp/red.md) en la referencia.

<!-- VERIFICAR:
(Ejecutar en orden. Sustituir el id de /echo según salga en el listado.)
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","nativeTls":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","id":7}'
inspector tool inspector_events '{"pkg":"com.lordmacu.fixture","category":"net","limit":20}'
-->
