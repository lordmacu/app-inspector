# Native memory: modules, reading, search, crypto and dumps

These tools look at the native memory (C/C++, `.so`) of the app's process: the native equivalent of what the heap does for Java. All of them are **read-only** and ask for no permission. They are used to locate libraries, read structures, search for bytes or text, find crypto without symbols and download whole regions to the PC.

Common concepts:

- **Addresses.** There are two forms: `module` + `offset` (e.g. `libfoo.so` + `0x1a2c`, relative to the module's base) or an absolute address `0xADDR`. Addresses are always in hexadecimal with the `0x` prefix. If two modules share a name, pass a partial path with `/` (`conscrypt/lib64/libcrypto.so`) or use `0xADDR`.
- **`pid`.** Without `pid`, the agent's process is read (a live session is required). With `pid`, **another process of the app** (e.g. a child fork) is read via root, **without agent or session**; it is enough for the app to be enabled. The pid comes from `inspector_modules` with `procs:true`.
- **Caps.** `inspector_native_read` reads 1..4096 bytes per call in the MCP (the CLI `native-read` allows up to 64 KiB). For large regions use `inspector_native_dump`.
- **Pagination.** `inspector_modules` with `regions:true` paginates with `from` = `nextFrom`. `inspector_native_find` paginates with `after` = `scannedTo`.

Typical flow:

1. `inspector_modules` → base and size of the library (and `procs:true` for the pid).
2. `inspector_native_read` / `inspector_native_find` → read or search.
3. `inspector_native_crypto_scan` → locate the crypto; then hook it with [hooks-nativos](hooks-nativos.md) or [hwbp](hwbp.md).
4. `inspector_native_dump` → download a large region to the PC for offline analysis.

Supporting manuals: [native memory](https://github.com/lordmacu/app-inspector/blob/main/docs/memoria-nativa.md), [CLI reference](https://github.com/lordmacu/app-inspector/blob/main/docs/cli-referencia.md) and [native BoringSSL/Go networking](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md).

## `inspector_modules` — Loaded native modules

What it is for: lists the `.so` files loaded in the process with their base and size, to resolve `module+offset`. It also lists the app's processes (to get a `pid`) and the memory regions of a process (to narrow searches and dumps).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `pid` | integer 1..4194304 | no | — | Pid of another process of the app; read via root without agent or session. Mutually exclusive with `procs`. | `"pid": 12345` |
| `procs` | boolean | no | — | Lists the app's processes (`{pid, ppid, name, main}`) instead of modules. | `"procs": true` |
| `regions` | boolean | no | — | With `pid`: lists the memory regions `{address, size, perms, label}` (includes anonymous heap). Requires `pid`; mutually exclusive with `procs`. | `"regions": true` |
| `all` | boolean | no | — | With `regions`: includes all regions, not just the writable ones. | `"all": true` |
| `from` | string `0xADDR` | no | — | With `regions`: start address; resume with the response's `nextFrom`. | `"from": "0x7a00000000"` |
| `to` | string `0xADDR` | no | — | With `regions`: end address (exclusive). | `"to": "0x7b00000000"` |

### Examples

**List the process's modules:**

```json
{ "pkg": "com.example.app" }
```

Returns the modules `{name, base, size, path}`. Use `base` to compute absolute addresses.

**Get the pid of a child process:**

```json
{ "pkg": "com.example.app", "procs": true }
```

Returns the processes `{pid, ppid, name, main}`.

**Memory regions of that process:**

```json
{ "pkg": "com.example.app", "pid": 12345, "regions": true, "all": true, "from": "0x7a00000000" }
```

Each region carries `address`, `size`, `perms` and `label` (path or `[anon:…]`).

### Notes and limits

- `all`, `from` and `to` are only valid with `regions`; `regions` requires `pid`. Otherwise the tool responds with a usage error.
- By default `regions` lists only the writable regions. If the response comes back `truncated`, repeat with `from` = `nextFrom` (the manual states a cap of 200 regions per call).
- A `.so` that loads on demand does not show up until the app uses it.
- Next step: `inspector_native_read`, `inspector_native_find` or `inspector_native_dump`.

## `inspector_native_read` — Read native memory

What it is for: you read raw bytes of native memory to see a structure, a constant or data embedded in a library.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `length` | integer 1..4096 | yes | — | Bytes to read. Hex and ascii must fit in the 24 KB response. | `"length": 64` |
| `address` | string `0xADDR` | no* | — | Absolute address. Mutually exclusive with `module`/`offset`. | `"address": "0x7f12345000"` |
| `module` | string | no* | — | Module name (`libfoo.so`) or partial path with `/` to disambiguate. Goes together with `offset`. | `"module": "libfoo.so"` |
| `offset` | string `0xOFF` | no* | — | Hex offset within the module. | `"offset": "0x1a2c"` |
| `pid` | integer 1..4194304 | no | — | Reads another process of the app via root, without agent or session. | `"pid": 12345` |

\* Give `address`, **or** `module` and `offset`. Any other combination gives a usage error.

### Examples

**Read 64 bytes at an offset of a module:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so", "offset": "0x1a2c", "length": 64 }
```

Returns `{address, module, hex, ascii}`; `module` indicates which `module+offset` the read landed on.

**Read at an absolute address of another process:**

```json
{ "pkg": "com.example.app", "address": "0x7f12345000", "length": 256, "pid": 12345 }
```

### Notes and limits

- It only reads if the **whole** range falls in a mapped, readable region; otherwise it returns an error and reads nothing.
- The MCP cap is 4096 bytes per call. For more, use several reads or `inspector_native_dump`.
- With an agent (no `pid`) the query uses the memory thread: if another memory query is in progress it may answer "busy".
- To see the usable value of a secret that is obfuscated at rest, read the buffer already decrypted at runtime (locate it with `inspector_native_find`) or hook the primitive with [hooks-nativos](hooks-nativos.md).

## `inspector_native_find` — Search bytes/text in native memory

What it is for: searches for a pattern (hex or text) in the readable regions of native memory, e.g. a key, a string or a header, and gives you the address of each match.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `pattern` | string (1..600 characters) | yes | — | Hex (with or without `0x`) or, with `text:true`, text. | `"pattern": "deadbeef"` |
| `text` | boolean | no | — | The pattern is UTF-8 text (max. 128 characters). | `"text": true` |
| `module` | string | no | — | Restricts to the given `.so` (much faster). Accepts a partial path with `/`. | `"module": "libfoo.so"` |
| `max` | integer 1..200 | no | 100 in the CLI (see notes) | Maximum number of matches. | `"max": 50` |
| `from` | string `0xADDR` | no | — | Scans only `[from, to)`. | `"from": "0x7a00000000"` |
| `to` | string `0xADDR` | no | — | End address (exclusive). | `"to": "0x7b00000000"` |
| `after` | string `0xADDR` | no | — | Resume: pass the `scannedTo` of the previous response. | `"after": "0x7a40000000"` |
| `pid` | integer 1..4194304 | no | — | Searches in another process of the app via root, without agent or session. | `"pid": 12345` |

### Examples

**Search for text inside a library:**

```json
{ "pkg": "com.example.app", "pattern": "api_key", "text": true, "module": "libfoo.so" }
```

**Search for bytes in a bounded region:**

```json
{ "pkg": "com.example.app", "pattern": "deadbeef", "from": "0x7a00000000", "to": "0x7b00000000", "max": 20 }
```

**Continue after a truncation:**

```json
{ "pkg": "com.example.app", "pattern": "deadbeef", "after": "0x7a40000000" }
```

Pass the previous response's `scannedTo` in `after`.

### Notes and limits

- Returns `{truncated, scannedBytes, scannedTo, hits:[{module, address, patternOffset, hex, ascii}]}`, with about 16 B of context on each side.
- Limits per call: pattern of 1 to 256 B, 512 MiB scanned, 15 s and `max` matches. If any is reached, `truncated:true`: repeat with `after` = `scannedTo`. This is how you reach high anonymous memory (dex in RAM, Go rodata).
- To bound the range use `inspector_modules` (modules or `regions:true`). If the map changes between calls, pagination is best-effort.
- Other transient copies of the pattern (receive buffers) may show up as matches.
- The default value of `max` is not listed in the MCP's schema; the CLI manual gives 100.
- With `pid` usage is the same: it searches in another process without a session.

## `inspector_native_crypto_scan` — Locate crypto by its constants

What it is for: finds where a library's cryptography is (even stripped or obfuscated) by searching for the characteristic constants of SHA-256, SHA-1, SHA-512, MD5 and AES. It is the first step to reach the function that encrypts or signs.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `module` | string | no | — | `.so` to restrict to (recommended; without it, it scans all memory). | `"module": "libfoo.so"` |
| `pid` | integer 1..4194304 | no | — | Another process of the app, via root. **Required with `watch`.** | `"pid": 12345` |
| `max` | integer 1..50 | no | 4 | Maximum matches per pattern. | `"max": 4` |
| `watch` | boolean | no | — | After locating, arms an `rw`+follow watchpoint on the first table found. Needs `pid`. | `"watch": true` |
| `count` | integer 1..64 | no | 8 | With `watch`: accesses to collect. | `"count": 8` |
| `timeoutMs` | integer 1..600000 | no | 60000 | With `watch`: maximum wait in ms. | `"timeoutMs": 60000` |

### Examples

**Scan a module:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so" }
```

Returns `{found:[{algo, module, address, patternOffset}]}`. If there is nothing, `found` comes back empty with a note (hardware crypto, non-standard, or out of range?).

**Locate and watch the function in one step:**

```json
{ "pkg": "com.example.app", "module": "libfoo.so", "pid": 12345, "watch": true, "count": 8, "timeoutMs": 60000 }
```

Besides `found`, it returns `armed:{algo, address, token}`. While you exercise the app (login, sync…), poll with `inspector_native_hwbp_poll {token}` ([hwbp](hwbp.md)): the `pc` of each sample is the crypto function and the registers carry its context.

### Notes and limits

- Constants searched: K table and initial state of SHA-256/SHA-1/SHA-512, T table of MD5, S-box and Rcon of AES. It composes `inspector_native_find` for each one.
- Total cap of ~45 s: if it is not enough, it returns what was found plus `incomplete:[algos not scanned]` and a hint. Narrow with `module` (or `pid`) and repeat.
- The function that uses the table is nearby: hook it with `inspector_native_hook` ([hooks-nativos](hooks-nativos.md)) or `inspector_native_hwbp` ([hwbp](hwbp.md)).
- With `watch`, the crypto must run during the window; otherwise there will be no samples.

## `inspector_native_dump` — Dump a native memory region to the PC

What it is for: downloads a large region (a mapped `.so`, a thread's stack, an anonymous heap) in one go to a file on the PC, for emulation or offline analysis. It avoids dozens of `inspector_native_read` calls.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `pid` | integer 1..4194304 | yes | — | Process pid (`inspector_modules` with `procs:true` lists it). | `"pid": 12345` |
| `address` | string `0xADDR` | yes | — | Absolute start address (module base + offset). | `"address": "0x721c78c000"` |
| `length` | integer 1..536870912 | yes | — | Bytes to dump. | `"length": 411784` |
| `out` | string | yes | — | `.bin` file on the PC, path relative to the current directory. | `"out": "libfoo.bin"` |

### Examples

**Dump a whole module:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x721c78c000", "length": 411784, "out": "libfoo.bin" }
```

Take `address` and `length` from `base` and `size` in `inspector_modules`. Returns `{pcFile, bytes}`.

### Notes and limits

- Best-effort dump: if the range crosses an unmapped area, it cuts there and `bytes` will be less than `length`.
- Cap of 512 MiB. `out` is a relative path and an existing file is not overwritten.
- It can take a while on large regions. It works via root, without agent or session (that is why it requires `pid`).
- For anonymous regions (heap, stack) get `address` and `size` from `inspector_modules` with `regions:true`.
