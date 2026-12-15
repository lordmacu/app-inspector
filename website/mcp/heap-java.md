# Heap Java: instancias, objetos, clases y volcado de dex

Estas herramientas miran el heap y las clases Java de una app viva, sin ejecutar su código (salvo el caso señalado de `annotated`). Sirven para encontrar objetos, abrirlos, leer sus campos, listar métodos y descubrir clases ofuscadas por su forma. Todas exigen una **sesión viva** de la app (relánzala con `inspector_launch` si hace falta; ver [primeros pasos](primeros-pasos.md)).

## Modelo de handles

Cuando una herramienta devuelve un objeto del heap, le asigna un **handle**: un número (`12`, también escrito `#12`) o una referencia `Clase@hash`. Los parámetros `ref` y `target` aceptan ambas formas.

- Un handle **sin fijar puede caducar**: tras un GC, leerlo da `ya no existe (GC)`. Fíjalo con `inspector_pin` si lo vas a usar en varias llamadas.
- `inspector_pin` mantiene vivos hasta 256 objetos de la app por app. Suéltalos al terminar; se sueltan solos al cerrar la sesión.
- Una clase no necesita fijarse.
- Algunas acciones (`inspector_object` con `read`) exigen un handle **numérico**, no `Clase@hash`.

Flujo típico:

1. `inspector_heap_find` (o `inspector_classes` si no sabes ni el nombre de la clase) → handles.
2. `inspector_object` para ver sus campos; `inspector_get` para leer un valor concreto; `inspector_methods` para ver qué se puede llamar.
3. `inspector_pin` si el handle debe sobrevivir.
4. `inspector_call` (ver [llamar e intervenir](llamar-e-intervenir.md)) para ejecutar un método sobre ese objeto.

---

## `inspector_heap_find` — Instancias en el heap

Para qué sirve: buscar instancias vivas de una clase en el heap. Devuelve handles y un resumen de cada una. Es el punto de partida del flujo.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `class` | string | sí | — | Nombre completo de la clase (mínimo 1 carácter). | `"class": "com.example.app.net.ApiClient"` |
| `max` | entero | no | 50 | Máximo de instancias a devolver (1 a 1000). | `"max": 100` |

### Ejemplos

**Buscar el cliente de red:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient" }
```

Obtienes los handles de las instancias vivas. Usa uno en `inspector_object`.

**Muchas instancias de una clase pequeña:**

```json
{ "pkg": "com.example.app", "class": "java.lang.String", "max": 1000 }
```

### Notas y límites

- Las clases de arreglo se escriben como `[I` o `[Ljava/lang/String;`.
- Si no sabes el nombre de la clase (ofuscada), búscala con `inspector_classes`.
- Para buscar un valor concreto en el heap, mira `inspector_find_value` en [traza y estado](traza-y-estado.md).
- La respuesta se recorta a ~24 KB.

---

## `inspector_object` — Inspeccionar un objeto

Para qué sirve: abrir un objeto del heap (ver sus campos) o leer por rangos un valor grande (`String`, `byte[]`, `char[]`, arreglos primitivos) sin el recorte habitual. Con `out` vuelca el valor entero a un archivo del PC.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `ref` | string | sí | — | Handle (`n` o `#n`) o `Clase@hash`. Con `action: "read"` debe ser numérico. | `"ref": "#12"` |
| `field` | entero | no | — | `fields`: índice (≥ 0) del campo a abrir. | `"field": 3` |
| `action` | `fields` \| `read` | no | `fields` | `fields` muestra los campos; `read` lee el valor grande por rangos. | `"action": "read"` |
| `offset` | entero | no | 0 | `read`: byte inicial (0 a 2147483647). | `"offset": 4096` |
| `len` | entero | no | 4096 | `read`: bytes por trozo (1 a 15360). Máximo efectivo: 10240 con `hex`, 15360 con `base64`, 4000 con `text` o sin `enc`. Pasarte da error de uso. | `"len": 4096` |
| `enc` | `text` \| `hex` \| `base64` | no | `text` para `String`/`char[]`; `hex` para bytes y arreglos | `read`: cómo se presenta el trozo. | `"enc": "hex"` |
| `out` | string | no | — | `read`: ruta de un archivo del PC donde volcar TODO el valor; no devuelve los bytes. | `"out": "dumps/payload.bin"` |

### Acciones

| Acción | Para qué | Parámetros que usa |
|---|---|---|
| `fields` (por defecto) | Mostrar los campos de un objeto. | `ref`, `field` |
| `read` | Leer un valor grande por rangos, sin recorte. | `ref` (numérico), `offset`, `len`, `enc`, `out` |

### Ejemplos

**Ver los campos de un objeto:**

```json
{ "pkg": "com.example.app", "ref": "#12" }
```

**Abrir el campo 3 (por ejemplo, otro objeto anidado):**

```json
{ "pkg": "com.example.app", "ref": "#12", "field": 3 }
```

**Leer un `byte[]` grande en hexadecimal, por trozos:**

```json
{ "pkg": "com.example.app", "ref": "#40", "action": "read", "offset": 0, "len": 4096, "enc": "hex" }
```

La respuesta trae `{total, offset, len, kind, encoding, chunk, more}`. Sigue con `offset` = `offset` + `len` hasta `more: false`. En `text`, con `len` ≥ 4, un trozo no parte caracteres y su `len` puede ser algo menor que el pedido.

**Volcar un payload completo a un archivo:**

```json
{ "pkg": "com.example.app", "ref": "#40", "action": "read", "out": "dumps/payload.bin" }
```

Devuelve `{path, total, sha256}` sin los bytes. Útil para ciphertext/plaintext grandes.

### Notas y límites

- Un handle sin fijar puede dar `ya no existe (GC)`: fíjalo con `inspector_pin`.
- `read` solo acepta handles numéricos; con `Clase@hash` da error de uso.
- La ruta de `out` es del PC, relativa al directorio actual, y no pisa archivos existentes (según el manual del MCP).
- Los campos de otros objetos traen su propio handle: encadena `inspector_object` para navegar.

---

## `inspector_get` — Leer un valor

Para qué sirve: leer un valor concreto (un campo estático, un handle) y obtener su tipo, valor y un handle si es un objeto. No ejecuta código de la app.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `target` | string | sí | — | Objetivo: `Clase.campo`, `#n` o `Clase@hash` (alfabeto `#A-Za-z0-9_.$@`, hasta 500 caracteres). | `"target": "com.example.app.Config.BASE_URL"` |

### Ejemplos

**Leer un campo estático:**

```json
{ "pkg": "com.example.app", "target": "com.example.app.Config.BASE_URL" }
```

**Leer un handle:**

```json
{ "pkg": "com.example.app", "target": "#12" }
```

Devuelve `{type, value, handle}`.

### Notas y límites

- Solo lectura: no invoca getters. Para ejecutar métodos usa `inspector_call` ([llamar e intervenir](llamar-e-intervenir.md)).
- Para ver todos los campos de un objeto usa `inspector_object`.

---

## `inspector_methods` — Métodos de una clase

Para qué sirve: listar los métodos de una clase para saber qué nombre y firma usar antes de llamarlos o capturarlos.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `class` | string | sí | — | Nombre completo de la clase. | `"class": "com.example.app.net.ApiClient"` |
| `inherited` | booleano | no | `false` | Si es `true`, incluye los métodos heredados. | `"inherited": true` |

### Ejemplos

**Métodos propios de la clase:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient" }
```

**Incluyendo heredados:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient", "inherited": true }
```

Cada método viene como `{name, sig, static, real}`; `sig` es la firma JNI, que necesitas para elegir una sobrecarga.

### Notas y límites

- En apps ofuscadas los nombres pueden ser `a`, `b`… pero `sig` y la clase siguen siendo válidas para `inspector_call` y `inspector_capture`.
- Para ver métodos de varias clases a la vez, usa `inspector_classes`.

---

## `inspector_classes` — Listar clases por interfaz o forma

Para qué sirve: enumerar clases **cargadas** (incluidas las ofuscadas) por su forma: qué interfaz implementan, qué retorno tienen sus métodos, qué anotaciones llevan, etc. Sirve para **nombrar** al firmador ofuscado y luego capturarlo o llamarlo.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

Da **exactamente uno** de los filtros `implements`, `returns`, `assignableTo`, `declares`, `annotated`, `nameContains` o `all`; con más de uno (o ninguno) responde error de uso.

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `implements` | string | filtro | — | Interfaz con puntos (`okhttp3.Interceptor`), 1 a 200 caracteres. Resuelve también por sufijo si el shading la reubicó. | `"implements": "okhttp3.Interceptor"` |
| `returns` | string | filtro | — | Retorno JNI de un método armable: `[B` (`byte[]`), `Ljava/lang/String;`… (1 a 64 caracteres). | `"returns": "[B"` |
| `assignableTo` | string | filtro | — | Clase o interfaz con puntos (`android.app.Activity`): lista las cargadas asignables a ella (subclases transitivas), sin la propia. Resuelve por sufijo. | `"assignableTo": "android.app.Activity"` |
| `declares` | string | filtro | — | Nombre exacto de método, sin clase ni `.` (letras, dígitos, `_`, `$`; 1 a 128). Devuelve las clases de la app que lo declaran. | `"declares": "sign"` |
| `annotated` | string | filtro | — | Subcadena del nombre del TIPO de anotación (`retrofit2.http.`, `SerializedName`) o `*` para cualquiera. **Exige `inApp: true`.** | `"annotated": "retrofit2.http."` |
| `nameContains` | string | filtro | — | Subcadena del nombre de clase con puntos (`Result`, `com.module.net`), 1 a 200 caracteres. | `"nameContains": "Result"` |
| `all` | booleano | filtro | `false` | Vuelca TODAS las clases del classloader de la app con sus métodos, sin filtro (fuerza `inApp`). | `"all": true` |
| `inApp` | booleano | no | `false` | Limita al classloader de la app: excluye el framework, incluye código reubicado por shading. Recomendado en apps ofuscadas. | `"inApp": true` |
| `from` | entero | no | 0 | Índice desde donde paginar (0 a 1000000); usa el `scannedTo` de la respuesta anterior. | `"from": 500` |
| `max` | entero | no | 100 | Máximo de clases por página (1 a 500). | `"max": 100` |

### Los filtros, uno a uno

**`implements`: quién implementa una interfaz.** Encuentra los interceptores de OkHttp aunque estén ofuscados.

```json
{ "pkg": "com.example.app", "implements": "okhttp3.Interceptor", "inApp": true }
```

**`returns`: qué clases tienen métodos que devuelven cierto tipo.** `[B` es `byte[]`; típico para firmadores y cifradores.

```json
{ "pkg": "com.example.app", "returns": "[B", "inApp": true }
```

**`assignableTo`: subclases (transitivas) de una clase o interfaz.** Sin incluir la propia.

```json
{ "pkg": "com.example.app", "assignableTo": "android.app.Activity", "inApp": true }
```

**`declares`: qué clases declaran un método con ese nombre exacto.** Útil porque R8 repite nombres cortos entre paquetes. Incluye métodos sin argumentos; excluye `<init>` y nativos. Si hay nativos con ese nombre, la respuesta trae `nativeSkipped` (no se arman por breakpoint: usa `inspector_native_hook`, ver [hooks nativos](hooks-nativos.md)).

```json
{ "pkg": "com.example.app", "declares": "sign" }
```

**`annotated`: clases con una anotación.** Mira clase, método, campo y parámetro por reflexión (solo anotaciones con retención RUNTIME). Devuelve por clase `annotations:[{member, kind, text}]` y en `methods` los métodos anotados, que puedes pasar a `inspector_capture`. Las entradas `kind` `omitted`, `incomplete` o `error` son avisos, no coincidencias, y no cuentan en `total`.

```json
{ "pkg": "com.example.app", "annotated": "retrofit2.http.", "inApp": true }
```

!!! warning
    `annotated` no es lectura pura: ART resuelve los valores de las anotaciones de todas las clases de la app, así que un valor enum o `Class` inicializa ese tipo y ejecuta su `<clinit>` (código de la app). La respuesta lo avisa en `note`.

**`nameContains`: por fragmento del nombre.** Trabaja sobre toda la VM y **no** exige `inApp`, así ve clases de classloaders hijos (dex descifrados en memoria) que `inApp` descartaría. Auto-recorta el ruido excluyendo prefijos de framework y librerías grandes (`java.`, `android.`, `androidx.`, `com.google.`, `kotlin.`, `anet.`, `com.alibaba.`, `miui.`, `org.`…). Sirve para hallar la superficie de endpoints y modelos (`*Result`, `*Req`) en apps empaquetadas.

```json
{ "pkg": "com.example.app", "nameContains": "Result" }
```

**`all`: todas las clases de la app.** Para apps empaquetadas donde las clases reales solo existen tras descifrar. Pagina con `from` = `scannedTo` hasta `truncated: false`.

```json
{ "pkg": "com.example.app", "all": true, "max": 500 }
```

**Paginar con `from`:**

```json
{ "pkg": "com.example.app", "all": true, "max": 500, "from": 500 }
```

(usa el `scannedTo` devuelto, no un número a ojo).

### Respuesta

Devuelve `{total, truncated, scannedTo, classes:[{class, super, interfaces, methods:[{name, sig}]}]}`, con la firma JNI real y el descriptor completo de cada método (para fijar sobrecargas al capturar).

### Notas y límites

- En modo `all`, `total` solo cuenta hasta el corte de la página, y las páginas **no son una instantánea**: justo tras arrancar puede salir vacío; mientras la app aún carga clases, deduplica por clase y repite la pasada completa hasta que no aparezcan clases nuevas.
- Con anti-tamper de arranque, usa `nameContains` con la app ya asentada (abierta un rato), no recién lanzada: durante el arranque el anti-tamper puede cortar la conexión del agente.
- La llamada tiene un plazo de 40 s.
- Siguientes pasos: `inspector_methods` para detallar una clase, `inspector_capture` ([capturas](capturas.md)) para observarla.

---

## `inspector_pin` — Fijar o soltar un handle

Para qué sirve: evitar que el GC recolecte un handle entre llamadas (o soltarlo después), para poder abrirlo o llamarlo más tarde.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | No cambia su comportamiento, pero **mantiene vivos** hasta 256 objetos (puede aumentar su memoria) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | `pin` \| `unpin` | sí | — | Fijar o soltar. | `"action": "pin"` |
| `ref` | string | sí | — | Handle (`n` o `#n`); con `unpin` también `all` para soltar todos. | `"ref": "#12"` |

### Ejemplos

**Fijar un handle:**

```json
{ "pkg": "com.example.app", "action": "pin", "ref": "#12" }
```

**Soltar todos al terminar:**

```json
{ "pkg": "com.example.app", "action": "unpin", "ref": "all" }
```

### Notas y límites

- Tope: 256 fijados por app; al pasarlo da error claro (suelta alguno con `unpin`).
- Fijar un handle ya fijado no hace nada. Los fijados se sueltan solos al cerrar la sesión del cliente.
- `inspector_call` con `pin: true` fija el objeto devuelto al devolverlo.

---

## `inspector_class_dump` — Volcar UNA clase viva al PC

Para qué sirve: bajar los bytes de una sola clase ya cargada, por nombre (aunque esté ofuscada o venga de un dex descifrado en memoria), sin pescar el dex entero. La salida es la **representación DEX** de la clase (se abre con jadx/baksmali), no un `.class` de JVM. Requiere la clase ya cargada, un dispositivo con root y un agente al que JVMTI conceda retransformar clases; las clases no modificables fallan.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `class` | string | sí | — | Nombre de la clase con puntos (internas con `$`). | `"class": "com.foo.Bar"` |
| `format` | string | no | `dex` | `dex`: representación dex vía RetransformClasses (exige runtime debuggable). `listing`: texto legible (super, interfaces, campos, métodos y bytecode dalvik desensamblado) vía GetBytecodes; funciona en teléfono físico de producción; sin constant pool los const-string salen como índice; guarda `<Clase>.txt`. | `"format": "listing"` |
| `outDir` | string | sí | — | Directorio del PC (relativo, sin `..`) donde se guarda `<Clase>.dex`; no pisa archivos. | `"outDir": "dex-out"` |

### Ejemplos

```json
{ "pkg": "com.example.app", "class": "com.foo.Bar", "outDir": "dex-out" }
```

Devuelve `{path, total, sha256}` sin los bytes.

---

## `inspector_decompile` — Decompilar un .dex ya bajado

Para qué sirve: corre `baksmali` (smali con nombres resueltos, no crashea) o `jadx` (Java, best-effort) sobre un `.dex` que ya está en el PC (el de `inspector_dex_dump` o `inspector_class_dump` con `format: dex`) y deja la salida en `outDir`. No toca el dispositivo. La herramienta se busca en `INSPECTOR_BAKSMALI` / `INSPECTOR_JADX` (un `.jar` se ejecuta con `java -jar`) o en `PATH`; si falta, error: «no encontré baksmali: instalalo y ponelo en PATH, o apuntá INSPECTOR_BAKSMALI al .jar». Si no hay baksmali en env/PATH/caché, se auto-extrae el fat-jar bundleado del APK del inspector instalado (vía adb) la primera vez.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `dex` | string | sí | — | Ruta relativa (sin `..`) de un `.dex` existente en el PC. | `"dex": "dex-out/dex-0x7f000000.dex"` |
| `outDir` | string | sí | — | Directorio relativo del PC donde se escribe la salida (se crea). | `"outDir": "dex-out/smali"` |
| `tool` | string | no | `baksmali` | `baksmali` o `jadx`. | `"tool": "jadx"` |

### Ejemplos

```json
{ "dex": "dex-out/dex-0x7f000000.dex", "outDir": "dex-out/smali" }
```

Devuelve `{outDir, tool, ok, files}`. Timeout de 120 s; si la herramienta sale con error, se devuelve su stderr recortado.

**baksmali viene bundleado:** el fat-jar ejecutable de baksmali (construido de source) viaja como asset del APK del inspector; por eso el auto-extract funciona offline y sin instalar nada tras instalar la app. Para actualizarlo/reconstruirlo: cloná `github.com/google/smali`, corré `./gradlew :baksmali:fatJar`, copiá el `baksmali-*-fat.jar` resultante a `app/src/main/assets/` y recompilá el APK. jadx NO viene bundleado (es más pesado): para `tool: jadx` instalalo y ponelo en PATH o apuntá `INSPECTOR_JADX`.

---

## `inspector_dex_dump` — Volcar dex en memoria al PC

Para qué sirve: cuando un packer descifra el código en memoria, busca esos archivos dex (incluidos los anónimos y los de `InMemoryDexClassLoader`) y los baja al PC para abrirlos con jadx.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `outDir` | string | sí, salvo con `list` | — | Directorio del PC (relativo, sin `..`) donde guardar `dex-<dirección>.dex`. | `"outDir": "dex-out"` |
| `list` | booleano | no | `false` | Solo lista los dex hallados, sin descargarlos (no necesita `outDir`). | `"list": true` |
| `all` | booleano | no | `false` | Incluye regiones respaldadas por archivos del sistema/APK (`/system`, `/apex`, `*.apk`, `*.oat`…): duplicados del disco. | `"all": true` |
| `from` | string | no | — | Dirección inicial `0xADDR` (hasta 16 dígitos hex). | `"from": "0x70000000"` |
| `to` | string | no | — | Dirección final, exclusiva, `0xADDR`. | `"to": "0x80000000"` |

### Ejemplos

**Listar sin descargar:**

```json
{ "pkg": "com.example.app", "list": true }
```

**Bajar todos los dex a una carpeta:**

```json
{ "pkg": "com.example.app", "outDir": "dex-out" }
```

Devuelve `{files:[{path, address, size, version, checksumOk, sha256, region}], skipped, truncated}` sin los bytes.

**Acotar a un rango de memoria:**

```json
{ "pkg": "com.example.app", "outDir": "dex-out", "from": "0x70000000", "to": "0x80000000" }
```

### Notas y límites

- Topes por llamada: 64 dex y 256 MiB (`truncated: true`). Lento en procesos grandes: corta a 512 MiB / 15 s por página.
- Los dex de `InMemoryDexClassLoader` se **capturan en el instante de la carga** (con la app lanzada con traza, por el hook `dex.load`): el agente retiene una copia de los bytes nada más entrar el constructor, así que los rescatas aunque el packer libere el `ByteBuffer` o le borre la cabecera justo después de definir las clases. La copia retenida está acotada (32 dex / 256 MiB, libera la más vieja). Lánzalo con traza y relanza la app si cambiaste de agente.
- No pisa archivos: los existentes van a `skipped`. Si la memoria cambió entre el escaneo y la lectura, el archivo se borra (`skipped` con `changed: true`). Los `cdex` se informan pero no se bajan.
- `outDir` es relativo al directorio actual.
- Aviso: un dex puede contener secretos (claves, URLs, tokens). Trátalo como sensible.
- Complemento: con `inspector_classes` + `all`/`nameContains` ves las clases cargadas sin bajar el dex.


---

## `inspector_heap_stats` — Estadísticas del heap (histograma, estáticos, asignaciones)

Para qué sirve: ver el heap en conjunto en vez de objeto a objeto: qué clases ocupan más (histograma), qué valen los campos estáticos de una clase y qué se asigna durante unos segundos. Equivale a `ctl heap-histo`, `statics` y `alloc`.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | `histo` y `statics`: No. `alloc`: no cambia su estado, pero la app va ~3 veces más lenta mientras graba |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | `histo` \| `statics` \| `alloc` | sí | — | `histo` = histograma de clases; `statics` = campos estáticos de una clase; `alloc` = grabar asignaciones unos segundos. | `"action": "histo"` |
| `top` | integer 1–5000 | no | 100 | Solo `histo`: cuántas clases devolver. | `"top": 200` |
| `class` | string | sí con `statics` | — | Solo `statics`: nombre completo de la clase. | `"class": "com.example.app.Config"` |
| `field` | integer 0–2147483647 | no | — | Solo `statics`: índice de un campo (el de la lista) para verlo entero. | `"field": 2` |
| `seconds` | integer 1–60 | sí con `alloc` | — | Solo `alloc`: segundos a grabar. | `"seconds": 10` |
| `every` | integer 1–65536 | no | 64 | Solo `alloc`: muestrea 1 de cada N asignaciones (1 = todas, más lento). | `"every": 64` |

### Ejemplos

**Las 100 clases con más instancias:**

```json
{ "pkg": "com.example.app", "action": "histo" }
```

**Campos estáticos de una clase, y uno de ellos entero:**

```json
{ "pkg": "com.example.app", "action": "statics", "class": "com.example.app.Config" }
```

```json
{ "pkg": "com.example.app", "action": "statics", "class": "com.example.app.Config", "field": 2 }
```

**Grabar 10 segundos de asignaciones:**

```json
{ "pkg": "com.example.app", "action": "alloc", "seconds": 10, "every": 64 }
```

### Notas y límites

- `alloc` bloquea la llamada `seconds` segundos más un margen (plazo de 90 s + `seconds`); mientras graba, la app va unas 3 veces más lenta. Pide `seconds` pequeño y no lo uses en medio de una medición de tiempos. Si pides más de 60 s el servidor lo recorta a 60; esta herramienta ya lo rechaza.
- Los nombres de clase se muestran desofuscados si subiste el `mapping.txt` con [inspector_mapping](primeros-pasos.md).
- Con el histograma, sigue con [inspector_heap_find](heap-java.md) para obtener instancias concretas y con [inspector_object](heap-java.md) para abrirlas.
- Respuesta recortada a unos 24 KB (`truncated:true`).
- Equivalentes en la línea de comandos: [`ctl heap-histo`, `statics`, `alloc`](../cli/ctl-memoria.md).
