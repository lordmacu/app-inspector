# How it works under the hood

This guide explains which pieces take part when you inspect an Android app with App Inspector, how they talk to each other, and what the concepts you will see in MCP responses mean: session, protocol, truncation and handles. It is written for people who want to understand what happens underneath, not just which tool to call.

## The pieces

```text
 PC                                      Dispositivo con root
┌───────────────────────┐   adb   ┌────────────────────────────────────────────────┐
│ Claude                │  forward│  App Inspector (Kotlin/Compose)                │
│   ↕ MCP (stdio)       │ ───────▶│   · pantalla Apps, burbuja                     │
│ CLI / servidor MCP    │ @inspec-│   · servicio de accesibilidad → @inspector.app │
│ (Node)                │ tor.app │   · almacén SQLite por app                     │
└───────────────────────┘         │        ↕ socket abstracto @inspector.<pid>     │
                                  │  Agente C++ JVMTI (libinspector.so)            │
                                  │   dentro del proceso de la app objetivo        │
                                  │                                                │
                                  │  Daemon root inspectord (InspectorDaemon)      │
                                  │   lanza/detiene apps con el agente             │
                                  └────────────────────────────────────────────────┘
```

| Piece | What it is and what it does |
|---|---|
| **Agent** (`libinspector.so`) | C/C++ code using JVMTI that is loaded **inside** the target app. It observes methods, network, heap and memory, and exposes an abstract socket `@inspector.<pid>`. It does not modify or re-sign the APK. |
| **Daemon `inspectord`** | Not a separate binary: it is the `InspectorDaemon` class, run as root with `app_process` from the APK. It launches and stops apps with the agent, maintains the `wrap`, and serves `launch`, `stop` and `agents`. |
| **App Inspector** | Kotlin/Compose app: an *Apps* screen (which apps to inspect and their permissions), a floating bubble with a panel, and an **accessibility service** that detects the foreground app and serves the query socket `@inspector.app`. It stores sessions in SQLite. |
| **CLI and MCP server** | A Node program on the PC. It talks to the Inspector through `adb forward tcp:0 localabstract:inspector.app`. It never talks to the app directly: it always goes through the Inspector. |
| **Claude** | Uses the `inspector_*` tools of the MCP server ([reference](../mcp/index.md)). |

!!! note "Why the accessibility service is needed"
    Without it `@inspector.app` does not exist, and without that socket there is no screen, no view tree and no queries from the PC. The MCP checks it and turns it on by itself when needed (just as it starts `inspectord` if it does not respond).

### Who talks to whom

1. Claude calls a tool; the MCP server translates it into a query over `@inspector.app` (via `adb forward`).
2. The Inspector answers with what it has already stored in SQLite or, if something live is needed (heap, calling a method), asks the agent over `@inspector.<pid>`.
3. To launch or relaunch an app with the agent, the Inspector relies on the root daemon.

Before the first request, the MCP compares the uid of `@inspector.app` with that of the Inspector app, to make sure it is talking to the right peer.

## How the agent gets in

There are two ways for `libinspector.so` to end up inside the app:

| Mode | How | When |
|---|---|---|
| **wrap** (from startup) | The daemon prepares the launch via `wrap.<pkg>`; the agent is loaded with the app from scratch. `inspector_launch` without `late`. | You need to see the cold start: the first request, an initialization that only happens once. |
| **late-attach** (live process) | The agent attaches to an already running process, without relaunching it or changing its pid. `inspector_launch {late:true}`. | The app has anti-tamper that hangs when the agent is present from the start, or it is already in a state you do not want to lose. |

A third gesture, `inspector_reconnect {pid}`, injects nothing: it reconnects to an **already injected** agent whose connection dropped. Details and examples in the recipe [Getting into an app with anti-tamper](../recetas/anti-tamper-late.md).

!!! tip "Tracing the main thread"
    By default the agent discards the main (UI) thread trace: hooking it overloads per-frame drawing and can cause an ANR. Turn it on with `main:true` in `inspector_launch`.

### The three sockets

| Socket | Who opens it | What for |
|---|---|---|
| `@inspector.<pid>` | The agent, in the target process (`VMInit`) | Binary agent ↔ Inspector channel (trace, hooks, memory, commands). |
| `@inspector.app` | The Inspector's accessibility service | Queries from the PC (CLI/MCP). |
| `@inspectord` | The root daemon | `launch`, `stop`, `agents` requests. |

All three are abstract Unix sockets authenticated with `SO_PEERCRED`: the agent's accepts only the Inspector's uid or root, and so does the daemon's.

## What a session is

A **session** is a recording: it is created when you launch (or attach to) an app with recording, and groups everything the agent reports until you close it.

- **Where it is stored:** each app has its own SQLite database in the Inspector's private storage (`databases/<package>.db`).
- **What it stores:** events, network, screens, memory, captures and the intervention log. The current schema is **version 9** (`SessionStore.SCHEMA_VERSION`).
- **How it ends:** it is closed (for example with `inspector_stop`) and can be exported as an `.inspector` file to `Documents/AppInspector/<package>/`.

`inspector_sessions` lists the live session and the saved ones with their id; almost all read tools accept `session` and, if you omit it, use the latest one.

### Why you must close the session to query the network

The HTTP exchanges of a live session are **indexed when it is closed**. While it is still recording, `inspector_find_value` does not find in the network a value that did go through; close the session (`inspector_stop`), wait a few seconds for indexing to finish and query again with `where:"all"`. You will see it in action in [Tracking a value](../recetas/rastrear-un-valor.md).

## The agent ↔ Inspector protocol

The binary format between the agent and the Inspector is documented in [`docs/protocol.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/protocol.md) (source of truth, version 3). A summary of the essentials:

- **Everything is little-endian**, frames `u32 len | u8 type | payload`. The Inspector rejects frames of 0 bytes or more than 16 MiB; the agent rejects commands over 64 KiB (except one specific one, the network rules, which allows up to 4 MiB + 64 KiB).
- **One client at a time.** Configuration is per connection: when the client leaves, the agent turns capture off and goes back to its defaults. A new client receives `HELLO` again.
- **Authentication** via `SO_PEERCRED`: only the Inspector's uid or root.
- **Two channels** with their own budgets: *trace* (`ENTER`/`EXIT`/`THREAD`) and *hooks* (`HOOK_DEF`/`HOOK`). That way a trace from startup does not leave the hooks without room. Whatever does not fit is dropped and counted (`DROPPED` message).

| Direction | Examples |
|---|---|
| **Agent → Inspector** (events and replies) | `HELLO`, `AGENT_CAPS`, `METHOD_DEF`, `ENTER`/`EXIT`, `HOOK`, `REPLY_STATUS`, `HEAP_OBJECT`, `CALL_RESULT`, `IV_PARKED` |
| **Inspector → agent** (commands) | `START`/`STOP`, `FILTERS`, `LIMITS`, `HOOKS_ADD`, `HEAP_FIND`, `OBJ_OPEN`, `CALL`, `IV_BP_SET`, `IV_RULE_SET` |

`AGENT_CAPS` announces what the agent can do (heap, captures, intervention, calls…) and the Inspector only sends the commands whose bit was announced. Commands that intervene (breakpoints, rules) or run app code (`CALL`) are only accepted if the corresponding permission (`allow intervene`, `allow call`) was set at startup; otherwise the agent answers with status 9, "no permitido" (not allowed). Values are read only through JNI/JVMTI: the agent never runs the app's Java code to read them (not even `toString()`).

### Limits you will see in responses

| Limit | Effect |
|---|---|
| MCP responses truncated to **~24 KB** | `truncated:true` arrives. Ask for less, filter, or read by ranges (`inspector_object action:"read"`). |
| `inspector_trace` / `inspector_events` | Paginate with `next` → `after`: pass the `next` of one response as the `after` of the next. |
| Strings and bytes per value | Cut at `LIMITS` (64 KiB cap in the agent) and the value is marked `truncated`. |
| Memory queries | One at a time: another one arriving while one is in progress gets status 1, "ocupado" (busy). |

## Object handles

When you look at the heap (`inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_call`) every live object is identified by a **handle**:

- `#n` (or just `n`): a number the agent assigns when tagging the object.
- `Class@hash`: the class plus the object's *identity hash*, as a readable alternative.

A handle **is not an address**: it is a JVMTI tag on a live object. That is why it **expires**:

- If the garbage collector (GC) frees the object, the handle ceases to exist and reading it gives `ya no existe (GC)` (no longer exists (GC); in the protocol, status 3).
- The handles a client has seen are erased when that client leaves.
- There is a cap of 100,000 handles per connection; when you reach it, you must close and reopen the session.

### Pinning with `inspector_pin`

`inspector_pin {action:"pin", ref:"#n"}` keeps an object alive so the GC does not collect it between calls, useful if you will open or call it several times. You can also pin when calling: `inspector_call` with `pin:true` pins the returned object. Up to 256 pins are allowed (they cost app memory, so release them with `unpin`, or `ref:"all"`) and they are released automatically when the session closes.

!!! warning "Do not keep handles from one session to another"
    A `#n` only makes sense in the connection and moment in which you obtained it. After relaunching the app or reconnecting, look it up again with `inspector_heap_find`.

## Next steps

- [MCP reference](../mcp/index.md): all the tools by area.
- [Install the MCP](../instalar-mcp.md): connect Claude to the Inspector.
- [Recipes](../recetas/index.md): complete cases on a test app.
- Full protocol: [`docs/protocol.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/protocol.md).
