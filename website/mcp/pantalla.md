# Pantalla e interacción: vistas, capturas, toques y texto

Estas herramientas te dejan ver lo que la app muestra y, con permiso, manejarla. Observar (`inspector_screen`, `inspector_ui_tree`, `inspector_screenshot`) no exige permisos especiales. Actuar (`inspector_tap`, `inspector_swipe`, `inspector_input`) exige *Permitir intervenir* en esa app y no existe con `--read-only`. Dependen del servicio de accesibilidad del Inspector y de que la app esté en pantalla.

Flujo típico:

1. `inspector_screen` para saber en qué pantalla estás.
2. `inspector_ui_tree` para obtener los nodos (`id`, `viewId`, `text`, `bounds`, `clickable`).
3. `inspector_tap` / `inspector_swipe` / `inspector_input` sobre un nodo por `view` o `id`.
4. `inspector_ui_tree` o `inspector_screenshot` para comprobar el resultado.

!!! tip "Encadenar ui_tree y tap"
    Toca por `view` (el `viewId` del árbol) o por `id` (el id del nodo), no por coordenadas: es más fiable. El `id` solo vale para el árbol que acabas de pedir; `inspector_tap` toma un árbol nuevo, así que si la pantalla cambió el mismo `id` puede ser otro nodo. Prefiere `view` si el nodo lo tiene y comprueba el nodo devuelto.

## `inspector_screen` — Pantalla actual

Para qué sirve: saber qué pantalla o actividad tiene la app ahora, con los spans recientes y los toques.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |

### Ejemplos

**Ver la pantalla actual:**

```json
{ "pkg": "com.example.app" }
```

Obtienes la pantalla/actividad actual, los spans recientes y los toques.

### Notas y límites

- Necesita el servicio de accesibilidad del Inspector activo y la app en pantalla.
- Para los nodos de la vista usa `inspector_ui_tree`.

## `inspector_ui_tree` — Árbol de vistas

Para qué sirve: obtener el árbol de vistas accesible de la app, con el tamaño de pantalla, para decidir qué tocar o leer qué texto se muestra.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `maxNodes` | entero 1–5000 | no | sin tope propio (lo que quepa en ~24 KB) | Baja el máximo de nodos devueltos. | `"maxNodes": 50` |

### Ejemplos

**Árbol completo (lo que quepa):**

```json
{ "pkg": "com.example.app" }
```

Cada nodo trae `cls`, `viewId`, `text`, `bounds`, `clickable` y su id; la respuesta incluye `screenW` y `screenH`.

**Solo los primeros 50 nodos:**

```json
{ "pkg": "com.example.app", "maxNodes": 50 }
```

### Notas y límites

- Los nodos vienen en orden del árbol, los menos profundos primero. Si no caben en ~24 KB se recorta y sale `truncated:true`.
- Los `bounds` y `screenW`/`screenH` sirven para `inspector_tap` y `inspector_swipe`.

## `inspector_screenshot` — Captura de pantalla (PNG)

Para qué sirve: guardar una captura PNG de la app en pantalla como archivo de tu PC.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `path` | string (1–500) | no | un archivo temporal | Ruta relativa al directorio actual donde guardar el PNG. No pisa archivos existentes. | `"path": "pantalla.png"` |
| `base64` | booleano | no | `false` | Además, incluye el PNG en base64 en la respuesta. | `"base64": true` |

### Ejemplos

**Guardar una captura:**

```json
{ "pkg": "com.example.app", "path": "pantalla.png" }
```

Devuelve `{path, bytes, screenW, screenH}`.

**Con base64 (solo PNG pequeños):**

```json
{ "pkg": "com.example.app", "base64": true }
```

### Notas y límites

- Necesita una sesión grabando (por ejemplo, `inspector_launch {trace:true}`, ver [primeros-pasos.md](primeros-pasos.md)): reutiliza la captura del panel.
- `base64:true` solo sirve si el PNG pesa 15360 bytes o menos; si pesa más da error y el archivo queda guardado.

## `inspector_tap` — Tocar una vista

Para qué sirve: tocar el centro de un nodo del árbol, o mantenerlo pulsado.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: actúa sobre la UI |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | uno de `view` o `id` | — | `viewId` del nodo: completo (`com.example.app:id/login`) o solo `login`. | `"view": "btn_login"` |
| `id` | entero ≥ 0 | uno de `view` o `id` | — | Id del nodo en `inspector_ui_tree`. | `"id": 14` |
| `longPress` | booleano | no | `false` | Mantiene el toque ~600 ms (menú contextual, arrastrar). | `"longPress": true` |

### Ejemplos

**Tocar por viewId:**

```json
{ "pkg": "com.example.app", "view": "btn_login" }
```

Devuelve el nodo tocado `{id, viewId, cls, x, y, longPress}`. Comprueba que es el que esperabas.

**Tocar por id del árbol:**

```json
{ "pkg": "com.example.app", "id": 14 }
```

**Pulsación larga:**

```json
{ "pkg": "com.example.app", "view": "message_item", "longPress": true }
```

### Notas y límites

- Sin *Permitir intervenir*, responde `isError`: enciéndelo con `inspector_permission` (ver [primeros-pasos.md](primeros-pasos.md)).
- Si la pantalla cambió, el mismo `id` puede apuntar a otro nodo; prefiere `view`.

## `inspector_swipe` — Deslizar / hacer scroll

Para qué sirve: deslizar el dedo para hacer scroll en una lista o hacer un gesto, por accesibilidad.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: actúa sobre la UI |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | modo por nodo | — | `viewId` del nodo a deslizar. | `"view": "recycler"` |
| `id` | entero ≥ 0 | modo por nodo | — | Id del nodo de `inspector_ui_tree` (alternativa a `view`). | `"id": 7` |
| `dir` | `up` \| `down` \| `left` \| `right` | modo por nodo | — | Dirección del dedo. Para bajar por una lista, el dedo va `up`. | `"dir": "up"` |
| `frac` | número 0.05–1 | no | 0.6 | Fracción del nodo que recorre el dedo. | `"frac": 0.3` |
| `fromX` | entero ≥ 0 | modo por coordenadas | — | X inicial en píxeles. | `"fromX": 540` |
| `fromY` | entero ≥ 0 | modo por coordenadas | — | Y inicial en píxeles. | `"fromY": 1600` |
| `toX` | entero ≥ 0 | modo por coordenadas | — | X final en píxeles. | `"toX": 540` |
| `toY` | entero ≥ 0 | modo por coordenadas | — | Y final en píxeles. | `"toY": 600` |
| `durMs` | entero 50–5000 | no | 300 | Duración del gesto en ms; más lento es más controlado y con menos inercia. | `"durMs": 800` |

### Acciones

Hay dos formas de llamar:

- **Por nodo:** `view` o `id`, más `dir` y opcional `frac`.
- **Por coordenadas:** `fromX`, `fromY`, `toX`, `toY` (píxeles; `screenW`/`screenH` salen de `inspector_ui_tree`).

### Ejemplos

**Bajar por una lista:**

```json
{ "pkg": "com.example.app", "view": "recycler", "dir": "up" }
```

Devuelve `{swiped:{from, to, durMs, ...}}`.

**Scroll corto y lento:**

```json
{ "pkg": "com.example.app", "id": 7, "dir": "up", "frac": 0.3, "durMs": 800 }
```

**Por coordenadas:**

```json
{ "pkg": "com.example.app", "fromX": 540, "fromY": 1600, "toX": 540, "toY": 600, "durMs": 400 }
```

### Notas y límites

- `dir` es la dirección del dedo, no del contenido.
- Sin *Permitir intervenir* responde `isError`.

## `inspector_input` — Escribir texto o teclas

Para qué sirve: escribir texto en un campo y/o pulsar una tecla de sistema.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: actúa sobre la UI |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | no | el campo con foco de entrada | `viewId` del campo donde escribir. | `"view": "search_input"` |
| `text` | string (1–300 caracteres) | no | — | Texto a poner en el campo. | `"text": "hola"` |
| `key` | enum | no | — | `back`, `home`, `recents`, `notifications` o `enter`. | `"key": "enter"` |

Indica `text` y/o `key`.

### Ejemplos

**Escribir en un campo:**

```json
{ "pkg": "com.example.app", "view": "search_input", "text": "hola" }
```

**Confirmar con enter:**

```json
{ "pkg": "com.example.app", "key": "enter" }
```

**Volver atrás:**

```json
{ "pkg": "com.example.app", "key": "back" }
```

### Notas y límites

- Sin `view`, el texto va al campo que tiene el foco de entrada.
- Para enfocar un campo antes, usa `inspector_tap`.
- Sin *Permitir intervenir* responde `isError`.
