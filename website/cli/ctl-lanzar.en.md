# ctl: launch, manage and sessions

`ctl` (`InspectorCtl`) commands to start the app you want to inspect, see what is alive, manage permissions and sessions, upload the `mapping.txt`, and dump the trace of a process. They are invoked from Windows with `tools\ctl.ps1 <command> …`.

## `launch` versus `app-launch`

There are two ways to launch an app with the agent loaded, and they talk to different components:

| | `launch` | `app-launch` |
|---|---|---|
| Talks to | `inspectord` (the root daemon) | the Inspector app (`@inspector.app`) |
| Requires | running daemon (`tools\start-daemon.ps1`) | the Inspector **accessibility service** enabled |
| Mechanism | the daemon prepares the app's *wrap* and relaunches it | asks the Inspector app to launch it (internally `launch <pkg> <trace> <main> …` over the query socket) |
| Own flags | `--exc`, `--include`, `--cfg`, `--procs`, `--webview-dbg` | only `--trace`, `--main`, `--native-tls`, `--late`, `--memcap` |
| Records the session in the Inspector | not the intended route for that | yes: it is the route that records (e.g. `events --category memcap`) |
| Undone with | `stop <pkg>` | `stop <pkg>` |

Rule of thumb: for the normal analysis flow (a session that records and can be queried with `trace`, `events`, `net`…) use `app-launch`. Use `launch` when you need the daemon's flags (`--include` filters, the `--cfg` startup file, secondary processes with `--procs`, the exceptions level `--exc`).

---

## `ctl launch` — Launch an app with the agent (daemon)

What it is for: asks the `inspectord` daemon to kill the app and start it with the agent loaded. Replies `ok <pid>`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 launch <pkg> [--trace] [--main] [--exc 0\|1\|2] [--include <prefix>]... [--cfg <file>] [--procs <p1,p2>] [--native-tls] [--webview-dbg] [--late] [--memcap <module>]` |
| **Permission** | None (the app must be enabled) |
| **MCP equivalent** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--trace` | no | off | Records the method trace from startup. | `--trace` |
| `--main` | no | off | Includes the main (UI) thread in the trace. Off by default: tracing it floods the UI and triggers ANRs. | `--main` |
| `--exc 0\|1\|2` | no | `1` | Exceptions: `0` off, `1` launch only, `2` launch and where they are caught (slower). Any other value prints the `usage`. | `--exc 2` |
| `--include <prefix>` | no | — | Class prefix to trace; can be repeated. Alphabet `A-Za-z0-9_.$`, 1 to 128 characters, up to 32 prefixes. | `--include com.example.app.` |
| `--cfg <file>` | no | — | Startup file **on the device** (lines `hook <line>`, `inc <p>`, `exc <p>`; written by `plan`). Max. 256 KiB, valid UTF-8, regular file. | `--cfg /data/local/tmp/app.cfg` |
| `--procs <p1,p2>` | no | — | Secondary processes of the app to inject, comma-separated. | `--procs com.example.app:push,com.example.app:sync` |
| `--native-tls` | no | off | Captures native TLS (BoringSSL/Cronet). | `--native-tls` |
| `--webview-dbg` | no | off | Opens the WebView debugger in the app's process. | `--webview-dbg` |
| `--late` | no | off | Attaches to the already running process without relaunching (for apps with anti-tamper). | `--late` |
| `--memcap <module>` | no | — | Captures the plaintext of a native client that encrypts in its own lib; see `app-launch`. `.so` name with alphabet `A-Za-z0-9_.+-`, 1 to 128 characters, not starting with `--`. | `--memcap libnet_core.so` |

### Examples

```powershell
tools\ctl.ps1 launch com.example.app --trace --exc 2 --include com.example.app.
```

Prints `ok <pid>`. If the daemon went through `--late` or a detected packer and did not honor `--procs`, the reply ends in ` procs-ignored` and a warning is added: only the main process has an agent.

### Notes and limits
- The code accepts `--late` and `--memcap` on `launch`, even though the `usage` text of `launch` does not list them (the `usage` shows them under `app-launch`).
- An invalid value for any flag (or an unknown flag) prints the `usage` and exits with code 2. A daemon failure exits as a message with code 1.
- A `--cfg` failure (does not exist, too large, not UTF-8) prints `err cfg: …` and exits with 1.
- Related: `app-launch`, `stop`, `agents`.

---

## `ctl app-launch` — Launch with trace via the Inspector app

What it is for: asks **the Inspector app** (not the daemon) to launch the app with the agent. It is the route that leaves the session recording and the one that enables `--memcap` to record.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 app-launch <pkg> [--trace] [--main] [--native-tls] [--late] [--memcap <module>]` |
| **Permission** | None (the app must be enabled) |
| **MCP equivalent** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--trace` | no | off | Method trace from startup. | `--trace` |
| `--main` | no | off | Includes the main (UI) thread in the trace; off by default so as not to flood the app (ANR). | `--main` |
| `--native-tls` | no | off | Captures the native TLS (BoringSSL/Cronet) that the Java hooks do not see. Recommended **without** `--trace` (light mode). See [native TLS capture](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md). | `--native-tls` |
| `--late` | no | off | Attaches to the live process without relaunching; the flow itself enables it automatically for apps with anti-tamper. | `--late` |
| `--memcap <module>` | no | off | Captures the plaintext of a native client that encrypts in its own lib (no symbols, where `--native-tls` does not reach). Hooks the GOT `memcpy`/`memmove` **of that module** (e.g. `libnet_core.so`) and emits the buffers that look like HTTP/JSON as `events --category memcap` events (they do not go to `net`). The module must satisfy `AgentOptions.validMemCap`: `.so` name with `A-Za-z0-9_.+-`, 1 to 128 characters. With no value, or with an invalid value or one starting with `--`, it prints the `usage`. | `--memcap libnet_core.so` |

`app-launch` accepts only these five flags; any other prints the `usage` and exits with 2. The `launch` flags (`--exc`, `--include`, `--cfg`, `--procs`, `--webview-dbg`) do not exist here.

### Examples

```powershell
tools\ctl.ps1 app-launch com.example.app --trace
tools\ctl.ps1 app-launch com.example.app --native-tls --memcap libnet_core.so
tools\ctl.ps1 events com.example.app live --category memcap --limit 50
```

It prints the JSON of the launch query; the immediate reply says it started, but if the app is not enabled the daemon rejects it afterwards with `err not-enabled` (not visible in this reply): confirm with `status`/`apps` or by checking that a session shows up in `sessions`.

### Notes and limits
- Waits up to 120 s for the reply.
- Without the accessibility service enabled it replies `err el servicio de accesibilidad del Inspector está apagado: actívalo en Ajustes > Accesibilidad` (code 1).
- `--memcap` is only wired into `app-launch` (and into the daemon's direct `launch`, but the latter is not the route that records); the MCP tool `inspector_launch` does not expose it. Full manual: [manual-memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).
- To recover a dropped session without relaunching, use `app-reconnect`.

---

## `ctl app-reconnect` — Reconnect to a live agent

What it is for: reconnects the Inspector to an agent **already injected** in a live process, without relaunching the app. Recovers a session that dropped. Returns `{pkg, pid, started}`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 app-reconnect <pkg> <pid>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_reconnect`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<pid>` | yes | — | Integer pid > 0 of the already injected app (from `sessions` or `apps`). The agent must still be alive at that pid. | `12345` |

### Examples

```powershell
tools\ctl.ps1 app-reconnect com.example.app 12345
```

### Notes and limits
- Waits up to 120 s. Requires the accessibility service to be enabled.
- If another client (the bubble, another session) is already connected to the agent, it will not be able to connect: the agent serves a single client.

---

## `ctl stop` — Stop the app

What it is for: stops the app and cleans up the daemon's *wrap*. Prints `ok`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 stop <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_stop`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 stop com.example.app
```

### Notes and limits
- Talks to `inspectord`; requires exactly one argument (otherwise `usage`).

---

## `ctl status` — Daemon status

What it is for: asks the `inspectord` daemon whether it responds. Prints `ok <active wraps>`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 status` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

None: with any extra argument it prints the `usage`.

### Examples

```powershell
tools\ctl.ps1 status
```

### Notes and limits
- Used by `tools\start-daemon.ps1` to detect a stale daemon after `install -r`: any reply (`ok` or `err ocupado`) counts as alive.
- If the daemon does not respond, the command exits with code 1 and the error message.

---

## `ctl agents` — Processes with an agent

What it is for: lists the app's processes (the main one and those chosen with `--procs`) that already have an agent listening. Prints `ok <pid>:<process>,<pid>:<process>…` (empty if none).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 agents <pkg>` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 agents com.example.app
```

### Notes and limits
- Talks to `inspectord`. Useful for getting the `<pid>` for `dump` or `app-reconnect`.

---

## `ctl apps` — Enabled apps

What it is for: lists the apps known to the Inspector, as JSON.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 apps` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_apps`](../mcp/primeros-pasos.md) |

### Arguments and options

None: with any extra argument it prints the `usage`.

### Examples

```powershell
tools\ctl.ps1 apps
```

### Notes and limits
- Talks to the Inspector app (needs the accessibility service enabled).

---

## `ctl allow-call` — The «Allow call» permission

What it is for: turns the «Allow call methods» permission of an app on or off (the same switch as on the Apps screen; in the phone UI it is called «Permitir llamar»). It applies instantly, with no confirmation on the phone; the app must be enabled. If there is a live session, an entry is left in `iv log` (origin PC).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 allow-call <pkg> on\|off` |
| **Permission** | None (it is the one that opens *Allow call*) |
| **MCP equivalent** | [`inspector_permission`](../mcp/primeros-pasos.md) (`permission: call`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `on\|off` | yes | — | Turns the permission on or off; any other value gives `usage` or an error. | `on` |

### Examples

```powershell
tools\ctl.ps1 allow-call com.example.app on
```

### Notes and limits
- The permission is read once per request: turning it off mid-call does not cancel it.
- For *Allow intervene* («Permitir intervenir» in the app) use `iv <pkg> allow on|off` (see [intervene](ctl-intervenir.md)).

---

## `ctl sessions` — The app's sessions

What it is for: lists the app's saved sessions (their ids are the ones other commands ask for as `<session|live>`).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 sessions <pkg>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_sessions`](../mcp/primeros-pasos.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |

### Examples

```powershell
tools\ctl.ps1 sessions com.example.app
```

The output is JSON with the sessions; a numeric id (> 0) or the word `live` (the live session) works as `<session|live>` in `trace`, `events`, `net`, etc. (see [observe](ctl-observar.md)).

### Notes and limits
- Talks to the Inspector app.

---

## `ctl snapshot` — Interface snapshot

What it is for: saves in the session a snapshot of the app's interface tree and, with `--png`, also the screenshot, which `tools\ctl.ps1` downloads to your PC.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 snapshot <pkg> [--png <file-on-the-PC>]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_screenshot`](../mcp/pantalla.md) (image only) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--png <file>` | no | no image | Also saves the screenshot. **The path is on the PC**: `ctl` (on the device) leaves the PNG in a private temp file (`/data/local/tmp/inspector-shot-<uuid>.png`, permissions `0600`) and prints `png <path>`; the `ctl.ps1` script downloads it with `adb exec-out` to `<file>`, deletes the temp file on the device and prints `png -> <path> (<n> bytes)`. With no path after `--png` the script replies `falta la ruta de --png` (code 2). | `--png C:\temp\shot.png` |

### Examples

```powershell
tools\ctl.ps1 snapshot com.example.app --png C:\temp\shot.png
```

It prints the snapshot's JSON (with its `id`) and the line `png -> C:\temp\shot.png (… bytes)`. If the screen was black it replies `no se guardó imagen (pantalla en negro)` and nothing is downloaded.

### Notes and limits
- Waits up to 60 s for each step (snapshot and image).
- Needs a recording session and the accessibility service enabled.
- Without the wrapper (`ctl` run directly on the device) the image stays in the device's temp file; with `ctl.ps1` you do not have to deal with it.

---

## `ctl mapping` — Upload the R8 mapping.txt

What it is for: uploads the R8 `mapping.txt` of an app version to deobfuscate class and method names in queries.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 mapping <pkg> <version> <mapping.txt>` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<version>` | yes | — | App version the mapping belongs to. Only `A-Za-z0-9._+-` and `%XX` (1 to 200 characters); any other character (spaces, etc.) goes encoded as `%XX`. | `1.2.3` |
| `<mapping.txt>` | yes | — | **Device** path of a regular file. If it does not exist: `err no existe <path>`. Size from 1 byte up to 200 MiB. | `/data/local/tmp/mapping.txt` |

### Examples

```powershell
tools\ctl.ps1 mapping com.example.app 1.2.3 /data/local/tmp/mapping.txt
```

### Notes and limits
- The path is on the device, not on the PC. From the PC there is `tools\push-mapping.ps1 -Pkg <pkg> -Mapping <PC-file> [-Version v]`, which copies it with `adb push`, encodes the version and calls this command.
- Waits up to 120 s. Related: `plan` and `dump --mapping` read a `mapping.txt` that is local to the device directly.

---

## `ctl plan` — Screen hooks from the mapping.txt

What it is for: plans the screen hooks (androidx Fragment, Navigation) from the R8 `mapping.txt` and writes a startup file for `launch --cfg`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 plan <pkg> --mapping <mapping.txt> --out <file>` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (goes in the header of the generated file). | `com.example.app` |
| `--mapping <mapping.txt>` | yes | — | R8 `mapping.txt`, device path. | `--mapping /data/local/tmp/mapping.txt` |
| `--out <file>` | yes | — | Startup file to write, device path. | `--out /data/local/tmp/app.cfg` |

### Examples

```powershell
tools\ctl.ps1 plan com.example.app --mapping /data/local/tmp/mapping.txt --out /data/local/tmp/app.cfg
tools\ctl.ps1 launch com.example.app --trace --cfg /data/local/tmp/app.cfg
```

Prints `ok <n> ganchos -> <file>` and, before it, one `[aviso] gancho omitido: …` for each hook that could not be planned.

### Notes and limits
- Both flags are required and take a value; if one is missing or there is an unknown flag, `usage` (code 2).
- The file contains lines `hook <line>`, `inc <p>`, `exc <p>`.

---

## `ctl dump` — Dump the trace of a pid

What it is for: dumps trace and hooks as text by talking **directly to the agent of a pid** (without going through the Inspector app). Meant for e2e tests and for watching live traffic.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 dump <pid> <seconds> [--include <prefix>]... [--limits <n>] [--no-trace] [--pretty] [--bytes] [--net] [--headers] [--hooks-file <file>] [--mapping <mapping.txt>]` |
| **Permission** | None |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pid>` | yes | — | Integer pid of the process with an agent (from `agents` or `sessions`). If it is not a number, `usage`. | `12345` |
| `<seconds>` | yes | — | How long it listens before closing (integer). After that time the connection is closed. | `20` |
| `--include <prefix>` | no | exclusion preset | Inclusion filter; can be repeated. With no `--include` at all, the app's exclusion preset is applied (`android.`, `androidx.`, `java.`, `kotlin.`, `com.google.`…). | `--include com.example.app.` |
| `--limits <n>` | no | the agent's | Cap on string bytes (integer). | `--limits 4096` |
| `--no-trace` | no | trace on | Does not send START: hooks only (always active). | `--no-trace` |
| `--pretty` | no | stable format | Hooks as `[category] name #obj values`. | `--pretty` |
| `--bytes` | no | off | Full bytes (`bytes[N] n=K trunc=0\|1 "…"`) and `DROPPED` lines. | `--bytes` |
| `--net` | no | off | Decoded network hooks (HTTP, WebSocket…), one line per exchange. | `--net` |
| `--headers` | no | off | Implies `--net`; adds the headers (`    > name: value` for the request, `    < name: value` for the response). | `--headers` |
| `--hooks-file <file>` | no | — | **Device** file: one line of the hook grammar per row (no blank lines or `#`); they are sent as HOOKS_ADD (up to 64 lines and 64 KiB per batch; if there are more, several batches with a warning). | `--hooks-file /data/local/tmp/hooks.txt` |
| `--mapping <mapping.txt>` | no | — | Device file: plans the androidx hooks (Fragment, Navigation), translates the `--include` values and deobfuscates classes. | `--mapping /data/local/tmp/mapping.txt` |

### Examples

```powershell
tools\ctl.ps1 dump 12345 20 --net --headers
```

For 20 seconds it prints one line per network exchange and, under each, its headers; when it closes, it reports whether the agent dropped events.

### Notes and limits
- If the agent does not send HELLO within 10 s it fails with a message: the agent serves **a single client**; if the Inspector bubble is connected to that app, close it or stop the session. It also fails if the agent speaks a newer protocol than this `InspectorCtl`.
- It does not go through the Inspector app: it does not need the accessibility service.
- A flag that takes a value but has none, or an unknown flag, prints the `usage` (code 2).
- Relatives that talk directly to a pid: `mem` and `ivs` (with `--steps <file>`), documented in [memory](ctl-memoria.md) and [intervene](ctl-intervenir.md).
