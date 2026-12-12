# Hooking without touching `.text`: hardware instead of inline

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_permission`, `inspector_native_hook`, `inspector_launch`, `inspector_events`</small>

Today we'll compare two ways to hook a native function and keep the one that leaves no trace in the code. An inline hook is quick and convenient, but it rewrites the first bytes of the function in `.text`; if the app ships an anti-tamper library that watches itself (it computes a hash of its own code), that patch gives you away and the app degrades or shuts down. The alternative is a hardware breakpoint: it doesn't touch a single instruction.

## What we'll use
- `inspector_permission` — turns on *Allow intervene* («Permitir intervenir» in the app), which `inspector_native_hook` requires for `action:"set"` ([reference](../mcp/primeros-pasos.md)).
- `inspector_native_hook` — hooks the function, in inline mode and in `hw:true` mode ([reference](../mcp/hooks-nativos.md)).
- `inspector_launch` — starts the session with the hooks pre-armed ([reference](../mcp/traza-y-estado.md)).
- `inspector_events` — reads the hits (`category:"nhook"`) ([reference](../mcp/traza-y-estado.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector.
- The `estado-nativo` scenario loads `libcronet_fx.so` and calls `EstadoNativo.escribir(n)` 50 times (every 100 ms, `n` from 1 to 50); that exported native call is `Java_com_lordmacu_fixture_estado_EstadoNativo_escribir` (JNI arguments: `x0`=`JNIEnv*`, `x1`=`jclass`, `x2`=the integer `n`). It's our target: a real function inside a fixture `.so`, just like hooking an encryption function in a real app.
- The fixture **has no anti-tamper at all**: nothing in the repo computes a hash of its own `.text` or watches `ptrace`. So in this recipe you'll *see* the inline hook work without any problem (nobody is watching) and we'll only *explain* the detection in the "The technique (in general)" section: in a real app with that kind of monitoring, the same inline hook would be the one that gives you away.
- *Allow intervene* turned on (Step 1): without it, `action:"set"` responds `isError`.

## Step 1 — Turn on *Allow intervene*
A `set` of `inspector_native_hook` patches code or arms a breakpoint: it's an intervention.

We ask Claude:
> "Turn on 'Allow intervene' for com.lordmacu.fixture."

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Response (trimmed):
```json
{"allowed": true, "relaunch": false}
```
It's recorded in the interventions log.

## Step 2 — Hook in inline mode (the default)
There's no live session yet, so the hook is pre-armed and installed on the next `inspector_launch`. `dump:"x2"` is enough for us: it's the integer each call writes.

We ask Claude:
> "Hook Java_com_lordmacu_fixture_estado_EstadoNativo_escribir in libcronet_fx.so and show me the x2 argument."

Under the hood, Claude calls:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2"}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "id": null,
  "address": null,
  "where": null,
  "category": "nhook",
  "applied": "relaunch",
  "status": "guardado (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```
With no session it responds `applied:"relaunch"` and `id:null`: it will be installed on the next launch. This mode is inline by default: Dobby will rewrite the function's prologue (it patches `.text`). In the fixture, with nobody watching that `.text`, nothing odd happens; in an app with anti-tamper, this would be the move the detection finds.

## Step 3 — Launch and trigger the scenario
The pre-armed hook is installed at launch, before the app calls the function.

We ask Claude:
> "Launch the test app with trace."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Response (trimmed):
```json
{"pkg": "com.lordmacu.fixture", "trace": true, "started": true, "state": "starting"}
```
Now we trigger the scenario:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

We read the hits:

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook"}
```

```json
{
  "events": [
    {"seq": 211, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x1\""},
    {"seq": 212, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x2\""},
    {"seq": 213, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x3\""},
    "… (recortado)"
  ]
}
```
Each event carries the hook name (`nhook#<id>` with module+offset, here `libcronet_fx.so+0x176c`) and the requested dump: you see `x2` go up 1, 2, 3… (the recipe's reading caught up to ~33; since the function is called every 100 ms the scenario keeps going to 50, so read again to see the rest). The inline hook worked because nobody is watching the fixture's `.text`.

## Step 4 — Remove the inline hook and set the same one with `hw:true`
We clear the inline hook (that also removes the `.text` patch) and arm the same hook with `hw:true`: now it's a hardware breakpoint, not a code patch.

We ask Claude:
> "Remove that hook and hook the same function again, but with hardware."

Under the hood, Claude calls:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2","hw":true}
```

Response (trimmed):
```json
{
  "sessionId": 103,
  "id": 0,
  "address": "0x7b4c45376c",
  "where": "libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [hw]",
  "category": "nhook",
  "applied": "now",
  "outOfLimit": 0
}
```
Since there's already a live session (the one from Step 3, here 103 after the `clear`), the hook is armed instantly (`applied:"now"`, with its real `address`): no relaunch needed.

## Step 5 — Trigger again and read the events in order
We rerun the scenario and read `nhook` again, this time ordered by `ts` (that's how you read any trace with several `hw:true` hooks: each event carries its timestamp and the order of arrival in `inspector_events` already matches execution order).

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook"}
```

```json
{
  "events": [
    {"seq": 300, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x1\""},
    {"seq": 301, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x2\""},
    "… (x2 sigue 0x3 … 0x1f)",
    {"seq": 334, "tid": 0, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"dropped=1\""},
    {"seq": 335, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x21\""},
    "… (recortado)"
  ]
}
```
Same sequence of `x2` (1, 2, 3… up to `0x1f`), and from there `dropped=1` events appear between values (`0x21`, `0x23`…): the hardware reader loses hits when the function is called very frequently; that's the cost of not patching. What matters: now `.text` isn't touched; the breakpoint lives in the CPU's debug registers. If this function were inside an anti-tamper library, this time the code integrity check would see nothing different.

## Step 6 — Undo
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
```

```json
{"sessionId": 103, "cleared": 1}
```
And we turn the permission off if you don't need it any more (`inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}`).

## The technique (in general)
**Problem.** To see the arguments of a native function, the simplest hook is inline: the first bytes of the function are rewritten (typically a jump to a trampoline) to intercept the call. It's the mechanism `inspector_native_hook` uses by default (with Dobby) when you don't ask for `hw:true`. The problem shows up when the app has an anti-tamper routine that, at some point, walks its own `.text` (or that of a specific library) and compares a hash against the expected one: the patch changes those bytes and the hash doesn't match. The app then degrades (part of it stops working) or simply aborts.

**When inline is enough.** If the app has no such monitoring (most "normal" apps, and this repo's fixture), inline is the default option: quicker to set up, dereferences inside the hook itself (it reads ephemeral stack memory without the delay of an asynchronous reader) and allows up to 8 simultaneous hooks. You can tell because, if you try it and the app keeps working just as before, there's no integrity check protecting that code.

**When it gives you away and what to do.** If, after setting an inline hook, the app behaves differently (a function stops responding, a value switches to a "degraded mode", the app closes on its own after a while), suspect an integrity check over `.text`: remove the hook (`clear`) and repeat the same `set` with `hw:true`. The mechanism changes completely: instead of patching the function, a `perf_event_open` from root places a **hardware** breakpoint on the function's address, in the CPU's debug registers. Not a single byte of code is written. And because it goes through `perf_event_open` (not `ptrace`), `TracerPid` doesn't change either: an anti-tamper that checks whether it's being debugged (by looking at that field in `/proc/self/status`) doesn't notice it either.

**The cost.** With `hw:true` you capture more registers (`x0`–`x30`, `sp`, `pc`) and can use the `ret` token to see the return value, but the dereference of the pointed-to memory is done by a reader thread after the thread moves on: for buffers that are freed or overwritten within microseconds, inline (which dereferences inside the hook itself) sees more. The slots are shared: up to 8 native hooks in total, but the CPU only has about 6 execution breakpoints on arm64 (shared with `inspector_state --hw`), so you can't hardware-hook a function with dozens of distinct entry points at once.

**Tracing in order without touching code.** When you need to see the full sequence of several native functions (for example, the path of a key: derivation → encryption → send), arm a `hw:true` hook at the entry of each one and read `inspector_events {category:"nhook"}`: each event carries its `ts`, so by sorting them you rebuild the execution flow between calls, all without modifying a single instruction of the app.

**How to recognize it in a real app.** First locate the function (exported symbol, byte pattern, or `inspector_native_crypto_scan` for crypto without symbols, see [cripto-en-memoria.md](cripto-en-memoria.md)). Try the inline hook; if the app degrades or closes shortly after, switch to `hw:true` without changing anything else in the `set`. If you also suspect the app watches `ptrace`/`TracerPid` directly (and not just its code hash), don't even try manual `ptrace`: go straight to `hw:true` or the `hwbp` tools (see [hwbp.md](../mcp/hwbp.md) and [congelar-proceso.md](congelar-proceso.md)), which work the same way from outside the process. For the general case of apps that detect intervention late in startup (and not only through `.text`), see [anti-tamper-late.md](anti-tamper-late.md).

## What we learned
- The inline hook (the default) rewrites the function prologue in `.text`: fast, but detectable by a code integrity check.
- `hw:true` places a hardware breakpoint (`perf_event_open`): it doesn't touch `.text` and doesn't change `TracerPid` either.
- With the same function you can go from inline to `hw:true` by changing nothing but that flag.
- Several `hw:true` hooks plus `inspector_events {category:"nhook"}` ordered by `ts` give a complete native trace without modifying code.

## Tips
- Try inline first if you don't know whether there's anti-tamper: it's cheaper and, if the app stays the same, you already have your answer.
- If the inline `set` leaves the app in a strange state, `clear` and relaunch before moving to `hw:true`: a half-applied patch can persist until the next launch.
- With `hw:true`, add `ret` to `dump` only if you need the return value: it consumes a stricter slot (one return entry per call site).
- Don't hook a function with many entry points at once with `hw:true`: the CPU's bank of ~6 execution breakpoints runs out.
- For internal functions without a symbol, `+0xOFF` over the module base works the same in inline and in `hw:true`.
- If you don't know which `.so` the function is in, start with `inspector_modules` and, if it's crypto, `inspector_native_crypto_scan` (see [cripto-en-memoria.md](cripto-en-memoria.md)).

## Common errors
- `isError` when doing `set` → *Allow intervene* is missing → `inspector_permission` with `intervene` and `on:true`.
- The app degrades or closes after an inline hook → anti-tamper detected the `.text` patch → `clear` and repeat the same `set` with `hw:true`.
- `applied:"relaunch"` with `id:null` → there was no live session: the hook will be installed on the next `inspector_launch`, not before.
- Few or no `nhook` events with `hw:true` → the hook wasn't armed before triggering the scenario, or the thread that calls the function was born later (use `allModules`/relaunch; for new threads in other hwbp tools there is `followThreads`).
- Ambiguous hook (`maxHits`) → the pattern matches in several places → use the full exported name or narrow with `module` (partial path if there are two `.so` with the same name).

## Next step
- [Native hooks: reference](../mcp/hooks-nativos.md)
- [HW breakpoints without ptrace: reference](../mcp/hwbp.md)
- [Freeze a process on the first hit](congelar-proceso.md)
- [Late anti-tamper detection](anti-tamper-late.md)
- [Locate cryptography in native memory](cripto-en-memoria.md)

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2"}'
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2","hw":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
Nota: el escenario dura ~5 s (50 llamadas a 100 ms); si no alcanzas a leer events antes de que termine, relee con inspector tool events (lee lo ya emitido, no hace falta que siga corriendo). Si el pid/sesión se reinicia entre pasos, repite desde inspector tool launch.
-->
