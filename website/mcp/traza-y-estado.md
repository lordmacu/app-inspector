# Traza, eventos, búsqueda de valores y estado en vivo

Estas seis herramientas observan lo que hace una app mientras corre: qué métodos se ejecutan y con qué datos (traza), qué eventos de sistema emite (red, UI, logs, crypto…), de dónde sale un valor concreto y cómo cambia el estado de la app (campos, contenedores y memoria nativa). Ninguna exige *Permitir llamar* ni *Permitir intervenir*; la app solo debe estar habilitada.

Flujo típico:

1. `inspector_launch` con `trace:true` (ver [primeros pasos](primeros-pasos.md)).
2. `inspector_trace` o `inspector_events` para ver qué ocurre; `inspector_methods_live` para descubrir métodos tocando la app.
3. `inspector_find_value` para rastrear un valor (token, clave, id) hasta su origen.
4. `inspector_state` para vigilar el campo y ver quién lo escribe.

!!! note
    Parámetro común `session`: un id numérico (de `inspector_sessions`) o `"live"`. Si lo omites, se usa la sesión viva o, si no hay, la última guardada. Todas las respuestas se recortan a unos 24 KB (`truncated: true`).

## `inspector_trace` — Traza de métodos

Para qué sirve: lee la traza de métodos de una sesión: qué método se llamó, en qué hilo, con qué argumentos y qué devolvió. Úsala para saber qué ejecuta la app al tocar algo o para encontrar el método que produce un valor.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `session` | `"live"` o entero | no | sesión viva o última guardada | Sesión a consultar: entero ≥ 1 (id de `inspector_sessions`), ese mismo número como texto, o `"live"`. | `"session": "live"` |
| `limit` | entero 1–2000 | no | 200 | Eventos por página. | `"limit": 500` |
| `after` | entero ≥ 0 | no | — | Devuelve solo eventos con `seq` posterior (entero 0–2147483647); usa el `next` de la respuesta anterior. | `"after": 1840` |
| `include` | lista de strings (máx. 8) | no | — | Prefijos de paquete/clase a incluir (alfabeto `A-Za-z0-9_.$`, hasta 200 caracteres cada uno). | `"include": ["com.example.app."]` |
| `sinceSeconds` | entero 0–86400 | no | — | Solo los últimos N segundos. | `"sinceSeconds": 30` |
| `method` | string (1–512) | no | — | Busca métodos por texto (subcadena, sin distinguir mayúsculas) en `clase.método`, real u ofuscado. La respuesta añade `methods:[{method,sig}]` y las filas llevan `sig`. | `"method": "ApiClient.sign"` |
| `regex` | boolean | no | `false` | Si es `true`, `method` es una expresión regular (sin anclar: pon `^`/`$`). | `"regex": true` |

### Ejemplos

**Los últimos 30 segundos de las clases propias:**

```json
{ "pkg": "com.example.app", "include": ["com.example.app."], "sinceSeconds": 30 }
```

Cada fila trae `seq`, `ts`, hilo, `kind`, profundidad, método, argumentos, retorno y `threw`. La respuesta incluye `next` y `truncated`.

**Seguir con la página siguiente (paginación `next` → `after`):**

```json
{ "pkg": "com.example.app", "include": ["com.example.app."], "limit": 500, "after": 1840 }
```

Pasa como `after` el `next` de la respuesta anterior. Repite hasta que no haya más eventos.

**Buscar quién llama a un método de firma (con regex):**

```json
{ "pkg": "com.example.app", "method": "^com\\.example\\.app\\.net\\.ApiClient\\.(sign|auth)", "regex": true }
```

La respuesta añade `methods` con la firma completa de cada coincidencia, que distingue sobrecargas. Para paginar mantén el mismo `method` y usa `after` = `next`.

### Notas y límites

- Requiere lanzar con traza (`inspector_launch {trace:true}`). Sin traza no hay eventos.
- **El hilo principal (UI) no se traza por defecto**: trazarlo satura la app y puede disparar un ANR. Si lo necesitas, lanza con `main:true`. Detalle en [traza sin hilo principal](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md).
- La respuesta se recorta a 24 KB: si `truncated` es `true`, pide la siguiente página con `after` = `next`.
- Con un mapping cargado después de grabar, la firma de `methods` sale ofuscada.
- Para activar/desactivar la traza o cambiar filtros sin relanzar usa `inspector_trace_set`.

## `inspector_trace_set` — Traza on/off + filtros en vivo

Para qué sirve: enciende o apaga la traza de una sesión viva y fija filtros por prefijo de clase, sin relanzar. Es clave en apps empaquetadas o con anti-tamper, donde dejar la traza prendida deoptimiza ART y puede colapsar la app: enciende, toca algo, apaga.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible, pero solo `on:false` (encender o fijar filtros se rechaza) |
| **Relanza o altera la app** | No relanza; cambia lo que traza el agente (fire-and-forget) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `on` | boolean | no | — | `true` enciende la traza (METHOD_ENTRY), `false` la apaga; ausente no toca el on/off. | `"on": true` |
| `include` | lista de strings (máx. 32) | no | — | Prefijos de clase a INCLUIR, p. ej. `com.example.app.`. | `"include": ["com.example.app."]` |
| `exclude` | lista de strings (máx. 32) | no | — | Prefijos de clase a EXCLUIR, p. ej. `io.reactivex.`. | `"exclude": ["io.reactivex."]` |

Hay que pasar al menos uno de `on`, `include` o `exclude`.

### Ejemplos

**Encender la traza solo para las clases propias:**

```json
{ "pkg": "com.example.app", "on": true, "include": ["com.example.app."] }
```

**Apagar la traza tras la prueba:**

```json
{ "pkg": "com.example.app", "on": false }
```

### Notas y límites

- Devuelve lo enviado (`{pkg, on?, include, exclude, sent}`); no confirma que el agente lo aplicó.
- Solo actúa sobre una sesión VIVA.
- Los métodos vistos se leen con `inspector_methods_live` o `inspector_trace`.

## `inspector_methods_live` — Métodos vistos en vivo

Para qué sirve: da un feed sin repetidos de los métodos distintos ejecutados en la sesión viva, sin clase ni argumentos. Sirve para descubrir el método ofuscado que hace algo: lees, tocas la app, lees solo lo nuevo.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `after` | entero ≥ 0 | no | 0 (desde el principio) | Cursor: entero 0–9007199254740991, el `next` de la llamada anterior; 0 o ausente = desde el principio. | `"after": 4120` |
| `limit` | entero 1–500 | no | — | Entero 1–500; máximo de métodos por llamada (sin valor propio: lo fija el servidor). | `"limit": 100` |

### Ejemplos

**Primera lectura (línea base):**

```json
{ "pkg": "com.example.app" }
```

Devuelve `{sessionId, live, next, methods:[{class, name, sig}]}`.

**Tocar algo en la app y ver solo lo nuevo:**

```json
{ "pkg": "com.example.app", "after": 4120 }
```

Los métodos que aparecen son los disparados por tu acción. Si la sesión viva aún no tiene métodos, la respuesta trae un `hint`.

### Notas y límites

- Necesita la traza encendida (`inspector_launch {trace:true}`, o `app-launch --late --trace` en apps anti-tamper) o `inspector_trace_set` con `on:true`.
- Los nombres son los crudos del agente: en apps ofuscadas son los ofuscados reales del dex.

## `inspector_events` — Eventos por categoría

Para qué sirve: lista eventos de sistema (red, UI, logs, SQL, prefs, excepciones, crypto, disparos de ganchos nativos…) con `seq`, `ts`, categoría, nombre y texto. Úsala para ver el "qué pasó" sin ruido de traza.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `session` | `"live"` o entero | no | sesión viva o última guardada | Sesión a consultar: entero ≥ 1 (id de `inspector_sessions`), ese mismo número como texto, o `"live"`. | `"session": "live"` |
| `category` | string | no | todas | Categoría a filtrar: token de hasta 40 caracteres (`A-Za-z0-9_.-`), p. ej. `net`. Ver la tabla de categorías. | `"category": "net"` |
| `limit` | entero 1–2000 | no | 200 | Entero 1–2000; eventos por página (200 si se omite). | `"limit": 100` |
| `after` | entero ≥ 0 | no | — | Eventos con `seq` posterior (entero 0–2147483647); usa el `next` anterior. | `"after": 932` |

### Categorías

`category` es un token libre de hasta 40 caracteres (`A-Za-z0-9_.-`): los nombres vienen de los ganchos de la sesión. Las que emite el Inspector y aparecen en el código y los manuales:

| Categoría | Qué contiene |
|---|---|
| `net` | Intercambios de red (incluye los eventos virtuales `tls.native.*` si lanzaste con `nativeTls`). |
| `ui` | Eventos de interfaz. |
| `log` | Logs de la app. |
| `sql` | Operaciones SQL. |
| `prefs` | Lecturas/escrituras de SharedPreferences. |
| `exception` | Excepciones. |
| `intent` | Intents. |
| `dexload` | Carga de dex en tiempo de ejecución. |
| `crypto` | Ops de `Cipher`, `Mac` y `MessageDigest` (algoritmo y clave en `crypto.init`, entrada/salida en `crypto.update`/`crypto.final`). |
| `state` | Cambios de las vigilancias de `inspector_state`. |
| `memcap` | Claro HTTP/JSON capturado por memcpy en un módulo nativo (lanzado con `memcap`). |
| `nhook` | Disparos de ganchos nativos de `inspector_native_hook` (registros y memoria volcada). |

Otras categorías internas (p. ej. `async`, `capture`) existen en las sesiones; el filtro acepta cualquier token con el formato indicado. Si una categoría no existe, la respuesta viene vacía.

### Ejemplos

**Solo la red:**

```json
{ "pkg": "com.example.app", "category": "net", "limit": 100 }
```

**Disparos de ganchos nativos:**

```json
{ "pkg": "com.example.app", "category": "nhook" }
```

**Siguiente página:**

```json
{ "pkg": "com.example.app", "category": "crypto", "after": 932 }
```

Pasa el `next` de la respuesta anterior como `after`.

### Notas y límites

- Pagina con `after` = `next`; la respuesta se recorta a 24 KB.
- Para peticiones de red ya reensambladas usa `inspector_network` ([red](red.md)); aquí ves los eventos crudos.

## `inspector_find_value` — Buscar un valor

Para qué sirve: busca un texto (un token, una clave, un id) y dice de dónde sale: en la traza o la red, en el heap vivo, en capturas guardadas y en campos de estado vigilados.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `text` | string (1–128) | sí | — | Texto a buscar. | `"text": "eyJhbGciOi"` |
| `session` | `"live"` o entero | no | sesión viva o última guardada | Sesión a consultar: entero ≥ 1 (id de `inspector_sessions`), ese mismo número como texto, o `"live"`. | `"session": 12` |
| `where` | `all`, `trace`, `heap`, `captures`, `state` | no | `all` | Limita la búsqueda a una parte. | `"where": "heap"` |
| `after` | entero ≥ 0 | no | — | Entero 0–2147483647. Si `heap` vino `truncated` con `scannedTo`, repite con `after` = `scannedTo` para seguir el recorrido del heap. Solo afecta a la parte `heap`. | `"after": 120000` |

### Ejemplos

**Rastrear un token en todo:**

```json
{ "pkg": "com.example.app", "text": "eyJhbGciOi" }
```

Devuelve `{ origin, heap, captures, state }`: `origin` = de dónde sale en traza/red; `heap` = coincidencias en el heap vivo (máx. 50); `captures` = capturas guardadas que lo contienen; `state` = campos de estado en vivo que lo contienen.

**Solo en el heap, y continuar si se cortó:**

```json
{ "pkg": "com.example.app", "text": "eyJhbGciOi", "where": "heap", "after": 120000 }
```

### Notas y límites

- `origin` trae `cryptoArg:true` si el valor apareció como ENTRADA (argumento o clave) de una operación crypto hookeada: es pista de que es clave o dato a cifrar, no la salida.
- Una parte que esta versión del Inspector aún no ofrece sale como `{"unavailable": motivo}`, no como error.
- Si el valor está en el heap pero la traza no le atribuye productor, la respuesta trae un `hint`: amplía el `include` de `inspector_launch`.
- Si no sabes en qué campo vive un valor: busca con `where:"heap"` y luego vigila el campo con `inspector_state`.

## `inspector_state` — Estado en vivo

Para qué sirve: vigila el estado de la app mientras corre: qué valor tiene un campo ahora, cuál era el anterior, quién lo cambió y dónde nació un valor. Cubre campos Java, valores devueltos por métodos, contenedores estándar (StateFlow, LiveData, Compose, listas de RecyclerView) y memoria nativa.

| | |
|---|---|
| **Permiso** | Ninguno (solo observa; la app debe estar habilitada y con sesión viva para armar en el momento) |
| **En `--read-only`** | Disponible solo para `current`, `list`, `history`, `search`, `owner`, `value` y `from-view` sin `watch`. `watch`, `watch-native`, `unwatch`, `frameworks` y `from-view` con `watch:true` se rechazan |
| **Relanza o altera la app** | No relanza. Con campos vigilados ART desoptimiza la app (más lenta): quita lo que no uses |

!!! tip
    Antes de usarla lee la receta del tema de ayuda: `inspector_help {"topic":"estado-en-vivo","section":"0"}`, o el [manual completo](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md). Para ver el arranque de la app, vigila ANTES de `inspector_launch`: las vigilancias guardadas se arman antes de `Application.onCreate`.

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | enum | sí | — | Acción a ejecutar; valores permitidos: `current`, `list`, `watch`, `unwatch`, `frameworks`, `owner`, `history`, `search`, `watch-native`, `from-view`, `value`. | `"action": "history"` |
| `session` | `"live"` o entero | no | sesión viva o última guardada | Solo `current`, `history`, `search` y `value`. Entero ≥ 1, ese número como texto o `"live"`. | `"session": 12` |
| `target` | string (1–300) | según acción | — | Texto 1–300. `watch`: `Clase.campo`, `Clase.*` o `Clase.método@return`. `unwatch` e `history`: id de la vigilancia (el de `list`/`current`). `watch-native`: `módulo+0xOFF` o `0xDIRECCIÓN`. | `"target": "com.example.app.Session.token"` |
| `initial` | boolean | no | — | Solo `watch`: emite además el valor actual de las instancias existentes. | `"initial": true` |
| `full` | boolean | no | — | Solo `watch`: ese campo emite el valor completo (hasta 64 KiB, no 4096); léelo con `value`. | `"full": true` |
| `sig` | string (1–300) | no | — | Solo `watch` de `Clase.método@return`: firma JNI (texto 1–300) para desambiguar sobrecargas, p. ej. `(I)Ljava/lang/String;`. | `"sig": "(I)Ljava/lang/String;"` |
| `on` | boolean | según acción | — | Solo `frameworks` (obligatorio ahí): `true` activa los contenedores estándar, `false` los apaga. | `"on": true` |
| `obj` | entero > 0 | según acción | — | Entero ≥ 1. `owner` (obligatorio): número del objeto. `history`: filtra por objeto. | `"obj": 123` |
| `after` | entero ≥ 0 | no | — | Entero 0–2147483647. `history`: el `next` anterior. `search`: el `scannedTo` si `truncated`. | `"after": 0` |
| `limit` | entero 1–4000 | no | — | Entero 1–4000 según la acción. `history`: 1–2000. `search`: 1–500. `value`: bytes por trozo 1–4000 (4000 por defecto). Sin efecto en las demás acciones. | `"limit": 200` |
| `text` | string (1–128) | según acción | — | Solo `search` (obligatorio): texto a buscar, 1–128 caracteres. | `"text": "eyJhbGciOi"` |
| `ci` | boolean | no | — | Solo `search`: no distingue mayúsculas. | `"ci": true` |
| `seq` | entero > 0 | según acción | — | Solo `value` (obligatorio): `seq` (entero 1–2147483647) del evento cuyo valor completo se lee. | `"seq": 1523` |
| `offset` | entero ≥ 0 | no | 0 | Solo `value`: byte inicial del trozo (entero 0–2147483647; por defecto 0). | `"offset": 4000` |
| `len` | entero 1–4096 | según acción | — | Solo `watch-native` (obligatorio ahí): bytes a vigilar, entero 1–4096 (con `hw`, solo 1, 2, 4 u 8 alineados). | `"len": 4` |
| `hw` | boolean | no | — | Solo `watch-native`: watchpoint de hardware, con escritor; excluyente con `poll`. | `"hw": true` |
| `poll` | entero 20–60000 | no | 100 | Solo `watch-native`: sondeo cada N ms, entero 20–60000 (100 por defecto); excluyente con `hw`. | `"poll": 100` |
| `class` | string (1–300) | no | `androidx.recyclerview.widget.RecyclerView` | Solo `from-view`: clase de la vista (texto 1–300). Sin punto se entiende `androidx.recyclerview.widget.<clase>`. Por defecto `androidx.recyclerview.widget.RecyclerView`. | `"class": "androidx.recyclerview.widget.RecyclerView"` |
| `watch` | boolean | no | — | Solo `from-view`: `true` vigila de inmediato los candidatos (no disponible en `--read-only`). | `"watch": true` |

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `watch` | Vigilar un campo, todos los de una clase o lo que devuelve un método | `target` (obligatorio), `initial`, `full`, `sig` |
| `list` | Ver las vigilancias y su estado | — |
| `current` | Valor actual por vigilancia y objeto | `session` |
| `history` | Línea de tiempo de una vigilancia (anterior → nuevo) | `target` (obligatorio), `obj`, `after`, `limit`, `session` |
| `search` | Dónde nació un valor y cuándo cambió | `text` (obligatorio), `ci`, `after`, `limit`, `session` |
| `value` | Leer por trozos el valor completo de un evento | `seq` (obligatorio), `offset`, `limit`, `session` |
| `unwatch` | Quitar una vigilancia | `target` = id (obligatorio) |
| `frameworks` | Encender/apagar StateFlow, LiveData, Compose y listas | `on` (obligatorio) |
| `owner` | Quién retiene un objeto | `obj` (obligatorio) |
| `from-view` | Candidatos a vigilar desde una lista en pantalla | `class`, `watch` |
| `watch-native` | Vigilar memoria de un `.so` | `target`, `len` (obligatorios), `hw` o `poll` |

### Ejemplos

#### `watch` — un campo, desde el arranque

Vigila antes de lanzar para no perder las escrituras tempranas:

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Session.token" }
```

Sin sesión viva responde `applied:"relaunch"` y `status:"guardada (se aplica al relanzar la app)"`. Luego lanza con `inspector_launch`. Con la app ya abierta, `applied:"now"` y `status` `instalada` o `se armará al cargar su clase`. Añade `"initial": true` para emitir el valor actual de las instancias existentes (no hay historia anterior). `"target": "com.example.app.Session.*"` vigila los campos declarados en esa clase (no los heredados).

#### `watch` con `@return` — lo que devuelve un método

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Repo.load@return", "sig": "(I)Ljava/lang/String;" }
```

Cada retorno es un cambio: `value` es lo devuelto, `writer` el llamador real y `obj` la instancia (0 si es estático). Sin mapping, `sig` es obligatoria. Solo lectura: no pone breakpoints ni pausa la app.

#### `watch` con `full` — valores grandes

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Cache.blob", "full": true }
```

El valor completo (hasta 64 KiB) se guarda en el Inspector; léelo con `value`.

#### `list` — qué hay vigilado

```json
{ "pkg": "com.example.app", "action": "list" }
```

Muestra cada vigilancia con `id` y `status` (`guardada` → `instalada`/`se armará al cargar su clase` → `activa` al llegar el primer evento) y `frameworksStatus`.

#### `current` — valor actual

```json
{ "pkg": "com.example.app", "action": "current" }
```

Busca la vigilancia por `id` y lee `objects[]`: `obj`, `value`, `changes`, `writer`, `lastTs`. `value` es siempre el valor actual exacto.

#### `history` — línea de tiempo

```json
{ "pkg": "com.example.app", "action": "history", "target": "com.example.app.Session.token", "limit": 200 }
```

Cada cambio sale como valor anterior → nuevo, con hilo y escritor. Pagina con `after` = `next`; filtra una instancia con `obj`. Por encima de 50 cambios/s por objeto y campo, una fila con `grouped` = N resume los intermedios.

#### `search` — dónde nació un valor

```json
{ "pkg": "com.example.app", "action": "search", "text": "eyJhbGciOi", "ci": true, "limit": 50 }
```

Devuelve `matches`, `first`, `total`, `truncated` y `scannedTo`. Si `truncated` es `true` faltan coincidencias: repite con `after` = `scannedTo` hasta que sea `false`.

#### `value` — leer un valor grande por trozos

```json
{ "pkg": "com.example.app", "action": "value", "seq": 1523, "offset": 0, "limit": 4000 }
```

Devuelve `{total, offset, len, chunk, encoding, more}`. Sigue con `offset` = `offset` + `len` hasta que `more` sea `false`. En texto un trozo no parte caracteres UTF-8, así que `len` puede ser algo menor que `limit`.

#### `frameworks` — StateFlow, LiveData, Compose

```json
{ "pkg": "com.example.app", "action": "frameworks", "on": true }
```

Con la app abierta se aplica al instante; si no, al abrirla. `current` trae luego filas `state.flow`, `state.livedata`, `state.livedata.post`, `state.list` y `state.compose`, una por objeto, con el `writer` = el código de la app que hizo el cambio. Apágalo con `"on": false`.

#### `owner` — quién lo retiene

```json
{ "pkg": "com.example.app", "action": "owner", "obj": 123 }
```

Usa el `obj` de una fila de `current`/`history`. Devuelve quién retiene el objeto (p. ej. el ViewModel). Necesita sesión viva.

#### `from-view` — vigilar lo que se ve en pantalla

```json
{ "pkg": "com.example.app", "action": "from-view", "watch": true }
```

Busca los `RecyclerView` vivos y devuelve `candidates` `{recycler, adapter, field, tipo, size, elemento}` leyendo solo campos del adapter. Con `watch:true` los vigila (y, si es un `ListAdapter`, enciende `frameworks`). Sin `watch`, solo lista candidatos y funciona en solo lectura.

#### `watch-native` — memoria de un `.so`

```json
{ "pkg": "com.example.app", "action": "watch-native", "target": "libapp.so+0x1a2c", "len": 4, "hw": true }
```

`hw:true` da el escritor exacto (`libapp.so+0xOFF`) pero solo para 1, 2, 4 u 8 bytes alineados. Con `"poll": 100` en lugar de `hw` se sondea (hasta 4096 bytes, sin escritor, sin ver escrituras intermedias; la primera lectura es la línea base). `hw` y `poll` se excluyen. El valor sale en hex little-endian (un `uint32` 50 es `32000000`); `history` añade `diff` (`off`, `old`, `new`).

#### `unwatch` — quitar

```json
{ "pkg": "com.example.app", "action": "unwatch", "target": "com.example.app.Session.token" }
```

`target` es el id de la vigilancia (el de `list`/`current`). Hazlo al terminar.

### Cómo leer las respuestas

- `applied`: `now` = armada en la sesión viva; `relaunch` = guardada para el próximo arranque con el Inspector.
- `prev → value`: `prev` es `null` en el primer cambio.
- `writer`: método que hizo el cambio (campo), llamador de la app (contenedor), `lib.so+0xOFF` (nativo `hw`) o vacío (nativo `poll`). Con mapping, un escritor `(ambiguo)` es una lista de candidatos que incluye el real.
- `obj`: etiqueta del objeto; **cambia tras reconectar**, no lo compares entre sesiones.
- `ts`/`lastTs`: milisegundos (epoch).

### Notas y límites

- Máximo **32 vigilancias por app** (y 32 nativas por sesión: los ids nativos no se reutilizan; tras eso, relanza la app).
- Tope de 50 cambios/s por (vigilancia, objeto, campo): lo que sobra se agrupa y se cuenta en `changes`; el valor actual sigue exacto.
- `current`, `history` y `search` leen la base de la sesión: funcionan aunque la app esté muerta (usa `session`). Tienen un plazo de 5 s por llamada; si se vence, la respuesta sale con `truncated:true`.
- `watch-native` con `hw` usa unos 4 watchpoints del CPU (la tabla del agente, de 8 entradas, se comparte con `native_hook` con `hw:true`; ver [hooks nativos](hooks-nativos.md)).
- No se ven las escrituras hechas con `Unsafe`, `VarHandle` o `Atomic*FieldUpdater`, ni el valor inicial del constructor de un contenedor. En apps release, `postValue` puede estar inlineado por R8; `list` → `frameworksStatus` lo indica.
- Errores típicos: "Ya hay 32 vigilancias…" → `unwatch` las que sobren; "el campo X no está declarado en Y" → vigila la clase que lo declara; "Relanza la app para vigilar…" → `inspector_launch`; "…no está disponible en modo solo lectura" → el MCP corre con `--read-only`. La tabla completa está en el [manual de estado en vivo](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md).
- Relacionadas: `inspector_find_value` (incluye la parte `state`), `inspector_capture` ([capturas](capturas.md)) para lo que devuelve un método con pila completa.


---

## `inspector_analysis` — Análisis de una sesión grabada

Para qué sirve: cuando ya tienes una sesión grabada (o la viva) y quieres saber dónde gasta tiempo la app, qué tirones tiene el hilo principal, qué toques hizo el usuario y qué corrió tras cada uno, seguir un objeto o ver las excepciones. Es el equivalente MCP de `ctl profile`, `jank`, `taps`, `tap`, `follow` y `exceptions`.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No: solo lee la sesión |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | `profile` \| `jank` \| `taps` \| `tap` \| `follow` \| `exceptions` | sí | — | Qué análisis hacer (ver «Acciones»). | `"action": "profile"` |
| `session` | `"live"` o id entero > 0 (número o cadena numérica) | no | `"live"` | Sesión a analizar: la viva o la última guardada si no se da. Aplica a todas las acciones. | `"session": 3` |
| `tid` | integer 1–2147483647 | no | todos los hilos | Solo `profile`: limita el perfil a ese hilo (tid > 0). | `"tid": 12345` |
| `top` | integer 1–200 | no | 20 | Solo `profile`: cuántas entradas devolver. | `"top": 50` |
| `appOnly` | boolean | no | `false` | Solo `profile`: `true` deja solo el código de la app (opción `--app`). | `"appOnly": true` |
| `n` | integer 0–2147483647 | sí con `tap` | — | Solo `tap`: índice del toque, empezando en 0; el índice sale de `action: "taps"`. | `"n": 2` |
| `hash` | integer −2147483648–2147483647 | con `follow`, uno de `hash` o `method` | — | Solo `follow`: hash del objeto, **entero decimal**. | `"hash": 1234567` |
| `method` | string (`A-Za-z0-9_.$`, 1–200) | con `follow`, uno de `hash` o `method` | — | Solo `follow`: método cuyo objeto devuelto se sigue; exige `ret: true`. No se combina con `hash`. | `"method": "com.example.app.net.ApiClient.login"` |
| `ret` | boolean | con `method` | — | Solo `follow` con `method`: debe ser `true`. | `"ret": true` |

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `profile` | Dónde gasta tiempo la app. | `session`, `tid`, `top`, `appOnly` |
| `jank` | Árbol de llamadas, tiempos y tirones del hilo principal. | `session` |
| `taps` | Toques y cambios de pantalla, cada toque con su índice. | `session` |
| `tap` | Qué corrió tras el toque `n`. | `session`, `n` |
| `follow` | Sigue un objeto por todas sus apariciones en la sesión. | `session`, y `hash` o `method`+`ret` |
| `exceptions` | Excepciones capturadas en la sesión. | `session` |

### Ejemplos

**Los 20 puntos que más tiempo gastan en la sesión viva:**

```json
{ "pkg": "com.example.app", "action": "profile" }
```

**Solo código de la app, de un hilo, de una sesión guardada:**

```json
{ "pkg": "com.example.app", "action": "profile", "session": 3, "tid": 12345, "top": 50, "appOnly": true }
```

**Ver los toques y qué corrió tras el tercero:**

```json
{ "pkg": "com.example.app", "action": "taps", "session": 3 }
```

```json
{ "pkg": "com.example.app", "action": "tap", "session": 3, "n": 2 }
```

**Seguir el objeto que devuelve un método:**

```json
{ "pkg": "com.example.app", "action": "follow", "session": 3, "method": "com.example.app.net.ApiClient.login", "ret": true }
```

### Notas y límites

- Cada llamada espera hasta 120 s (los cálculos sobre sesiones grandes pueden tardar). Como el resto de respuestas, se recorta a unos 24 KB (`truncated:true`).
- `follow` acepta una sola forma: `hash`, o `method` con `ret: true`. El servidor limita a las primeras apariciones.
- Las excepciones dependen de la opción de captura del lanzamiento; para un resumen general usa [inspector_summary](primeros-pasos.md).
- El id de sesión sale de [inspector_sessions](primeros-pasos.md). Para ver la traza cruda usa [inspector_trace](traza-y-estado.md).
- Equivalentes en la línea de comandos: [`ctl profile`, `jank`, `taps`, `tap`, `follow`, `exceptions`](../cli/ctl-observar.md).
