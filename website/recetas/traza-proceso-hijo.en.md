# Trace the engine that runs in a child process (`:catalog`, `:streaming`…)

<small>Level: Advanced · ⏱ ~10 min · Tools: `inspector_modules`, `inspector_launch`, `inspector_trace`, `inspector_network`</small>

Today we solve a case that throws a lot of people off: you launch the app with trace, navigate it, hit Play… and the trace shows almost nothing of the network or crypto you expected. It's not that the app does nothing: it's that **its engine doesn't run in the main process**. Many apps (players, aggregators, streaming clients) start the heavy work —catalog download, request signing, DRM— in a separate **child process**, named `package:suffix` (for example `com.example.app:catalog` or `:streaming`). The main process trace can't see that process. The fix is to tell `launch` to attach to the child too.

## What we'll use
- `inspector_modules` with `procs:true` — lists the app's live processes to discover the child ([reference](../mcp/memoria-nativa.md)).
- `inspector_launch` with `procs` — besides the main one, attaches the trace to the child processes you name ([reference](../mcp/primeros-pasos.md)).
- `inspector_trace` / `inspector_network` — to confirm you now see what happens in the child ([reference](../mcp/traza-y-estado.md), [network](../mcp/red.md)).

## Setup
- The app installed and **enabled** in App Inspector.
- No permission gate is needed: tracing is observation.
- You need an Inspector daemon that supports attaching to child processes. If it's old, `launch` with `procs` is rejected with "this Inspector version doesn't support/rejected the arguments": update the Inspector on the phone.
- The values below (`com.example.app`, `:catalog`, pids) are illustrative: replace them with your app's.

## How to tell the engine is in another process

Typical symptoms:

- You launch with `trace:true`, navigate, and the main package's trace stays nearly empty right when you expected network activity.
- [inspector_network](../mcp/red.md) doesn't show the catalog/stream requests you know happen.
- In `adb shell ps -A | grep <package>` you see **two or more** lines: one with the package name and another with `package:something`.

That `package:something` is the child process where the engine lives.

## Step 1 — Discover the app's processes

We ask Claude:
> "What processes does com.example.app have running?"

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.example.app","procs":true}
```

Response:
```json
{
  "processes": [
    {"pid": 1018, "ppid": 901, "name": "com.example.app", "main": true},
    {"pid": 1547, "ppid": 901, "name": "com.example.app:catalog", "main": false}
  ]
}
```

The one with `main:false` and name `…:catalog` is the child we want. If it's not there yet, it may not have spawned: open the screen that triggers it (e.g. enter the catalog or hit Play) and ask for the list again.

## Step 2 — Launch tracing the main process **and** the child

Now we relaunch asking the agent to also enter `:catalog`. The daemon **watches it and injects the agent as soon as it spawns** —even if the child doesn't start until you hit Play—, and creates one session per process.

We ask Claude:
> "Relaunch com.example.app with trace and attach to the :catalog process too."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.example.app","trace":true,"procs":"com.example.app:catalog","wait":true,"waitSeconds":60}
```

`procs` takes several processes separated by commas (up to 8), with the **full name** (`package`, `package:suffix` or `package.something` of the same app). A name from another app, or a misspelled suffix, is rejected.

`wait` waits for the **main process** to be recording; the child is hooked when it appears, so give it time (raise `waitSeconds`) and, if the child starts on Play, do it within that window.

## Step 3 — Confirm you see the child

Trigger the action that uses the engine (enter the catalog, hit Play) and look at the trace and the network. Each process has its own session; with [inspector_sessions](../mcp/primeros-pasos.md) you see the ids, and [inspector_trace](../mcp/traza-y-estado.md) / [inspector_network](../mcp/red.md) now show you the activity that was missing before —request signing, the catalog's HTTP calls, the stream handshake— because they happen in `:catalog`, not in the main process.

## The technique (in general)

**Problem.** Android lets an app run components in separate processes (`android:process=":catalog"` in the manifest). It's common to isolate a heavy engine or to hide it: the sensitive code (network protocol, crypto, DRM) lives in a `.jar`/class that's only loaded in that child process. An agent that only enters the main process sees none of it.

**Why the main process isn't enough.** Trace, network and heap are per process: the main's agent and the child's agent are distinct instances, with distinct sessions. There's no way to "see the child from the main process".

**The lever.** `procs` in `inspector_launch` separates "which app I launch" from "which processes I enter". The daemon registers each requested name and, with a watcher per process, waits for that child to appear (which can be well after startup, on Play) and injects the agent right there.

**Two things it doesn't do:**

- **It doesn't combine with `late`.** The `late` path (attaching to an already-open app without relaunching) only touches the main process and ignores `procs`. If your app has *both* anti-tamper (which requires `late`) and the engine in a child, today you must choose: either enter the main process late, or relaunch to catch the child. See [Entering an anti-tamper app (late-attach)](anti-tamper-late.md).
- **You don't need it just to read memory.** If you don't want to *trace* the child but only read its native memory (find a key, dump a `.so`, scan crypto), you don't need `procs`: pass the child's `pid` to [inspector_modules](../mcp/memoria-nativa.md), `inspector_native_read`, `inspector_native_find` or `inspector_native_crypto_scan`. Those read by `pid` via root, without an agent or session.

## What we learned
- If the main process trace is empty where you expected activity, suspect a child process (`package:suffix`).
- `inspector_modules {procs:true}` lists the app's live processes and marks which is `main`.
- `inspector_launch {procs:"…"}` traces the main process and the named children; the daemon hooks each child when it spawns, one session per process.
- Trace/network/heap are per process: each has its own session.
- `procs` doesn't mix with `late`; and to only read the child's memory the `pid` is enough.

## Tips
- Discover the child's exact name with `inspector_modules {procs:true}` before writing it in `procs`: a misspelled suffix is rejected.
- If the child starts on Play, raise `waitSeconds` and do the Play within that window so you don't miss its startup.
- Several children at once: comma-separate them (`"com.example.app:catalog,com.example.app:player"`), up to 8.
- To see the child's startup with [inspector_state](../mcp/traza-y-estado.md), watch before the launch.

## Common mistakes
- `launch` with `procs` is rejected with "this Inspector version doesn't support/rejected the arguments" → the phone's daemon is old or the process name is invalid → update the Inspector and use the full name (`package:suffix`).
- The child doesn't show up in `inspector_modules {procs:true}` → it hasn't spawned yet → open the screen that triggers it (catalog, Play) and list again.
- You launched with `procs` but the child's trace is still empty → the child started outside the `wait` window → raise `waitSeconds` and trigger the action within it.
- You only wanted to read a key from the child and got tangled up with `procs` → for native memory the `pid` in `native_read`/`native_find` is enough.

## Next step
- [Entering an anti-tamper app (late-attach)](anti-tamper-late.md)
- [Search for a key or word in memory](buscar-en-memoria.md)
- [inspector_launch, procs: reference](../mcp/primeros-pasos.md)

<!-- VERIFICAR:
Replace com.example.app and :catalog with a real app that has a child process.
inspector tool inspector_modules '{"pkg":"<pkg>","procs":true}'
inspector tool inspector_launch '{"pkg":"<pkg>","trace":true,"procs":"<pkg>:catalog","wait":true,"waitSeconds":60}'
inspector tool inspector_sessions '{"pkg":"<pkg>"}'
inspector tool inspector_trace '{"pkg":"<pkg>"}'
Note: the fixture has no child process; this recipe can't be reproduced with com.lordmacu.fixture.
-->
