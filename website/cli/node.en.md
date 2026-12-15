# Node CLI: `inspector`

`inspector` is the PC CLI (Node >= 21) that talks to the device's Inspector through `adb`. It uses the same operations as the [MCP](../mcp/index.md) (`lib/ops.js`, `lib/tools.js`), so almost every command has an equivalent MCP tool. For memory, native hooks, breakpoints and rules use the `ctl` CLI (Kotlin, on the device) or the MCP; this CLI covers what is documented below, plus `raw` for any other socket request.

Invoke it like this (or `inspector` if you linked it with npm):

```bash
node tools/inspector-cli/bin/inspector.js [--serial s] [--human] [--no-verify-peer] <command> [args…]
```

## Global options

They go **before** the command (the command is the first word that doesn't start with `--`). `--serial`, `--human` and `--no-verify-peer` are also accepted after the command, except with `raw`, where everything that follows is sent as is.

| Option | Default | Description | Example |
|---|---|---|---|
| `--serial s` | autodetect | `adb` serial of the device. Missing value: usage error (2). | `--serial 0123456789ABCDEF` |
| `--human` | off | Indented text output (`key: value`) instead of JSON. Errors come out as `error: <message>`. | `--human` |
| `--no-verify-peer` | off | Skips the check that the `inspector.app` socket belongs to the Inspector (uid). By default it is verified before the first real request. | `--no-verify-peer` |
| `--` | — | End of options: what follows is positional even if it starts with `--` (e.g. a `find-value` text). | `find-value com.example.app -- "--token"` |

**How it chooses the device.** `--serial`; otherwise the `ANDROID_SERIAL` variable; otherwise the only device in `device` state in `adb devices`. No devices: error 3. Several: error 2 naming them (pick one with `--serial` or `ANDROID_SERIAL`). To locate `adb` it tries `ADB_PATH`, `ANDROID_HOME/platform-tools` and `%LOCALAPPDATA%\Android\Sdk\platform-tools`, and finally `adb` on the `PATH`.

**Output.** By default, a one-line JSON object on standard output. With `--human`, the same content as text. An error also goes to standard output: `{"error":"<message>"}` (or `error: <message>` with `--human`).

**Exit codes** (set by `InspectorError`):

| Code | Meaning |
|---|---|
| 0 | Success. |
| 2 | Usage error: unknown option, missing or invalid argument, disallowed output path, several devices with none chosen. |
| 3 | No device or no Inspector: `adb` fails, timed out waiting for the Inspector, accessibility off, the socket is not the Inspector's, the app did not start recording in time. Also any Node error with a text `code` (network, file system). |
| 4 | Error returned by the app or the agent (`err …` from the socket), invalid response, or internal error. If an old Inspector version rejects the request (`pedido no válido`), the message says that version doesn't support or accept the command. |
| 130 / 143 | Interrupted with Ctrl+C (SIGINT) / SIGTERM. |

**Common command options.** The options that take a value are `--serial`, `--where`, `--on`, `--timeout`, `--session`, `--obj`, `--after`, `--limit`, `--poll`, `--sig`, `--offset`, `--len`, `--enc`, `--class`, `--out`, `--view`, `--id`, `--text`, `--key`, `--from`, `--to`, `--port`, `--host`, `--iface`, `--seconds`, `--max`, `--pid`, `--filter`, `--chain`. The flags without a value are `--trace`, `--main`, `--on-main`, `--on-new`, `--human`, `--no-verify-peer`, `--inherited`, `--native-tls`, `--initial`, `--ci`, `--hw`, `--pin`, `--observe`, `--watch`, `--full`, `--off`, `--all`, `--list`, `--reinstall`, `--late`. An option outside those lists gives a usage error (`opción desconocida`). `--wait` is separate (optional value). `--timeout`, if given, must be a positive number.

**Output paths (`--out`).** Always a **relative** path inside the current directory; an absolute one, one that escapes with `..` or a symbolic link that leaves the directory gives error 2. An existing file is never overwritten.

**Timing.** Each request waits 30 s, except `launch` and `reconnect` (120 s), `sqlite` (20 s) and `call` (its `--timeout`, 5 s by default, plus 10 s).

**Full list.** The commands of this CLI are: `devices`, `help`, `apps`, `launch`, `analyze`, `reconnect`, `screen`, `ui`, `screenshot`, `tap`, `input`, `get`, `methods`, `methods-live`, `call`, `pin`, `unpin`, `find-value`, `read`, `dex-dump`, `state`, `prefs`, `read-file`, `sqlite`, `net-pin`, `net-capture-rule`, `permission`, `pcap`, `pdump`, `raw`. An unknown command gives error 2 with the usage text.

---

## `inspector devices` — adb devices

What it's for: list the devices that `adb devices -l` sees (serial, state, model, kind). It needs neither Inspector nor app.

| | |
|---|---|
| **Syntax** | `inspector [--human] devices` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_device`](../mcp/primeros-pasos.md) with `action: list` |

### Arguments and options

It takes no arguments. Each item carries `serial`, `state` (`device`, `unauthorized`, `offline`…), `model` and `kind` (`emulador` if the serial starts with `emulator-`, otherwise `físico`).

### Examples

```bash
node tools/inspector-cli/bin/inspector.js devices
```

It prints `{"devices":[…]}`. Check that the state is `device`; with `unauthorized` you have to accept debugging on the phone.

### Notes and limits
- With several ready devices, the other commands require `--serial` or `ANDROID_SERIAL`.

---

## `inspector help` — Help

What it's for: the same help as the MCP. Without a topic it gives the index; with a topic, that topic's manual.

| | |
|---|---|
| **Syntax** | `inspector help [<topic> [<section>]]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_help`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<topic>` | no | index | A help topic (`flujo`, `permisos`, `red`, `estado-en-vivo`…), `herramientas` (tool catalog) or `estado` (devices and apps of the resolved serial). An unknown topic gives error 2 with the list of topics. | `estado-en-vivo` |
| `<section>` | no | whole topic | Title or start of the title of a `##` section of the topic. If it doesn't exist, error 2 with the available sections. | `0` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js help
node tools/inspector-cli/bin/inspector.js help estado-en-vivo 0
```

Without a topic it prints `{"index":…}`; with a topic, `{"topic","text"}`.

### Notes and limits
- `help estado` does query the device; the other topics are read from local files and don't need a device.

---

## `inspector apps` — Inspectable apps

What it's for: lists the apps the Inspector can observe, with their state (enabled, permissions).

| | |
|---|---|
| **Syntax** | `inspector apps` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_apps`](../mcp/primeros-pasos.md) |

### Arguments and options

It takes no arguments.

### Examples

```bash
node tools/inspector-cli/bin/inspector.js --human apps
```

It prints the list of apps. It is the first step of the flow: pick an enabled package.

### Notes and limits
- It is the same response the CLI uses to verify the socket before any other request.

---

## `inspector launch` — Relaunch the app

What it's for: relaunches the app with (or without) the trace agent. With `--wait` it waits until a session is recording.

| | |
|---|---|
| **Syntax** | `inspector launch <pkg> [--trace] [--main] [--native-tls] [--late] [--wait [seconds]]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package (`a.b.c` format; otherwise error 2). | `com.example.app` |
| `--trace` | no | off | Launches with the method trace agent. | `--trace` |
| `--main` | no | off | Includes the UI thread in the trace. | `--main` |
| `--native-tls` | no | off | Captures native TLS (Cronet/BoringSSL). | `--native-tls` |
| `--late` | no | off | Attaches to the already open app without relaunching it (for anti-tamper apps). | `--late` |
| `--wait [seconds]` | no | no wait; without a value, 30 | Waits until there is a new, still open session. Must be in (0, 120] s or error 2. Returns `ready`, `sessionId` and `pid` (or error 3 if it times out). | `--wait 60` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js launch com.example.app --trace --wait
```

Without `--wait` it prints the immediate launch response; with it, also `ready: true`, the session id and the pid.

### Notes and limits
- Request timeout: 120 s.
- Without `--trace`, neither trace nor network is recorded for the session.
- Related: `reconnect`, `analyze`.

---

## `inspector analyze` — Analyze an app (install, enable, launch)

What it's for: launches with trace and waits for the session; if you pass it an `.apk`, it first installs it (if missing) and enables it. It also creates the `inspector-experto` subagent in `.claude/agents/`.

| | |
|---|---|
| **Syntax** | `inspector analyze <pkg\|path.apk> [--reinstall] [--main] [--native-tls]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_analyze`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg\|path.apk>` | yes | — | Package, or path to an existing `.apk`. | `./app-release.apk` |
| `--reinstall` | no | off | With `.apk`: reinstalls even if it is already installed. | `--reinstall` |
| `--main` | no | off | Also traces the UI thread. | `--main` |
| `--native-tls` | no | off | Captures native TLS. | `--native-tls` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js analyze com.example.app --main
node tools/inspector-cli/bin/inspector.js analyze ./app-release.apk
```

It prints the result of the launch with trace (always with `--trace` and a wait of up to 30 s), `helper` (the provisioned subagent) and `directive`. With an `.apk` it also prints `pkg`, `justInstalled` and `enabled`.

### Notes and limits
- With an `.apk`, `aapt2` is needed (Android SDK build-tools, through `ANDROID_HOME`) to read the package; if missing, error 3.
- If the app isn't recording within 30 s, error 3.

---

## `inspector reconnect` — Reconnect to the app

What it's for: reconnect the agent to a process that is already running (known pid).

| | |
|---|---|
| **Syntax** | `inspector reconnect <pkg> <pid>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_reconnect`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<pid>` | yes | — | The process pid (for example `12345`). | `12345` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js reconnect com.example.app 12345
```

### Notes and limits
- Request timeout: 120 s.

---

## `inspector permission` — App permissions

What it's for: turns on or off one of an app's gates (*Allow call* or *Allow intervene*; «Permitir llamar» / «Permitir intervenir» in the app). It applies instantly, with no confirmation on the phone; the app must be enabled.

| | |
|---|---|
| **Syntax** | `inspector permission <pkg> <call\|intervene> <on\|off>` |
| **Permission** | None (it is what opens the other gates) |
| **MCP equivalent** | [`inspector_permission`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `call` \| `intervene` | yes | — | `call` = *Allow call* (same as `allow-call`); `intervene` = *Allow intervene* (same as `iv allow`). | `intervene` |
| `on` \| `off` | yes | — | Turn on or off. | `on` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js permission com.example.app intervene on
```

### Notes and limits
- Any other value gives a usage error (2).

---

## `inspector screen` — Current screen

What it's for: describes the current screen (activity and view of the foreground app).

| | |
|---|---|
| **Syntax** | `inspector screen <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_screen`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js screen com.example.app
```

---

## `inspector ui` — View tree

What it's for: the screen's view tree (class, `viewId`, text, bounds, whether it is tappable) and the screen size.

| | |
|---|---|
| **Syntax** | `inspector ui <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_ui_tree`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js ui com.example.app
```

The `id` and `viewId` it prints are what you use for `tap` and `input`.

---

## `inspector screenshot` — Screenshot (PNG)

What it's for: saves a PNG of the app's screen on the PC. It needs a recording session.

| | |
|---|---|
| **Syntax** | `inspector screenshot <pkg> [--out <file.png>]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_screenshot`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. Without it, error 2. | `com.example.app` |
| `--out file.png` | no | `inspector-<pkg>-<ms>.png` in the system temp folder | Relative path inside the current directory. An existing file is not overwritten. | `--out captura.png` |
| `--no-verify-peer` | no | off | Skips the socket verification (global). | `--no-verify-peer` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js screenshot com.example.app --out captura.png
```

It prints `{path, bytes, screenW, screenH}` and, if present, `note`.

### Notes and limits
- It fails without a recording session: launch first with `launch --trace`.

---

## `inspector tap` — Tap a view

What it's for: taps the center of a view from the `ui` tree, by `viewId` or by tree id.

| | |
|---|---|
| **Syntax** | `inspector tap <pkg> (--view <viewId> \| --id <n>)` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_tap`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `--view viewId` | one of the two | — | The view's `viewId`. | `--view com.example.app:id/search` |
| `--id n` | one of the two | — | Numeric id of the node in the `ui` tree. Integer. | `--id 14` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js tap com.example.app --id 14
```

### Notes and limits
- Giving both or neither gives a usage error (2). Without permission, the request fails (error 4).

---

## `inspector input` — Type text or keys

What it's for: types text into a view and/or presses a system key.

| | |
|---|---|
| **Syntax** | `inspector input <pkg> [--view <viewId>] [--text <t>] [--key back\|home\|recents\|notifications\|enter]` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_input`](../mcp/pantalla.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `--view viewId` | no | — | View to type into. | `--view com.example.app:id/search` |
| `--text t` | one of `--text` / `--key` | — | Text to type. String; with spaces, in quotes. | `--text "hola mundo"` |
| `--key k` | one of `--text` / `--key` | — | `back`, `home`, `recents`, `notifications` or `enter`. | `--key enter` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js input com.example.app --view com.example.app:id/search --text hola --key enter
```

### Notes and limits
- Without `--text` or `--key`, usage error (2).

---

## `inspector get` — Read a value

What it's for: reads a static field, a field of a pinned object or a heap value by its target.

| | |
|---|---|
| **Syntax** | `inspector get <pkg> <target>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_get`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<target>` | yes | — | Sent as is to the Inspector; the grammar (static field, handle…) is in the [`inspector_get` reference](../mcp/heap-java.md). | `com.example.app.net.ApiClient.BASE_URL` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js get com.example.app com.example.app.net.ApiClient.BASE_URL
```

---

## `inspector methods` — A class's methods

What it's for: lists the methods (with JNI signature) of a loaded class.

| | |
|---|---|
| **Syntax** | `inspector methods <pkg> <Class> [--inherited]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_methods`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<Class>` | yes | — | Full name, e.g. `com.example.app.net.ApiClient`. | `com.example.app.net.ApiClient` |
| `--inherited` | no | off | Also includes inherited methods. | `--inherited` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js methods com.example.app com.example.app.net.ApiClient --inherited
```

---

## `inspector methods-live` — Methods seen live

What it's for: methods the trace has seen executing in the live session, paginated.

| | |
|---|---|
| **Syntax** | `inspector methods-live <pkg> [--after <cursor>] [--limit <n>]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_methods_live`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `--after cursor` | no | from the start | Cursor from the previous response to continue. Opaque string: the `next` cursor of the previous response. | `--after 250` |
| `--limit n` | no | decided by the Inspector | Maximum number of items. Positive integer; the CLI sets no limit of its own (the Inspector decides). | `--limit 100` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js methods-live com.example.app --limit 100
```

---

## `inspector call` — Call a method

What it's for: invokes an app method (static, or on an instance) with JSON arguments and returns the result.

| | |
|---|---|
| **Syntax** | `inspector call <pkg> '<Class.method>(<JSON args>)' [--on …\|--on-new] [--on-main] [--pin] [--observe] [--timeout s] [--sig <JNI signature>]` |
| **Permission** | *Allow call* |
| **MCP equivalent** | [`inspector_call`](../mcp/llamar-e-intervenir.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `'Class.method(args)'` | yes | — | In quotes. The arguments go as JSON inside the parentheses, e.g. `'com.example.app.Calc.sumar(2,3)'`. They are validated as a JSON array; otherwise error 2. | `'com.example.app.Calc.sumar(2,3)'` |
| `--on x` | no | — | Receiver object (a handle). The object's handle number (the one `pin` or `find-value` give). | `--on 12` |
| `--on-new` | no | off | Creates a new instance as the receiver. | `--on-new` |
| `--on-main` | no | off | Runs on the main thread. | `--on-main` |
| `--pin` | no | off | Pins the result as a handle. | `--pin` |
| `--observe` | no | off | Observes the call without intervening (see the MCP). | `--observe` |
| `--timeout s` | no | 5 | Seconds; must be positive. The request waits `s + 10` s. | `--timeout 10` |
| `--sig signature` | no | — | JNI signature to pick an overload. Full JNI signature, e.g. `(II)I`. | `--sig "(II)I"` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js call com.example.app 'com.example.app.Calc.sumar(2,3)' --on-main
```

### Notes and limits
- Use single quotes in bash/PowerShell so the shell doesn't swallow the parentheses or the JSON quotes.

---

## `inspector pin` — Pin a handle

What it's for: pins a heap object so the collector doesn't free it.

| | |
|---|---|
| **Syntax** | `inspector pin <pkg> <handle>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pin`](../mcp/heap-java.md) with `action: pin` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<handle>` | yes | — | The object's number (`12` or `#12`); a non-numeric value gives error 2. | `12` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js pin com.example.app 12
```

---

## `inspector unpin` — Release a handle

What it's for: releases a pinned handle, or all of them with `all`.

| | |
|---|---|
| **Syntax** | `inspector unpin <pkg> <handle\|all>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pin`](../mcp/heap-java.md) with `action: unpin` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<handle\|all>` | yes | — | The object's number, or `all` to release them all. | `all` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js unpin com.example.app all
```

---

## `inspector find-value` — Find a value

What it's for: searches for a text in the origin (trace), the heap, the captures and the watched state, in a single call.

| | |
|---|---|
| **Syntax** | `inspector find-value <pkg> "<text>" [--where all\|trace\|heap\|captures\|state] [--after <heap.scannedTo>] [--session <id\|live>]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_find_value`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `"<text>"` | yes | — | Text to search for. Once encoded it allows at most 300 characters (with accents or symbols use a shorter one). If it starts with `--`, put it after `--`. | `"token"` |
| `--where d` | no | `all` | `all`, `trace` (origin), `heap`, `captures` or `state`. Any other value, error 2. | `--where heap` |
| `--after n` | no | from the start | Heap only: the `scannedTo` of a truncated response, to continue. Must be an integer. | `--after 4096` |
| `--session s` | no | `live` | Session id or `live`. Numeric session id or the word `live`. | `--session live` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js find-value com.example.app "token" --where heap
```

With `all` the response carries one part per source (`origin`, `heap`, `captures`, `state`). A part this version doesn't support comes out as `{unavailable: reason}`; a truncated heap carries a `hint` with the next `--after`.

---

## `inspector read` — Read a handle's content

What it's for: reads a chunk (String, `byte[]`, `char[]`, primitive array) of an object. With `--out` it downloads **all** the content to a file.

| | |
|---|---|
| **Syntax** | `inspector read <pkg> <handle> [--offset n] [--len n] [--enc text\|hex\|base64] [--out file]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_object`](../mcp/heap-java.md) with `action: read` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<handle>` | yes | — | The object's number; `Class@hash` is not valid (error 2). | `12` |
| `--offset n` | no | 0 | Position to start reading from. Integer >= 0. | `--offset 128` |
| `--len n` | no | decided by the Inspector | Chunk size (1 to 16384). | `--len 256` |
| `--enc e` | no | — | `text`, `hex` or `base64`; any other value, error 2. | `--enc hex` |
| `--out file` | no | — | Dumps everything in a loop of 16384-byte chunks, always in base64 (raw bytes). Relative path; doesn't overwrite. If it fails midway, no partial file is left. With `--out`, `--offset`, `--len` and `--enc` are ignored. | `--out cuerpo.bin` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js read com.example.app 12 --len 256 --enc hex
node tools/inspector-cli/bin/inspector.js read com.example.app 12 --out cuerpo.bin
```

With `--out` it prints `{path, handle, total, sha256}` (without the bytes).

---

## `inspector dex-dump` — Dump dex from memory

What it's for: finds the dex files loaded in the app's memory (useful with packers) and downloads them to the PC as `dex-<dirhex>.dex`, verifying their checksum.

| | |
|---|---|
| **Syntax** | `inspector dex-dump <pkg> (--out <directory> \| --list) [--all] [--from 0xADDR] [--to 0xADDR]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_dex_dump`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `--out directory` | one of `--out` / `--list` | — | Relative directory inside the current directory (it is created). Doesn't overwrite files (those that already exist come out in `skipped` with `reason: exists`). | `--out dex` |
| `--list` | one of `--out` / `--list` | off | Only lists the dex files (`address`, `size`, `version`, `checksumOk`, `region`) without downloading anything. | `--list` |
| `--all` | no | off | Includes all regions, not just the usual ones. | `--all` |
| `--from 0xADDR` | no | start | Address where the scan starts. Hexadecimal with `0x` prefix. | `--from 0x7f00000000` |
| `--to 0xADDR` | no | end | Address where it ends. Hexadecimal with `0x` prefix. | `--to 0x7f40000000` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js dex-dump com.example.app --list
node tools/inspector-cli/bin/inspector.js dex-dump com.example.app --out dex
```

It prints `{files, skipped, truncated}`. Check each file's `checksumOk` and the reasons in `skipped` (`cdex`, `exists`, `changed`, `unreadable`).

### Notes and limits
- Limits per call: 64 dex and 256 MiB; if reached, `truncated: true`.
- Compact dex (`cdex`, version 0) are skipped.
- Without `--out` or `--list`, error 2.

---

## `inspector class-dump` — Dump ONE live class

What it's for: downloads **one** loaded class by name (even obfuscated or from an in-memory dex). `format: dex` gives the dex representation (for jadx) but needs a *debuggable* runtime; `format: listing` gives a readable `.txt` (structure + dalvik bytecode via `GetBytecodes`) and **works on a production physical phone**.

| | |
|---|---|
| **Syntax** | `inspector class-dump <pkg> <Class> --out <directory> [--format dex\|listing]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_class_dump`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Class>` | yes | — | Dotted name (obfuscated included); inner with `$`. The class must already be loaded. | `com.foo.Bar` |
| `--out directory` | yes | — | Relative directory (created). Saves `<Class>.dex` or `<Class>.txt`. Does not overwrite files. | `--out dump` |
| `--format dex\|listing` | no | `dex` | `dex`: dex representation (jadx; needs debuggable runtime). `listing`: readable text via `GetBytecodes` (works on physical). | `--format listing` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js class-dump com.example.app com.foo.Bar --out dump --format listing
```

It prints `{path, total, sha256}`. With `listing`, operands (`const-string`, `invoke`, `field`) come out as a raw index (no constant pool).

### Notes and limits
- `format: dex` on a production physical phone returns a capability error (JVMTI `kArtTiVersion` does not grant `RetransformClasses`): use `listing`.
- The class must be loaded; otherwise, error.
- It does not overwrite existing files.

---

## `inspector decompile` — Decompile an already-downloaded .dex

What it's for: runs `baksmali` (default) or `jadx` on a `.dex` already on the PC (from `dex-dump` or `class-dump --format dex`) and writes the output to a directory. It does not use the device. If baksmali is not in env/PATH/cache, the bundled fat-jar is auto-extracted from the installed inspector APK (via adb) the first time.

| | |
|---|---|
| **Syntax** | `inspector decompile <dexfile> --out <directory> [--tool baksmali\|jadx]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_decompile`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<dexfile>` | yes | — | Relative path (no `..`) of an existing `.dex`. | `dump/dex-0x7f000000.dex` |
| `--out directory` | yes | — | Relative output directory (created). | `--out dump/smali` |
| `--tool baksmali\|jadx` | no | `baksmali` | Decompiler. Looked up in `INSPECTOR_BAKSMALI` / `INSPECTOR_JADX` (`.jar` → `java -jar`) or in `PATH`. | `--tool jadx` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js decompile dump/dex-0x7f000000.dex --out dump/smali
```

It prints `{outDir, tool, ok, files}`.

### Notes and limits
- If the tool isn't found in env/PATH/cache and can't be auto-extracted from the APK: error with instructions to install baksmali/jadx.
- baksmali is **bundled** in the inspector APK (built from source) and auto-extracted to `~/.inspector/tools/` on first use: that's why it works offline with nothing to install. To rebuild/update: clone `github.com/google/smali`, `./gradlew :baksmali:fatJar`, copy the fat-jar into `app/src/main/assets/` and rebuild. jadx is not bundled.
- 120 s timeout.

---

## `inspector state` — Live state

What it's for: watches fields, containers (StateFlow/LiveData/Compose) and native memory, and queries current value, history and origin. Before using it, read the recipe `help estado-en-vivo 0`.

| | |
|---|---|
| **Syntax** | `inspector state <pkg> <current\|list\|watch\|watch-native\|unwatch\|frameworks\|owner\|history\|search\|from-view\|value> …` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<subcommand>` | yes | — | One from the table below; any other gives error 2 with the syntax. | `current` |

### Subcommands

| Subcommand | What it's for | Syntax |
|---|---|---|
| `current` | Current values of what is watched | `inspector state <pkg> current [--session s]` |
| `list` | What is watched | `inspector state <pkg> list` |
| `watch` | Watch a field, pattern or method return | `inspector state <pkg> watch <Class.field\|pattern\|Class.method@return> [--initial] [--full] [--sig <JNI signature>]` |
| `value` | Full stored value of an event | `inspector state <pkg> value <seq> [--session s] [--offset n] [--limit n]` |
| `watch-native` | Watch native memory | `inspector state <pkg> watch-native <mod+0xOFF\|0xADDR> <len> [--hw\|--poll ms]` |
| `unwatch` | Stop watching | `inspector state <pkg> unwatch <id>` |
| `frameworks` | Turn StateFlow/LiveData/Compose support on or off | `inspector state <pkg> frameworks on\|off` |
| `owner` | Who references an object | `inspector state <pkg> owner <obj>` |
| `from-view` | State behind the view on screen | `inspector state <pkg> from-view [--class c] [--watch]` |
| `history` | Previous → new of an id | `inspector state <pkg> history <id> [--session s] [--obj n] [--after n] [--limit n]` |
| `search` | Search for a text in what is watched | `inspector state <pkg> search "<text>" [--session s] [--ci] [--after n] [--limit n]` |

### `state current`

Current values of what is watched. `--session s`: session id or `live` (default `live`).

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app current
```

### `state list`

Lists what is being watched. It takes no options.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app list
```

### `state watch`

Watches `Class.field`, `Class.*` or `Class.method@return`. `--initial` also emits the initial value; `--full` stores the full value (retrieve it with `state value`); `--sig` gives the JNI signature to disambiguate `@return` overloads.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch com.example.app.net.ApiClient.token --initial
```

To see the startup, watch **before** `launch`.

### `state value`

Serves in chunks the full stored value of event `<seq>` (integer; otherwise error 2). `--session` (default `live`), `--offset`, `--limit` (1 to 16384). The response carries the total.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app value 42 --limit 4096
```

### `state watch-native`

Watches `<len>` bytes (positive integer) at `module+0xOFFSET` or `0xADDR`. `--hw` uses a hardware watchpoint (aligned sizes 1/2/4/8); `--poll ms` polls every `ms` (minimum 20, default 100 in the Inspector). `--hw` and `--poll` are mutually exclusive (error 2).

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch-native libexample.so+0x1a2b0 8 --hw
```

### `state unwatch`

Removes the watch with the `<id>` that `list` gives.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app unwatch com.example.app.net.ApiClient.token
```

### `state frameworks`

`on` or `off` (any other value, error 2): turns support for StateFlow, LiveData and Compose containers on or off.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app frameworks on
```

### `state owner`

Who references object `<obj>` (number, with or without `#`; non-numeric, error 2). With `mapping`, a writer "(ambiguo)" is a list of candidates that includes the real one.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app owner 12
```

### `state from-view`

Finds the state behind the view on screen. `--class c` narrows to a class; `--watch` starts watching what it finds.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app from-view --watch
```

### `state history`

Previous → new history of `<id>`. `--session` (default `live`), `--obj n` (instance), `--after n`, `--limit n` to paginate.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app history com.example.app.net.ApiClient.token --limit 20
```

### `state search`

Searches for `"<text>"` in the watched values (where a value was born). `--session`, `--ci` (case-insensitive), `--after n` (the `scannedTo` of a truncated response), `--limit n` (maximum 500, or error 2). With no matches and no truncation, the response adds a `hint` to search the heap with `find-value`.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app search "abc123" --ci
```

### Examples

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch com.example.app.net.ApiClient.token
node tools/inspector-cli/bin/inspector.js state com.example.app history com.example.app.net.ApiClient.token
```

### Notes and limits
- It doesn't need *Allow intervene*.
- A subcommand without its required argument gives error 2 with the syntax (`inspector state <pkg> <sub> …`).

---

## `inspector prefs` — The app's SharedPreferences

What it's for: lists the files in `shared_prefs/` or reads one, parsed. Read-only access to the data dir of an enabled app (the daemon reads it as root).

| | |
|---|---|
| **Syntax** | `inspector prefs <pkg> [<name>]` |
| **Permission** | None (the app must be enabled) |
| **MCP equivalent** | [`inspector_prefs`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<name>` | no | list | Name of the prefs file. Without it, the list; with it, its values. | `main_prefs` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js prefs com.example.app main_prefs
```

### Notes and limits
- It may contain secrets: ask only for what you need.

---

## `inspector read-file` — Read a file from the data dir

What it's for: reads bytes from a file under `/data/data/<pkg>/`, by range. Read-only.

| | |
|---|---|
| **Syntax** | `inspector read-file <pkg> <path> [--offset n] [--len n] [--enc text\|hex\|base64]` |
| **Permission** | None (the app must be enabled) |
| **MCP equivalent** | [`inspector_file`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<path>` | yes | — | Relative to the data dir (`files/x.json`, `databases/a.db`). `..`, foreign absolute paths and links that leave are rejected. | `files/config.json` |
| `--offset n` | no | 0 | Where to start reading. Integer >= 0. | `--offset 128` |
| `--len n` | no | 4096 | 1 to 65536. | `--len 1024` |
| `--enc e` | no | — | `text`, `hex` or `base64`. | `--enc hex` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js read-file com.example.app files/config.json --len 1024
```

The response carries `total` (the file size) so you can continue with `--offset`.

---

## `inspector sqlite` — Query a SQLite DB

What it's for: read-only SQL on a database in the data dir, executed on the device (it doesn't download the DB).

| | |
|---|---|
| **Syntax** | `inspector sqlite <pkg> <db> <SQL query> [--max n]` |
| **Permission** | None (the app must be enabled) |
| **MCP equivalent** | [`inspector_sqlite`](../mcp/almacenamiento.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<db>` | yes | — | DB relative to the data dir (`databases/app.db`). | `databases/app.db` |
| `<SQL query>` | yes | — | Query, in quotes (up to 1000 characters); a write fails (`query_only`). | `"SELECT name FROM sqlite_master"` |
| `--max n` | no | 100 | Maximum number of rows. Positive integer; the CLI sets no limit of its own. | `--max 50` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js sqlite com.example.app databases/app.db "SELECT name FROM sqlite_master WHERE type='table'"
```

It prints `{columns, rows, rowCount, truncated}`.

### Notes and limits
- Request timeout: 20 s.
- The daemon queries a copy of the DB and of its `-wal`, limit 256 MiB.

---

## `inspector net-pin` — Pin a network request

What it's for: retains a request by id so it isn't lost from the capture ring.

| | |
|---|---|
| **Syntax** | `inspector net-pin <pkg> <session\|live> <id> [--off]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) with `action: pin` / `unpin` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<session\|live>` | yes | — | Session id or `live`. | `live` |
| `<id>` | yes | — | Request id (integer >= 1). | `12` |
| `--off` | no | off | Releases the request instead of pinning it. | `--off` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js net-pin com.example.app live 12
```

---

## `inspector net-capture-rule` — Network capture rules

What it's for: defines URL patterns whose requests are stored with the full body.

| | |
|---|---|
| **Syntax** | `inspector net-capture-rule <pkg> <pattern\|list\|clear [pattern]>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_network`](../mcp/red.md) with `action: rule-add` / `rule-list` / `rule-clear` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<pattern>` | one of the three | — | URL pattern to add. | `/api/v1/` |
| `list` | one of the three | — | Lists the rules. | `list` |
| `clear [pattern]` | one of the three | — | Without a pattern, deletes **all** the rules; with a pattern, only that one. | `clear /api/v1/` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js net-capture-rule com.example.app /api/v1/
node tools/inspector-cli/bin/inspector.js net-capture-rule com.example.app list
```

### Notes and limits
- A pattern that is exactly `list` or `clear` is encoded so it isn't read as a subcommand.

---

## `inspector pcap` — Network capture to .pcap

What it's for: captures packets from the device (root) filtering by port and, optionally, by host, and downloads the `.pcap` to the PC.

| | |
|---|---|
| **Syntax** | `inspector pcap <pkg> --port n [--host ip] [--iface i\|any] [--seconds s] [--max n] [--out file.pcap]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pcap`](../mcp/red.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `--port n` | yes | — | Port, 1 to 65535. | `--port 443` |
| `--host ip` | no | all | IPv4 address (`a.b.c.d`). | `--host 192.0.2.10` |
| `--iface i` | no | `any` | Interface (`wlan0`, `any`…). | `--iface wlan0` |
| `--seconds s` | no | 20 | 1 to 120. | `--seconds 30` |
| `--max n` | no | 2000 | Maximum number of packets, 1 to 4000. | `--max 1000` |
| `--out file.pcap` | no | — | Downloads the file to the PC (relative path, doesn't overwrite). Without it, the file stays on the device and `devicePath` is reported. | `--out trafico.pcap` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js pcap com.example.app --port 443 --seconds 30 --out trafico.pcap
```

With `--out` it prints `{pcFile, packets}`; without it, `{devicePath, packets}`.

### Notes and limits
- TLS traffic stays encrypted in the `.pcap`.
- Without `--port`, error 2. Out-of-range values are rejected by the Inspector (error 4).

---

## `inspector pdump` — Dump a process memory region

What it's for: dumps a native memory region of a process to a file and downloads it to the PC (for offline analysis or emulation).

| | |
|---|---|
| **Syntax** | `inspector pdump <pkg> <0xADDR> <len> --pid N [--out file.bin]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_dump`](../mcp/memoria-nativa.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package. | `com.example.app` |
| `<0xADDR>` | yes | — | Start address in hexadecimal. | `0x7f00000000` |
| `<len>` | yes | — | Bytes to dump: decimal or `0x…`, from 1 to 512 MiB. | `65536` |
| `--pid N` | yes | — | Process to read from. | `--pid 12345` |
| `--out file.bin` | no | — | Downloads the file to the PC (relative path, doesn't overwrite). Without it, it stays on the device (`devicePath`). | `--out region.bin` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js pdump com.example.app 0x7f00000000 65536 --pid 12345 --out region.bin
```

With `--out` it prints `{pcFile, bytes}`.

### Notes and limits
- The CLI converts `<len>` with `Number`, so use decimal if you doubt the `0x…` format.

---

## `inspector tools` — List the MCP tools

What it's for: lists all the MCP tools (name, title and whether they remain available in `--read-only`) from the same definitions the MCP server uses.

| | |
|---|---|
| **Syntax** | `inspector tools [--read-only] [--human]` |
| **Permission** | None (it doesn't talk to the device) |
| **MCP equivalent** | [MCP reference](../mcp/index.md) (`tools/list`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `--read-only` | no | all | Lists only the tools that exist in read-only mode. | `--read-only` |
| `--human` | no | JSON | One line of text per tool (`name  title  [read-only]`). | `--human` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js tools
node tools/inspector-cli/bin/inspector.js --human tools --read-only
```

It prints an array `[{name, title, readOnly}]`; `readOnly: true` marks the tools that change nothing on the device.

### Notes and limits
- With a name from the list (with or without the `inspector_` prefix) you run it with [`inspector tool`](node.md).

---

## `inspector tool` — Run any MCP tool

What it's for: runs the MCP tool `<name>` with JSON arguments, validated with its own schema and with the same context as the MCP server. This way the CLI covers 100 % of the MCP without duplicating code.

| | |
|---|---|
| **Syntax** | `inspector tool <name> [<json> \| @file.json] [--read-only]` |
| **Permission** | That of the chosen tool (*Allow call* / *Allow intervene* are opened with `inspector permission`) |
| **MCP equivalent** | The tool itself: [MCP reference](../mcp/index.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<name>` | yes | — | Name of the tool, with or without the `inspector_` prefix (`inspector tools` lists them). Unknown: code 2. | `trace` |
| `<json>` | no | `{}` | Arguments as a JSON object, validated with the tool's schema; if it fails, code 2 with the affected parameter. In PowerShell, in single quotes. | `'{"pkg":"com.example.app","limit":50}'` |
| `@file.json` | no | — | Instead of `<json>`: reads the object from a file (the safe way in PowerShell). | `@hook.json` |
| `--read-only` | no | off | Only the read-only tools exist and actions that change something are refused, as in `mcp.js --read-only`. | `--read-only` |

Global options it honors (before the command): `--serial`, `--no-verify-peer`, `--human`.

### Examples

```bash
# read
node tools/inspector-cli/bin/inspector.js tool apps '{}'
node tools/inspector-cli/bin/inspector.js --serial 0123456789ABCDEF tool trace '{"pkg":"com.example.app","limit":50}'

# action with permission: first open the gate, then intervene
node tools/inspector-cli/bin/inspector.js permission com.example.app intervene on
node tools/inspector-cli/bin/inspector.js tool intervention '{"pkg":"com.example.app","action":"status"}'

# arguments from a file
node tools/inspector-cli/bin/inspector.js tool inspector_native_hook @hook.json
```

It prints the same JSON the MCP would return (truncated the same way). A misspelled parameter comes out as `{"error": "inspector_reconnect: argumentos no válidos: pid: …"}` with exit code `2`.

### Notes and limits
- It is 1:1 with the [MCP reference](../mcp/index.md): each tool's parameters are documented there.
- There is no MCP session here: the device is chosen with `--serial` (or `ANDROID_SERIAL`/the only one connected) and `inspector_device use` only holds within that process.
- Decryption recipes are read from `~/.inspector/decoders.json`, as in the MCP.

---

## `inspector raw` — Direct request to the socket

What it's for: sends a line as is to the Inspector socket, for commands this CLI doesn't wrap (`sessions`, `trace`, `events`, `net`, `heap`, `bp`, `summary`…). It is the same vocabulary as `ctl`.

| | |
|---|---|
| **Syntax** | `inspector raw <pkg> <cmd> [args…]` |
| **Permission** | Depends on the command |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | The app's package (`a.b.c` format). | `com.example.app` |
| `<cmd>` | yes | — | Command name: lowercase letters, digits and hyphens, starting with a letter. | `sessions` |
| `[args…]` | no | — | Uninterpreted arguments. `--serial` and `--human` are not read after `raw` (put them before). | `live --limit 50` |

### Examples

```bash
node tools/inspector-cli/bin/inspector.js --human raw com.example.app sessions
node tools/inspector-cli/bin/inspector.js raw com.example.app trace live --limit 50
```

### Notes and limits
- An argument cannot contain line breaks and the whole line must be under 4096 bytes.
- The syntax and ranges of each command are in [the `ctl` reference](index.md) and in the [MCP](../mcp/index.md).

---

## `inspector web` — Web panel

What it's for: opens a panel in the browser (single page that queries `/api/*`; each route is translated into the same socket line the CLI uses). It is not a subcommand of `inspector.js`: it is a separate program, `tools/inspector-cli/bin/web.js`.

| | |
|---|---|
| **Syntax** | `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders path]` |
| **Permission** | None to view; the panel's actions follow each app's gates |
| **MCP equivalent** | [`inspector_panel`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `--serial s` | no | autodetect (as the CLI) | Device. | `--serial 0123456789ABCDEF` |
| `--port n` | no | 0 (random free port) | Integer from 0 to 65535; any other value, error. | `--port 8765` |
| `--read-only` | no | off (or `APP_INSPECTOR_READ_ONLY=1`) | Rejects actions (rules, breakpoints, `undo-all`) with 403. | `--read-only` |
| `--no-verify-peer` | no | off | Skips the socket check. | `--no-verify-peer` |
| `--decoders path` | no | `~/.inspector/decoders.json` | Recipes file to decrypt responses (see [`mcp/index.md`](../mcp/index.md)). | `--decoders ./decoders.json` |

### Examples

```bash
node tools/inspector-cli/bin/web.js --port 8765 --read-only
```

It prints `Panel del Inspector: http://127.0.0.1:<port>  (serial …)` and keeps running; Ctrl+C closes it.

### Notes and limits
- It only listens on `127.0.0.1`. It rejects with 403 requests whose `Host` is not `127.0.0.1:<port>` or `localhost:<port>` (DNS rebinding) and POSTs without the `x-inspector: 1` header (CSRF).
- Exit codes: 2 for an unknown option or one without a value (with the usage on the error output), 1 if it fails to start (no device, invalid decoders), 0 when closed with Ctrl+C or SIGTERM.
- It also opens inside the MCP process with `mcp.js --web [port]`.
