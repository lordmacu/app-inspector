# Capturas: copiar this, argumentos y retorno de un método

Una captura guarda una copia de `this`, de los argumentos y del retorno cada vez que la app llama a un método. Sirve para ver qué datos entran y salen (una clave, un cuerpo a firmar, un token) sin parar la app. Todo se hace con una sola herramienta, `inspector_capture`, que tiene varias acciones.

Flujo típico:

1. `inspector_capture` `set` sobre el método que te interesa (o el preset de cripto, ver abajo).
2. Usa la app para que el método se ejecute.
3. `inspector_capture` `list` para ver las capturas y `get` para abrir una completa (con la pila de llamadores).
4. Para cripto: `ops` agrupa cada operación y recalcula HMAC y digest. Para comparar llamadas: `diff`.

Para capturar el **arranque** de la app, usa [inspector_launch](primeros-pasos.md) con `captures` o `preset` (ver [Capturar desde el arranque](#capturar-desde-el-arranque)).

## `inspector_capture` — Capturas de objetos de un método

Para qué sirve: guardar copia de `this`, argumentos y retorno de un método cada vez que se llama. Es útil para ver lo que devuelve un método ofuscado, reconstruir una firma o un HMAC que la app calcula en Java, o comparar varias llamadas.

| | |
|---|---|
| **Permiso** | Ninguno (solo observa; no exige *Permitir intervenir*) |
| **En `--read-only`** | Disponible solo en parte: `list`, `get`, `ops` y `diff` funcionan; `set` y `clear` dan error. La herramienta no figura entre las de solo lectura (`readOnlyHint` es false). |
| **Relanza o altera la app** | Un método nuevo se arma al instante con la app viva. Un cambio sobre un método ya armado, o `off`, se aplica al relanzar la app. No cambia el comportamiento de la app: solo copia. |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `action` | `set` \| `list` \| `get` \| `ops` \| `clear` \| `diff` | sí | — | Acción a ejecutar (ver [Acciones](#acciones)); cada parámetro de abajo indica a cuáles aplica. | `"action": "set"` |
| `session` | `"live"` o entero > 0 | no | la viva, o la última guardada | Sesión de la que leer (acciones `list`, `get`, `ops` y `diff`; `set` y `clear` no la usan). Acepta un id numérico o `"live"`. | `"session": "live"` |
| `method` | string (1–200) | según acción | — | `set`: `Clase.método` (con el punto). `list`: filtra por `Clase.método`, solo el nombre del método (incluso de 1 carácter) o el nombre de gancho de una fila (`cap.Foo.m_ab12cd`, `capp.…`). `ops`: uno o varios `Clase.método` separados por coma. `diff`: obligatorio. | `"method": "com.example.app.net.ApiClient.sign"` |
| `sig` | string (1–128) | no | — | `set`: firma JNI para desambiguar sobrecargas. | `"sig": "(Ljava/lang/String;)[B"` |
| `depth` | entero 1–8 | no | 3 | `set`: profundidad de la copia de cada objeto. | `"depth": 3` |
| `rate` | entero 1–1000 | no | sin tope | `set`: máximo de capturas por segundo. | `"rate": 10` |
| `this` | boolean | no | true | `set`: `false` no copia `this`. | `"this": false` |
| `args` | boolean | no | true | `set`: `false` no copia los argumentos. | `"args": false` |
| `ret` | boolean | no | true | `set`: `false` no copia el retorno. | `"ret": false` |
| `off` | boolean | no | false | `set`: `true` apaga la captura de ese método. | `"off": true` |
| `stack` | boolean | no | true | `set`: `false` no graba la pila Java de los llamadores. | `"stack": false` |
| `limit` | entero 1–200 | no | según acción | `list`: máx. filas (1–200). `ops`: operaciones por página (1–50; si no pasas nada se piden 20). `diff`: llamadas a comparar, 2–16 (por defecto 8). | `"limit": 20` |
| `text` | string (1–128) | no | — | `list`: busca este texto dentro de las capturas. | `"text": "Bearer"` |
| `before` | entero > 0 | no | — | `list` con `text`: pagina de nuevas a viejas; usa el `next` de la respuesta anterior. | `"before": 120` |
| `after` | entero ≥ 0 | no | — | `list` sin `text`, `ops` y `diff`: pagina hacia delante con el `next` anterior. | `"after": 57` |
| `id` | entero > 0 | según acción | — | `get`: id de la captura (obligatorio). | `"id": 12` |
| `bytes` | boolean | no | false | `ops`: incluye los `byte[]` en base64. | `"bytes": true` |
| `ids` | arreglo de enteros > 0 (2–32) | no | — | `diff`: ids de capturas explícitos (máx. 32) en vez de paginar. | `"ids": [12, 15, 19]` |
| `where` | objeto | no | — | `set` por predicado (sin `method`): `{ returns \| declares, inApp: true }`. Ver [Captura por predicado](#captura-por-predicado). | `"where": { "returns": "[B", "inApp": true }` |
| `arm` | boolean | no | false | `set` por predicado: `true` arma los métodos (máx. 64); sin él es un dry-run. | `"arm": true` |
| `from` | entero ≥ 0 | no | — | `set` por predicado (dry-run): desde la clase n. | `"from": 100` |
| `max` | entero 1–500 | no | — | `set` por predicado (dry-run): máx. clases a examinar. | `"max": 100` |

Dentro de `where`:

| Campo | Tipo | Descripción | Ejemplo |
|---|---|---|---|
| `returns` | string (≤200) | Descriptor JNI del retorno, p. ej. `"[B"` o `"Ljava/lang/String;"`. | `"returns": "[B"` |
| `declares` | string (≤128) | Nombre de método exacto, sin clase (p. ej. `"mkSumStrings"`): todas las clases de la app que lo declaran. Solo letras, dígitos, `_` y `$`. | `"declares": "sign"` |
| `inApp` | boolean | Obligatorio y debe ser `true`. | `"inApp": true` |

`where` lleva exactamente uno de `returns` o `declares`.

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `set` | Configura la captura de un método (reemplaza la configuración de ese método). | `method`, `sig`, `depth`, `this`, `args`, `ret`, `rate`, `off`, `stack`; o por predicado: `where`, `arm`, `from`, `max`, `stack` |
| `list` | Lista las capturas guardadas. | `session`, `method`, `limit`, `text`, `before`, `after` |
| `get` | Abre una captura completa, con su pila. | `id` (obligatorio), `session` |
| `ops` | Agrupa operaciones criptográficas por instancia. | `session`, `method`, `after`, `limit`, `bytes` |
| `clear` | Vacía todas las capturas guardadas. | solo `pkg` |
| `diff` | Compara varias llamadas del mismo método. | `method` (obligatorio), `session`, `after`, `limit`, `ids` |

#### `set`

Configura un método con `method` = `Clase.método`. Si hay sobrecargas, pasa `sig`. `depth`, `this`, `args`, `ret`, `rate` y `stack` afinan qué se copia. `off: true` apaga la captura de ese método. Funciona también en clases del framework (`java.*`, `android.*`).

Un método **nuevo** se arma al instante si la app está viva. Un cambio de configuración (o `off`) de un método ya armado se aplica al relanzar; la respuesta lo indica con `applied: "relaunch"`.

#### `list`

Devuelve las capturas (id, método, fase y resumen). Sin `text`, pagina hacia delante: pasa el `next` de la respuesta como `after`. Con `text`, busca dentro de las capturas y recorre de las más nuevas a las más viejas: pasa el `next` como `before`. `before` solo vale con `text`, y `text` no se combina con `after`. Si el filtro `method` no coincide con nada, devuelve 0 filas.

#### `get`

Devuelve una captura completa, con `stack`: los 16 llamadores como `Clase.método(firma):línea` (con nombres reales si hay mapping). El marco 0 es quien llamó al método. Un `byte[]` de la copia sale **entero** en base64 con `{bytes, len, totalLen, truncated}`, sin el recorte de 32 B de la lista. El agente topa cada `byte[]` en 16 KiB; `totalLen` dice el tamaño real.

#### `ops`

Para cripto. En vez de N `get`, agrupa por instancia cada operación (`init`, `update`…, `doFinal`) en un registro `{ id, class, hashHex, tid, algorithm, open, steps, input, output, key, recomputed }`. Un `byte[]` sale como `{len, sha256, head}`; con `bytes: true` se añade el base64.

`recomputed` vale `match`, `mismatch` o `n/a`: el PC recalcula el HMAC o el digest con la clave y la entrada capturadas. Es `n/a` si la operación está abierta o parcial, está recortada o el algoritmo no es estándar. Arma antes `Mac.init`/`update`/`doFinal` o `MessageDigest.digest` con `depth` 2 (o usa el [preset de cripto](#preset-de-cripto)).

#### `clear`

Vacía **todas** las capturas guardadas, también las de predicado. Los ganchos vivos siguen activos hasta relanzar. La respuesta incluye `applied: "relaunch"`.

#### `diff`

Solo lectura. Compara N llamadas que la propia app hizo a `method` (empareja entrada y retorno por hilo). Devuelve una tabla `{entryId, returnId, args, ret}` con `{type, len, view, sha8}`, las columnas constantes y variables, el prefijo y sufijo común del retorno, y `matches` con las hipótesis que aciertan en todas las llamadas (hex o base64 de md5/sha1/sha256/sha512 de un argumento o de la concatenación; HMAC-sha1/256 con otro argumento como clave). Si nada acierta, trae `hint`. No deriva firmas con clave secreta que no esté en los argumentos.

### Preset de cripto

El MCP trae un preset llamado `crypto` (solo existe en `inspector_launch`, parámetro `preset`). Arma de un tiro estos 13 métodos, todos con `depth` 2:

- `javax.crypto.Cipher`: `init`, `update`, `doFinal`
- `javax.crypto.Mac`: `init`, `update`, `doFinal`
- `java.security.MessageDigest`: `update`, `digest`
- `java.security.Signature`: `initSign`, `initVerify`, `update`, `sign`, `verify`

`depth` 2 alcanza `SecretKeySpec.key` y `(GCM|Iv)ParameterSpec.iv` dentro del argumento de `init`. `this` da el algoritmo y `ret` la salida. La pila (activa por defecto) da el llamador. Luego lees el resultado con `inspector_capture` `ops`, que agrupa las operaciones y recalcula HMAC y digest. Las operaciones GCM y las asimétricas salen con clave y texto claro, pero con `recomputed: "n/a"`.

### Capturar desde el arranque

`inspector_capture` `set` sobre un método guardado queda armado en el siguiente arranque, pero para armar **y relanzar en un paso** usa `inspector_launch`:

- `captures`: arreglo de 1 a 16 objetos `{ method, sig?, depth?, this?, args?, ret?, rate? }`, equivalentes a un `set` cada uno.
- `preset: "crypto"`: añade los 13 métodos de arriba. Se combina con `captures`.
- `resetCaptures: true`: vacía antes todas las capturas guardadas.

Con `captures` o `preset` el lanzamiento espera por defecto a que la app esté lista (`wait`). No está disponible en `--read-only`. Devuelve `{steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}` y se detiene en el primer error sin relanzar.

### Captura por predicado

En código ofuscado no sabes el nombre del método. Con `where` enganchas todos los métodos de la app que cumplen un criterio:

1. `set` con `where` y sin `arm`: dry-run. Solo lista `{matched, methods:[{class,method,sig}]}` y no engancha nada. Pagina con `from` y `max`.
2. Revisa la lista y repite con `arm: true`. Devuelve `{matched, armed, applied}`.

`arm` recorre todas las páginas de clases (ignora `from` y `max`) y se **rechaza sin armar nada** si hay más de 64 métodos: acota con otro retorno. Armar un conjunto de predicado **reemplaza** el anterior (la respuesta trae `replaced`). Exige sesión viva y es excluyente con `method`. `where.declares` arma ese nombre en todas las clases que lo declaran (firma exacta, hasta 64); los métodos nativos no se arman por breakpoint y se cuentan en `nativeSkipped` (usa [native_hook](hooks-nativos.md)).

### Ejemplos

**Capturar un método y leerlo:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "depth": 3 }
```

Ahora usa la app y lista:

```json
{ "pkg": "com.example.app", "action": "list", "method": "com.example.app.net.ApiClient.sign", "limit": 10 }
```

Obtienes las capturas con su id. Si hay más, pasa el `next` de la respuesta como `after`.

**Abrir una captura completa con su pila:**

```json
{ "pkg": "com.example.app", "action": "get", "id": 12 }
```

Mira `stack` para saber quién llamó, y las copias de `this`, argumentos y retorno.

**Buscar un valor dentro de las capturas (y paginar hacia atrás):**

```json
{ "pkg": "com.example.app", "action": "list", "text": "Bearer", "limit": 20 }
```

Para la página siguiente, repite con `"before"` igual al `next` recibido.

**Capturar solo el retorno, con tope de frecuencia:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "this": false, "args": false, "rate": 10, "stack": false }
```

**Armar por predicado (primero dry-run, luego armar):**

```json
{ "pkg": "com.example.app", "action": "set", "where": { "returns": "[B", "inApp": true } }
```

```json
{ "pkg": "com.example.app", "action": "set", "where": { "returns": "[B", "inApp": true }, "arm": true }
```

El primero lista los candidatos; el segundo los arma si son 64 o menos.

**Cripto desde el arranque con el preset, y leer las operaciones:**

```json
{ "pkg": "com.example.app", "preset": "crypto" }
```

Es una llamada a `inspector_launch`. Después:

```json
{ "pkg": "com.example.app", "action": "ops", "method": "javax.crypto.Mac.doFinal", "limit": 5 }
```

Cada registro trae algoritmo, clave, entrada, salida y `recomputed`.

**Comparar llamadas para descubrir cómo se firma:**

```json
{ "pkg": "com.example.app", "action": "diff", "method": "com.example.app.net.ApiClient.sign", "limit": 8 }
```

Mira `matches`: si una hipótesis acierta en todas las llamadas, esa es la fórmula.

**Apagar un método y vaciar todo:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "off": true }
```

```json
{ "pkg": "com.example.app", "action": "clear" }
```

### Notas y límites

- `set` exige `method` con punto (`Clase.método`). Si la clase es incorrecta (R8 repite nombres cortos), la respuesta trae `candidates:[{class,sig}]` y un `hint` con la forma `where.declares`.
- `list` con `before` sin `text`, o con `text` y `after` a la vez, da error. `limit` de `list` máximo 200.
- `diff` pide `limit` entre 2 y 16; `ids` acepta de 2 a 32.
- `ops` pagina con `after` (= `next`). Si una página no cabe en ~24 KB, repite con la mitad de `limit` y conserva el cursor. Una operación que no cabe sale marcada, con sus pasos recortados.
- Las respuestas se recortan a ~24 KB (`truncated: true`). Una captura de predicado puede auto-apagarse si el método es muy caliente.
- Para ver qué texto aparece en capturas, traza, heap y estado a la vez usa `inspector_find_value` (ver [traza-y-estado.md](traza-y-estado.md)).
- Una captura puede contener secretos (claves, tokens). Tómala solo de apps tuyas o autorizadas.
- Para leer una captura dentro de una llamada con efecto, mira `observe` en [llamar-e-intervenir.md](llamar-e-intervenir.md).
