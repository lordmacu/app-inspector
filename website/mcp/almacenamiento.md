# Almacenamiento de la app: SharedPreferences, archivos y SQLite

Tres herramientas de solo lectura para mirar lo que la app guarda en su data dir: preferencias, archivos sueltos y bases SQLite. El daemon las lee con root, así que la app debe estar **habilitada** en el Inspector. No necesitan *Permitir llamar* ni *Permitir intervenir*, no modifican nada y funcionan con `--read-only`.

Flujo típico:

1. `inspector_prefs` sin `name` para listar los XML de preferencias; luego con `name` para leer uno.
2. `inspector_sqlite` para consultar una base (`databases/…`): primero el esquema, luego filas.
3. `inspector_file` para lo que no encaja en los anteriores (JSON, blobs, un XML cifrado).

!!! warning
    Estos archivos pueden contener secretos (tokens, claves, datos personales). Pide solo el rango o las filas que necesitas.

## `inspector_prefs` — SharedPreferences de la app

Para qué sirve: ver las preferencias que guarda la app (`shared_prefs/`), ya parseadas, sin bajar el XML a mano.

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `name` | string | no | — | Archivo de `shared_prefs`, con o sin `.xml`. Solo letras, dígitos, `_`, `.` y `-` (1–200). Sin él, lista los archivos. | `"name": "main_prefs"` |

### Ejemplos

**Listar los archivos de preferencias:**

```json
{ "pkg": "com.example.app" }
```

Devuelve `{"files":[...]}` con los XML de `shared_prefs/`.

**Leer uno:**

```json
{ "pkg": "com.example.app", "name": "main_prefs" }
```

Devuelve `{name, values:{clave: valor}}`: cadenas, números y booleanos tal cual; los `set` salen como arreglo.

### Notas y límites

- Un archivo que no es XML (por ejemplo un blob cifrado con nombre `.xml`, como EncryptedSharedPreferences) devuelve `{name, kind:"binario", bytes, hexPreview}` con los primeros 64 B en hex. Léelo entero con [`inspector_file`](#inspector_file-leer-un-archivo-del-data-dir-de-la-app).
- El daemon lee hasta 2 MiB por archivo de preferencias. Un XML con DOCTYPE/ENTITY se rechaza.
- Un nombre con caracteres fuera del patrón da error de validación.

## `inspector_file` — Leer un archivo del data dir de la app

Para qué sirve: leer bytes de cualquier archivo dentro del data dir de la app (`files/`, `databases/`, `shared_prefs/`…), por rangos, como texto, hex o base64.

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `path` | string (1–300) | sí | — | Ruta relativa al data dir, p. ej. `files/config.json`. | `"path": "files/config.json"` |
| `offset` | entero ≥ 0 | no | 0 | Byte desde el que leer. | `"offset": 4096` |
| `len` | entero 1–15360 | no | 4096 | Bytes a leer. Máximo real según `enc`: 10240 con `hex`, 15360 con `base64`, 4000 con `text`. | `"len": 64` |
| `enc` | string | no | `text` | `text` (UTF-8), `hex` o `base64`. | `"enc": "hex"` |

### Ejemplos

**Leer un JSON de configuración:**

```json
{ "pkg": "com.example.app", "path": "files/config.json" }
```

**Ver la cabecera de una base de datos en hex:**

```json
{ "pkg": "com.example.app", "path": "databases/app.db", "enc": "hex", "len": 64 }
```

Devuelve el tamaño del archivo (`total`) y `len`. Para seguir leyendo, repite con `offset` igual al `offset` anterior más `len`.

### Notas y límites

- **Rutas permitidas:** solo dentro de `/data/data/<pkg>/`. Se rechazan `..`, rutas absolutas fuera del data dir, bytes NUL y symlinks que salgan (se compara la ruta real). Se aceptan también rutas absolutas con el prefijo del propio data dir.
- **Tamaño:** si `len` pasa del tope de su `enc`, da error y dice el máximo; pide el resto con `offset`. Los topes existen para que la respuesta quepa en ~24 KB.
- En `text`, con `len` ≥ 4, un trozo no parte caracteres UTF-8.
- Para consultar una base SQLite usa [`inspector_sqlite`](#inspector_sqlite-consultar-una-bd-sqlite-de-la-app), no leas el binario a mano.

## `inspector_sqlite` — Consultar una BD SQLite de la app

Para qué sirve: correr SQL de solo lectura sobre una base de la app (por ejemplo ver el esquema o las últimas filas de una tabla) sin sacar el archivo del dispositivo.

| | |
|---|---|
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `db` | string (1–300) | sí | — | Ruta relativa al data dir, p. ej. `databases/app.db`. | `"db": "databases/app.db"` |
| `query` | string (1–1000) | sí | — | SQL de solo lectura (hasta 1000 caracteres). | `"query": "SELECT * FROM users LIMIT 20"` |
| `maxRows` | entero 1–1000 | no | 100 | Máximo de filas a devolver. | `"maxRows": 20` |

### Ejemplos

**Ver el esquema:**

```json
{ "pkg": "com.example.app", "db": "databases/app.db", "query": "SELECT name,sql FROM sqlite_master WHERE type='table'" }
```

**Leer filas de una tabla:**

```json
{ "pkg": "com.example.app", "db": "databases/app.db", "query": "SELECT * FROM users LIMIT 20", "maxRows": 20 }
```

Devuelve `{columns, rows, rowCount, truncated}`. Los BLOB salen como `{blob: longitud, hex: primeros 16 B}`.

### Notas y límites

- **Cómo se ejecuta:** en el dispositivo, con el motor SQLite de Android (el daemon corre con el framework). **No** se baja la base al PC y **no** hace falta el binario `sqlite3` en el dispositivo: la herramienta no lo usa, así que funciona aunque el teléfono no lo tenga.
- **Solo lectura:** el daemon copia la base y su `-wal` a un temporal privado (solo legible por el dueño, root) y consulta la **copia**. La base de la app no se toca ni se crean `-shm`/`-wal` en su carpeta, y se ven también las escrituras aún no volcadas al WAL. Una escritura en `query` da error (`PRAGMA query_only`). Los temporales se borran al terminar.
- **Tamaño:** una base mayor de 256 MiB da error. La copia es de mejor esfuerzo: si la app escribe a la vez, un `-wal` a medio escribir se descarta.
- **Filas y celdas:** `maxRows` por defecto 100, máximo 1000; `truncated: true` indica que había más. El texto de una celda se recorta a 2000 caracteres (con `…`). Si aun así la respuesta pasa de ~24 KB, el MCP deja el mayor prefijo de filas que cabe y marca `truncated`.
- **Ruta:** `db` sigue las mismas reglas de ruta que [`inspector_file`](#inspector_file-leer-un-archivo-del-data-dir-de-la-app) (dentro del data dir, sin `..`).
- Un SQL inválido devuelve el error de SQLite. La consulta tiene un tiempo máximo de 20 s.
- Para ver el SQL que la app ejecuta en vivo mira los eventos en [traza-y-estado.md](traza-y-estado.md).
