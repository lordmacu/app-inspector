# Red: HTTP, WebSocket, pcap, Postman y WebView

Estas herramientas muestran lo que la app habla por la red. `inspector_network` lista y detalla las peticiones que la app hace por la pila Java (OkHttp y similares), tal como las ve el Inspector. `inspector_export_postman` convierte lo capturado en una colección Postman. `inspector_pcap` baja un `.pcap` del dispositivo. `inspector_webview` opera sobre el WebView de la app (páginas, JS y red de la página).

!!! warning "Qué ve la red Java y qué no"
    `inspector_network` solo ve el tráfico que pasa por la pila Java de la app. Si la app usa TLS nativo (Cronet, BoringSSL estático, Go), esas peticiones no aparecen aquí. Para eso hay que lanzar con `nativeTls` o con captura de memoria (`memcap`). Mira [hooks-nativos.md](hooks-nativos.md) y los manuales del repo: [captura TLS nativa](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md), [red nativa BoringSSL/Go](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md) y [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).

Flujo típico:

1. `inspector_launch {trace:true}` (ver [primeros-pasos.md](primeros-pasos.md)).
2. `inspector_network` sin `id` para listar; con `id` para el detalle.
3. `inspector_network` con `action:"pin"` o `rule-add` si necesitas el cuerpo completo.
4. `inspector_export_postman` para llevarte la captura a Postman.

## `inspector_network` — Red

Para qué sirve: listar las peticiones de red de la sesión, ver el detalle (headers y cuerpos) de una y fijarlas o guardarlas completas con reglas de retención. Úsala cuando quieres saber a qué URL llama la app y con qué datos.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible, pero solo `rule-list`: `pin`, `unpin`, `rule-add` y `rule-clear` dan error de uso |
| **Relanza o altera la app** | No (`pin` y las reglas solo cambian qué se retiene en el dispositivo) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `session` | `"live"` o id numérico | no | la sesión viva o la última guardada | Sesión de la que leer. | `"session": "live"` |
| `url` | string | no | — | Patrón de URL para filtrar el listado. | `"url": "api.example.com"` |
| `id` | entero > 0 | no | — | Id de una petición del listado: devuelve su detalle. También lo usan `pin` y `unpin`. | `"id": 12` |
| `action` | enum | no | — | Retención: `pin`, `unpin`, `rule-add`, `rule-clear`, `rule-list`. | `"action": "pin"` |
| `pattern` | string | no | — | Patrón de URL para `rule-add` y `rule-clear`. | `"pattern": "api.example.com/v2/"` |

### Acciones

| Forma de llamar | Para qué | Parámetros que usa |
|---|---|---|
| Sin `id` ni `action` | Lista las peticiones: id, método, URL, estado, ms, `modified`. Los streams gRPC aún abiertos salen con `cut:true`. | `session`, `url` |
| Con `id` | Detalle con headers y cuerpos. | `session`, `id` |
| `pin` / `unpin` | Evita (o permite de nuevo) que esa petición se evicte; el dispositivo la da sin su recorte. | `id` (obligatorio), `session` |
| `rule-add` | Guarda en el dispositivo request y response completos de las URLs que casen. | `pattern` (obligatorio) |
| `rule-clear` | Quita una regla de captura. | `pattern` |
| `rule-list` | Lista las reglas de captura. | — |

### Decodificadores de respuesta

Si hay recetas cargadas (`--decoders <ruta>` o `~/.inspector/decoders.json`) y la URL de la petición contiene el patrón `url` de una receta (subcadena, sin distinguir mayúsculas), el detalle (con `id`) añade `decoded`, `decoder` y, si un paso falla, `error`. La decodificación se hace en tu PC sobre lo ya capturado: nada sale a la red. Los pasos disponibles son `base64`, `hex`, `gunzip`, `inflate`, `slice`, `aes-ctr`, `aes-gcm`, `sha256`, `utf8` y `json`. Con receta, el MCP pide el cuerpo hasta 64 KB para poder descomprimir o descifrar, y `decoded` se recorta a 8 KB con `decodedTotal` con el total. El esquema completo está en el [manual del MCP](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md).

Ejemplo de `~/.inspector/decoders.json`:

```json
{
  "recipes": [
    { "name": "app-session", "url": "api/client/session",
      "steps": [
        { "op": "slice", "off": 16 },
        { "op": "aes-ctr", "key": { "hex": "00112233...eeff" }, "nonce": { "body": { "off": 0, "len": 16 } } },
        { "op": "gunzip" },
        { "op": "json" }
      ] }
  ]
}
```

### Ejemplos

**Listar las peticiones a una API:**

```json
{ "pkg": "com.example.app", "url": "api.example.com" }
```

Obtienes la lista con id, método, URL, estado y ms. Toma el `id` de la que te interese.

**Ver el detalle de una petición:**

```json
{ "pkg": "com.example.app", "id": 12 }
```

Obtienes headers y cuerpos de request y response (y `decoded` si una receta casa la URL).

**Fijar una petición para que no se pierda:**

```json
{ "pkg": "com.example.app", "action": "pin", "id": 12 }
```

**Guardar completo todo lo que case con una URL:**

```json
{ "pkg": "com.example.app", "action": "rule-add", "pattern": "api.example.com/v2/" }
```

Las peticiones siguientes que casen se guardan con req y resp completos.

### Notas y límites

- Cada cuerpo se corta a 8 KB en este MCP, incluso en peticiones fijadas o con regla; la respuesta entera se recorta a ~24 KB (`truncated:true`).
- Una petición sin fijar puede evictarse del búfer del dispositivo; usa `pin` o `rule-add` antes de que ocurra.
- `pin`/`unpin` sin `id` y `rule-add` sin `pattern` dan error de uso.
- Si la app no aparece aquí, probablemente usa TLS nativo: relanza con `nativeTls` o usa `memcap` (ver arriba).
- Relacionadas: `inspector_export_postman`, `inspector_pcap`, [traza-y-estado.md](traza-y-estado.md) (`inspector_find_value` para buscar un valor en el tráfico).

## `inspector_export_postman` — Exportar a Postman

Para qué sirve: armar una colección Postman v2.1 a partir de lo capturado, emparejando cada response con su request, para repetir las llamadas fuera del dispositivo. Es post-proceso puro: no toca el dispositivo.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No (escribe un archivo en tu PC) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `session` | `"live"` o id numérico | no | la sesión viva o la última guardada | Sesión de la que exportar. | `"session": 3` |
| `out` | string | sí | — | Archivo `.postman_collection.json` del PC, relativo al directorio actual. No pisa archivos existentes. | `"out": "captura.postman_collection.json"` |
| `name` | string (1–120) | no | el `pkg` | Nombre de la colección. | `"name": "Mi API"` |
| `source` | `memcap` \| `crypto` | no | `memcap` | `memcap`: claro de memcpy. `crypto`: operaciones de `capture` descifradas por el propio `Cipher`, enteras (sin el truncado de memcap); exige haber capturado `javax.crypto.Cipher`. | `"source": "crypto"` |
| `scheme` | `http` \| `https` | no | `https` | Esquema de las URLs (el claro capturado no lo dice). | `"scheme": "http"` |

### Ejemplos

**Exportar la captura de memcap:**

```json
{ "pkg": "com.example.app", "out": "captura.postman_collection.json" }
```

Devuelve `{pcFile, stats:{requests, withResponse, skipped}}`.

**Exportar desde operaciones criptográficas, con nombre y esquema:**

```json
{ "pkg": "com.example.app", "source": "crypto", "name": "Mi API", "scheme": "http", "out": "api.postman_collection.json" }
```

### Notas y límites

- Reconoce HTTP/1 y los envelopes JSON del portal (request con `portalCode`/`apkVersion`; response con `status`+`headers`+`body` dentro del JSON). Filtra analítica.
- Descarta copias del mismo memcpy (`stats.skipped.dup`).
- Con `source:"crypto"` ver [capturas.md](capturas.md) para capturar `Cipher`.
- Para tráfico nativo ver el manual de [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).

## `inspector_pcap` — Captura de red a .pcap

Para qué sirve: capturar paquetes del dispositivo (root) filtrando por puerto y, si quieres, por host, y bajar el `.pcap` a tu PC para abrirlo en Wireshark. Úsalo cuando la pila Java no ve el tráfico y necesitas ver el transporte crudo.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `port` | entero 1–65535 | sí | — | Puerto a filtrar. | `"port": 443` |
| `host` | string IPv4 `a.b.c.d` | no | — | Filtra además por host. | `"host": "192.0.2.10"` |
| `iface` | string (1–16 caracteres: letras, números, `_`, `.`, `-`) | no | `any` | Interfaz de red. | `"iface": "wlan0"` |
| `seconds` | entero 1–120 | no | 20 | Duración de la captura. | `"seconds": 30` |
| `maxPkts` | entero 1–4000 | no | 2000 | Corta al llegar a este número de paquetes. | `"maxPkts": 200` |
| `out` | string | sí | — | Archivo `.pcap` del PC, relativo al directorio actual. No se pisa. | `"out": "trafico.pcap"` |

### Ejemplos

**Capturar 30 s del puerto 443:**

```json
{ "pkg": "com.example.app", "port": 443, "seconds": 30, "out": "trafico.pcap" }
```

Devuelve `{pcFile, packets}`.

**Un solo servidor, pocos paquetes:**

```json
{ "pkg": "com.example.app", "port": 8080, "host": "192.0.2.10", "iface": "wlan0", "maxPkts": 200, "out": "api.pcap" }
```

### Notas y límites

- No filtra por pid: usa `port` y `host` para acotar.
- Bloquea hasta que pasen `seconds` (o se llegue a `maxPkts`). Lanza la acción en la app mientras captura.
- El tráfico TLS sale cifrado en el `.pcap`; para ver el claro usa `inspector_network` o la captura nativa (ver arriba).

## `inspector_webview` — WebView: depuración, red y JS

Para qué sirve: operar sobre el WebView de cualquier app (por `pkg`, o por `pid` si el WebView corre en otro proceso) mediante el protocolo de depuración de Chrome. Sirve para listar páginas, ejecutar JS, ver su red y leer los scripts. Requiere el depurado del WebView habilitado (`enable` lo activa).

| | |
|---|---|
| **Permiso** | *Permitir llamar* solo para `enable`; el resto, ninguno |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Puede alterarla: `eval` ejecuta código, `navigate` y `reload` cambian la página |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `action` | enum | sí | — | `enable`, `targets`, `eval`, `network`, `source`, `navigate`, `reload`, `close`. | `"action": "eval"` |
| `pid` | entero > 0 | no | pid vivo de `pkg` | Pid del proceso del WebView, si corre en otro proceso. | `"pid": 12345` |
| `target` | string | no | la página más reciente | Id o URL (parcial) de la página. | `"target": "example.com"` |
| `expression` | string | no | — | `eval`: JS a evaluar en la página. | `"expression": "document.title"` |
| `seconds` | número 1–50 | no | 3 | `network`: segundos de captura. | `"seconds": 10` |
| `url` | string | no | — | `navigate`: URL a abrir. | `"url": "https://example.com/"` |
| `script` | string | no | — | `source`: scriptId o subcadena de URL del script a volcar; sin él, lista los scripts. | `"script": "player.min.js"` |
| `out` | string | no | — | `source`: archivo `.js` del PC (relativo, no se pisa) donde escribir la fuente entera. | `"out": "player.js"` |

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `enable` | Activa `WebView.setWebContentsDebuggingEnabled(true)` vía `call`. Exige *Permitir llamar*. | `pkg` |
| `targets` | Lista las páginas del WebView. | `pkg`, `pid` |
| `eval` | Evalúa JS en la página y devuelve el valor. **Ejecuta código.** | `expression`, `target`, `pid` |
| `network` | Captura los intercambios `{requestId, url, method, type, timestamp, status, mimeType, finished, encodedDataLength}` de la página. | `seconds`, `target`, `pid` |
| `source` | Lista los scripts `{scriptId, url, length}`; con `script` vuelca su fuente. | `script`, `out`, `target`, `pid` |
| `navigate` | Navega la página a una URL. | `url`, `target`, `pid` |
| `reload` | Recarga la página. | `target`, `pid` |
| `close` | Cierra las sesiones de depuración cacheadas de ese `pkg` (y de ese `pid` si se da). | `pid` |

### Ejemplos

**Activar el depurado (una vez):**

```json
{ "pkg": "com.example.app", "action": "enable" }
```

**Listar las páginas abiertas:**

```json
{ "pkg": "com.example.app", "action": "targets" }
```

**Leer el título de la página:**

```json
{ "pkg": "com.example.app", "action": "eval", "expression": "document.title" }
```

**Capturar 10 s de red de la página:**

```json
{ "pkg": "com.example.app", "action": "network", "seconds": 10 }
```

**Listar scripts y volcar uno a un archivo:**

```json
{ "pkg": "com.example.app", "action": "source", "script": "player.min.js", "out": "player.js" }
```

**Navegar y recargar:**

```json
{ "pkg": "com.example.app", "action": "navigate", "url": "https://example.com/" }
```

```json
{ "pkg": "com.example.app", "action": "reload" }
```

**Cerrar las sesiones cacheadas:**

```json
{ "pkg": "com.example.app", "action": "close" }
```

### Notas y límites

- La sesión de depuración se reutiliza entre llamadas y se reconecta sola si cae.
- `network` tiene tope de 50 s porque el cliente MCP suele cortar a ~60 s.
- Un `eval` que vence (~30 s) evicciona la sesión compartida y puede truncar una captura `network` concurrente sobre la misma página (datos parciales).
- Sin `target` se usa la página más reciente.
- La herramienta se marca como destructiva (por `eval`, `navigate` y `enable`) y no existe con `--read-only`.
