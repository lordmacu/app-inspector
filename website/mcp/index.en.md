# MCP reference

The `app-inspector` MCP server (`tools/inspector-cli/bin/mcp.js`) exposes **58 `inspector_*` tools** to Claude. Claude calls them like any other tool: you describe what you want to find out and it picks the tool, fills in the parameters and reads the response. The server talks to the device through `adb`. To install it, see [Install the MCP](../instalar-mcp.md).

The pages in this reference group the tools by topic. Each tool has its own section with permission, parameters, examples and limits. Further down is the [table of all tools](#all-tools).

## Common concepts

### First move: `inspector_help`

When in doubt, call `inspector_help` **with no arguments**. It returns the index: `primerPaso` (the flow), `herramientas` (all the tools with their title) and `index` (the topics). With `topic` it gives the detail of a topic. See [getting started](primeros-pasos.md).

### The `pkg` parameter

Almost every tool asks for `pkg`: the app's package (for example `com.example.app`). The exceptions are `inspector_apps`, `inspector_help`, `inspector_panel` and `inspector_device`. The app must be **enabled** in the Inspector; `inspector_apps` lists the ones that already are.

### The three gates per app

Each app has three gates, **off by default**:

| Gate | What it allows | How to change it |
|---|---|---|
| **Enabled** | The Inspector can observe it (trace, network, screen, heap…). | In the Inspector app on the phone (or with `inspector_analyze` and `apkPath`, which enables it). |
| **Allow call** («Permitir llamar» in the app) | Running the app's methods (`inspector_call`, `inspector_webview` `enable`). | `inspector_permission` with `permission: "call"`. |
| **Allow intervene** («Permitir intervenir» in the app) | Changing its behavior: breakpoints, rules, native hooks, taps, swipes and text. | `inspector_permission` with `permission: "intervene"`. |

`inspector_permission` changes the setting instantly, with no confirmation on the phone, and it is recorded in the intervention log; if the app is already live and was launched without that permission, the response carries `relaunch: true` and you must relaunch it for the change to take effect. Details in [getting started](primeros-pasos.md). Without the required permission, the tool responds with an error (`isError`).

### `--read-only` mode

If you start the server with `--read-only` (or `APP_INSPECTOR_READ_ONLY=1`), **11 action tools** are removed and 47 remain. They are the ones marked with † in the table (those with `removedInReadOnly: true` in their entry): `inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission` and `inspector_undo_all`. Other tools remain available but reject some of their actions; each section says so under "In `--read-only`".

### Truncated responses and pagination

Each response fits in about **24 KB**. If it has to be cut, the response carries `truncated: true`. To continue:

- `inspector_trace` and `inspector_events` return `next`: pass it as `after` in the next call.
- `inspector_find_value` and `inspector_state` `search` return `scannedTo`: use it as `after`.
- Byte reads (`inspector_file`, `inspector_object`, `inspector_native_read`…) are requested in chunks with `offset` and `len`; going over the cap gives a usage error.

### Sessions and recording

A **session** is a capture of an app (the live one and the saved ones). Many tools accept `session`: a numeric id or `"live"` (the default: the live one or the last saved). `inspector_sessions` lists the ids. Trace, events, network and captures are recorded while the app runs launched with the agent: use `inspector_launch` with `trace: true`. Some tools, such as `inspector_screenshot`, need a session that is recording.

### Object handles and `inspector_pin`

The heap tools (`inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_call`) return **handles**: references to live objects in the app, such as `#3` or `com.example.app.net.ApiClient@1a2b3c`. You can pass them as `ref`, `on`, etc. A handle can stop existing after a garbage collection (GC): `inspector_pin` pins it so it survives between calls. Release the ones you no longer use.

### Errors (`isError`)

When a tool fails, it responds with `isError: true` and a message. Typical cases:

- **Missing permission**: turn on the gate with `inspector_permission` and repeat.
- **App not enabled**: enable it in the Inspector on the phone.
- **Accessibility off or `inspectord` down**: the MCP tries to fix it on its own; if not, use `inspector_device` with `action: "prepare"`.
- **Invalid parameter** (usage error): the message says which one; check ranges and caps in the tool's section.
- **Unsupported command**: the installed Inspector is older than the MCP; update the app.

## All tools

† = removed with `--read-only`.

| Tool | Purpose | Permission | Page |
|---|---|---|---|
| `inspector_device` | Active device | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_help` | App Inspector help | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_panel` | Web panel | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_apps` | Inspectable apps | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_permission` † | App permissions | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_sessions` | App sessions | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_mapping` | Upload mapping.txt (deobfuscate) | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_intervention` | Intervention status and log | None | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_summary` | Session summary | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_launch` | Relaunch the app | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_analyze` | Analyze the app (install + enable + launch + expert) | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_reconnect` | Reconnect to the app | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_stop` | Stop the app | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_undo_all` † | Undo everything | None | [primeros-pasos](primeros-pasos.md) |
| `inspector_trace` | Method trace | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_trace_set` | Trace on/off + live filters | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_methods_live` | Methods seen live | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_events` | Events by category | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_find_value` | Find a value | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_state` | Live state | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_analysis` | Analysis of a recorded session | None | [traza-y-estado](traza-y-estado.md) |
| `inspector_network` | Network | None | [red](red.md) |
| `inspector_export_postman` | Export to Postman | None | [red](red.md) |
| `inspector_pcap` | Network capture to .pcap | None | [red](red.md) |
| `inspector_webview` † | WebView: debugging, network and JS | *Allow call* (`enable` only) | [red](red.md) |
| `inspector_screen` | Current screen | None | [pantalla](pantalla.md) |
| `inspector_ui_tree` | View tree | None | [pantalla](pantalla.md) |
| `inspector_screenshot` | Screenshot (PNG) | None | [pantalla](pantalla.md) |
| `inspector_tap` † | Tap a view | *Allow intervene* | [pantalla](pantalla.md) |
| `inspector_swipe` † | Swipe / scroll | *Allow intervene* | [pantalla](pantalla.md) |
| `inspector_input` † | Type text or keys | *Allow intervene* | [pantalla](pantalla.md) |
| `inspector_heap_find` | Instances on the heap | None | [heap-java](heap-java.md) |
| `inspector_object` | Inspect an object | None | [heap-java](heap-java.md) |
| `inspector_get` | Read a value | None | [heap-java](heap-java.md) |
| `inspector_methods` | Methods of a class | None | [heap-java](heap-java.md) |
| `inspector_classes` | List classes by interface or shape | None | [heap-java](heap-java.md) |
| `inspector_pin` † | Pin or release a handle | None | [heap-java](heap-java.md) |
| `inspector_dex_dump` | Dump in-memory dex to the PC | None | [heap-java](heap-java.md) |
| `inspector_capture` | Object captures of a method | None | [capturas](capturas.md) |
| `inspector_prefs` | The app's SharedPreferences | None | [almacenamiento](almacenamiento.md) |
| `inspector_file` | Read a file from the app's data dir | None | [almacenamiento](almacenamiento.md) |
| `inspector_sqlite` | Query one of the app's SQLite DBs | None | [almacenamiento](almacenamiento.md) |
| `inspector_call` † | Call a method | *Allow call* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_breakpoint` † | Breakpoints | *Allow intervene* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_rule` † | Value and network rules | *Allow intervene* | [llamar-e-intervenir](llamar-e-intervenir.md) |
| `inspector_modules` | Loaded native modules | None | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_read` | Read native memory | None | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_find` | Search bytes/text in native memory | None | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_crypto_scan` | Locate crypto by its constants | None | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_dump` | Dump a native memory region to the PC | None | [memoria-nativa](memoria-nativa.md) |
| `inspector_native_hook` † | Arbitrary native hooks | *Allow intervene* | [hooks-nativos](hooks-nativos.md) |
| `inspector_native_trace_value` | Trace who reads/writes a value in memory | None | [hooks-nativos](hooks-nativos.md) |
| `inspector_native_hwbp` | HW breakpoint in another process (agentless) | None | [hwbp](hwbp.md) |
| `inspector_native_hwbp_watch` | Persistent HW breakpoint (watch) | None; *Allow intervene* with `stop:true` | [hwbp](hwbp.md) |
| `inspector_native_hwbp_poll` | Poll a persistent hwbp | None | [hwbp](hwbp.md) |
| `inspector_native_hwbp_stop` | Stop a persistent hwbp | None | [hwbp](hwbp.md) |
| `inspector_native_hwbp_resume` | Resume a frozen process (freeze-on-hit) | *Allow intervene* | [hwbp](hwbp.md) |


## Typical end-to-end flow

1. **Device and help.** `inspector_device` with `action: "list"` to see the active device; `inspector_help` with no arguments if in doubt.
2. **Pick the app.** `inspector_apps` lists the known apps with their permissions. Choose an enabled `pkg`.
3. **Launch with trace.** `inspector_launch` with `pkg`, `trace: true` and `wait: true` (or `inspector_analyze` to install, enable and launch).
4. **Look at the screen.** `inspector_screen`, `inspector_ui_tree` and `inspector_screenshot` tell you what the user sees.
5. **Observe.** `inspector_trace` and `inspector_events` (what runs), `inspector_network` (requests) and `inspector_find_value` (where a value comes from).
6. **Dig deeper.** `inspector_heap_find` and `inspector_object` to read objects; `inspector_capture` to see what a method returns.
7. **Intervene, with permission.** `inspector_permission` opens the gate; then `inspector_call`, `inspector_breakpoint`, `inspector_rule`, `inspector_tap` or `inspector_input`.
8. **Clean up.** `inspector_undo_all` removes rules and breakpoints, and `inspector_pin` with `unpin` releases the handles.
