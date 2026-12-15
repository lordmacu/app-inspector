# ctl: heap Java, capturas y memoria directa

Comandos de `tools\ctl.ps1` para mirar el heap de la VM de la app (histograma, instancias, objetos, retenedores, estáticos, texto), guardar copias de objetos de un método (capturas), listar clases, grabar asignaciones, buscar dex en memoria y lanzar una serie de consultas directas al agente (`mem --steps`).

Conceptos y modelo de handles: [heap Java en el MCP](../mcp/heap-java.md) y [capturas](../mcp/capturas.md). La memoria nativa (`modules`, `native-read`, `native-find`…) está en [ctl-nativo](ctl-nativo.md).

Reglas comunes:

- Todos reenvían la línea a la app Inspector y exigen una **sesión viva** de una app habilitada y lanzada con el agente. Un comando ocupa una conexión hasta 90 s (`alloc` suma su duración). La validación fina (rangos, flags) la hace el servidor: un flag desconocido, repetido o sin valor da error.
- Estos comandos solo observan: no exigen *Permitir llamar* ni *Permitir intervenir* (`capture` copia datos, no cambia la app).
- Un handle sin fijar puede dejar de existir tras un GC (`El objeto ya no existe (GC)`); fíjalo con `pin`.
- El texto libre (patrón de `heap-text`, `--sig` y `--text` de `capture`/`captures`) lo codifica `tools\ctl.ps1` como `%XX` (UTF-8) antes de mandarlo; tú escribes el texto normal. Las clases de arreglo (`[I`, `[Ljava/lang/String;`) también se codifican solas en `heap`, `statics` y `object`.

---

## `ctl heap-histo` — Histograma del heap

Para qué sirve: ver qué clases tienen más objetos y más bytes en el heap.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 heap-histo <pkg> [--top n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"histo"`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--top n` | no | 100 | Cuántas clases devolver. Rango 1 a 5000. | `--top 20` |

### Ejemplos

```powershell
tools\ctl.ps1 heap-histo com.example.app --top 20
```

Sale la lista de clases con su número de objetos y bytes. Sirve para localizar la clase ofuscada que más crece, y seguirla con `heap`.

### Notas y límites
- Pausa el recorrido del heap un instante; la respuesta incluye la pausa.
- Relacionado: `heap`, `alloc`.

---

## `ctl heap` — Instancias de una clase

Para qué sirve: listar las instancias vivas de una clase, con un handle y un resumen de cada una.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 heap <pkg> <Clase> [--max n] [--sub]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_heap_find`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase>` | sí | — | Nombre completo, p. ej. `com.example.app.net.ApiClient`. Arreglos: `[I`, `[Ljava/lang/String;`. | `com.example.app.net.ApiClient` |
| `--max n` | no | 200 | Máximo de instancias. Rango 1 a 1000. | `--max 10` |
| `--sub` | no | apagado | Incluye también las subclases. | `--sub` |

### Ejemplos

```powershell
tools\ctl.ps1 heap com.example.app com.example.app.net.ApiClient --max 10
```

Cada instancia sale con su handle numérico; úsalo en `object`, `referrers` o `pin`.

### Notas y límites
- Si no sabes el nombre (clase ofuscada), búscala con `classes` o con `heap-histo`.

---

## `ctl object` — Abrir un objeto

Para qué sirve: ver los campos de un objeto (o los elementos de un arreglo) por handle o por `Clase@hash`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 object <pkg> <handle\|Clase@hash> [--field i] [--from n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_object`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle\|Clase@hash>` | sí | — | Un handle numérico (> 0), o la clase seguida de `@` y el hash en hexadecimal (1 a 8 dígitos). | `42` o `com.example.app.net.ApiClient@1a2b3c` |
| `--field i` | no | — | Abre el campo número `i` (entero >= 0): el objeto que contiene. | `--field 3` |
| `--from n` | no | 0 | Desde el campo o elemento `n` (paginación de arreglos y listas largas). Entero >= 0. | `--from 20` |

### Ejemplos

```powershell
tools\ctl.ps1 object com.example.app 42
tools\ctl.ps1 object com.example.app 42 --field 3
tools\ctl.ps1 object com.example.app com.example.app.net.ApiClient@1a2b3c
```

### Notas y límites
- Para leer un valor grande (`String`, `byte[]`) sin el recorte de 8 KB existe `read`, pero solo en el CLI de Node (`inspector read`): ver [node](node.md).
- Un handle sin fijar puede caducar tras un GC.

---

## `ctl referrers` — Quién retiene un objeto

Para qué sirve: listar los objetos o raíces que mantienen vivo un objeto (útil para saber quién guarda un token o una sesión).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 referrers <pkg> <handle>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_state`](../mcp/traza-y-estado.md) con `action:"owner"` (quién retiene un objeto) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle>` | sí | — | Handle numérico (> 0). No admite `Clase@hash`. No lleva más opciones. | `42` |

### Ejemplos

```powershell
tools\ctl.ps1 referrers com.example.app 42
```

### Notas y límites
- En `mem --steps` el equivalente es el paso `refs`.

---

## `ctl pin` — Fijar un handle

Para qué sirve: evitar que el GC recolecte un objeto entre una consulta y otra. El agente guarda una referencia global; no cambia la app.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 pin <pkg> <handle>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pin`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle>` | sí | — | Handle numérico (> 0). | `12` |

### Ejemplos

```powershell
tools\ctl.ps1 pin com.example.app 12
```

### Notas y límites
- Tope de **256 fijados por app**; al pasarlo da error claro (suelta alguno con `unpin`).
- Fijar un handle ya fijado no hace nada. Una clase no se fija (no se recolecta mientras la app la use).
- Los fijados se borran al cerrarse la sesión del cliente o con `unpin <pkg> all`.
- `call … --pin` (ver [ctl-intervenir](ctl-intervenir.md)) fija el objeto devuelto al devolverlo.

---

## `ctl unpin` — Soltar un handle fijado

Para qué sirve: liberar un handle fijado con `pin` (o con `call --pin`), o todos a la vez.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 unpin <pkg> <handle\|all>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pin`](../mcp/heap-java.md) con la acción `unpin` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle\|all>` | sí | — | Un handle numérico (> 0) o la palabra `all` para soltar todos. | `12` o `all` |

### Ejemplos

```powershell
tools\ctl.ps1 unpin com.example.app 12
tools\ctl.ps1 unpin com.example.app all
```

---

## `ctl statics` — Campos estáticos de una clase

Para qué sirve: ver los campos `static` de una clase (singletons, configuración, claves guardadas en estáticos).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 statics <pkg> <Clase> [--field i]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"statics"`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase>` | sí | — | Nombre completo de la clase. | `com.example.app.Config` |
| `--field i` | no | — | Abre el campo estático número `i` (entero >= 0). | `--field 2` |

### Ejemplos

```powershell
tools\ctl.ps1 statics com.example.app com.example.app.Config
```

### Notas y límites
- Una clase todavía sin inicializar se informa como tal (sin valores).

---

## `ctl heap-text` — Buscar texto en el heap

Para qué sirve: buscar un texto (o unos bytes) dentro de los `String`, `char[]` y `byte[]` del heap. Es la forma de saber en qué objeto vive un valor que viste en pantalla o en la red.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 heap-text <pkg> <texto> [--ci] [--hex] [--in s,c,b] [--max n] [--after n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_find_value`](../mcp/traza-y-estado.md) con `where: heap` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<texto>` | sí | — | Texto a buscar, hasta 128 caracteres (sin vacío ni caracteres de control). `ctl.ps1` lo codifica `%XX`. | `"token"` |
| `--ci` | no | apagado | Ignora mayúsculas y minúsculas. | `--ci` |
| `--hex` | no | apagado | El patrón son bytes en hexadecimal (pares `0-9a-f`, 1 a 256 bytes; los espacios se ignoran). | `--hex` |
| `--in s,c,b` | no | `s,c,b` | Dónde buscar: `s` = `String`, `c` = `char[]`, `b` = `byte[]`; se pueden combinar con comas. | `--in s,b` |
| `--max n` | no | 100 | Máximo de coincidencias. Rango 1 a 500. | `--max 50` |
| `--after n` | no | 0 | Continúa un recorrido recortado: usa el `scannedTo` de la respuesta anterior. Entero >= 0. | `--after 1048576` |

### Ejemplos

```powershell
tools\ctl.ps1 heap-text com.example.app "token" --ci --in s
tools\ctl.ps1 heap-text com.example.app 6a7b --hex --in b
```

Cada coincidencia trae su handle (para `object`/`referrers`). Si la respuesta trae `truncated: true` y `scannedTo`, repite con `--after <scannedTo>` hasta que `truncated` sea `false`.

### Notas y límites
- El heap se recorre por páginas de unos 8 s; el orden es estable entre pedidos seguidos, pero un GC que mueva objetos puede repetir o saltarse alguno.
- Un texto con caracteres raros se manda bien porque `ctl.ps1` lo codifica; pero si llamas directo a `InspectorCtl` sin el wrapper, debes escribir tú el `%XX`.

---

## `ctl classes` — Listar clases por forma

Para qué sirve: encontrar clases cargadas por lo que implementan, heredan, declaran, retornan o por su nombre; sirve sobre todo con código ofuscado.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 classes <pkg> (--implements <interfaz> \| --assignable-to <clase> \| --returns <retorno JNI> \| --declares <método> \| --annotated <anotación> \| --name-contains <texto> \| --all) [--in-app] [--from n] [--max n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_classes`](../mcp/heap-java.md) |

### Argumentos y opciones

Da **exactamente uno** de los criterios (`--all` cuenta como uno); si no, el servidor responde con la lista de criterios válidos.

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--implements <interfaz>` | uno de los criterios | — | Clases que implementan esa interfaz. | `--implements java.lang.Runnable` |
| `--assignable-to <clase>` | uno de los criterios | — | Clases asignables a una clase o interfaz (subclases transitivas, sin la propia). | `--assignable-to android.app.Activity` |
| `--returns <retorno JNI>` | uno de los criterios | — | Clases con métodos que devuelven ese tipo, p. ej. `[B`. En `ctl.ps1` solo pasa el retorno sin `;` (un tipo objeto como `Ljava/lang/String;` rompe el shell interno; usa el MCP para esos). | `--returns [B` |
| `--declares <método>` | uno de los criterios | — | Clases que declaran ese método: nombre exacto, sin clase (letras, dígitos, `_` y `$`; sin `<init>`). Un método nativo no se arma por breakpoint: se cuenta en `nativeSkipped` (usa `native-hook`). | `--declares sign` |
| `--annotated <tipo>` | uno de los criterios | — | Clases con esa anotación en clase, método, campo o parámetro (subcadena del tipo, p. ej. `retrofit2.http.`). **Exige `--in-app`.** Solo anotaciones con retención RUNTIME. `ctl.ps1` no deja pasar `*`: usa `.` para cualquiera. | `--annotated retrofit2.http.` |
| `--name-contains <texto>` | uno de los criterios | — | Clases cuyo nombre contiene el texto. | `--name-contains Api` |
| `--all` | uno de los criterios | — | Vuelca todas las clases de la app (fuerza `--in-app`). | `--all` |
| `--in-app` | no | apagado | Solo clases del loader de la app (sin el framework). | `--in-app` |
| `--from n` | no | 0 | Desde la clase `n` (paginación). Rango 0 a 1 000 000. | `--from 200` |
| `--max n` | no | 200 | Máximo por página. Rango 1 a 500. | `--max 100` |

### Ejemplos

```powershell
tools\ctl.ps1 classes com.example.app --implements java.lang.Runnable --in-app --max 50
tools\ctl.ps1 classes com.example.app --declares sign --in-app
tools\ctl.ps1 classes com.example.app --returns [B --in-app
```

### Notas y límites
- Sin `--in-app` el resultado incluye el framework y llena la página enseguida.
- `--annotated` usa reflexión: ART resuelve las anotaciones de todas las clases de la app y un valor enum o `Class` puede inicializar ese tipo (corre su `<clinit>`); la respuesta lo avisa en `note`. Las entradas `omitted`, `incomplete` y `error` son avisos y no cuentan en `total`.
- Pasa la clase hallada a `heap`, `methods` o `capture`.

---

## `ctl capture` — Configurar la captura de un método

Para qué sirve: guardar copia de `this`, de los argumentos y del retorno cada vez que se llama un método (también de `java.*` y `android.*`), o configurar capturas por predicado, o borrar todas.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 capture <pkg> <Clase.método> [--sig <firma>] [--depth n] [--rate n] [--no-this] [--no-args] [--no-ret] [--no-stack] [--off]` |
| **Permiso** | Ninguno (solo observa) |
| **Equivalente MCP** | [`inspector_capture`](../mcp/capturas.md) |

Tiene tres formas:

| Forma | Sintaxis |
|---|---|
| Un método | `capture <pkg> <Clase.método> [opciones]` |
| Por predicado | `capture <pkg> (--returns <retorno JNI> \| --declares <método>) --in-app [--arm] [--no-stack] [--from n] [--max n]` |
| Borrar todo | `capture <pkg> --clear` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase.método>` | forma 1 | — | Clase y método separados por el último punto (`com.example.app.net.ApiClient.sign`). | `com.example.app.net.ApiClient.sign` |
| `--sig <firma>` | no | — | Firma JNI para desambiguar sobrecargas, p. ej. `([B)[B`. `ctl.ps1` la codifica `%XX`; máximo 128 caracteres. | `--sig '([B)[B'` |
| `--depth n` | no | 3 | Profundidad de la copia de cada objeto. Rango 1 a 8. | `--depth 2` |
| `--rate n` | no | sin tope | Máximo de capturas por segundo. Rango 1 a 1000; el valor es obligatorio. | `--rate 10` |
| `--no-this` | no | copia `this` | No copia `this`. | `--no-this` |
| `--no-args` | no | copia los argumentos | No copia los argumentos. | `--no-args` |
| `--no-ret` | no | copia el retorno | No copia el retorno. | `--no-ret` |
| `--no-stack` | no | graba la pila | No graba la pila Java de los llamadores. | `--no-stack` |
| `--off` | no | — | Apaga la captura de ese método (se aplica al relanzar). | `--off` |
| `--returns <retorno JNI>` | forma 2 | — | Captura todo método de la app que devuelva ese tipo, p. ej. `[B`. Solo `--returns` o `--declares`, no ambos. | `--returns [B` |
| `--declares <método>` | forma 2 | — | Captura ese nombre de método (exacto, sin clase) en todas las clases de la app que lo declaran. | `--declares sign` |
| `--in-app` | forma 2 | — | Obligatorio en la forma por predicado. | `--in-app` |
| `--arm` | no | apagado | En la forma por predicado: arma los métodos (tope 64, firma exacta). Sin `--arm` es un dry-run que solo lista qué armaría. | `--arm` |
| `--from n` | no | 0 | Dry-run: desde la clase `n`. Rango 0 a 1 000 000. | `--from 100` |
| `--max n` | no | 500 | Dry-run: máximo de clases a examinar. Rango 1 a 500. | `--max 100` |
| `--clear` | forma 3 | — | Vacía las capturas guardadas y la configuración de capturas (va sola, sin más argumentos). Los ganchos vivos siguen hasta relanzar. | `--clear` |

### Ejemplos

```powershell
# Capturar el input y la salida de un hash (la firma se escribe cruda; ctl la codifica)
tools\ctl.ps1 capture com.example.app java.security.MessageDigest.digest --sig '([B)[B' --depth 2

# Predicado: dry-run, y luego armar
tools\ctl.ps1 capture com.example.app --returns [B --in-app
tools\ctl.ps1 capture com.example.app --declares sign --in-app --arm

# Apagar una captura / borrar todas
tools\ctl.ps1 capture com.example.app com.example.app.net.ApiClient.sign --off
tools\ctl.ps1 capture com.example.app --clear
```

La respuesta describe la configuración (`on`, `depth`, `rate`, `applied`: `now` si se armó en caliente o `relaunch` si se aplica al relanzar, `hooks`, `outOfLimit`). Las capturas se leen con `captures`, `capture-get` y `capture-ops`.

### Notas y límites
- **Funciona en clases del framework y se arma en el arranque.** Si configuras la captura **antes** de `app-launch`, queda guardada (`applied: relaunch`) y se arma al inicio de la VM, así que atrapa las primeras llamadas del arranque (por ejemplo el input de un hash que ocurre en `onCreate`). Ver [ctl-lanzar](ctl-lanzar.md).
- Un método nuevo se arma al instante con la app viva; un cambio sobre uno ya armado, o `--off`, se aplica al relanzar. `capture` **reemplaza** la configuración de ese método.
- Cada `byte[]` capturado se topa en 16 KiB en el agente (`totalLen` dice el tamaño real).
- `--returns`/`--declares` exigen `--in-app` y rechazan más de 64 métodos al armar; `--declares` cuenta los nativos en `nativeSkipped`.

---

## `ctl captures` — Listar capturas

Para qué sirve: ver las filas de captura guardadas de una sesión, o buscar texto dentro de ellas.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 captures <pkg> [--session id\|live] [--method m] [--limit n] [--text <t> [--before id] \| --after id]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_capture`](../mcp/capturas.md) con `action: list` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--session id\|live` | no | la viva (o la última guardada) | Sesión a leer: id numérico > 0 o `live`. Sirven también sesiones cerradas. | `--session live` |
| `--method m` | no | todas | Filtra por `Clase.método`, solo el nombre del método, o el nombre de gancho de una fila (`cap.Foo.m_ab12cd`, `capp.…`). Sin coincidencia da 0 filas. | `--method java.security.MessageDigest.digest` |
| `--limit n` | no | 50 | Máximo de filas. Rango 1 a 200. | `--limit 20` |
| `--text <t>` | no | — | Busca ese texto dentro de las capturas (hasta 128 caracteres, `ctl.ps1` lo codifica). Recorre de las más nuevas a las más viejas. | `--text token` |
| `--before id` | no | — | Solo con `--text`: pagina con el `next` de la respuesta anterior (id > 0). | `--before 120` |
| `--after id` | no | 0 | Solo **sin** `--text`: pagina hacia delante con el `next` anterior. No se combina con `--text`. | `--after 50` |

### Ejemplos

```powershell
tools\ctl.ps1 captures com.example.app --method java.security.MessageDigest.digest --limit 5
tools\ctl.ps1 captures com.example.app --text token --limit 20
```

### Notas y límites
- `--before` sin `--text` y `--after` con `--text` dan error explicando qué paginación usar.
- Para abrir una fila completa usa `capture-get`.

---

## `ctl capture-ops` — Operaciones agrupadas de captura

Para qué sirve: agrupar las capturas por operación (típicamente una operación criptográfica: init, update y doFinal de la misma instancia) para reconstruir lo que entró y salió.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 capture-ops <pkg> [--session id\|live] [--method m1,m2] [--after id] [--limit n] [--bytes]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_capture`](../mcp/capturas.md) con `action: ops` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--session id\|live` | no | la viva (o la última guardada) | Sesión a leer. | `--session 3` |
| `--method m1,m2` | no | todos | Uno o varios `Clase.método` separados por coma (máximo 8). | `--method javax.crypto.Mac.doFinal,javax.crypto.Cipher.doFinal` |
| `--after id` | no | 0 | Pagina hacia delante con el `next` de la respuesta anterior. | `--after 50` |
| `--limit n` | no | 20 | Operaciones por página. Rango 1 a 50. | `--limit 10` |
| `--bytes` | no | apagado | Incluye los `byte[]` en base64. | `--bytes` |

### Ejemplos

```powershell
tools\ctl.ps1 capture-ops com.example.app --method javax.crypto.Mac.doFinal --limit 10 --bytes
```

### Notas y límites
- Si la respuesta es muy grande se corta por operaciones; baja `--limit` o pagina con `--after`.
- Detalle de lo que recalcula (HMAC, digest) en [capturas del MCP](../mcp/capturas.md).

---

## `ctl capture-get` — Una captura completa

Para qué sirve: abrir una fila de `captures` con todas sus copias (`this`, argumentos, retorno) y la pila de llamadores.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 capture-get <pkg> <id> [--session id\|live]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_capture`](../mcp/capturas.md) con `action: get` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<id>` | sí | — | Id de la captura (entero > 0), tomado de `captures`. | `17` |
| `--session id\|live` | no | la viva (o la última guardada) | Sesión de la captura. | `--session live` |

### Ejemplos

```powershell
tools\ctl.ps1 capture-get com.example.app 17
```

Cada `byte[]` de una copia sale entero como `{bytes: "<base64>", len, totalLen, truncated}`; en `copies[].step` verás `arg0`, `arg1`, … y el retorno.

---

## `ctl alloc` — Grabar asignaciones

Para qué sirve: grabar qué clases se asignan (y desde qué pila) durante unos segundos, para ver quién genera objetos.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 alloc <pkg> <seg> [--every n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"alloc"`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<seg>` | sí | — | Duración en segundos (entero >= 1); se recorta a 60. | `10` |
| `--every n` | no | 64 | Muestrea 1 de cada `n` asignaciones. Rango 1 a 65536. | `--every 128` |

### Ejemplos

```powershell
tools\ctl.ps1 alloc com.example.app 10 --every 64
```

Sale el total de asignaciones y bytes, las clases más frecuentes y los sitios (pila) donde se asignan.

### Notas y límites
- `ctl.ps1` avisa antes de grabar: mientras dura, la app va unas 3 veces más lenta (máximo 60 s).
- El tiempo de espera del comando es 90 s más la duración pedida.

---

## `ctl class-dump` — Volcar una clase viva (handle del byte[])

Para qué sirve: pedir al agente los bytes (representación DEX, no `.class`) de UNA clase cargada; responde `{handle,total}` y los bytes se leen con `ctl read` por ese handle. Para bajarlos directo al PC usa `inspector_class_dump`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 class-dump <pkg> <firma JNI>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_class_dump`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<firma JNI>` | sí | — | Clase en firma JNI. | `Lcom/foo/Bar;` |

### Ejemplos

```powershell
tools\ctl.ps1 class-dump com.example.app Lcom/foo/Bar;
```

---

## `ctl dex-scan` — Buscar dex en memoria

Para qué sirve: encontrar archivos dex cargados en la memoria del proceso (por ejemplo los descifrados en tiempo de ejecución por un empaquetador): busca la firma `dex` con una cabecera válida.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 dex-scan <pkg> [--all] [--from 0xA] [--to 0xB] [--max n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_dex_dump`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--all` | no | apagado | Incluye regiones además de las habituales. | `--all` |
| `--from 0xA` | no | 0 | Dirección inicial (hexadecimal con `0x`, hasta 16 dígitos). | `--from 0x70000000` |
| `--to 0xB` | no | sin tope | Dirección final; debe ser mayor que `--from` y distinta de 0. | `--to 0x80000000` |
| `--max n` | no | 64 | Máximo de dex a devolver. Rango 1 a 64. | `--max 8` |

### Ejemplos

```powershell
tools\ctl.ps1 dex-scan com.example.app
```

Sale la lista de dex con dirección y tamaño; si hay más, pagina con `nextFrom`.

### Notas y límites
- Para bajar los dex al PC usa `inspector dex-dump <pkg> --out <dir>` del CLI de Node ([node](node.md)).
- Relacionado: [ctl-nativo](ctl-nativo.md) (`modules`, `native-read`).

---

## `ctl mem` — Serie de consultas directas al agente

Para qué sirve: ejecutar una serie de consultas de heap, asignaciones y llamadas **directamente al agente de un pid**, en una sola conexión, desde un archivo de pasos. Los handles de un paso se reutilizan en los siguientes con `@k`, sin pasar por la app Inspector.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 mem <pid> --steps <archivo>` |
| **Permiso** | Ninguno (el paso `call` ejecuta código de la app: úsalo solo con tu permiso explícito en esa app) |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pid>` | sí | — | Pid (número) del proceso con el agente. | `12345` |
| `--steps <archivo>` | sí | — | Archivo de pasos **en el dispositivo** (p. ej. `/data/local/tmp/pasos.txt`). Debe ir como tercer y cuarto argumento: `mem <pid> --steps <archivo>`. | `--steps /data/local/tmp/pasos.txt` |

### Formato del archivo de pasos

- Un paso por línea. Se ignoran las líneas vacías y las que empiezan por `#`.
- Los pasos se numeran desde 1 en el orden en que aparecen (sin contar vacías ni comentarios).
- `@k` es el **primer handle** que devolvió el paso `k`: un `HEAP_OBJECT` (`find`, `open`), el primer retenedor con handle (`refs`) o el objeto devuelto por una llamada (`call`). Si el paso `k` no devolvió ninguno, el paso que lo usa falla con `el paso k no devolvió ningún handle`.
- Opciones con forma `nombre=valor` (`top=`, `max=`, `hash=`, `in=`…); las banderas sin valor (`sub`, `ci`, `hex`, `inherited`, `main`, `static`) van sueltas.
- Cada paso espera su respuesta final hasta 60 s. Antes de nada el agente debe enviar su saludo (HELLO) en 10 s; el agente atiende a **un solo cliente**, así que si otro está conectado falla.
- Una línea inválida imprime `[mem] paso k inválido: <motivo>` y marca el fallo, pero los demás pasos se ejecutan. El comando termina con código 1 si algún paso falla, no responde o la conexión se cierra.

Salida: `[mem] paso k: <línea>` seguido de líneas `[mem] …`, `[methods] …` y `[call] …`. El estado de un paso sale como `[mem] status <n> <texto>` con los textos: 0 ok, 1 ocupado, 2 no soportado, 3 no existe, 4 error de JVMTI, 5 truncado, 6 argumento inválido.

Ejemplo de archivo (`/data/local/tmp/pasos.txt` en el dispositivo):

```text
# buscar la sesión, abrir su campo token y ver quién la retiene
find Lcom/example/app/Session; max=5
open @1 field=token
refs @1 max=10
pin @1
```

```powershell
tools\ctl.ps1 mem 12345 --steps /data/local/tmp/pasos.txt
```

### Pasos

### `histo`

Histograma del heap (como `heap-histo`).

| | |
|---|---|
| **Sintaxis** | `histo [top=N]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `top=N` | 300 | Número de clases a listar (entero). | `top=50` |

- Salida: `[mem] histo pausa=… objetos=… bytes=… clases=…` y una línea por clase.

### `find`

Instancias de una clase (como `heap`).

| | |
|---|---|
| **Sintaxis** | `find <firma> [max=N] [sub] [hash=H]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `<firma>` | obligatorio | La clase en firma JVM, sin `=`. | `Lcom/example/app/Session;` |
| `max=N` | 200 | Máximo de instancias (entero). | `max=5` |
| `sub` | apagado | Incluye subclases (bandera sin valor). | `sub` |
| `hash=H` | todas | Solo la instancia con ese hash de identidad (decimal o `0x…`). | `hash=0x1a2b3c` |

### `text`

Busca texto o bytes en el heap (como `heap-text`).

| | |
|---|---|
| **Sintaxis** | `text "<patrón>" [ci] [hex] [in=s,c,b] [max=N]` |

- El patrón va entre comillas dobles (puede llevar espacios y `=`); sin comillas toma la primera palabra. Aquí se escribe tal cual, **sin** `%XX`. Debe tener de 1 a 256 bytes.

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `"<patrón>"` | obligatorio | Texto a buscar (o bytes en hexadecimal si lleva `hex`). | `"Bearer "` |
| `ci` | apagado | Ignora mayúsculas (bandera sin valor). | `ci` |
| `hex` | apagado | El patrón son bytes en hexadecimal (pares, espacios permitidos). | `hex` |
| `in=s,c,b` | `s,c,b` | Dónde buscar: `s` String, `c` char[], `b` byte[]; se combinan con comas. | `in=s,b` |
| `max=N` | 100 | Máximo de coincidencias (entero). | `max=20` |

### `classes`

Clases que coinciden con una firma.

| | |
|---|---|
| **Sintaxis** | `classes <firma>` |

- `<firma>` es obligatoria (p. ej. `classes Lcom/example/app/Session;`). A diferencia de `ctl classes`, aquí no hay criterios `--implements` ni paginación: es la búsqueda de clases del agente por firma.

### `open`

Abre el objeto que devolvió un paso anterior (como `object`).

| | |
|---|---|
| **Sintaxis** | `open @k [field=i\|nombre] [from=n]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `@k` | obligatorio | Handle devuelto por el paso `k`. | `@1` |
| `field=i\|nombre` | — | Índice del campo, o su **nombre** (se resuelve con la última vista de ese objeto; si no existe el campo, el paso falla). | `field=token` |
| `from=n` | 0 | Desde el campo o elemento `n` (entero >= 0). | `from=20` |

### `refs`

Retenedores de un objeto (como `referrers`).

| | |
|---|---|
| **Sintaxis** | `refs @k [max=N]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `@k` | obligatorio | Handle devuelto por el paso `k`. | `@1` |
| `max=N` | 100 | Máximo de retenedores (entero). | `max=10` |

- Salida: `[mem] refs status=… n=…` y una línea `ref` por retenedor.

### `alloc-start`

Inicia la grabación de asignaciones (como `alloc`).

| | |
|---|---|
| **Sintaxis** | `alloc-start [every=N] [ms=M]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `every=N` | 64 | Muestrea 1 de cada N asignaciones (entero). | `every=128` |
| `ms=M` | 10000 | Duración en milisegundos (entero). | `ms=5000` |

- El resultado (`[mem] alloc …`) llega cuando termina la ventana o con `alloc-stop`; si llega durante un `sleep`, se imprime al terminar la espera.

### `alloc-stop`

Detiene la grabación de asignaciones.

| | |
|---|---|
| **Sintaxis** | `alloc-stop` |

### `pin`

Fija el handle del paso `k` (como `pin`).

| | |
|---|---|
| **Sintaxis** | `pin @k` |

### `unpin`

Suelta un handle fijado, o todos.

| | |
|---|---|
| **Sintaxis** | `unpin @k` o `unpin all` |

### `methods`

Lista los métodos de una clase (como `methods`, ver [ctl-intervenir](ctl-intervenir.md)).

| | |
|---|---|
| **Sintaxis** | `methods <firma> [inherited]` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `<firma>` | obligatorio | La clase en firma JVM. | `Lcom/example/app/Session;` |
| `inherited` | apagado | Incluye los métodos heredados (bandera sin valor). | `inherited` |

- Salida: `[methods] status … n=…` y una línea por método (clase, nombre, firma, modificadores).

### `call`

Llama a un método dentro de la app.

| | |
|---|---|
| **Sintaxis** | `call [main] [static] <clase> <método> <firma> [on=@k] [timeout=ms] [pin=1] <args…>` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `main` | apagado | Ejecuta en el hilo principal (bandera sin valor). | `main` |
| `static` | apagado | Método estático (bandera sin valor). | `static` |
| `<clase>` | obligatorio | Clase del método; va antes que `<método>`. | `com.example.app.Session` |
| `<método>` | obligatorio | Nombre del método. | `getToken` |
| `<firma>` | obligatorio | Firma JNI del método. | `(ILjava/lang/String;)V` |
| `on=@k` | 0 (sin receptor) | El objeto receptor es el handle del paso `k`. | `on=@1` |
| `timeout=ms` | 0 (el del agente) | Plazo de la llamada en milisegundos (entero). | `timeout=5000` |
| `pin=1` | apagado | Fija el objeto devuelto. | `pin=1` |
| `<args…>` | según la firma | Argumentos en orden (ver abajo). | `42 hola` |

- `<args…>`: tantos como parámetros pida la firma, en orden: enteros para `I`/`J`/`B`/`S`, decimales para `F`/`D`, `true`/`false`/`1` para `Z`, un carácter para `C`, texto para `Ljava/lang/String;` (una sola palabra, sin espacios), y `null` o `@k` para el resto de objetos y arreglos. Si el número no cuadra con la firma, el paso es inválido.
- Salida: `[call] status <n> <texto> req=… ms=… handle=… <valor>` con el valor tipado (`INT 5`, `LONG 5`, `"texto"`, `OBJ clase@hash`…). Estados: 0 ok, 1 ocupado, 3 no existe, 6 argumento inválido, 8 tipo incompatible, 9 no permitido, 10 ambigua, 11 lanzó, 12 venció el tiempo.

### `sleep`

Espera mostrando lo que llegue mientras tanto.

| | |
|---|---|
| **Sintaxis** | `sleep <ms>` |

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `<ms>` | obligatorio | Milisegundos a esperar (entero). | `sleep 6000` |

- Útil entre `alloc-start` y la lectura de su resultado.

### Ejemplos

```text
# 1) Instancias de la sesión
find Lcom/example/app/Session; max=3
# 2) Ver el campo "token" del primero
open @1 field=token
# 3) Texto en el heap, sin distinguir mayúsculas
text "Bearer " ci in=s max=20
# 4) Grabar asignaciones 5 s
alloc-start every=64 ms=5000
sleep 6000
```

### Notas y límites
- Documentación de la memoria nativa y de otros flujos con `mem`: [memoria nativa](../mcp/memoria-nativa.md).
- Pasos del mismo estilo para intervenir: `ivs` ([ctl-intervenir](ctl-intervenir.md)).
- `mem` habla con el agente directamente: no necesita que la app Inspector tenga la sesión registrada, pero exige que no haya otro cliente conectado al agente.

---

## `ctl read` — Leer el contenido de un handle

Para qué sirve: lee por trozos el contenido de un objeto del heap por su handle (el texto de un `String`, los bytes de un `byte[]`…), sin recortes de la vista de [`ctl object`](#ctl-object-abrir-un-objeto).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 read <pkg> <handle> [--offset n] [--len n] [--enc text\|hex\|base64]` |
| **Permiso** | Ninguno (sesión viva) |
| **Equivalente MCP** | [`inspector_object`](../mcp/heap-java.md) (`read`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle>` | sí | — | Entero > 0 que dieron `heap`, `heap-text`, `object`… (fíjalo con `pin` si el GC puede llevárselo). | `42` |
| `--offset n` | no | 0 | Posición inicial (entero 0 a 4294967295). | `--offset 4096` |
| `--len n` | no | 4096 | Elementos a leer, 1 a 16384. | `--len 8192` |
| `--enc e` | no | según el tipo del objeto | `text`, `hex` o `base64`. | `--enc hex` |

### Ejemplos

```powershell
tools\ctl.ps1 read com.example.app 42 --len 200
tools\ctl.ps1 read com.example.app 42 --offset 4 --len 8 --enc hex
```

Devuelve `{sessionId, handle, total, offset, len, kind, encoding, chunk, more}`; con `more:true` sigue con `--offset <offset+len>`.

### Notas y límites
- Si la sesión terminó responde «la sesión … terminó: relánzala con app-launch».
- Tiempo máximo: 60 s.
