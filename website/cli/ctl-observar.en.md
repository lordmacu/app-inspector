# ctl: trace, network, screen and analysis

`ctl` **observation** commands (`tools\ctl.ps1`): they read the trace, events, network, screen and state of an app that has already been launched. Except for `ui-tap`, `ui-swipe` and `ui-input` (which need *Allow intervene*, «Permitir intervenir» in the app), they require no extra permission, only that the app be enabled. To launch the app and for sessions, see [ctl: launch and manage](ctl-lanzar.md); the other groups are [ctl: memory](ctl-memoria.md), [ctl: native memory](ctl-nativo.md) and [ctl: intervene](ctl-intervenir.md).

!!! note "`<session|live>`"
    Almost all of these commands ask for a session: a numeric id greater than 0 (given by `sessions`) or `live` for the current session.

!!! note "Text with `%XX`"
    The socket line is split on spaces and admits few characters, so free text travels `%XX`-encoded (UTF-8). `tools\ctl.ps1` encodes it automatically in `find-value`, `net-capture-rule`, `trace --match`/`--match-re`, `ui-input --text`, `state-search`, `state-history` and the ids of `state` (type them normally; an `%XX` you already typed gets encoded again). With other commands pass it already as `%XX` (space = `%20`, `*` = `%2A`, `:` = `%3A`). In addition, `ctl.ps1` rejects any argument outside `A-Za-z0-9_.:/=,@%+$[]-`.

---

## `ctl trace` — Method trace for a session

What it is for: lists the method trace events (class, method, thread, arguments) of a session, paginated by `seq`. The main thread is not traced unless you launched with `--main` (see [tracing without the main thread](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md)).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 trace <pkg> <session\|live> [--after n] [--limit n] [--since-ms n] [--include p]... [--match t \| --match-re re]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_trace`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id (> 0) or `live`. | `live` |
| `--after n` | no | 0 | Only events with `seq` greater than `n`; to paginate use the `next` from the response. Integer ≥ 0. | `--after 1200` |
| `--limit n` | no | 200 | How many to return, 1 to 2000 (an out-of-range value is clamped to the limit). | `--limit 50` |
| `--since-ms n` | no | — | Only those from the last `n` ms of the session (≥ 0; internal cap 10^12). | `--since-ms 5000` |
| `--include p` | no | — | Class or method prefix/substring (`A-Za-z0-9_.$`, up to 200 characters). Can be repeated, **up to 8 times**. | `--include com.example.app.net` |
| `--match t` | no | — | Case-insensitive substring search among the session's methods, with their signature: `Firma.firmar` matches class **and** method. `ctl.ps1` encodes the text. | `--match "ApiClient sign"` |
| `--match-re re` | no | — | Same but with a regular expression (case-insensitive); an invalid regex gives an error. `ctl.ps1` encodes the text. | `--match-re "ApiClient\.(login\|sign)"` |

Each option is accepted only once (except `--include`). `--match` and `--match-re` cannot be combined with each other; with `--include` they intersect. A missing value or an unknown option makes the server reject the line.

### Examples

```powershell
tools\ctl.ps1 trace com.example.app live --limit 50
tools\ctl.ps1 trace com.example.app 3 --include com.example.app.net --since-ms 5000
tools\ctl.ps1 trace com.example.app live --match ApiClient.login
```

Returns JSON with the events and a `next`; request the next page with `--after <next>`.

### Notes and limits
- Maximum query time: 120 s.
- `--match`/`--match-re` are not in the `cli-referencia.md` manual (only in the `raw` table); they exist in the parser.
- Related: `events` (other categories), `find-value` (search for a value).

---

## `ctl events` — System events for a session

What it is for: lists the events from the system hooks (network, UI, logs, SQL, prefs, exceptions, `nhook`…), filtered by category.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 events <pkg> <session\|live> [--category c] [--after n] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_events`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `--category c` | no | all | Category (1 to 40 characters `A-Za-z0-9_.-`; the names come from the session's hooks, e.g. `net`, `nhook`). | `--category net` |
| `--after n` | no | 0 | Only events with `seq` greater than `n` (≥ 0); use the `next` from the response. | `--after 1200` |
| `--limit n` | no | 200 | 1 to 2000 (clamped to the range). | `--limit 20` |

### Examples

```powershell
tools\ctl.ps1 events com.example.app live --category net --limit 20
```

### Notes and limits
- Maximum time: 120 s. `native-hook` firings show up here with `--category nhook`.

---

## `ctl net` — Decoded network exchanges

What it is for: lists the decoded network exchanges (HTTP, WebSocket…) of a session; the `id` of each one is used by `net-get` and `net-pin`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 net <pkg> <session\|live> [--url t] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `--url t` | no | — | Only those containing `t` in the URL (up to 300 characters, no control characters). | `--url api.example.com` |
| `--limit n` | no | 100 | 1 to 500 (clamped to the range). | `--limit 20` |

### Examples

```powershell
tools\ctl.ps1 net com.example.app live --url api.example.com --limit 20
```

### Notes and limits
- Maximum time: 120 s.
- A URL with characters outside the `ctl.ps1` alphabet is rejected; for complex filters use the Node CLI or the MCP.

---

## `ctl net-get` — Detail of a network exchange

What it is for: returns a specific exchange (headers and body) by its `id`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 net-get <pkg> <session\|live> <id> [--max-body n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) (with `id`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<id>` | yes | — | Exchange id, as shown in `net` (integer > 0). | `42` |
| `--max-body n` | no | 8192 | Cap on body bytes, 1 to 65536 (clamped to the range). | `--max-body 65536` |

### Examples

```powershell
tools\ctl.ps1 net-get com.example.app live 42 --max-body 65536
```

### Notes and limits
- Maximum time: 120 s. If the exchange has already been evicted from the reassembly window it cannot be read: pin it beforehand with `net-pin` or a `net-capture-rule` rule. A pinned exchange is returned untrimmed.

---

## `ctl net-pin` — Pin an exchange

What it is for: pins an exchange by id so that it is **not evicted** (the window drops the oldest ones in apps with a lot of traffic) and `net-get` returns it without trimming the body. Useful so you do not lose a token or a signature you have just seen.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 net-pin <pkg> <session\|live> <id> [--off]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) (`action:"pin"`/`"unpin"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<id>` | yes | — | Exchange id from `net` (integer > 0, stable within the session). | `42` |
| `--off` | no | pins | Releases the exchange instead of pinning it. | `--off` |

### Examples

```powershell
tools\ctl.ps1 net-pin com.example.app live 42
tools\ctl.ps1 net-pin com.example.app live 42 --off
```

### Notes and limits
- It is persisted per app (`files/netkeep/<pkg>.json`, according to the manual).
- Requires at least 4 arguments (`net-pin <pkg> <session> <id>`).

---

## `ctl net-capture-rule` — Retention by URL pattern

What it is for: saves the **complete request and response** (untrimmed) of the URLs that match a pattern and exempts them from eviction. The pattern matches as a case-insensitive substring or as a glob if it contains `*`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 net-capture-rule <pkg> <URL-pattern>` · `net-capture-rule <pkg> list` · `net-capture-rule <pkg> clear [pattern]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) (`action:"rule-add"`, `rule-list`, `rule-clear`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<URL-pattern>` | yes (to add) | — | Substring or glob with `*`; non-empty, up to 300 characters, no control characters. `ctl.ps1` encodes it as `%XX` automatically. | `api.example.com/variants` |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| (add) | Adds a rule. | `net-capture-rule <pkg> <URL-pattern>` |
| `list` | Lists the rules. | `net-capture-rule <pkg> list` |
| `clear` | Removes the rule with that pattern, or all of them if you give no pattern. | `net-capture-rule <pkg> clear [pattern]` |

### Examples

```powershell
tools\ctl.ps1 net-capture-rule com.example.app api.example.com/variants
tools\ctl.ps1 net-capture-rule com.example.app list
tools\ctl.ps1 net-capture-rule com.example.app clear
```

### Notes and limits
- There is no way to add a pattern that is literally `list` or `clear` (they are interpreted as a subcommand).
- It does not recover bytes that the agent's ring has already discarded under load (e.g. `--trace` and `--native-tls` together): to avoid losing network responses, launch with `--native-tls` **without** `--trace`.
- Set it before triggering the traffic you want to keep.

---

## `ctl screen` — Active screen

What it is for: tells you which screen (Activity/Fragment/destination) the app has in the foreground.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 screen <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_screen`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (exactly one argument). | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 screen com.example.app
```

### Notes and limits
- Talks to the Inspector app (needs its accessibility service enabled).

---

## `ctl ui` — View tree

What it is for: returns the current interface tree (read by the accessibility service): `screenW`/`screenH` in pixels and, per node, `id`, `viewId`, text and bounds `l,t,r,b` to decide where to tap.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 ui <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_ui_tree`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (exactly one argument). | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 ui com.example.app
```

### Notes and limits
- The `id` of each node is the one used by `ui-tap --id` and `ui-swipe --id`.
- To save the tree and a PNG in the session, see `snapshot` in [ctl: launch and manage](ctl-lanzar.md).

---

## `ctl ui-tap` — Tap a view

What it is for: taps the center of a node through accessibility. More reliable than guessing coordinates.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 ui-tap <pkg> (--view <viewId> \| --id <n>) [--long]` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_tap`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--view <viewId>` | one of the two | — | Full `viewId` (`pkg:id/foo`, `android:id/...`) or just the suffix `foo` (`A-Za-z0-9_.:/-`, up to 200). | `--view btn_login` |
| `--id <n>` | one of the two | — | Node `id` in the `ui` tree (integer ≥ 0). | `--id 17` |
| `--long` | no | short tap | Long press (~600 ms). | `--long` |

Exactly one of `--view` or `--id`; with both or neither it gives an error.

### Examples

```powershell
tools\ctl.ps1 ui-tap com.example.app --view btn_login
tools\ctl.ps1 ui-tap com.example.app --id 17 --long
```

Returns the node that was tapped.

### Notes and limits
- Maximum time: 15 s.

---

## `ctl ui-swipe` — Swipe / scroll

What it is for: swipes a finger over a node (scroll) or between two points.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 ui-swipe <pkg> (--view <viewId> \| --id <n>) --dir up\|down\|left\|right [--frac f] [--dur ms]` · `tools\ctl.ps1 ui-swipe <pkg> --from x,y --to x,y [--dur ms]` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_swipe`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--view <viewId>` / `--id <n>` | by node: one of the two | — | Node from whose center the swipe starts (same rules as in `ui-tap`). | `--view list_items` or `--id 5` |
| `--dir up\|down\|left\|right` | by node: yes | — | Direction of the **finger**: to scroll down a list the finger goes `up`. | `--dir up` |
| `--frac f` | no | 0.6 | Fraction of the node's size that it covers, 0.05 to 1.0 (out of range = error). | `--frac 0.6` |
| `--from x,y` / `--to x,y` | by coordinates: yes | — | Points in pixels (integers ≥ 0). | `--from 540,1600` `--to 540,600` |
| `--dur ms` | no | 300 | Gesture duration, 50 to 5000 ms (slower = less inertia). | `--dur 500` |

The two modes (by node and by coordinates) are mutually exclusive.

### Examples

```powershell
tools\ctl.ps1 ui-swipe com.example.app --id 5 --dir up
tools\ctl.ps1 ui-swipe com.example.app --from 540,1600 --to 540,600 --dur 500
```

### Notes and limits
- Maximum time: 15 s.

---

## `ctl ui-input` — Type text or keys

What it is for: types text into a field and/or runs a key or global action.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 ui-input <pkg> [--view <viewId>] [--text <text>] [--key back\|home\|recents\|notifications\|enter]` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_input`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--view <viewId>` | no | field with input focus | Field to type into. | `--view et_user` |
| `--text <text>` | one of `--text`/`--key` | — | Text to type, as plain text (`ctl.ps1` encodes it as `%XX`); maximum 300 decoded characters. | `--text "hola mundo"` |
| `--key k` | one of `--text`/`--key` | — | `back`, `home`, `recents`, `notifications` or `enter`. | `--key back` |

Give `--text`, `--key` or both.

### Examples

```powershell
tools\ctl.ps1 ui-input com.example.app --view et_user --text "hola mundo"
tools\ctl.ps1 ui-input com.example.app --key back
```

### Notes and limits
- Maximum time: 15 s.

---

## `ctl exceptions` — Exceptions for a session

What it is for: lists the exceptions captured in a session.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 exceptions <pkg> <session\|live>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"exceptions"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id (> 0) or `live`. | `live` |

### Examples

```powershell
tools\ctl.ps1 exceptions com.example.app live
```

### Notes and limits
- Exactly three arguments. Exception capture depends on the `--exc` launch option (see [`launch`](ctl-lanzar.md)).

---

## `ctl follow` — Follow an object in the session

What it is for: follows an object across all its appearances in the trace (the server limits it to the first ones), by its hash or by the object a method returns.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 follow <pkg> <session\|live> <hash>` · `tools\ctl.ps1 follow <pkg> <session\|live> --method <Class.method> --ret` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"follow"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id (> 0) or `live`. | `live` |
| `<hash>` | form 1 | — | Object hash, **decimal integer**. | `1234567` |
| `--method <Class.method>` | form 2 | — | Method whose returned object is followed (`A-Za-z0-9_.$`, up to 200). | `--method com.example.app.net.ApiClient.login` |
| `--ret` | form 2 | — | Required together with `--method`; it is the only flag accepted in that form. | `--ret` |

The two forms are exclusive; any other combination gives the usage.

### Examples

```powershell
tools\ctl.ps1 follow com.example.app live 1234567
tools\ctl.ps1 follow com.example.app 3 --method com.example.app.net.ApiClient.login --ret
```

### Notes and limits
- Maximum time: 120 s.

---

## `ctl anaperf` — Analysis indexing performance

What it is for: shows the write retention of the app's analysis indexing (how long it takes and how much accumulates when saving the session's events). It is a diagnostic of the Inspector itself.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 anaperf <pkg>` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (exactly one argument). | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 anaperf com.example.app
```

### Notes and limits
- Read-only; it has no options.

---

## `ctl profile` — Where the app spends time

What it is for: ranks methods by self time in a session.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 profile <pkg> <session\|live> [--tid t] [--top n] [--app]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"profile"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id (> 0) or `live`. | `live` |
| `--tid t` | no | all threads | Only that thread (integer > 0). | `--tid 12` |
| `--top n` | no | 20 | How many methods, 1 to 200 (clamped). | `--top 30` |
| `--app` | no | — | App code only (package = `applicationId`); with R8 and no mapping it comes out empty. The app comes first. | `--app` |

### Examples

```powershell
tools\ctl.ps1 profile com.example.app live --top 30 --app
```

### Notes and limits
- Maximum time: 120 s. Needs a recorded trace; for the main thread launch with `--main`. Related: `jank`.

---

## `ctl jank` — Main-thread jank

What it is for: call tree, timings and jank of the main thread.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 jank <pkg> <session\|live>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"jank"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id (> 0) or `live`. Takes no further options. | `live` |

### Examples

```powershell
tools\ctl.ps1 jank com.example.app live
```

### Notes and limits
- Maximum time: 120 s. It only has data if the session was launched with `--trace --main`: without the main thread traced there is no jank analysis (see `profile` and [tracing without the main thread](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md)).

---

## `ctl taps` — Taps and screen changes

What it is for: lists the user's taps and the session's screen changes, numbered; the number is used by `tap`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 taps <pkg> <session\|live>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"taps"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live` (exactly three arguments). | `live` |

### Examples

```powershell
tools\ctl.ps1 taps com.example.app live
```

### Notes and limits
- Maximum time: 120 s.

---

## `ctl tap` — What ran after a tap

What it is for: shows the trace activity that followed tap number `n`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 tap <pkg> <session\|live> <n>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analysis`](../mcp/traza-y-estado.md) (`action:"tap"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<n>` | yes | — | Tap number, as listed by `taps` (integer ≥ 0). | `3` |

### Examples

```powershell
tools\ctl.ps1 tap com.example.app live 3
```

### Notes and limits
- Maximum time: 120 s. Not to be confused with `ui-tap`, which **taps** the screen.

---

## `ctl find-value` — Where a value came from

What it is for: searches for a text or value in the session's trace, network and captures and tells you where it appeared.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 find-value <pkg> <session\|live> <text> [--ci]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_find_value`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<text>` | yes | — | Value to search for, 1 to 128 characters (non-empty). `ctl.ps1` encodes it as `%XX` automatically. | `"Bearer abc123"` |
| `--ci` | no | case-sensitive | Ignores case (captures always ignore it). | `--ci` |

### Examples

```powershell
tools\ctl.ps1 find-value com.example.app live "Bearer abc123" --ci
```

### Notes and limits
- Maximum time: 120 s. Accepts exactly 4 or 5 arguments (with `--ci`).

---

## `ctl state` — Live state

What it is for: watches fields, containers (StateFlow/LiveData/Compose) and native memory, and shows the current values. It does not require *Allow intervene*; maximum 32 watches per app. Details and recipes: [live state](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md). To see startup, watch **before** launching the app.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 state <pkg> <session\|live>` · `state <pkg> list` · `state <pkg> watch …` · `state <pkg> unwatch <id>` · `state <pkg> frameworks on\|off` · `state <pkg> from-view …` · `state <pkg> watch-native …` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) |

`ctl.ps1` encodes as `%XX` the ids (`watch`, `unwatch`, `state-history`), `--sig` and `--class` of these commands: type them normally (`Class.*`, `Class.m@return`); an `%XX` you already typed gets encoded again.

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | in the values form | — | Current values of what is being watched. | `live` |
| `--initial` | no | — | (`watch`) also emits the current value of existing instances. | `--initial` |
| `--full` | no | — | (`watch`) that field emits the full value (up to 64 KiB). | `--full` |
| `--sig <signature>` | no | — | (`watch …@return`) JNI signature to disambiguate overloads. | `--sig "(Ljava/lang/String;)V"` |
| `--class <class>` | no | RecyclerView | (`from-view`) another class; without a `.` it is understood as `androidx.recyclerview.widget.<class>`. | `--class RecyclerView` |
| `--watch` | no | — | (`from-view`) watches the candidates right away and, if it is a `ListAdapter`, turns `frameworks` on. | `--watch` |
| `--hw` | no | polling | (`watch-native`) hardware watchpoint (1/2/4/8 aligned bytes, with writer). | `--hw` |
| `--poll ms` | no | 100 | (`watch-native`) polling every `ms` (minimum 20); mutually exclusive with `--hw`. | `--poll 200` |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| (values) | Current values. | `state <pkg> <session\|live>` |
| `list` | Watches and their status. | `state <pkg> list` |
| `watch` (field) | Watches a field or all the fields of a class. | `state <pkg> watch <Class.field\|Class.*> [--initial] [--full]` |
| `watch` (return) | Watches the value a method returns. | `state <pkg> watch <Class.method@return> [--sig <signature>]` |
| `unwatch` | Removes a watch. | `state <pkg> unwatch <id>` |
| `frameworks` | Turns container watching on/off. | `state <pkg> frameworks on\|off` |
| `from-view` | Finds live `RecyclerView`s and returns candidates `{recycler, adapter, field, tipo, size, elemento}`. | `state <pkg> from-view [--class <class>] [--watch]` |
| `watch-native` | Watches native memory. | `state <pkg> watch-native <module+0xOFF\|0xADDR> <len> [--hw \| --poll ms]` |

`<len>` of `watch-native` ranges from 1 to 4096. The `<module>` accepts a partial path with `/` to disambiguate two with the same name.

### Examples

```powershell
tools\ctl.ps1 state com.example.app watch com.example.app.ui.MainViewModel.%2A
tools\ctl.ps1 state com.example.app watch com.example.app.ui.MainViewModel.count --initial
tools\ctl.ps1 state com.example.app live
```

### Notes and limits
- Maximum time: 120 s. A watch with `--full` stores the full value; read it with `state-value`, which `ctl` does not have: use `inspector state <pkg> value <seq>` from the [Node CLI](node.md).
- Next: `state-history` and `state-search`.

---

## `ctl state-history` — History of a watch

What it is for: shows the changes (previous → new, and who wrote them) of a watch.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 state-history <pkg> <session\|live> <id> [--obj n] [--after n] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) (`history`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<id>` | yes | — | Watch id (`Class.field`, `Class.*`, `Class.method@return`), `ctl.ps1` encodes it. | `com.example.app.ui.MainViewModel.count` |
| `--obj n` | no | all | Only that object (integer). | `--obj 7` |
| `--after n` | no | 0 | The `next` from the previous response (≥ 0). | `--after 120` |
| `--limit n` | no | 200 | 1 to 2000 (clamped; `0` is rejected). | `--limit 50` |

### Examples

```powershell
tools\ctl.ps1 state-history com.example.app live com.example.app.ui.MainViewModel.count --limit 50
```

### Notes and limits
- Maximum time: 120 s.

---

## `ctl state-search` — Search the state history

What it is for: searches for a text in the values of the state history and tells you where it originated.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 state-search <pkg> <session\|live> <text> [--ci] [--after n] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) (`search`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<text>` | yes | — | Text to search for; `ctl.ps1` encodes it as `%XX` (max. 128 characters). | `"token abc"` |
| `--ci` | no | case-sensitive | Case-insensitive. | `--ci` |
| `--after n` | no | 0 | Continues from a previous `scannedTo` (≥ 0). | `--after 120` |
| `--limit n` | no | 50 | 1 to 500 (clamped; `0` is rejected). | `--limit 50` |

### Examples

```powershell
tools\ctl.ps1 state-search com.example.app live "token abc" --ci
```

### Notes and limits
- If there are more matches than `--limit`, or the search deadline runs out, the response carries `truncated: true` and `scannedTo` (with more matches than the limit, the `seq` of the last one returned). Continue with `--after <scannedTo>` until `truncated` is `false`.
- Maximum time: 120 s.

---

## `ctl summary` — Summary of a session

What it is for: a single response with a snapshot of the session: duration, events, threads, network by status and host, exceptions and more. It is the first look before diving into `trace`, `net` or `exceptions`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 summary <pkg> <session\|live>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_summary`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | `live` (the most recent session) or an integer session id greater than 0 (it comes from [`ctl sessions`](ctl-lanzar.md)). Any other value gives «pedido no válido». | `live` |

### Examples

```powershell
tools\ctl.ps1 summary com.example.app live
```

Returns a JSON with `sessionId`, `pid`, `versionName`, `startedAt`/`endedAt` (ms epoch), `durationMs`, `live` (`true` if the session is still open), counters `events`, `hooks` and `dropped`, the threads seen (`threads.count` and `threads.names`) and the session's network and exception aggregates. With `live`, if the last session has already ended, the summary is for that session (`live:false`).

### Notes and limits
- Maximum time: 120 s (it walks the whole session; on huge sessions it takes a while).
- Related: `ctl net`, `ctl exceptions`, `ctl profile`.

---

## `ctl trace-set` — Turn the live trace on, off and filter it

What it is for: turns the method trace of a live session on or off without relaunching the app, and sets the class-prefix filters. It is the way to «time» the trace: turn it on, tap something in the app, turn it off and read with `ctl methods-live` or `ctl trace`. Leaving it on for a long time slows down packed or anti-tamper apps.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 trace-set <pkg> [--on \| --off] [--include p1,p2] [--exclude p1,p2]` |
| **Permission** | None (requires a live session with the agent connected) |
| **MCP equivalent** | [`inspector_trace_set`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (with a live session). | `com.example.app` |
| `--on` | no | does not change the state | Turns the method trace on. Cannot be used together with `--off`. | `--on` |
| `--off` | no | does not change the state | Turns the trace off. Cannot be used together with `--on`. | `--off` |
| `--include prefixes` | no | no filter | Class prefixes to include, comma-separated with no spaces (up to 32; empty ones are ignored). | `--include com.example.app.,okhttp3.` |
| `--exclude prefixes` | no | no filter | Class prefixes to exclude, same format and cap. | `--exclude io.analytics.,java.` |

**At least one** of `--on`, `--off`, `--include` or `--exclude` is required; otherwise the server replies «trace-set necesita al menos --on/--off, o --include/--exclude…».

### Examples

```powershell
tools\ctl.ps1 trace-set com.example.app --include com.example.app. --exclude java.
tools\ctl.ps1 trace-set com.example.app --on
tools\ctl.ps1 trace-set com.example.app --off
```

Returns what was sent, e.g. `{"pkg":"com.example.app","on":true,"include":[],"exclude":[],"sent":true}`. It is fire-and-forget: it does not confirm that the agent applied it.

### Notes and limits
- With no connected agent it replies «sin conexión con el agente de …: lánzala de nuevo con `app-launch`».
- The prefixes travel as they are (no `%XX`): do not use spaces.
- Maximum time: 30 s.

---

## `ctl methods-live` — Methods seen live

What it is for: lists, page by page, the methods the agent has seen run in the current session (class, name and signature), with the agent's raw names (in obfuscated apps these are the real ones from execution). It is the natural output of `ctl trace-set`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 methods-live <pkg> [--after n] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_methods_live`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--after n` | no | 0 | Cursor: the `next` from the previous response (integer 0 to 2147483647); 0 = from the start. | `--after 3240` |
| `--limit n` | no | 200 | Rows per page, 1 to 500; out of range gives «pedido no válido». | `--limit 50` |

### Examples

```powershell
tools\ctl.ps1 methods-live com.example.app --limit 50
tools\ctl.ps1 methods-live com.example.app --after 3240 --limit 50
```

Returns `{sessionId, live, next, methods:[{id, class, name, sig}, …]}`. Request the next page with `--after <next>` until `methods` comes back empty. If the session is live and there are no methods yet, it adds a `hint` reminding you to turn the trace on with `trace-set --on`.

### Notes and limits
- Operates on the app's most recent session (live or the last one that ended).
- Maximum time: 30 s.

---

## `ctl state-value` — Full value of a state change

What it is for: `state-history` and `state-search` trim long values; with `state-value` you read, in chunks, the full value of a specific state event.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 state-value <pkg> <session\|live> <seq> [--offset n] [--limit n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) (`value`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<seq>` | yes | — | Number of the state event (integer > 0): the `seq` given by `ctl state-history` and `ctl state-search`. | `120` |
| `--offset n` | no | 0 | Character to start reading from (integer ≥ 0). | `--offset 4096` |
| `--limit n` | no | 4096 | Characters to return, 1 to 16384. | `--limit 8192` |

### Examples

```powershell
tools\ctl.ps1 state-value com.example.app live 120 --limit 8192
```

Returns the chunk of the value with its position. If the `seq` does not exist in that session it replies `{"sessionId":…,"seq":…,"error":"no existe ese evento de estado en la sesión"}` (with no process error code).

### Notes and limits
- First set up a watch with `ctl state` and let it change; the `seq` values come from its history.
- Maximum time: 120 s.

---

## `ctl prefs` — The app's SharedPreferences

What it is for: lists the app's SharedPreferences files, or shows the already parsed content of one. It reads the data dir as root through the daemon, with no session or agent.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 prefs <pkg> [<file>]` |
| **Permission** | The app must be enabled in the Inspector (otherwise: «la app no está habilitada en el Inspector») |
| **MCP equivalent** | [`inspector_prefs`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<file>` | no | lists all | Name of the prefs file **without** `.xml`: 1 to 200 characters of `A-Za-z0-9_.-`. | `settings` |

### Examples

```powershell
tools\ctl.ps1 prefs com.example.app
tools\ctl.ps1 prefs com.example.app settings
```

With no file it returns `{"files":["settings", …]}`; with a file, `{"name":"settings","values":{key: value, …}}`.

### Notes and limits
- Read-only. For the raw XML use `ctl read-file` with `shared_prefs/<file>.xml`.
- Maximum time: 60 s.

---

## `ctl read-file` — Read a file from the data dir

What it is for: reads, in chunks, a file from the app's data directory (preferences, databases, caches, its own files) via root. Read-only.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 read-file <pkg> <path> [--offset n] [--len n] [--enc text\|hex\|base64]` |
| **Permission** | The app must be enabled in the Inspector |
| **MCP equivalent** | [`inspector_file`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<path>` | yes | — | Path **relative to the data dir** (up to 300 characters); a path that escapes it gives «no existe ese archivo dentro del data dir». `ctl.ps1` encodes it as `%XX`: type it normally. | `shared_prefs/settings.xml` |
| `--offset n` | no | 0 | Byte to start reading from (integer ≥ 0). | `--offset 4096` |
| `--len n` | no | 4096 | Bytes to read, 1 to 65536. | `--len 16384` |
| `--enc e` | no | `text` | Encoding of `data`: `text`, `hex` or `base64`. | `--enc hex` |

### Examples

```powershell
tools\ctl.ps1 read-file com.example.app shared_prefs/settings.xml --len 200
tools\ctl.ps1 read-file com.example.app databases/app.db --len 16 --enc hex
```

Returns `{pkg, path, offset, len, total, enc, data}`: `total` is the file size; to continue, repeat with `--offset <offset+len>`. In `text` a UTF-8 character is never split (`len` may be slightly less than requested).

### Notes and limits
- Maximum time: 60 s.
- To query a database with SQL, prefer `ctl sqlite`.

---

## `ctl sqlite` — Query an app SQLite database

What it is for: runs read-only SQL against a database in the app's data dir, on the device and with Android's SQLite engine, without pulling the database to the PC. Writes still in the WAL are visible too.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 sqlite <pkg> <db> "<query>" [--max n]` |
| **Permission** | The app must be enabled in the Inspector |
| **MCP equivalent** | [`inspector_sqlite`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<db>` | yes | — | Database path **relative to the data dir** (up to 300 characters). `ctl.ps1` encodes it as `%XX`. | `databases/app.db` |
| `<query>` | yes | — | SQL on **a single line** (up to 1000 characters, no line breaks); put it in quotes. `ctl.ps1` encodes it as `%XX`. A write gives an error (the database is opened read-only). | `"select name from sqlite_master where type='table'"` |
| `--max n` | no | 100 | Maximum rows to return, 1 to 1000. | `--max 500` |

### Examples

```powershell
tools\ctl.ps1 sqlite com.example.app databases/app.db "select name from sqlite_master where type='table'"
tools\ctl.ps1 sqlite com.example.app databases/app.db "select * from users" --max 20
```

Returns `{columns, rows, rowCount, truncated}`; `truncated:true` if there were more rows than `--max`.

### Notes and limits
- Maximum time: 60 s.
- To see the schema: `select name, sql from sqlite_master`.
