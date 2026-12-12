# Trace, events, value search and live state

These six tools observe what an app does while it runs: which methods execute and with what data (trace), which system events it emits (network, UI, logs, crypto…), where a specific value comes from, and how the app's state changes (fields, containers and native memory). None of them requires *Allow call* or *Allow intervene* (called «Permitir llamar» and «Permitir intervenir» in the app); the app only needs to be enabled.

Typical flow:

1. `inspector_launch` with `trace:true` (see [getting started](primeros-pasos.md)).
2. `inspector_trace` or `inspector_events` to see what happens; `inspector_methods_live` to discover methods by tapping around the app.
3. `inspector_find_value` to trace a value (token, key, id) back to its origin.
4. `inspector_state` to watch the field and see who writes to it.

!!! note
    Common `session` parameter: a numeric id (from `inspector_sessions`) or `"live"`. If you omit it, the live session is used or, if there is none, the last saved one. All responses are truncated to about 24 KB (`truncated: true`).

## `inspector_trace` — Method trace

What it is for: reads a session's method trace: which method was called, on which thread, with which arguments and what it returned. Use it to find out what the app runs when you tap something, or to find the method that produces a value.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `session` | `"live"` or integer | no | live session or last saved | Session to query: integer ≥ 1 (id from `inspector_sessions`), that same number as text, or `"live"`. | `"session": "live"` |
| `limit` | integer 1–2000 | no | 200 | Events per page. | `"limit": 500` |
| `after` | integer ≥ 0 | no | — | Returns only events with a later `seq` (integer 0–2147483647); use the `next` from the previous response. | `"after": 1840` |
| `include` | list of strings (max 8) | no | — | Package/class prefixes to include (alphabet `A-Za-z0-9_.$`, up to 200 characters each). | `"include": ["com.example.app."]` |
| `sinceSeconds` | integer 0–86400 | no | — | Only the last N seconds. | `"sinceSeconds": 30` |
| `method` | string (1–512) | no | — | Searches methods by text (substring, case-insensitive) in `class.method`, real or obfuscated. The response adds `methods:[{method,sig}]` and the rows carry `sig`. | `"method": "ApiClient.sign"` |
| `regex` | boolean | no | `false` | If `true`, `method` is a regular expression (unanchored: add `^`/`$`). | `"regex": true` |

### Examples

**The last 30 seconds of the app's own classes:**

```json
{ "pkg": "com.example.app", "include": ["com.example.app."], "sinceSeconds": 30 }
```

Each row carries `seq`, `ts`, thread, `kind`, depth, method, arguments, return value and `threw`. The response includes `next` and `truncated`.

**Continue with the next page (`next` → `after` pagination):**

```json
{ "pkg": "com.example.app", "include": ["com.example.app."], "limit": 500, "after": 1840 }
```

Pass the `next` from the previous response as `after`. Repeat until there are no more events.

**Find who calls a signing method (with regex):**

```json
{ "pkg": "com.example.app", "method": "^com\\.example\\.app\\.net\\.ApiClient\\.(sign|auth)", "regex": true }
```

The response adds `methods` with the full signature of each match, which tells overloads apart. To paginate, keep the same `method` and use `after` = `next`.

### Notes and limits

- Requires launching with trace (`inspector_launch {trace:true}`). Without trace there are no events.
- **The main (UI) thread is not traced by default**: tracing it overloads the app and can trigger an ANR. If you need it, launch with `main:true`. Details in [trace without the main thread](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md).
- The response is truncated to 24 KB: if `truncated` is `true`, request the next page with `after` = `next`.
- With a mapping loaded after recording, the `methods` signature comes out obfuscated.
- To turn trace on/off or change filters without relaunching, use `inspector_trace_set`.

## `inspector_trace_set` — Trace on/off + live filters

What it is for: turns the trace of a live session on or off and sets class-prefix filters, without relaunching. It is key in packed or anti-tamper apps, where leaving the trace on deoptimizes ART and can bring the app down: turn it on, tap something, turn it off.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available, but only `on:false` (turning on or setting filters is rejected) |
| **Restarts or alters the app** | Does not relaunch; changes what the agent traces (fire-and-forget) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `on` | boolean | no | — | `true` turns the trace on (METHOD_ENTRY), `false` turns it off; if absent, the on/off state is left untouched. | `"on": true` |
| `include` | list of strings (max 32) | no | — | Class prefixes to INCLUDE, e.g. `com.example.app.`. | `"include": ["com.example.app."]` |
| `exclude` | list of strings (max 32) | no | — | Class prefixes to EXCLUDE, e.g. `io.reactivex.`. | `"exclude": ["io.reactivex."]` |

You must pass at least one of `on`, `include` or `exclude`.

### Examples

**Turn the trace on only for the app's own classes:**

```json
{ "pkg": "com.example.app", "on": true, "include": ["com.example.app."] }
```

**Turn the trace off after the test:**

```json
{ "pkg": "com.example.app", "on": false }
```

### Notes and limits

- Returns what was sent (`{pkg, on?, include, exclude, sent}`); it does not confirm that the agent applied it.
- Only acts on a LIVE session.
- The methods seen are read with `inspector_methods_live` or `inspector_trace`.

## `inspector_methods_live` — Methods seen live

What it is for: gives a deduplicated feed of the distinct methods executed in the live session, without class or arguments. It is useful for discovering the obfuscated method that does something: you read, tap the app, and read only what is new.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `after` | integer ≥ 0 | no | 0 (from the start) | Cursor: integer 0–9007199254740991, the `next` from the previous call; 0 or absent = from the start. | `"after": 4120` |
| `limit` | integer 1–500 | no | — | Integer 1–500; maximum methods per call (no default of its own: the server sets it). | `"limit": 100` |

### Examples

**First read (baseline):**

```json
{ "pkg": "com.example.app" }
```

Returns `{sessionId, live, next, methods:[{class, name, sig}]}`.

**Tap something in the app and see only what is new:**

```json
{ "pkg": "com.example.app", "after": 4120 }
```

The methods that show up are the ones triggered by your action. If the live session has no methods yet, the response carries a `hint`.

### Notes and limits

- Needs trace on (`inspector_launch {trace:true}`, or `app-launch --late --trace` in anti-tamper apps) or `inspector_trace_set` with `on:true`.
- Names are the agent's raw ones: in obfuscated apps they are the real obfuscated names from the dex.

## `inspector_events` — Events by category

What it is for: lists system events (network, UI, logs, SQL, prefs, exceptions, crypto, native hook hits…) with `seq`, `ts`, category, name and text. Use it to see "what happened" without the trace noise.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `session` | `"live"` or integer | no | live session or last saved | Session to query: integer ≥ 1 (id from `inspector_sessions`), that same number as text, or `"live"`. | `"session": "live"` |
| `category` | string | no | all | Category to filter: token of up to 40 characters (`A-Za-z0-9_.-`), e.g. `net`. See the categories table. | `"category": "net"` |
| `limit` | integer 1–2000 | no | 200 | Integer 1–2000; events per page (200 if omitted). | `"limit": 100` |
| `after` | integer ≥ 0 | no | — | Events with a later `seq` (integer 0–2147483647); use the previous `next`. | `"after": 932` |

### Categories

`category` is a free token of up to 40 characters (`A-Za-z0-9_.-`): the names come from the session's hooks. The ones emitted by the Inspector that appear in the code and manuals:

| Category | What it contains |
|---|---|
| `net` | Network exchanges (includes the virtual `tls.native.*` events if you launched with `nativeTls`). |
| `ui` | UI events. |
| `log` | App logs. |
| `sql` | SQL operations. |
| `prefs` | SharedPreferences reads/writes. |
| `exception` | Exceptions. |
| `intent` | Intents. |
| `dexload` | Runtime dex loading. |
| `crypto` | `Cipher`, `Mac` and `MessageDigest` ops (algorithm and key in `crypto.init`, input/output in `crypto.update`/`crypto.final`). |
| `state` | Changes from `inspector_state` watches. |
| `memcap` | Cleartext HTTP/JSON captured by memcpy in a native module (launched with `memcap`). |
| `nhook` | Hits of `inspector_native_hook` native hooks (registers and dumped memory). |

Other internal categories (e.g. `async`, `capture`) exist in sessions; the filter accepts any token with the stated format. If a category does not exist, the response comes back empty.

### Examples

**Network only:**

```json
{ "pkg": "com.example.app", "category": "net", "limit": 100 }
```

**Native hook hits:**

```json
{ "pkg": "com.example.app", "category": "nhook" }
```

**Next page:**

```json
{ "pkg": "com.example.app", "category": "crypto", "after": 932 }
```

Pass the `next` from the previous response as `after`.

### Notes and limits

- Paginate with `after` = `next`; the response is truncated to 24 KB.
- For already reassembled network requests use `inspector_network` ([network](red.md)); here you see the raw events.

## `inspector_find_value` — Find a value

What it is for: searches for a text (a token, a key, an id) and tells you where it comes from: in the trace or the network, in the live heap, in saved captures and in watched state fields.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `text` | string (1–128) | yes | — | Text to search for. | `"text": "eyJhbGciOi"` |
| `session` | `"live"` or integer | no | live session or last saved | Session to query: integer ≥ 1 (id from `inspector_sessions`), that same number as text, or `"live"`. | `"session": 12` |
| `where` | `all`, `trace`, `heap`, `captures`, `state` | no | `all` | Limits the search to one part. | `"where": "heap"` |
| `after` | integer ≥ 0 | no | — | Integer 0–2147483647. If `heap` came back `truncated` with `scannedTo`, repeat with `after` = `scannedTo` to continue the heap walk. Only affects the `heap` part. | `"after": 120000` |

### Examples

**Trace a token everywhere:**

```json
{ "pkg": "com.example.app", "text": "eyJhbGciOi" }
```

Returns `{ origin, heap, captures, state }`: `origin` = where it comes from in trace/network; `heap` = matches in the live heap (max 50); `captures` = saved captures that contain it; `state` = live state fields that contain it.

**Heap only, and continue if it was cut off:**

```json
{ "pkg": "com.example.app", "text": "eyJhbGciOi", "where": "heap", "after": 120000 }
```

### Notes and limits

- `origin` carries `cryptoArg:true` if the value appeared as an INPUT (argument or key) of a hooked crypto operation: a hint that it is a key or data to be encrypted, not the output.
- A part that this version of the Inspector does not offer yet comes out as `{"unavailable": reason}`, not as an error.
- If the value is in the heap but the trace attributes no producer to it, the response carries a `hint`: widen the `include` of `inspector_launch`.
- If you do not know which field a value lives in: search with `where:"heap"` and then watch the field with `inspector_state`.

## `inspector_state` — Live state

What it is for: watches the app's state while it runs: what value a field has now, what it was before, who changed it and where a value was born. It covers Java fields, values returned by methods, standard containers (StateFlow, LiveData, Compose, RecyclerView lists) and native memory.

| | |
|---|---|
| **Permission** | None (observe only; the app must be enabled and have a live session to arm right away) |
| **In `--read-only`** | Available only for `current`, `list`, `history`, `search`, `owner`, `value` and `from-view` without `watch`. `watch`, `watch-native`, `unwatch`, `frameworks` and `from-view` with `watch:true` are rejected |
| **Restarts or alters the app** | Does not relaunch. With watched fields ART deoptimizes the app (slower): remove what you do not use |

!!! tip
    Before using it, read the recipe from the help topic: `inspector_help {"topic":"estado-en-vivo","section":"0"}`, or the [full manual](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md). To see the app's startup, watch BEFORE `inspector_launch`: saved watches are armed before `Application.onCreate`.

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | enum | yes | — | Action to run; allowed values: `current`, `list`, `watch`, `unwatch`, `frameworks`, `owner`, `history`, `search`, `watch-native`, `from-view`, `value`. | `"action": "history"` |
| `session` | `"live"` or integer | no | live session or last saved | Only `current`, `history`, `search` and `value`. Integer ≥ 1, that number as text, or `"live"`. | `"session": 12` |
| `target` | string (1–300) | depends on action | — | Text 1–300. `watch`: `Class.field`, `Class.*` or `Class.method@return`. `unwatch` and `history`: watch id (the one from `list`/`current`). `watch-native`: `module+0xOFF` or `0xADDRESS`. | `"target": "com.example.app.Session.token"` |
| `initial` | boolean | no | — | `watch` only: also emits the current value of existing instances. | `"initial": true` |
| `full` | boolean | no | — | `watch` only: that field emits the full value (up to 64 KiB, not 4096); read it with `value`. | `"full": true` |
| `sig` | string (1–300) | no | — | `watch` of `Class.method@return` only: JNI signature (text 1–300) to disambiguate overloads, e.g. `(I)Ljava/lang/String;`. | `"sig": "(I)Ljava/lang/String;"` |
| `on` | boolean | depends on action | — | `frameworks` only (required there): `true` enables the standard containers, `false` turns them off. | `"on": true` |
| `obj` | integer > 0 | depends on action | — | Integer ≥ 1. `owner` (required): object number. `history`: filters by object. | `"obj": 123` |
| `after` | integer ≥ 0 | no | — | Integer 0–2147483647. `history`: the previous `next`. `search`: the `scannedTo` if `truncated`. | `"after": 0` |
| `limit` | integer 1–4000 | no | — | Integer 1–4000 depending on the action. `history`: 1–2000. `search`: 1–500. `value`: bytes per chunk 1–4000 (4000 by default). No effect on the other actions. | `"limit": 200` |
| `text` | string (1–128) | depends on action | — | `search` only (required): text to search for, 1–128 characters. | `"text": "eyJhbGciOi"` |
| `ci` | boolean | no | — | `search` only: case-insensitive. | `"ci": true` |
| `seq` | integer > 0 | depends on action | — | `value` only (required): `seq` (integer 1–2147483647) of the event whose full value is read. | `"seq": 1523` |
| `offset` | integer ≥ 0 | no | 0 | `value` only: starting byte of the chunk (integer 0–2147483647; 0 by default). | `"offset": 4000` |
| `len` | integer 1–4096 | depends on action | — | `watch-native` only (required there): bytes to watch, integer 1–4096 (with `hw`, only 1, 2, 4 or 8 aligned). | `"len": 4` |
| `hw` | boolean | no | — | `watch-native` only: hardware watchpoint, with writer; mutually exclusive with `poll`. | `"hw": true` |
| `poll` | integer 20–60000 | no | 100 | `watch-native` only: poll every N ms, integer 20–60000 (100 by default); mutually exclusive with `hw`. | `"poll": 100` |
| `class` | string (1–300) | no | `androidx.recyclerview.widget.RecyclerView` | `from-view` only: view class (text 1–300). Without a dot it is read as `androidx.recyclerview.widget.<class>`. Defaults to `androidx.recyclerview.widget.RecyclerView`. | `"class": "androidx.recyclerview.widget.RecyclerView"` |
| `watch` | boolean | no | — | `from-view` only: `true` immediately watches the candidates (not available in `--read-only`). | `"watch": true` |

### Actions

| Action | Purpose | Parameters used |
|---|---|---|
| `watch` | Watch a field, all of a class's fields, or what a method returns | `target` (required), `initial`, `full`, `sig` |
| `list` | See the watches and their status | — |
| `current` | Current value per watch and object | `session` |
| `history` | Timeline of a watch (previous → new) | `target` (required), `obj`, `after`, `limit`, `session` |
| `search` | Where a value was born and when it changed | `text` (required), `ci`, `after`, `limit`, `session` |
| `value` | Read the full value of an event in chunks | `seq` (required), `offset`, `limit`, `session` |
| `unwatch` | Remove a watch | `target` = id (required) |
| `frameworks` | Turn StateFlow, LiveData, Compose and lists on/off | `on` (required) |
| `owner` | Who retains an object | `obj` (required) |
| `from-view` | Watch candidates from an on-screen list | `class`, `watch` |
| `watch-native` | Watch memory of a `.so` | `target`, `len` (required), `hw` or `poll` |

### Examples

#### `watch` — a field, from startup

Watch before launching so you do not miss early writes:

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Session.token" }
```

With no live session it responds `applied:"relaunch"` and `status:"guardada (se aplica al relanzar la app)"`. Then launch with `inspector_launch`. With the app already open, `applied:"now"` and `status` is `instalada` or `se armará al cargar su clase`. Add `"initial": true` to emit the current value of existing instances (there is no earlier history). `"target": "com.example.app.Session.*"` watches the fields declared in that class (not inherited ones).

#### `watch` with `@return` — what a method returns

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Repo.load@return", "sig": "(I)Ljava/lang/String;" }
```

Each return is a change: `value` is what was returned, `writer` the real caller and `obj` the instance (0 if static). Without a mapping, `sig` is required. Read-only: it sets no breakpoints and does not pause the app.

#### `watch` with `full` — large values

```json
{ "pkg": "com.example.app", "action": "watch", "target": "com.example.app.Cache.blob", "full": true }
```

The full value (up to 64 KiB) is stored in the Inspector; read it with `value`.

#### `list` — what is being watched

```json
{ "pkg": "com.example.app", "action": "list" }
```

Shows each watch with `id` and `status` (`guardada` → `instalada`/`se armará al cargar su clase` → `activa` when the first event arrives) and `frameworksStatus`.

#### `current` — current value

```json
{ "pkg": "com.example.app", "action": "current" }
```

Find the watch by `id` and read `objects[]`: `obj`, `value`, `changes`, `writer`, `lastTs`. `value` is always the exact current value.

#### `history` — timeline

```json
{ "pkg": "com.example.app", "action": "history", "target": "com.example.app.Session.token", "limit": 200 }
```

Each change comes out as previous value → new, with thread and writer. Paginate with `after` = `next`; filter one instance with `obj`. Above 50 changes/s per object and field, a row with `grouped` = N summarizes the intermediate ones.

#### `search` — where a value was born

```json
{ "pkg": "com.example.app", "action": "search", "text": "eyJhbGciOi", "ci": true, "limit": 50 }
```

Returns `matches`, `first`, `total`, `truncated` and `scannedTo`. If `truncated` is `true`, matches are missing: repeat with `after` = `scannedTo` until it is `false`.

#### `value` — read a large value in chunks

```json
{ "pkg": "com.example.app", "action": "value", "seq": 1523, "offset": 0, "limit": 4000 }
```

Returns `{total, offset, len, chunk, encoding, more}`. Continue with `offset` = `offset` + `len` until `more` is `false`. For text, a chunk never splits UTF-8 characters, so `len` can be slightly smaller than `limit`.

#### `frameworks` — StateFlow, LiveData, Compose

```json
{ "pkg": "com.example.app", "action": "frameworks", "on": true }
```

With the app open it applies instantly; otherwise, when it is opened. `current` then brings rows `state.flow`, `state.livedata`, `state.livedata.post`, `state.list` and `state.compose`, one per object, with `writer` = the app code that made the change. Turn it off with `"on": false`.

#### `owner` — who retains it

```json
{ "pkg": "com.example.app", "action": "owner", "obj": 123 }
```

Use the `obj` from a `current`/`history` row. Returns who retains the object (e.g. the ViewModel). Needs a live session.

#### `from-view` — watch what is on screen

```json
{ "pkg": "com.example.app", "action": "from-view", "watch": true }
```

Finds the live `RecyclerView`s and returns `candidates` `{recycler, adapter, field, tipo, size, elemento}`, reading only adapter fields. With `watch:true` it watches them (and, if it is a `ListAdapter`, turns `frameworks` on). Without `watch`, it only lists candidates and works in read-only mode.

#### `watch-native` — memory of a `.so`

```json
{ "pkg": "com.example.app", "action": "watch-native", "target": "libapp.so+0x1a2c", "len": 4, "hw": true }
```

`hw:true` gives the exact writer (`libapp.so+0xOFF`) but only for 1, 2, 4 or 8 aligned bytes. With `"poll": 100` instead of `hw` it polls (up to 4096 bytes, no writer, intermediate writes are not seen; the first read is the baseline). `hw` and `poll` are mutually exclusive. The value comes out as little-endian hex (a `uint32` 50 is `32000000`); `history` adds `diff` (`off`, `old`, `new`).

#### `unwatch` — remove

```json
{ "pkg": "com.example.app", "action": "unwatch", "target": "com.example.app.Session.token" }
```

`target` is the watch id (the one from `list`/`current`). Do this when you are done.

### How to read the responses

- `applied`: `now` = armed in the live session; `relaunch` = saved for the next start with the Inspector.
- `prev → value`: `prev` is `null` on the first change.
- `writer`: method that made the change (field), app caller (container), `lib.so+0xOFF` (native `hw`) or empty (native `poll`). With a mapping, a `(ambiguo)` writer is a list of candidates that includes the real one.
- `obj`: object label; **it changes after reconnecting**, so do not compare it across sessions.
- `ts`/`lastTs`: milliseconds (epoch).

### Notes and limits

- At most **32 watches per app** (and 32 native ones per session: native ids are not reused; after that, relaunch the app).
- Cap of 50 changes/s per (watch, object, field): the excess is grouped and counted in `changes`; the current value stays exact.
- `current`, `history` and `search` read the session database: they work even if the app is dead (use `session`). They have a 5 s deadline per call; if it expires, the response comes out with `truncated:true`.
- `watch-native` with `hw` uses about 4 CPU watchpoints (the agent's 8-entry table is shared with `native_hook` with `hw:true`; see [native hooks](hooks-nativos.md)).
- Writes done with `Unsafe`, `VarHandle` or `Atomic*FieldUpdater` are not seen, nor is the initial value from a container's constructor. In release apps, `postValue` may be inlined by R8; `list` → `frameworksStatus` indicates it.
- Typical errors: "Ya hay 32 vigilancias…" → `unwatch` the extra ones; "el campo X no está declarado en Y" → watch the class that declares it; "Relanza la app para vigilar…" → `inspector_launch`; "…no está disponible en modo solo lectura" → the MCP is running with `--read-only`. The full table is in the [live state manual](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md).
- Related: `inspector_find_value` (includes the `state` part), `inspector_capture` ([captures](capturas.md)) for what a method returns with a full stack.


---

## `inspector_analysis` — Analysis of a recorded session

What it is for: when you already have a recorded session (or the live one) and want to know where the app spends time, what jank the main thread has, which taps the user made and what ran after each one, to follow an object, or to see the exceptions. It is the MCP equivalent of `ctl profile`, `jank`, `taps`, `tap`, `follow` and `exceptions`.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No: it only reads the session |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | `profile` \| `jank` \| `taps` \| `tap` \| `follow` \| `exceptions` | yes | — | Which analysis to run (see "Actions"). | `"action": "profile"` |
| `session` | `"live"` or integer id > 0 (number or numeric string) | no | `"live"` | Session to analyze: the live one, or the last saved one if not given. Applies to all actions. | `"session": 3` |
| `tid` | integer 1–2147483647 | no | all threads | `profile` only: limits the profile to that thread (tid > 0). | `"tid": 12345` |
| `top` | integer 1–200 | no | 20 | `profile` only: how many entries to return. | `"top": 50` |
| `appOnly` | boolean | no | `false` | `profile` only: `true` keeps only the app's code (the `--app` option). | `"appOnly": true` |
| `n` | integer 0–2147483647 | yes with `tap` | — | `tap` only: index of the tap, starting at 0; the index comes from `action: "taps"`. | `"n": 2` |
| `hash` | integer −2147483648–2147483647 | with `follow`, one of `hash` or `method` | — | `follow` only: object hash, **decimal integer**. | `"hash": 1234567` |
| `method` | string (`A-Za-z0-9_.$`, 1–200) | with `follow`, one of `hash` or `method` | — | `follow` only: method whose returned object is followed; requires `ret: true`. Not combined with `hash`. | `"method": "com.example.app.net.ApiClient.login"` |
| `ret` | boolean | with `method` | — | `follow` with `method` only: must be `true`. | `"ret": true` |

### Actions

| Action | Purpose | Parameters used |
|---|---|---|
| `profile` | Where the app spends time. | `session`, `tid`, `top`, `appOnly` |
| `jank` | Call tree, timings and jank of the main thread. | `session` |
| `taps` | Taps and screen changes, each tap with its index. | `session` |
| `tap` | What ran after tap `n`. | `session`, `n` |
| `follow` | Follows an object through all its appearances in the session. | `session`, and `hash` or `method`+`ret` |
| `exceptions` | Exceptions captured in the session. | `session` |

### Examples

**The 20 spots that spend the most time in the live session:**

```json
{ "pkg": "com.example.app", "action": "profile" }
```

**App code only, from one thread, from a saved session:**

```json
{ "pkg": "com.example.app", "action": "profile", "session": 3, "tid": 12345, "top": 50, "appOnly": true }
```

**See the taps and what ran after the third one:**

```json
{ "pkg": "com.example.app", "action": "taps", "session": 3 }
```

```json
{ "pkg": "com.example.app", "action": "tap", "session": 3, "n": 2 }
```

**Follow the object a method returns:**

```json
{ "pkg": "com.example.app", "action": "follow", "session": 3, "method": "com.example.app.net.ApiClient.login", "ret": true }
```

### Notes and limits

- Each call waits up to 120 s (computations over large sessions can take a while). Like the other responses, it is truncated to about 24 KB (`truncated:true`).
- `follow` accepts a single form: `hash`, or `method` with `ret: true`. The server limits it to the first appearances.
- Exceptions depend on the launch's capture option; for a general summary use [inspector_summary](primeros-pasos.md).
- The session id comes from [inspector_sessions](primeros-pasos.md). To see the raw trace use [inspector_trace](traza-y-estado.md).
- Command-line equivalents: [`ctl profile`, `jank`, `taps`, `tap`, `follow`, `exceptions`](../cli/ctl-observar.md).
