# Freezing a process on the first hit (freeze-on-hit)

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_permission`, `inspector_modules`, `inspector_native_hwbp_watch`, `inspector_native_hwbp_poll`, `inspector_native_read`, `inspector_native_hwbp_resume`, `inspector_native_hwbp_stop`</small>

Today we'll stop a process at the exact instant it writes a native value, inspect it calmly while it's still, and then let it continue. We do it without injecting an agent and without `ptrace`, so an anti-tamper that watches `TracerPid` doesn't notice. It matters because many values change hundreds of times per second: sampling "by eye" almost always arrives too late.

## What we'll use
- `inspector_permission` — to turn on *Allow intervene* («Permitir intervenir» in the app), which `stop:true` and `resume` require ([reference](../mcp/primeros-pasos.md)).
- `inspector_modules` — gets the pid and the `.so` base ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_watch` with `stop:true` — hardware breakpoint/watchpoint that freezes the process on the first hit ([reference](../mcp/hwbp.md)).
- `inspector_native_hwbp_poll` — reads the captured hit ([reference](../mcp/hwbp.md)).
- `inspector_native_read` — reads memory while the process is stopped ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_resume` and `inspector_native_hwbp_stop` — resume the process and clean up ([reference](../mcp/hwbp.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector.
- *Allow intervene* turned on (we do it in Step 1): without it, `stop:true` and `resume` answer `isError`.
- Fire the `estado-nativo` scenario: it loads `libcronet_fx.so`, logs the address of the native variable `fx_estado` and writes 1..50 to it every 100 ms from its own thread (lasts ~5 s):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

- We relaunch it later: the watch is armed **before** the write we want to catch.

## Step 1 — Grant permission to intervene
Freezing a process is an intervention (we send it `SIGSTOP`), so the gate must be open.

We ask Claude:
> "Turn on "Allow intervene" for com.lordmacu.fixture."

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Response (trimmed):
```json
{"allowed":true,"relaunch":true}
```
It gets recorded in the intervention log. When you finish the recipe you can turn it off with `"on":false`.

## Step 2 — Get the pid and the address to watch
We need the process pid and an address inside the fixture's `.so`. The scenario writes the address of `fx_estado` to the log.

We ask Claude:
> "List the processes of com.lordmacu.fixture and the modules of the main one."

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Response (trimmed):
```json
{"processes":[{"pid":22128,"ppid":905,"name":"com.lordmacu.fixture","main":true}]}
```
Look for the process with `main:true` and note its `pid` (in the recipe we use `12345`; substitute yours). Now the modules:

```text
inspector_modules {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
{
  "sessionId": null,
  "pid": 22128,
  "modules": [
    {"name": "boot.oat", "base": "0x71b24000", "size": 15945728, "path": "/data/misc/apexdata/com.android.art/dalvik-cache/arm64/boot.oat"},
    {"name": "app_process64", "base": "0x60cac57000", "size": 20480, "path": "/system/bin/app_process64"},
    "… (recortado: 167 módulos)"
  ],
  "truncated": true
}
```
The list is trimmed and `libcronet_fx.so` doesn't appear by name: it is mapped from `base.apk` (which is why this recipe's reads come out with `module: null`). It doesn't matter: the address we'll watch comes from the log. And the exact address comes from the log:

```bash
adb logcat -d | grep "estado-nativo dir="
```

You'll see something like `estado-nativo dir=0x7a1b2c3d40`. With ASLR it changes on every start: always read it after launching.

## Step 3 — Arm the watch with `stop:true`
We watch **writes** (`type:"w"`) of 4 bytes on `fx_estado` and ask it to freeze the process on the first hit. `followThreads` re-hooks new threads: the writer is born when the scenario starts.

We ask Claude:
> "Watch writes at that address and freeze the process on the first one."

Under the hood, Claude calls:
```text
inspector_native_hwbp_watch {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","type":"w","len":4,"count":1,"stop":true,"followThreads":true,"timeoutMs":60000}
```

Response (trimmed):
```json
{"token": "24765:hwbp-159719767540944.ndjson"}
```
It returns a `token` and comes back right away: the watch runs in the background in the daemon (up to 10 minutes). Here the hwbp lives in **another process** (the root daemon) and observes the app's by its `pid`: nothing is injected into the fixture.

## Step 4 — Trigger the hit and confirm it froze
Relaunch the scenario (the command from Setup): its new thread writes `fx_estado`, the watch hooks it on the next rescan (≤ ~250 ms) and, on the first write, the process freezes. Query:

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{
  "done": true,
  "samples": [
    {"tid": 24790, "pc": "0x7b3d864774", "sp": "0x7b39a34ff0", "x": ["0xb400007bacae4940", "0x6a120e28", "0x1", "… (recortado)"]}
  ]
}
```
What to look at: `done:true`, a `sample` with `tid`, `pc` (the instruction in `libcronet_fx.so` that wrote; it falls in the `base.apk` mapping) and the registers. The real `token` is the one Step 3 returned. While the process is frozen, the scenario's log stops advancing and the app doesn't respond: that's expected.

## Step 5 — Inspect calmly
With the process stopped, the state doesn't change. We read `fx_estado` twice, a few seconds apart: it should give the same result.

We ask Claude:
> "Read 4 bytes at that address."

Under the hood, Claude calls:
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":4}
```

Response (trimmed):
```json
{"sessionId": null, "pid": 22128, "address": "0x7b3d8669c0", "length": 4, "module": null, "hex": "01 00 00 00", "ascii": "...."}
```
The bytes (little-endian) are the value just written, here `01 00 00 00` = 1 (the first write). Read it again and check that it didn't move: without freezing, it would change every 100 ms. This is the advantage: you can read whole structures, pointers and buffers without them mutating under your feet.

## Step 6 — Resume and clean up
First we resume (`SIGCONT`, identified by `pid`) and then we clean up the watch file.

We ask Claude:
> "Resume the process and delete the watch."

Under the hood, Claude calls:
```text
inspector_native_hwbp_resume {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
{"resumed": true}
```
It returns `{resumed:true}`. Now the scenario keeps writing; a new read gives a higher value (here `2c` = 44):

```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":4}
```

```json
{"sessionId": null, "pid": 22128, "address": "0x7b3d8669c0", "length": 4, "module": null, "hex": "2c 00 00 00", "ascii": ",..."}
```

```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{"stopped": true}
```
It returns `{stopped:true}`.

## The technique (in general)
**Problem.** You want to examine a process right when it runs a certain function or touches a certain value, but (a) the app has anti-tamper that detects `ptrace`/`TracerPid` or an injected agent and shuts down, and (b) the state changes too fast to read "live".

**When to apply it.** In any release app where you already know **where** to look (an encryption function, a buffer, a state variable) and you need a coherent snapshot: keys and buffers in memory at the exact moment, or the call stack of whoever writes. If it's enough to see *that* it happens, sample (a normal watch with `count`); freeze when you need to read **several** things that are coherent with each other after the hit.

**The lever.** `inspector_native_hwbp_watch` uses `perf_event_open` from root: the kernel arms the hardware breakpoint on the target process's threads, without `ptrace` and without touching `TracerPid`, and everything happens **between processes** (the root helper observes the app by its pid; there is nothing inside it). With `stop:true`, on the first counted hit the helper sends `SIGSTOP` to the process. Another `SIGCONT` (`inspector_native_hwbp_resume`) resumes it. To get the address: `inspector_modules` (base + offset) or `inspector_native_crypto_scan` if you're after crypto.

**Limits.** The `SIGSTOP` lands microseconds to milliseconds **after** the hit: it works for persistent state (heap, live structures), not for an ephemeral stack buffer. A process frozen for a long time ends up in an ANR or is closed by the system.

## What we learned
- A hardware breakpoint via `perf` observes another process without `ptrace`, without an agent and without changing `TracerPid`.
- `stop:true` freezes the whole process on the first hit; `resume` resumes it by `pid`.
- Freezing and resuming require *Allow intervene*; observing (poll, read) doesn't.
- While frozen, reads are stable: two consecutive reads give the same value.

## Tips
- Arm the watch **before** triggering the action; then fire the scenario.
- Read everything you need before `inspector_native_hwbp_stop`: it also resumes the process if it was left frozen.
- Keep `timeoutMs` tight: if it expires without a hit, nothing gets frozen.
- If the function is called a lot, narrow with `filter` (e.g. `x2:eq:20`) to freeze only on the call that matters.
- Add `deref` (e.g. `x0:0:32`) to dump the argument at the same hit, and `stack` to see the callers.
- Don't leave the process stopped while you think: read and resume, or the app hangs.

## Common errors
- `isError` when using `stop:true` or `resume` → *Allow intervene* is missing → `inspector_permission` with `intervene` and `on:true`.
- `opened:0` / no samples → the bp couldn't be set or the write already happened → check `errno`, and relaunch the scenario with the watch armed.
- It never freezes → the address is wrong (ASLR changed) or the writer thread didn't get hooked → re-read the address from the log and use `followThreads:true`.
- The app stays hung after the recipe → you forgot to resume → `inspector_native_hwbp_resume` with the `pid`.
- Invalid `token` → it must have the form `<n>:hwbp-<n>.ndjson`: use the one the watch returned.

## Next step
- [Locating cryptography in native memory](cripto-en-memoria.md)
- [HW breakpoints without ptrace: reference](../mcp/hwbp.md)
- [Native memory: reference](../mcp/memoria-nativa.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid main, <DIR> por la dirección del log (estado-nativo dir=0x...) y <TOKEN> por el token devuelto por el watch.
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
adb logcat -d | grep "estado-nativo dir="
inspector tool inspector_native_hwbp_watch '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","type":"w","len":4,"count":1,"stop":true,"followThreads":true,"timeoutMs":60000}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_hwbp_resume '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
Nota: el escenario termina a los ~5 s; si el proceso queda congelado, ANR posible: reanudar rápido. Si la 1ª lectura tras el relanzamiento ya no ve el hit (escenario terminó antes), repite con el watch armado antes del am start. Los tokens/pids de los bloques text son de ejemplo; el test solo valida el esquema.
-->
