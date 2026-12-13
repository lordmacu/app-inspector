# App Inspector

[Español](README.md) · **English**

A dynamic analysis tool for Android apps: it observes runtime behavior (methods, data, network, screen, heap, native memory) without modifying or re-signing the APK. Built for developers debugging their own app in production and for researchers documenting network protocols. With explicit permission, it also allows intervening (changing values, breakpoints, network rules). It does not require decompiling the app or knowing its source code. Requires a **rooted** device or emulator.

## Why App Inspector

- **No APK changes:** a JVMTI agent loaded at startup or attached to the live process (*late-attach*).
- **Built for AI:** 58 MCP tools with built-in help (`inspector_help`); Claude inspects without you writing scripts.
- **Recorded, searchable sessions:** SQLite, `inspector_find_value` to trace where a value came from, and Postman export.
- **Network from inside the app:** sees the Java stack's requests without a proxy; native TLS with `nativeTls`, `memcap` and native hooks.
- **Hardware breakpoints without an agent** (`perf_event_open`, no `ptrace`, no change to `TracerPid`) and **per-app intervention gates**, logging, `inspector_undo_all` and `--read-only` mode.

| | App Inspector | Frida / Objection | Xposed / LSPosed | MITM proxy | jadx (static) | Android Studio debugger |
|---|---|---|---|---|---|---|
| Needs root? | ✅ Yes | ⚠️ frida-server does; the gadget does not, but it repackages | ✅ Yes | ❌ No (the CA on Android 7+ usually requires root or modifying the app) | ❌ No | ⚠️ No, if the app is debuggable |
| Modifies the APK? | ❌ No | ⚠️ Only with the gadget | ❌ No | ⚠️ Sometimes, to trust the CA | ❌ No | ❌ No |
| Do you have to write scripts? | ❌ No | ⚠️ JS scripts (Objection ships ready-made commands) | ⚠️ A Java module | ❌ No | ❌ No | ❌ No |
| HTTPS without CA or pinning | ✅ Plaintext from Java's TLS layer (Conscrypt), before encryption | ⚠️ Possible with scripts | ⚠️ Possible with a module | ⚠️ Requires its CA; pinning blocks it | ❌ | ⚠️ Not its purpose |
| Heap and live objects | ✅ | ⚠️ Possible with scripts | ⚠️ Only what the module hooks | ❌ | ❌ | ✅ In debuggable apps |
| AI-driven (MCP)? | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Platforms | Android only | Android, iOS and desktop | Android only | Anything that uses a proxy | Android/Java files | Android |

✅ = yes, ❌ = no: they answer the question in the row, they are not a rating. These are complementary tools, not mutually exclusive. Details, limits and when to use each one: [full page](https://lordmacu.github.io/app-inspector/en/que-es/) and [documentation](https://lordmacu.github.io/app-inspector/en/).

## Components

- **C++ JVMTI agent** (`libinspector.so`): loaded into the target app at startup (via `wrap.<pkg>`, or late-attach on physical phones with Magisk — the agent attaches to the already running process, without restarting the app) and exposes an abstract socket `@inspector.<pid>`.
- **Root daemon `inspectord`**: not a separate binary, it is the `InspectorDaemon` class run with `app_process` from the APK. It starts/stops apps with the agent, maintains the `wrap`, and serves `launch`, `stop` and `agents`.
- **App Inspector** (Android, Kotlin/Compose): *Apps* screen (which apps to inspect and their permissions), floating **bubble** with a panel (Trace, Network, Events, Screens, UI, Filters, Memory, Intervene) and an **accessibility service** that detects the foreground app and serves the `@inspector.app` query socket. It stores sessions in SQLite.
- **CLI and MCP server on the PC**: `tools/ctl.ps1` (a CLI that runs `InspectorCtl` as root on the device) and `tools/inspector-cli/` (the Node CLI and the `app-inspector` MCP server so Claude can inspect and drive apps).

## Module map

| Path | What it is |
|---|---|
| `app/` | The Inspector app (UI, bubble, accessibility service, SQLite storage, query server) and the Kotlin daemon `inspectord` + `InspectorCtl`. |
| `agent/` | The C++ JVMTI agent (`src/`, `include/`, `test/`, `third_party/`; `CMakeLists.txt`). |
| `fixture/` | Test app the e2e tests run against. |
| `magisk/` | Magisk module for physical phones (built with `tools/build-magisk-module.ps1`). |
| `tools/` | PowerShell scripts: `ctl.ps1`, `device.ps1`, `start-daemon.ps1`, `inspector.ps1`, `e2e-*.ps1`, `demo-*.ps1`, benchmarks, etc. |
| `tools/inspector-cli/` | The `inspector` CLI and MCP server (Node): `bin/inspector.js`, `bin/mcp.js`, `lib/`, `test/`. |
| `docs/` | Stub: the documentation lives at https://lordmacu.github.io/app-inspector/ (index below). |

## Build

```
./gradlew :app:assembleDebug :fixture:assembleRelease
```

The Gradle project (`AppInspector`) includes the `:app` and `:fixture` modules. The C++ agent ships inside the APK. Node CLI tests: `npm test` inside `tools/inspector-cli/` (Node >= 21).

## Deploy and use

Not repeated here; follow these documents (in Spanish):

- Deploy on a physical phone and debug it: [`guias/telefono-fisico.md`](https://lordmacu.github.io/app-inspector/guias/telefono-fisico/).
- Use the bubble and the Apps screen on the device: [`guias/en-el-telefono.md`](https://lordmacu.github.io/app-inspector/guias/en-el-telefono/).
- Use the CLI from the PC: [`cli/index.md`](https://lordmacu.github.io/app-inspector/cli/).
- Capture native TLS (BoringSSL/Cronet) that the Java hooks do not see: [`recetas/captura-tls-nativo.md`](https://lordmacu.github.io/app-inspector/recetas/captura-tls-nativo/).
- Hook any native function of a `.so` by byte pattern or address and dump registers + memory: [`mcp/hooks-nativos.md`](https://lordmacu.github.io/app-inspector/mcp/hooks-nativos/).
- Install the MCP in Claude (Code/Desktop): [`website/instalar-mcp.md`](website/instalar-mcp.md).
- Use it from Claude (MCP): [`mcp/index.md`](https://lordmacu.github.io/app-inspector/mcp/) and `tools/inspector-cli/README.md`.

In short: install the APK, enable the overlay permission and the "App Inspector" accessibility service, start the daemon (`tools\start-daemon.ps1`), enable the app in *Apps* and launch it with the inspector.

## Data: unified SQLite schema v9

Each app has its own SQLite database in the Inspector's private storage (`databases/<package>.db`), with the sessions, events, network, screens, memory, captures and intervention log. The current schema is **version 9** (`SessionStore.SCHEMA_VERSION`): it includes the analysis tables (v7) and the intervention ones. When a session closes, an `.inspector` file can be exported to `Documents/AppInspector/<package>/`.

## Documentation index

| Document | What it contains |
|---|---|
| [`cli/index.md`](https://lordmacu.github.io/app-inspector/cli/) | Complete reference of all `ctl` commands and flags. |
| [`guias/en-el-telefono.md`](https://lordmacu.github.io/app-inspector/guias/en-el-telefono/) | Guide to the bubble, its tabs and the per-app switches. |
| [`website/instalar-mcp.md`](website/instalar-mcp.md) | How to install the MCP in Claude Code/Desktop and verify it. |
| [`mcp/index.md`](https://lordmacu.github.io/app-inspector/mcp/) | Guide to the `app-inspector` MCP server for agents. |
| [`recetas/captura-tls-nativo.md`](https://lordmacu.github.io/app-inspector/recetas/captura-tls-nativo/) | Capture native TLS (BoringSSL/Cronet) with the `--native-tls` flag. |
| [`mcp/traza-y-estado.md`](https://lordmacu.github.io/app-inspector/mcp/traza-y-estado/) | Live state: watch fields, containers and native memory; current value, history and search (`state`, `inspector_state`). |
| [`guias/red-nativa.md`](https://lordmacu.github.io/app-inspector/guias/red-nativa/) | Capture the plaintext of a native client that encrypts in its own `.so` (`--memcap`). |
| [`mcp/traza-y-estado.md`](https://lordmacu.github.io/app-inspector/mcp/traza-y-estado/) | Why the trace excludes the main (UI) thread by default and how to turn it on (`--main`). |
| [`mcp/memoria-nativa.md`](https://lordmacu.github.io/app-inspector/mcp/memoria-nativa/) | Read memory of a `.so` (`modules`, `native-read`). |
| [`mcp/hooks-nativos.md`](https://lordmacu.github.io/app-inspector/mcp/hooks-nativos/) | Hook native functions by pattern/address and dump registers + memory (`native-hook`). |
| [`guias/telefono-fisico.md`](https://lordmacu.github.io/app-inspector/guias/telefono-fisico/) | Runbook to deploy on a physical phone (Redmi, Magisk) and its pitfalls. |
| [`guias/protocolo.md`](https://lordmacu.github.io/app-inspector/guias/protocolo/) | Binary agent ↔ Inspector protocol (v3). |
| [`tools/inspector-cli/README.md`](tools/inspector-cli/README.md) | Node CLI and MCP server: installation, options, tests. |
