# Getting started: device, apps, session and permissions

These are the tools you start and finish any analysis with: see what help is available, choose the device, choose the app, open the permission gates, launch the app with trace, recover a dropped session and undo whatever you touched.

Typical flow:

1. [`inspector_help`](#inspector_help-app-inspector-help) with no arguments: the index and the flow.
2. [`inspector_device`](#inspector_device-active-device) `list` (and `use` if there are several devices).
3. [`inspector_apps`](#inspector_apps-inspectable-apps): choose an enabled package.
4. [`inspector_permission`](#inspector_permission-app-permissions): open the gates you need.
5. [`inspector_launch`](#inspector_launch-relaunch-the-app) `{trace:true}`: the app starts recording.
6. Observe with the tools for [trace and state](traza-y-estado.md), [network](red.md), [screen](pantalla.md), [heap](heap-java.md)…
7. [`inspector_undo_all`](#inspector_undo_all-undo-everything) when you finish.

!!! note
    This session talks to a single device at a time. If `inspectord` doesn't respond or the Inspector's accessibility is off, the MCP fixes it on its own before the first request, before every `launch`/`reconnect` and after a connection failure.

---

## `inspector_help` — App Inspector help

Purpose: it is the first move when you don't know where to start. With no arguments it returns the full index: `primerPaso` (the flow), `herramientas` (all the tools with their title) and `index` (the topics).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `topic` | string | no | — (without it, the index) | Help topic: one of the topics below (free text; an unknown one gives an error with the list). | `"topic": "permisos"` |
| `section` | string (1–100 chars) | no | — | Only that `## ` section of the topic: its leading number (`"0"` matches `## 0. Receta…`) or the start of its title. A long topic without `section` brings `sections` (the titles) and the beginning. | `"section": "0"` |

Available topics: `flujo`, `permisos`, `limites`, `herramientas`, `estado`, `red`, `memoria`, `api`, `intervenir`, `tls-nativo`, `hooks-nativos`, `memoria-nativa`, `estado-en-vivo`, `panel`, `memcap`. An unknown topic gives an error with the list of topics.

### Examples

**The full index:**

```json
{}
```

You get `primerPaso`, `herramientas` and `index`.

**A specific topic:**

```json
{ "topic": "permisos" }
```

**Only one section of a long topic:**

```json
{ "topic": "estado-en-vivo", "section": "0" }
```

### Notes and limits

- The `estado` topic is not the app's live state: it is the Inspector's current situation (device, read-only, panel, apps and permissions). The app's live state is the `estado-en-vivo` topic and the [inspector_state](traza-y-estado.md) tool.
- Long topics arrive truncated with the `sections` list: request one with `section`.
- Most topics are read from the repo's manuals (`tools/inspector-cli/help/`); the `herramientas` topic is generated from the code.

---

## `inspector_device` — Active device

Purpose: see which adb devices are connected, switch from one to another without restarting the MCP, or get the active device ready to inspect.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No (it doesn't touch any inspected app) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `action` | `list` \| `use` \| `prepare` | yes | — | What to do (see actions). | `"action": "use"` |
| `serial` | string (`^[A-Za-z0-9._:-]{1,64}$`) | only with `use` | — | adb serial, as it appears in `list`. | `"serial": "emulator-5554"` |

### Actions

| Action | Purpose | Parameters |
|---|---|---|
| `list` | Lists the devices (serial, state, model, emulator/physical) and marks which one this session uses. | — |
| `use` | Switches device on the fly. | `serial` |
| `prepare` | Gets the active one ready: starts `inspectord` as root if it doesn't respond and turns on the Inspector's accessibility service if it's missing. Returns `{daemon, accessibility}`: `"ya estaba"`, `"lanzado"`/`"relanzado"` or `"encendida"`. | — |

### Examples

**See what's connected:**

```json
{ "action": "list" }
```

**Switch to the chosen device:**

```json
{ "action": "use", "serial": "emulator-5554" }
```

**Force preparation of the active device:**

```json
{ "action": "prepare" }
```

### Notes and limits

- The MCP already runs `prepare` on its own before the first request, before every `launch`/`reconnect` and after a connection failure; use it by hand only if something doesn't respond.
- The web panel follows the active device: see [inspector_panel](#inspector_panel-web-panel).
- JVMTI limits are greater on physical phones than on the emulator.

---

## `inspector_apps` — Inspectable apps

Purpose: see which apps the Inspector knows about, to choose an enabled `pkg` and check which permissions each one has.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

No parameters.

### Examples

**List the apps:**

```json
{}
```

Returns, per app, the package, whether it is active/alive, the `pid`, the version and the intervene (`intervene`) and call (`allowCall`) permissions.

### Notes and limits

- An app that is not enabled can't be inspected. How to enable it: see [inspector_analyze](#inspector_analyze-analyze-the-app-install-enable-launch-expert) (with `apkPath` it enables it on its own) or the Inspector app on the phone.
- The `pid` is used as a parameter of [inspector_reconnect](#inspector_reconnect-reconnect-to-the-app).
- Permissions are changed with [inspector_permission](#inspector_permission-app-permissions).

---

## `inspector_permission` — App permissions

Purpose: turn an app's permission gates on or off from the PC, with no confirmation on the phone. Without permission, the tools that require it respond `isError`.

| | |
|---|---|
| **Permission** | None (it is the tool that grants them) |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes, if the response carries `relaunch:true` |

Each app has three gates, all off by default:

| Gate | What it enables |
|---|---|
| **App enabled** (`enabled`) | The Inspector can observe it. `inspector_apps` shows its state. It is not changed with this tool. |
| **Allow call** (`permission: "call"`; «Permitir llamar» in the app) | [inspector_call](llamar-e-intervenir.md). After turning it on with the app open, the app is relaunched (`relaunch:true`). |
| **Allow intervene** (`permission: "intervene"`; «Permitir intervenir» in the app) | [inspector_breakpoint](llamar-e-intervenir.md), [inspector_rule](llamar-e-intervenir.md), [inspector_native_hook](hooks-nativos.md) (`set`), and on the screen [inspector_tap](pantalla.md), `inspector_swipe` and [inspector_input](pantalla.md). |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `permission` | `call` \| `intervene` | yes | — | Gate to change: `call` = *Allow call*, `intervene` = *Allow intervene*. | `"permission": "call"` |
| `on` | boolean | yes | — | `true` turns it on, `false` turns it off. | `"on": true` |

### Examples

**Allow calling methods:**

```json
{ "pkg": "com.example.app", "permission": "call", "on": true }
```

If the app was open, the response carries `relaunch:true`: relaunch it with [inspector_launch](#inspector_launch-relaunch-the-app).

**Allow intervening (breakpoints, rules, taps):**

```json
{ "pkg": "com.example.app", "permission": "intervene", "on": true }
```

**Close the gate when you finish:**

```json
{ "pkg": "com.example.app", "permission": "intervene", "on": false }
```

### Notes and limits

- The setting changes instantly (no confirmation on the phone) and is recorded in the intervention log with origin PC. But if the app is already live and was launched **without** that permission, the response carries `relaunch: true`: you must relaunch it with `inspector_launch` for it to take effect (the call fails asking for it otherwise).
- The app must be enabled before allowing calls.
- [inspector_get](heap-java.md), [inspector_methods](heap-java.md), [inspector_state](traza-y-estado.md) and [inspector_capture](capturas.md) only observe and don't require these gates. [inspector_undo_all](#inspector_undo_all-undo-everything) works even if *Allow intervene* is off.
- With `--read-only` the tool doesn't exist.

---

## `inspector_launch` — Relaunch the app

Purpose: closes and reopens the app so it starts under the agent, normally with trace on. It is the step that leaves the app "recording" and creates the live session.

| | |
|---|---|
| **Permission** | None (`captures` and `preset` require not being in read-only mode) |
| **In `--read-only`** | Available (without `captures` or `preset`) |
| **Restarts or alters the app** | Yes: it closes it and opens it again (or, with `late`, attaches without relaunching) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `trace` | boolean | no | — (omitted = no trace) | Starts with method trace on. | `"trace": true` |
| `wait` | boolean | no | `false` (with `captures`/`preset`: `true`) | Waits for the app to be recording (a new live session) before responding. | `"wait": true` |
| `waitSeconds` | integer 1–120 | no | 30 (max. 120) | Timeout of `wait` in seconds. If it isn't recording in time, it gives an error. | `"waitSeconds": 60` |
| `main` | boolean | no | `false` | Includes the main (UI) thread in the trace; by default it doesn't, to avoid overloading the app. | `"main": true` |
| `nativeTls` | boolean | no | `false` | Captures the app's native TLS/BoringSSL (Cronet); by default it doesn't, it uses inline-hook. | `"nativeTls": true` |
| `webviewDbg` | boolean | no | `false` | Turns on WebView debugging (`setWebContentsDebuggingEnabled`) from startup, without "Allow calls"; then [inspector_webview](llamar-e-intervenir.md) `targets`/`eval`/`network`. | `"webviewDbg": true` |
| `memcap` | string (`.so` name, `[A-Za-z0-9_.+-]`, 1–128) | no | — | Captures the cleartext HTTP of a native client that encrypts inside its own lib (static, stripped BoringSSL, where `nativeTls` can't reach): hooks that module's `memcpy`/`memmove` via its GOT and emits `memcap` category events. | `"memcap": "libranger-jni.so"` |
| `late` | boolean | no | `false` (automatic if a packer is detected) | Attaches to the app already open and settled, without relaunching it. | `"late": true` |
| `procs` | string | no | — | Besides the main process, attaches the trace to these child processes of the app (full name, comma-separated, up to 8). The daemon watches them and injects the agent when they spawn (even on Play, up to 180 s) and each child is recorded as another session of the app, with the process in its name. Not honored by `late` or by an app with an auto-detected packer (the session says so). | `"procs": "com.example.app:catalog"` |
| `captures` | array of 1–16 objects | no | — | Arms these captures before relaunching, to capture the startup. Each object: `method` (string 3–200, required), `sig` (string 1–128), `depth` (integer 1–8), `this` (boolean), `args` (boolean), `ret` (boolean), `rate` (integer 1–1000). Same fields as `inspector_capture set`. | `"captures": [{"method": "com.example.app.net.ApiClient.sign", "depth": 2}]` |
| `preset` | `crypto` | no | — | Arms all the Java crypto in one go (`Cipher`/`Mac`/`MessageDigest`/`Signature`: init + update + doFinal/digest/sign/verify, `depth` 2). | `"preset": "crypto"` |
| `resetCaptures` | boolean | no | `false` | With `captures`: first clears all saved captures (including predicate ones). Only armed captures: it never deletes app data. | `"resetCaptures": true` |

### Modes

- **`trace`**: without it the app is relaunched but without method trace. For almost any analysis use `trace:true`.
- **`main`**: adds the main (UI) thread to the trace. It gives more UI coverage but more noise.
- **`nativeTls`**: without this, [inspector_network](red.md) doesn't see TLS traffic that goes through a native library (Cronet/BoringSSL). Turn it on for apps that use their own native client.
- **`memcap`**: when the native HTTP client ships a static BoringSSL inside its own `.so` (no exported `SSL_read`/`SSL_write`), `nativeTls` sees nothing. Pass the module name (`"libranger-jni.so"`) and the agent hooks its `memcpy`/`memmove` via the GOT: buffers that look like HTTP come out as `memcap` events (read them with [inspector_events](traza-y-estado.md) `category:"memcap"`, [inspector_find_value](traza-y-estado.md) or `inspector_export_postman`). Details: `inspector_help memcap`.
- **`webviewDbg`**: turns on WebView debugging from startup, without "Allow calls" (the live alternative is `inspector_webview action:"enable"`, which does need it). Useful to see the pages of the first launch.
- **`late`**: for apps with anti-tamper or a packer (SecNeo/DexHelper type) that crash on the splash screen if the agent enters at startup. Open the app, leave it idle (for example at the login) and call with `late:true`: it attaches without relaunching. It turns on by itself if a packer is detected. With `captures` it doesn't record the startup.
- **`procs`**: by default the trace only covers the main process. Many apps run their network/content engine in a separate **child process** (one named `package:suffix`, e.g. `com.example.app:catalog` or `:streaming`), where you'd see nothing. Pass them in `procs` (full name, comma-separated, up to 8) and the daemon **watches them and injects the agent as soon as they spawn** —even if the child doesn't start until you hit Play, up to 180 s—. Each child is recorded as **another session of the same app**, with the process in its name (`Sesión 1.0 · pid 8123 · com.example.app:catalog`): find it with [inspector_sessions](traza-y-estado.md) and pass its `id` as `session` to `inspector_trace`/`inspector_events`/`inspector_network`. `live` is still the main process. If a child doesn't show up in time, the main session says so in its `notice`. The child records the agent's trace and events; captures, watches and intervention stay with the main process. To discover the app's processes use [inspector_modules](memoria-nativa.md) with `procs:true`. Not honored by `late:true` (that path only touches the main process).
- **`captures` / `preset` / `resetCaptures`**: arm method captures before relaunching, so you catch the first calls of the startup. `preset:"crypto"` can be combined with `captures`. They are read later with [inspector_capture](capturas.md) (`list`, `get`, and `ops` to group crypto operations and recompute HMAC/digest; GCM and asymmetric come out with key and plaintext but `recomputed:"n/a"`). It stops at the first error without relaunching. Response: `{steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}`.
- **`wait` / `waitSeconds`**: the launch is asynchronous. Without `wait`, it responds `state:"starting"` and the app takes about 10 s to be recording. With `wait:true` the call waits for a new live session and also returns `{ready:true, sessionId, pid}`.

### Examples

**Normal launch with trace, waiting for the session:**

```json
{ "pkg": "com.example.app", "trace": true, "wait": true }
```

You get `{pkg, trace, started, state}` plus `{ready:true, sessionId, pid}`.

**Native TLS and main thread, with a longer timeout:**

```json
{ "pkg": "com.example.app", "trace": true, "main": true, "nativeTls": true, "wait": true, "waitSeconds": 60 }
```

**Attach to an already open app (anti-tamper):**

```json
{ "pkg": "com.example.app", "trace": true, "late": true }
```

**Also trace a child process (the engine runs in `:catalog`):**

```json
{ "pkg": "com.example.app", "trace": true, "procs": "com.example.app:catalog", "wait": true, "waitSeconds": 60 }
```

**Capture the startup crypto:**

```json
{ "pkg": "com.example.app", "trace": true, "preset": "crypto" }
```

**Capture a specific method from startup:**

```json
{
  "pkg": "com.example.app",
  "trace": true,
  "resetCaptures": true,
  "captures": [
    { "method": "com.example.app.net.ApiClient.sign", "depth": 2 }
  ]
}
```

### Notes and limits

- If the app isn't recording within `waitSeconds`, the call gives an error: raise the timeout (max. 120) or check with [inspector_sessions](#inspector_sessions-app-sessions).
- `captures` and `preset` are not available in `--read-only`.
- Relaunching closes the app and loses its in-memory state. If only the session dropped and the app is still alive, use [inspector_reconnect](#inspector_reconnect-reconnect-to-the-app).
- To watch the startup with [inspector_state](traza-y-estado.md), watch before the launch.
- `procs` requires a daemon that supports attaching to child processes; an old Inspector rejects the line with "this Inspector version doesn't support/rejected the arguments". Each process name must be the full one (`package`, `package:suffix` or `package.something` of the same app); any other name is rejected. If you only want to read a child's native memory without tracing it, you don't need `procs`: use its `pid` in [inspector_modules](memoria-nativa.md)/`native_read`/`native_find`.
- If a later step is missing permission, see [inspector_permission](#inspector_permission-app-permissions).

---

## `inspector_analyze` — Analyze the app (install + enable + launch + expert)

Purpose: start an end-to-end analysis. It relaunches the app with trace (like `inspector_launch`) and provisions the `inspector-experto` subagent (it copies it to `.claude/agents/` if missing), which guides which inspector tool to use. With `apkPath`, before launching it reads the APK's package (with `aapt2`), installs it if missing (`adb install -r`) and enables it in the Inspector.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available, but not `apkPath` |
| **Restarts or alters the app** | Yes: it installs (with `apkPath`) and relaunches |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | one of `pkg` or `apkPath` | — | App package. If given together with `apkPath` it must match the APK's. | `"pkg": "com.example.app"` |
| `apkPath` | string (min. 1) | one of `pkg` or `apkPath` | — | Local path to the APK. If passed, it installs if missing and enables before launching (requires root; retries the launch if the allowlist gets overwritten). | `"apkPath": "./app-release.apk"` |
| `reinstall` | boolean | no | `false` | With `apkPath`: reinstalls (`install -r`) even if already installed; by default it uses the one that's there. | `"reinstall": true` |
| `main` | boolean | no | `false` | Also traces the main (UI) thread. | `"main": true` |
| `nativeTls` | boolean | no | `false` | Captures native TLS/BoringSSL (Cronet) from startup. | `"nativeTls": true` |
| `trace` | boolean | no | `true` | Starts with trace on. | `"trace": true` |
| `wait` | boolean | no | `true` | Waits for the app to be recording. | `"wait": true` |
| `waitSeconds` | integer 1–120 | no | 30 (max. 120) | Timeout of `wait` in seconds. | `"waitSeconds": 60` |

### Examples

**An already installed app:**

```json
{ "pkg": "com.example.app" }
```

**Install an APK, enable it and launch it with native TLS:**

```json
{ "apkPath": "./app-release.apk", "nativeTls": true }
```

Returns `{pkg, justInstalled, enabled, started, ready, sessionId, pid, helper, directive}`. `justInstalled` is `true` only if it was installed in this call.

**Reinstall a newer version:**

```json
{ "apkPath": "./app-release.apk", "reinstall": true, "main": true }
```

### Notes and limits

- You must give `pkg` or `apkPath`; otherwise, error.
- It doesn't run an analysis battery: it only prepares and launches. The full battery is driven by the repo's `analizar-apk` skill, which first asks which device to use and whether the analysis is passive or active.
- The response includes `directive`: delegate to the `inspector-experto` subagent to decide which tool to use.
- It doesn't expose `late` or `captures`; for those use [inspector_launch](#inspector_launch-relaunch-the-app).
- It needs `adb` and `aapt2` on the PC for the `apkPath` flow.

---

## `inspector_reconnect` — Reconnect to the app

Purpose: recover a session that dropped while the app is still alive, without relaunching it (and without losing its state).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No: it connects to an already injected agent |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `pid` | integer > 0 | yes | — | `pid` of the already injected app (from `inspector_sessions` or `inspector_apps`). | `"pid": 12345` |

### Examples

**Recover the session of a live process:**

```json
{ "pkg": "com.example.app", "pid": 12345 }
```

Returns `{pkg, pid, started}`.

### Notes and limits

- It only works if the agent is already injected in that `pid`. If the app died, use [inspector_launch](#inspector_launch-relaunch-the-app).
- Get the `pid` with [inspector_apps](#inspector_apps-inspectable-apps) or [inspector_sessions](#inspector_sessions-app-sessions).

---

## `inspector_sessions` — App sessions

Purpose: list an app's capture sessions (the live one and the saved ones) with their id. It is the source of the `session` parameter of other tools.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |

### Examples

**List the sessions:**

```json
{ "pkg": "com.example.app" }
```

You get the live session and the saved ones, each with its id.

### Notes and limits

- Other tools accept as `session` a numeric id or `"live"` (the live one, or the last saved).
- With the id you can request the summary: [inspector_summary](#inspector_summary-session-summary).

---

## `inspector_summary` — Session summary

Purpose: get at a glance what happened in a session: threads, network and exceptions. It is a good first step before digging deeper with [trace](traza-y-estado.md) or [network](red.md).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `session` | `"live"` or integer id > 0 (number or numeric string) | no | `"live"` | Session to summarize: the live one or the last saved if not given. | `"session": 3` |

### Examples

**Summary of the live session:**

```json
{ "pkg": "com.example.app" }
```

**Summary of a saved session:**

```json
{ "pkg": "com.example.app", "session": 3 }
```

### Notes and limits

- The id comes from [inspector_sessions](#inspector_sessions-app-sessions).
- Like the rest of the responses, it is truncated to about 24 KB (`truncated:true`).

---

## `inspector_panel` — Web panel

Purpose: open (or query) App Inspector's web panel, a browser page to look at and operate by hand the same things the MCP does (trace, events, network, exceptions, heap, object, state…).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available; in that mode the panel can't call or intervene either |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `action` | `open` \| `status` | yes | — | `open` opens the panel (idempotent); `status` only queries. | `"action": "open"` |
| `port` | integer 0–65535 | no | a free port | Port for `open`. | `"port": 8765` |

### Examples

**Open the panel:**

```json
{ "action": "open" }
```

Returns `{open, url, readOnly, serial}`; the URL is `http://127.0.0.1:<port>`.

**Open it on a fixed port:**

```json
{ "action": "open", "port": 8765 }
```

**Check whether it's open:**

```json
{ "action": "status" }
```

### Notes and limits

- It only listens on `127.0.0.1` and rejects requests with a foreign `Host` or origin, because the panel can call methods and intervene. To view it from another machine, only through an SSH tunnel.
- The panel follows the device of [inspector_device](#inspector_device-active-device) and closes when the MCP process ends.
- Detail: `inspector_help` with `topic:"panel"`.

---

## `inspector_mapping` — Upload mapping.txt (deobfuscate)

Purpose: upload an app's R8/ProGuard `mapping.txt` to the Inspector so trace, heap and state show the real names instead of the obfuscated ones. The server stores one mapping per app version.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available (it doesn't alter the app: it only stores the mapping in the Inspector) |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `path` | string | yes | — | Path of the `mapping.txt` on the PC. Must be a file of 1 byte to 200 MiB. | `"path": "mapping.txt"` |
| `version` | string | no | installed `versionName` (the one from `inspector_apps`) | `versionName` the mapping belongs to, 1 to 64 characters. If not given and the installed one can't be read, it gives an error asking for it. | `"version": "2.3.1"` |

### Examples

**Upload the mapping of the installed version:**

```json
{ "pkg": "com.example.app", "path": "C:\\proyecto\\app\\build\\outputs\\mapping\\release\\mapping.txt" }
```

**Specify the version by hand:**

```json
{ "pkg": "com.example.app", "path": "mapping.txt", "version": "2.3.1" }
```

Returns `{pkg, version, classes}`: how many classes were loaded.

### Notes and limits

- It uploads the whole file (up to 200 MiB, with a 120 s timeout). A cut halfway doesn't overwrite the good mapping.
- Use it with the mapping of **the same build** that is installed; otherwise the names won't match.
- If the server rejects the file, the error says so ("mapping rechazado: …").

---

## `inspector_stop` — Stop the app

Purpose: close the inspected app and clean up what the Inspector prepared for it. It is the MCP equivalent of `ctl stop`; to open it again use [inspector_launch](#inspector_launch-relaunch-the-app).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available (same as `inspector_launch`: it closes the app, it doesn't change its data) |
| **Restarts or alters the app** | Yes: it closes it; the live session ends |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | Package of the app to stop (a valid Android package name). | `"pkg": "com.example.app"` |

### Examples

**Stop the app:**

```json
{ "pkg": "com.example.app" }
```

Returns `{pkg, stopped: true}`.

### Notes and limits

- It doesn't just use `am force-stop`: the MCP runs `InspectorCtl stop` as root on the device and the daemon, besides closing the app, deletes the `wrap.<pkg>` files the launch left and cancels pending child-process watchers.
- It needs root and a live `inspectord`; if the daemon doesn't respond, the error says so: use [inspector_device](#inspector_device-active-device) with `action: "prepare"`.
- It doesn't delete the app's data or uninstall it. To undo rules and interventions before closing, use [inspector_undo_all](#inspector_undo_all-undo-everything).
- Command-line equivalent: [`ctl stop`](../cli/ctl-lanzar.md).

---

## `inspector_undo_all` — Undo everything

Purpose: leave the app clean when you finish (or whenever in doubt). It removes all active rules, breakpoints and pauses and resumes the threads.

| | |
|---|---|
| **Permission** | None (works even if *Allow intervene* is off) |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | It resumes paused threads; it doesn't relaunch it |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |

### Examples

**Clean everything up when you finish:**

```json
{ "pkg": "com.example.app" }
```

Returns the state after undoing.

### Notes and limits

- It covers what [inspector_breakpoint](llamar-e-intervenir.md) and [inspector_rule](llamar-e-intervenir.md) set. It doesn't turn off the permission gates: for that use [inspector_permission](#inspector_permission-app-permissions) with `on:false`.
- It doesn't delete saved captures: for that, `inspector_capture` with `action:"clear"`, or `resetCaptures` in [inspector_launch](#inspector_launch-relaunch-the-app).
