<p align="center">
  <img src="website/assets/banner.svg" alt="App Inspector" width="820">
</p>

<p align="center">
  Look inside an Android app while it runs —methods and data, network, screen, heap and native memory— without modifying or re-signing the APK. And let an AI inspect it over MCP.
</p>

<p align="center">
  <img alt="Rooted Android" src="https://img.shields.io/badge/Android-rooted-1E1B4B?style=flat-square">
  <img alt="MCP: 60 tools" src="https://img.shields.io/badge/MCP-60%20tools-4F46E5?style=flat-square">
  <a href="https://lordmacu.github.io/app-inspector/en/"><img alt="Documentation" src="https://img.shields.io/badge/docs-guides%20and%20recipes-818CF8?style=flat-square"></a>
  <a href="https://lordmacu.github.io/app-inspector/llms-full.txt"><img alt="llms-full.txt" src="https://img.shields.io/badge/llms--full.txt-full%20docs%20for%20agents-F5B14C?style=flat-square"></a>
</p>

<p align="center"><a href="README.md">Español</a> · <b>English</b></p>

A dynamic analysis tool for Android apps: it observes runtime behavior (methods, data, network, screen, heap, native memory) without modifying or re-signing the APK. Built for developers debugging their own app in production and for researchers documenting network protocols. With explicit permission, it also allows intervening (changing values, breakpoints, network rules). It does not require decompiling the app or knowing its source code. Requires a **rooted** device or emulator.

## How it works

```mermaid
flowchart LR
  subgraph pc["PC"]
    ia["Claude or another AI agent"]
    term["Terminal"]
    cli["inspector-cli<br/>MCP server + CLI"]
  end
  subgraph tel["Rooted phone"]
    svc["App Inspector<br/>service and SQLite sessions"]
    dmn["inspectord<br/>root daemon"]
    subgraph obj["App you inspect"]
      ag["JVMTI agent (C++)"]
    end
  end
  ia -->|MCP| cli
  term -->|CLI| cli
  cli -->|adb| svc
  svc -->|launches the app| dmn
  dmn -.->|loads the agent| ag
  ag -->|"trace, network, heap,<br/>native memory"| svc
  classDef brand fill:#1E1B4B,stroke:#818CF8,color:#F4F5FB
  classDef signal fill:#F5B14C,stroke:#F5B14C,color:#1E1B4B
  class ia,term,cli,svc,dmn brand
  class ag signal
  style pc fill:none,stroke:#818CF8,stroke-dasharray:5 4
  style tel fill:none,stroke:#818CF8,stroke-dasharray:5 4
  style obj fill:none,stroke:#F5B14C,stroke-dasharray:5 4
```

The agent lives inside the app you inspect and never touches the APK. The phone records every session; from the PC, you or an AI query and intervene over adb.

## What you can do

| Capability | What it gives you |
|---|---|
| **Observe** | Method trace with arguments and return values; network from inside the app, with no proxy or CA; screen and view tree; prefs, SQL, crypto and intent events; heap and live objects; what an object receives when it is constructed (capturing `Class.<init>`); live state of fields, StateFlow/LiveData/Compose and native memory. |
| **Intervene** | With per-app permission: call methods and construct objects, breakpoints that force a return value, rules that fake network responses, tap and type in the UI. `inspector_undo_all` reverts everything. |
| **Recover code** | Dump the dex files a packer decrypts in memory, even if it frees the buffer (`inspector_dex_dump`); dump a live class by name (`inspector_class_dump`, with a readable listing that works on a physical phone) and decompile any dex to resolved smali (`inspector_decompile`, with baksmali inside the APK: nothing to install). |
| **Native** | Read and search the memory of any `.so`, native hooks by pattern or address, hardware breakpoints without `ptrace`, and native TLS (BoringSSL/Cronet) with `nativeTls` and `memcap`. |
| **Sessions** | Everything is recorded in SQLite: find where a value came from (`inspector_find_value`), export to Postman or browse it in the web panel. |
| **With AI** | 60 MCP tools with built-in help (`inspector_help`), step-by-step recipes and the whole documentation in one file ([`llms-full.txt`](https://lordmacu.github.io/app-inspector/llms-full.txt)). |
| **Safe by default** | Per-app gates start off, every intervention is logged, there's a `--read-only` mode and the APK is never touched. |

## Compared with other tools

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
| [`recetas/`](https://lordmacu.github.io/app-inspector/en/recetas/) | Step-by-step recipes: network, dex from memory, decompiling to smali, obfuscated classes, crypto, anti-tamper and more. |
| [`recetas/decompilar-dex`](https://lordmacu.github.io/app-inspector/en/recetas/decompilar-dex/) | From a `.dex` to readable smali/Java with `inspector_decompile`. |
| [`recetas/volcar-clase`](https://lordmacu.github.io/app-inspector/en/recetas/volcar-clase/) | Dump a live class by name: dex (emulator) or readable listing (physical phone). |
| [`llms-full.txt`](https://lordmacu.github.io/app-inspector/llms-full.txt) | The whole documentation in a single file, so an agent can read it in one go (index: [`llms.txt`](https://lordmacu.github.io/app-inspector/llms.txt)). |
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
