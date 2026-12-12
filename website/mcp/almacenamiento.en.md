# App storage: SharedPreferences, files and SQLite

Three read-only tools to look at what the app stores in its data dir: preferences, loose files and SQLite databases. The daemon reads them with root, so the app must be **enabled** in the Inspector. They do not need *Allow call* or *Allow intervene* (in the app: «Permitir llamar» / «Permitir intervenir»), they modify nothing and they work with `--read-only`.

Typical flow:

1. `inspector_prefs` without `name` to list the preference XMLs; then with `name` to read one.
2. `inspector_sqlite` to query a database (`databases/…`): first the schema, then rows.
3. `inspector_file` for whatever does not fit the above (JSON, blobs, an encrypted XML).

!!! warning
    These files may contain secrets (tokens, keys, personal data). Request only the range or rows you need.

## `inspector_prefs` — The app's SharedPreferences

What it is for: viewing the preferences the app stores (`shared_prefs/`), already parsed, without pulling the XML by hand.

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `name` | string | no | — | A `shared_prefs` file, with or without `.xml`. Only letters, digits, `_`, `.` and `-` (1–200). Without it, lists the files. | `"name": "main_prefs"` |

### Examples

**List the preference files:**

```json
{ "pkg": "com.example.app" }
```

Returns `{"files":[...]}` with the XMLs in `shared_prefs/`.

**Read one:**

```json
{ "pkg": "com.example.app", "name": "main_prefs" }
```

Returns `{name, values:{key: value}}`: strings, numbers and booleans as they are; `set` values come out as an array.

### Notes and limits

- A file that is not XML (for example an encrypted blob named `.xml`, such as EncryptedSharedPreferences) returns `{name, kind:"binario", bytes, hexPreview}` with the first 64 B in hex. Read it whole with `inspector_file`.
- The daemon reads up to 2 MiB per preferences file. An XML with DOCTYPE/ENTITY is rejected.
- A name with characters outside the pattern returns a validation error.

## `inspector_file` — Read a file from the app's data dir

What it is for: reading bytes from any file inside the app's data dir (`files/`, `databases/`, `shared_prefs/`…), by ranges, as text, hex or base64.

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `path` | string (1–300) | yes | — | Path relative to the data dir, e.g. `files/config.json`. | `"path": "files/config.json"` |
| `offset` | integer ≥ 0 | no | 0 | Byte to start reading from. | `"offset": 4096` |
| `len` | integer 1–15360 | no | 4096 | Bytes to read. Actual maximum depends on `enc`: 10240 with `hex`, 15360 with `base64`, 4000 with `text`. | `"len": 64` |
| `enc` | string | no | `text` | `text` (UTF-8), `hex` or `base64`. | `"enc": "hex"` |

### Examples

**Read a configuration JSON:**

```json
{ "pkg": "com.example.app", "path": "files/config.json" }
```

**View a database header in hex:**

```json
{ "pkg": "com.example.app", "path": "databases/app.db", "enc": "hex", "len": 64 }
```

Returns the file size (`total`) and `len`. To keep reading, repeat with `offset` equal to the previous `offset` plus `len`.

### Notes and limits

- **Allowed paths:** only inside `/data/data/<pkg>/`. `..`, absolute paths outside the data dir, NUL bytes and symlinks that escape are rejected (the real path is compared). Absolute paths with the data dir's own prefix are also accepted.
- **Size:** if `len` exceeds the cap for its `enc`, it returns an error and states the maximum; request the rest with `offset`. The caps exist so the response fits in ~24 KB.
- In `text`, with `len` ≥ 4, a chunk does not split UTF-8 characters.
- To query a SQLite database use `inspector_sqlite`; do not read the binary by hand.

## `inspector_sqlite` — Query an app's SQLite DB

What it is for: running read-only SQL on one of the app's databases (for example to see the schema or the latest rows of a table) without pulling the file off the device.

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `db` | string (1–300) | yes | — | Path relative to the data dir, e.g. `databases/app.db`. | `"db": "databases/app.db"` |
| `query` | string (1–1000) | yes | — | Read-only SQL (up to 1000 characters). | `"query": "SELECT * FROM users LIMIT 20"` |
| `maxRows` | integer 1–1000 | no | 100 | Maximum rows to return. | `"maxRows": 20` |

### Examples

**See the schema:**

```json
{ "pkg": "com.example.app", "db": "databases/app.db", "query": "SELECT name,sql FROM sqlite_master WHERE type='table'" }
```

**Read rows from a table:**

```json
{ "pkg": "com.example.app", "db": "databases/app.db", "query": "SELECT * FROM users LIMIT 20", "maxRows": 20 }
```

Returns `{columns, rows, rowCount, truncated}`. BLOBs come out as `{blob: length, hex: first 16 B}`.

### Notes and limits

- **How it runs:** on the device, with Android's SQLite engine (the daemon runs with the framework). The database is **not** pulled to the PC and the `sqlite3` binary is **not** needed on the device: the tool does not use it, so it works even if the phone does not have it.
- **Read-only:** the daemon copies the database and its `-wal` to a private temporary file (readable only by the owner, root) and queries the **copy**. The app's database is not touched and no `-shm`/`-wal` files are created in its folder, and writes not yet flushed to the WAL are visible too. A write in `query` returns an error (`PRAGMA query_only`). The temporary files are deleted when done.
- **Size:** a database larger than 256 MiB returns an error. The copy is best-effort: if the app writes at the same time, a half-written `-wal` is discarded.
- **Rows and cells:** `maxRows` defaults to 100, maximum 1000; `truncated: true` means there were more. A cell's text is cut to 2000 characters (with `…`). If the response still exceeds ~24 KB, the MCP keeps the largest prefix of rows that fits and marks `truncated`.
- **Path:** `db` follows the same path rules as `inspector_file` (inside the data dir, no `..`).
- Invalid SQL returns SQLite's error. The query has a maximum time of 20 s.
- To see the SQL the app runs live, look at the events in [traza-y-estado.md](traza-y-estado.md).
