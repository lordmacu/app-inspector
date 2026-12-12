# What is App Inspector

App Inspector is a **dynamic analysis tool for Android apps** on a **rooted** device. It observes an app while it runs (methods and data, network, screen, heap, native memory), even if it is a *release* build and obfuscated, and it **does not modify or re-sign the APK**. With explicit permission it can also call methods and change values or network responses.

You drive it from **Claude** through an **MCP** server ([reference](mcp/index.md)), from the PC with a **CLI** ([reference](cli/index.md)), or on the phone itself with the floating **bubble**.

**Who it is for:** anyone debugging their own app in production, anyone investigating how an app or a protocol behaves, and QA.

## How it fits together

```text
JVMTI agent (inside the target app)
      |   local socket
      v
App Inspector + root daemon (on the phone)
      |   adb
      v
CLI / MCP server (on the PC)
      |
      v
Claude
```

- **JVMTI agent** (C/C++): loaded into the target app, where it observes it.
- **App Inspector** (Kotlin) and the **root daemon** `inspectord`: store the sessions, launch the apps with the agent and serve the queries.
- **CLI and MCP server** (Node, on the PC): expose the `inspector_*` tools.

To install it: [install the app](instalar-app.md) and [install the MCP](instalar-mcp.md).

## Advantages

- **No APK changes.** It uses JVMTI, ART's tooling interface. The agent is loaded when the app starts or attached to an already running process (*late-attach*).
- **Built for AI.** 58 MCP tools with built-in help (`inspector_help`): Claude inspects without you writing scripts.
- **Recorded, searchable sessions.** Everything is stored in SQLite. `inspector_find_value` traces where a value came from (trace, network, heap, captures); `inspector_state` gives the live state with history; `inspector_export_postman` exports what was captured to Postman.
- **Network from inside the app.** `inspector_network` sees the requests of the app's Java stack because it watches them with hooks, no proxy. For native TLS (BoringSSL, Cronet) there are `nativeTls`, `memcap` and native hooks, with `reconstruct` for TLS, UDP and HMAC.
- **Memory.** Java heap (instances and objects), native memory (read, search, dump, locate crypto by its constants) and dumping of the dex files in memory.
- **Hardware breakpoints without an agent.** A helper launched by the root daemon uses `perf_event_open` on the process threads: it injects no agent and uses no `ptrace`, so it does not change `TracerPid`. A `ptrace`-based anti-tamper does not see it that way; this is not a guarantee against any other detection.
- **Controlled intervention.** Each app has gates (enabled, *Allow calling*, *Allow intervening*), interventions are logged, `inspector_undo_all` reverts whatever is active, and the server supports `--read-only`.
- **Local web panel and bubble.** `inspector_panel` opens a panel in the browser; on the phone, the floating bubble.

## Comparison

| | App Inspector | Frida / Objection | Xposed / LSPosed | MITM proxy | jadx (static) | Android Studio debugger |
|---|---|---|---|---|---|---|
| Needs root? | ✅ Yes, always | ⚠️ frida-server does; the gadget does not, but it repackages | ✅ Yes | ❌ No (the CA on Android 7+ usually requires root or modifying the app) | ❌ No | ⚠️ No, if the app is debuggable |
| Modifies the APK? | ❌ No | ⚠️ Only with the gadget | ❌ No | ⚠️ Sometimes, to trust the CA | ❌ No | ❌ No |
| Do you have to write code or scripts? | ❌ No: Claude does it with tools | ⚠️ JS scripts (Objection ships ready-made commands) | ⚠️ A Java module | ❌ No | ❌ No | ❌ No |
| Sees the app running? | ✅ | ✅ | ✅ | ⚠️ Only its traffic | ❌ Does not run the app | ✅ |
| App HTTPS without installing a CA or bypassing pinning | ✅ Reads the plaintext at Java's TLS layer (Conscrypt) before encryption: OkHttp, HttpURLConnection and other libraries that use Android's TLS sockets | ⚠️ Possible with scripts | ⚠️ Possible with a module | ⚠️ Requires its CA; pinning blocks it unless disabled | ❌ | ⚠️ Not its purpose |
| Native TLS | ⚠️ With `nativeTls`, `memcap` and native hooks | ⚠️ Possible with scripts | ⚠️ Hooks are for Java methods | ❌ | ❌ | ⚠️ Not its purpose |
| Heap and live objects | ✅ | ⚠️ Possible with scripts | ⚠️ Only what the module hooks | ❌ | ❌ | ✅ In debuggable apps |
| Call methods or change values? | ✅ With permission | ✅ With scripts | ✅ With a module | ⚠️ Can modify traffic, not the app | ❌ | ⚠️ Evaluate expressions while paused |
| Third-party *release* or obfuscated apps | ✅ With JVMTI's limitations (see Limits) | ⚠️ Many apps detect Frida | ✅ Yes, with the right module | ⚠️ Only its traffic, subject to pinning | ✅ Reads obfuscated code, though harder | ⚠️ Requires it to be debuggable or `ro.debuggable` |
| AI-driven (MCP)? | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Platforms | Android only | Android, iOS and desktop | Android only | Anything that uses a proxy | Android/Java files | Android |

!!! note "About the table"
    The cells for other tools summarize general, conservative facts; see their documentation for details. The icons answer the question in the row (✅ = yes, ❌ = no); they are not a rating: "Needs root? ✅" is a requirement, not an advantage. A ⚠️ means "it depends" or "possible with extra work".

## When to use each one

App Inspector does not replace all the others:

- **jadx + App Inspector:** jadx to read the code, App Inspector to watch it run with real data.
- **Frida:** if you need iOS, desktop or highly customized scripts.
- **MITM proxy:** if you only need the traffic and the app does not use pinning.
- **Android Studio:** for your own debuggable app.

!!! tip "Combine them"
    They are complementary: what you read in jadx you verify at runtime with App Inspector.

## Limits

- **Root required.** It only works on a rooted device or emulator, and only on Android.
- **Limited JVMTI on physical phones with *release* apps:** the trace, heap and calls may be incomplete.
- **Native TLS:** it is not visible unless you launch with `nativeTls` or use native techniques (`memcap`, native hooks).
- **One device per MCP session**; switch on the fly with `inspector_device`.
- **Agent architectures:** arm64 and x86_64.
- **It is not a static decompiler.**

## Intended use

App Inspector is a dynamic analysis and debugging tool, for technical research and integration development. Use it on your own devices with legitimately installed apps.

Next step: [install the app](instalar-app.md), [install the MCP](instalar-mcp.md) and the [MCP reference](mcp/index.md).
