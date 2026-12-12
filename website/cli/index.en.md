# CLI reference

App Inspector ships **two CLIs** for the PC. They do almost the same as the [MCP](../mcp/index.md), but from the terminal.

| | `ctl` | `inspector` (Node) |
|---|---|---|
| **What it is** | `InspectorCtl` (Kotlin), runs **as root on the device** through `app_process` | Node CLI on the PC, talks to the app through `adb forward` |
| **How to invoke it** | `tools\ctl.ps1 <command> …` (PowerShell, Windows) | `node tools/inspector-cli/bin/inspector.js <command> …` (or `inspector` if you link it with npm) |
| **Coverage** | The most complete: launch, observe, heap, native memory, intervene, hwbp, batch `mem`/`ivs` | The same operations as the MCP tools (`lib/ops.js`, `lib/tools.js`) |
| **Output** | A single `ok …` / `err …` line or JSON (see below) | One-line JSON, or text with `--human` |
| **Use it when** | You need a command the Node CLI doesn't have, or you work without Node | You want the same as the MCP from scripts, or there is an equivalent MCP tool |

`inspector tool` gives you terminal access to **all** the MCP tools (same schema and JSON arguments); `inspector tools` lists them.

If you already use Claude, the [MCP](../mcp/index.md) is the normal path; these CLIs are for scripts, debugging and commands that have no MCP tool.

## Requirements

- A **rooted** device or emulator, with the App Inspector app installed and the daemon active (see [install the app](../instalar-app.md)).
- **adb** on the PC. `ctl` also needs PowerShell; `inspector` needs **Node ≥ 21**.
- The target app must be **enabled** in the Inspector's *Apps* screen. Commands that call or intervene also need *Allow call* / *Allow intervene* («Permitir llamar» / «Permitir intervenir» in the app), which you open with `allow-call`, `iv allow` or `inspector permission`.

## Choosing the device

Both CLIs use the same rule, in this order:

1. `inspector --serial <serial> …` (Node CLI only).
2. The `ANDROID_SERIAL` environment variable.
3. The only ready device in `adb devices`.

With several devices and no choice made, they fail with the list of serials. `tools\ctl.ps1` only supports `ANDROID_SERIAL` (it has no `--serial`):

```powershell
$env:ANDROID_SERIAL = "emulator-5554"
tools\ctl.ps1 status
```

## Sessions: `<session|live>`

Many read commands ask for `<session|live>`: the id of a recorded session (list them with `sessions <pkg>`) or the word `live` for the session that is running right now.

## Output format

- **`ctl`**: control commands (`status`, `stop`, `agents`, `app-launch`…) print `ok …` on success; errors come out as `err <message>` (or the bare message) and the process exits with a non-zero code (`2` with the usage text if the arguments don't fit). Query commands (trace, network, heap…) return the app's JSON as is. `snapshot --png` and `dump` have their own text output (see [ctl-lanzar](ctl-lanzar.md)); `pcap` and `pdump` accept `--out <file-on-the-PC>` to download the file (see [ctl-nativo](ctl-nativo.md)).
- **`inspector`**: prints one-line JSON; with `--human` it shows indented text. Errors come out as `{"error": "…"}` (or `error: …` with `--human`) and the exit code is `2` (wrong usage), `3` (device or connection) or `4` (Inspector or internal error). Global options go before the command: `--serial <s>`, `--human`, `--no-verify-peer`.

## Text with spaces or special characters (`%XX`)

The line travels through the device's `sh` and is split on spaces, so `tools\ctl.ps1` **rejects** any argument that is not `A-Z a-z 0-9 _ . : / = , @ % + $ [ ] -` (`argumento no permitido: …`). For free text, the wrapper encodes it by itself in these cases:

| Command | What it encodes |
|---|---|
| `heap-text` | the text to search for (max. 128 characters) |
| `find-value` | the text to search for (max. 128 characters) |
| `capture`, `captures` | the value of `--sig` and `--text` |
| `net-capture-rule` | the URL pattern (not `list`/`clear`) |
| `get` | the target |
| `call` | the class.method and the values of `--on` and `--sig` |
| `native-hook` | the value of `--dump` |
| `heap`, `statics`, `object` | array classes with `[` or `;` |
| `native-find` | the pattern, only with `--text` |
| `ui-input` | the value of `--text` |
| `trace` | the value of `--match` and `--match-re` |
| `state-search`, `state-history` | the text / the id |
| `read-file`, `sqlite` | the path (and the SQL of `sqlite`) |
| `state watch`, `state unwatch`, `state from-view` | the id, and `--sig` / `--class` |

In the other commands (for example `rule`, `net-rule`, `iv`, `ivs`) the text must be **already encoded by you** (also `bp`/`rule`, `read-file`, `sqlite`) as `%XX` (UTF-8): `%20` is the space, `%2A` is `*`, `%22` is a double quote. What the wrapper encodes you write **normally**: if you already pass it as `%XX`, it is encoded again (`%` becomes `%25`), just like in `heap-text` or `find-value`. The JSON arguments of `call` are written normally; the wrapper encodes them and `InspectorCtl` decodes them.

The Node CLI doesn't have this limitation: it receives the arguments as they are (put them in quotes in your shell).

## Timeouts

- **`ctl`**: each command has its own deadline when talking to the app: 15 s (`ui-tap`, `ui-swipe`, `ui-input`), 30 s by default (`screen`, `ui`, `sessions`, `apps`…), 75 s (`bp`, `rule`, `iv`; `bp wait` waits up to 60 s), 90 s (memory and native; `alloc` adds its window), 120 s (`trace`, `events`, `net`, `app-launch`, `profile`…) and 180 s (`call`).
- **`inspector`**: 30 s per request unless the operation asks for a different deadline; `launch --wait [seconds]` accepts up to 120 s and the `--timeout` of `call` must be positive.

## All `ctl` commands

| Command | What it's for | Page |
|---|---|---|
| `launch` | Launch an app with the agent from the daemon | [ctl-lanzar](ctl-lanzar.md) |
| `app-launch` | Launch an app through the Inspector app | [ctl-lanzar](ctl-lanzar.md) |
| `app-reconnect` | Reconnect to an already injected agent | [ctl-lanzar](ctl-lanzar.md) |
| `stop` | Stop an app's session | [ctl-lanzar](ctl-lanzar.md) |
| `status` | Daemon status | [ctl-lanzar](ctl-lanzar.md) |
| `agents` | Connected agents of an app | [ctl-lanzar](ctl-lanzar.md) |
| `apps` | Inspectable apps and their permissions | [ctl-lanzar](ctl-lanzar.md) |
| `allow-call` | Turn *Allow call* on or off | [ctl-lanzar](ctl-lanzar.md) |
| `sessions` | List an app's sessions | [ctl-lanzar](ctl-lanzar.md) |
| `snapshot` | Screen snapshot (JSON or PNG) | [ctl-lanzar](ctl-lanzar.md) |
| `mapping` | Upload an R8 `mapping.txt` | [ctl-lanzar](ctl-lanzar.md) |
| `plan` | Plan hooks from a `mapping.txt` | [ctl-lanzar](ctl-lanzar.md) |
| `dump` | Dump a pid's trace for a few seconds | [ctl-lanzar](ctl-lanzar.md) |
| `trace` | Method trace of a session | [ctl-observar](ctl-observar.md) |
| `events` | Events by category | [ctl-observar](ctl-observar.md) |
| `net` | List of network requests | [ctl-observar](ctl-observar.md) |
| `net-get` | One full network request | [ctl-observar](ctl-observar.md) |
| `net-pin` | Pin a request so it is not evicted | [ctl-observar](ctl-observar.md) |
| `net-capture-rule` | Store in full the URLs that match a pattern | [ctl-observar](ctl-observar.md) |
| `screen` | Current screen | [ctl-observar](ctl-observar.md) |
| `ui` | View tree | [ctl-observar](ctl-observar.md) |
| `ui-tap` | Tap a view through accessibility | [ctl-observar](ctl-observar.md) |
| `ui-swipe` | Swipe or scroll | [ctl-observar](ctl-observar.md) |
| `ui-input` | Type text or keys | [ctl-observar](ctl-observar.md) |
| `exceptions` | A session's exceptions | [ctl-observar](ctl-observar.md) |
| `follow` | Follow a value or a method's return | [ctl-observar](ctl-observar.md) |
| `anaperf` | Indexing write retention | [ctl-observar](ctl-observar.md) |
| `profile` | Thread timing profile | [ctl-observar](ctl-observar.md) |
| `jank` | Call tree and main-thread jank | [ctl-observar](ctl-observar.md) |
| `taps` | Taps and screen changes | [ctl-observar](ctl-observar.md) |
| `tap` | What ran after tap n | [ctl-observar](ctl-observar.md) |
| `find-value` | Where a value appeared | [ctl-observar](ctl-observar.md) |
| `state` | Live state (watched fields) | [ctl-observar](ctl-observar.md) |
| `state-history` | History of a watched value | [ctl-observar](ctl-observar.md) |
| `state-search` | Search for a value in the state history | [ctl-observar](ctl-observar.md) |
| `state-value` | Full value of a state change | [ctl-observar](ctl-observar.md) |
| `summary` | Summary of a session | [ctl-observar](ctl-observar.md) |
| `trace-set` | Turn the live trace on, off and filter it | [ctl-observar](ctl-observar.md) |
| `methods-live` | Methods seen live | [ctl-observar](ctl-observar.md) |
| `prefs` | The app's SharedPreferences | [ctl-observar](ctl-observar.md) |
| `read-file` | Read a file from the data dir | [ctl-observar](ctl-observar.md) |
| `sqlite` | Query one of the app's SQLite databases | [ctl-observar](ctl-observar.md) |
| `heap-histo` | Heap histogram | [ctl-memoria](ctl-memoria.md) |
| `heap` | Instances of a class | [ctl-memoria](ctl-memoria.md) |
| `object` | Inspect an object | [ctl-memoria](ctl-memoria.md) |
| `referrers` | Who references an object | [ctl-memoria](ctl-memoria.md) |
| `pin` | Pin a handle | [ctl-memoria](ctl-memoria.md) |
| `unpin` | Release a handle | [ctl-memoria](ctl-memoria.md) |
| `statics` | A class's static fields | [ctl-memoria](ctl-memoria.md) |
| `heap-text` | Search for text in the heap | [ctl-memoria](ctl-memoria.md) |
| `read` | Read a handle's content | [ctl-memoria](ctl-memoria.md) |
| `classes` | List classes by interface or shape | [ctl-memoria](ctl-memoria.md) |
| `capture` | Arm object captures for a method | [ctl-memoria](ctl-memoria.md) |
| `captures` | Query captures | [ctl-memoria](ctl-memoria.md) |
| `capture-ops` | Captures grouped by operation | [ctl-memoria](ctl-memoria.md) |
| `capture-get` | One full capture | [ctl-memoria](ctl-memoria.md) |
| `alloc` | Record allocations for a few seconds | [ctl-memoria](ctl-memoria.md) |
| `dex-scan` | Look for dex in memory | [ctl-memoria](ctl-memoria.md) |
| `mem` | Batch memory queries from a file | [ctl-memoria](ctl-memoria.md) |
| `modules` | Loaded native modules | [ctl-nativo](ctl-nativo.md) |
| `native-read` | Read native memory | [ctl-nativo](ctl-nativo.md) |
| `native-find` | Search for bytes or text in native memory | [ctl-nativo](ctl-nativo.md) |
| `native-hook` | Inline native hooks | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp` | One-shot hardware breakpoint | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-watch` | Persistent hardware breakpoint | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-poll` | Poll a persistent hwbp | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-stop` | Stop a persistent hwbp | [ctl-nativo](ctl-nativo.md) |
| `native-hwbp-resume` | Resume a frozen process | [ctl-nativo](ctl-nativo.md) |
| `pcap` | Network capture to `.pcap` | [ctl-nativo](ctl-nativo.md) |
| `pdump` | Dump another process's memory | [ctl-nativo](ctl-nativo.md) |
| `get` | Read a value (field, static, handle) | [ctl-intervenir](ctl-intervenir.md) |
| `methods` | A class's methods | [ctl-intervenir](ctl-intervenir.md) |
| `call` | Call a method | [ctl-intervenir](ctl-intervenir.md) |
| `bp` | Breakpoints | [ctl-intervenir](ctl-intervenir.md) |
| `rule` | Value rules (return and arguments) | [ctl-intervenir](ctl-intervenir.md) |
| `iv` | Intervention status, log and permission | [ctl-intervenir](ctl-intervenir.md) |
| `net-rule` | Rules that replace network responses | [ctl-intervenir](ctl-intervenir.md) |
| `ivs` | Batch interventions from a file | [ctl-intervenir](ctl-intervenir.md) |

## All `inspector` (Node) commands

Details in [Node CLI](node.md). `help` and `devices` have no exact MCP equivalent (`help` = `inspector_help`; `devices` = `inspector_device list`).

| Command | MCP equivalent | Page |
|---|---|---|
| `devices` | [`inspector_device`](../mcp/primeros-pasos.md) (`list`) | [node](node.md) |
| `help` | [`inspector_help`](../mcp/primeros-pasos.md) | [node](node.md) |
| `apps` | [`inspector_apps`](../mcp/primeros-pasos.md) | [node](node.md) |
| `launch` | [`inspector_launch`](../mcp/primeros-pasos.md) | [node](node.md) |
| `analyze` | [`inspector_analyze`](../mcp/primeros-pasos.md) | [node](node.md) |
| `reconnect` | [`inspector_reconnect`](../mcp/primeros-pasos.md) | [node](node.md) |
| `permission` | [`inspector_permission`](../mcp/primeros-pasos.md) | [node](node.md) |
| `screen` | [`inspector_screen`](../mcp/pantalla.md) | [node](node.md) |
| `ui` | [`inspector_ui_tree`](../mcp/pantalla.md) | [node](node.md) |
| `screenshot` | [`inspector_screenshot`](../mcp/pantalla.md) | [node](node.md) |
| `tap` | [`inspector_tap`](../mcp/pantalla.md) | [node](node.md) |
| `input` | [`inspector_input`](../mcp/pantalla.md) | [node](node.md) |
| `get` | [`inspector_get`](../mcp/heap-java.md) | [node](node.md) |
| `methods` | [`inspector_methods`](../mcp/heap-java.md) | [node](node.md) |
| `methods-live` | [`inspector_methods_live`](../mcp/traza-y-estado.md) | [node](node.md) |
| `call` | [`inspector_call`](../mcp/llamar-e-intervenir.md) | [node](node.md) |
| `pin` / `unpin` | [`inspector_pin`](../mcp/heap-java.md) | [node](node.md) |
| `find-value` | [`inspector_find_value`](../mcp/traza-y-estado.md) | [node](node.md) |
| `read` | [`inspector_object`](../mcp/heap-java.md) (reading a handle) | [node](node.md) |
| `dex-dump` | [`inspector_dex_dump`](../mcp/heap-java.md) | [node](node.md) |
| `state` | [`inspector_state`](../mcp/traza-y-estado.md) | [node](node.md) |
| `prefs` | [`inspector_prefs`](../mcp/almacenamiento.md) | [node](node.md) |
| `read-file` | [`inspector_file`](../mcp/almacenamiento.md) | [node](node.md) |
| `sqlite` | [`inspector_sqlite`](../mcp/almacenamiento.md) | [node](node.md) |
| `net-pin` | [`inspector_network`](../mcp/red.md) (pin) | [node](node.md) |
| `net-capture-rule` | [`inspector_network`](../mcp/red.md) (capture-rule) | [node](node.md) |
| `pcap` | [`inspector_pcap`](../mcp/red.md) | [node](node.md) |
| `pdump` | [`inspector_native_dump`](../mcp/memoria-nativa.md) | [node](node.md) |
| `tools` | [MCP reference](../mcp/index.md) (tool list) | [node](node.md) |
| `tool` | Any MCP tool (`inspector tool <name> '<json>'`) | [node](node.md) |
| `raw` | — (direct request to the socket) | [node](node.md) |
