# Watching a field live and seeing who changes it

<small>Level: Intermediate · ⏱ ~10 min · Tools: `inspector_state`, `inspector_launch`, `inspector_find_value`</small>

Today we're going to answer a question that comes up in any app: "this value (a session token, a counter, a flag) changes, but when, from which value to which, and who writes it?". The usual way would be reading code or setting breakpoints. Here we solve it with neither: we watch the field and let the inspector tell us its story.

## What we'll use
- [`inspector_state`](../mcp/traza-y-estado.md) — watches fields (`watch`), shows the current value (`current`), the previous → new timeline (`history`) and searches for a value across the whole history (`search`).
- [`inspector_launch`](../mcp/primeros-pasos.md) — relaunches the app with the inspector so saved watches are armed before startup.
- [`inspector_find_value`](../mcp/traza-y-estado.md) — for when you don't know which field a value lives in.

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector (`inspector_apps`).
- The installed test app is an obfuscated release build (`Sesion` is actually `p1.f`): upload its `mapping.txt` first with `inspector_mapping {"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}`. Without it, the `target` with real names stays at "will be armed when its class loads" and never reaches `activa` (we checked this on the device).
- Watching does **not** need *Allow call* («Permitir llamar» in the app) or *Allow intervene* («Permitir intervenir» in the app): it only observes.
- The test app's `estado` scenario creates a `Sesion` and changes its `token` three times (`tok-0`, `tok-1`, `tok-2`, one every 100 ms); then it writes `contador` 10,000 times (from 1 to 10,000) and sets `Config.modo` to `fx-estado`. We trigger it like this:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
```

## Step 1 — Watch BEFORE launching
If we watch with the app already running, we miss what happened before. That's why order matters: first we save the watch, then we launch. Without a live session, the response says `applied:"relaunch"`: it's saved and travels in the startup file.

We ask Claude:
> «Watch the `token` field of the test app's `Sesion` class, before launching it.»

Under the hood, Claude calls:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

Response (trimmed):
```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "applied": "relaunch",
  "watchId": null,
  "status": "guardada (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```
Look at `applied` and `status`: `relaunch` + "guardada (se aplica al relanzar la app)" (saved, applied when the app is relaunched) means nobody is watching yet, but it will on the next startup with the inspector.

Let's also watch the counter, which changes a lot:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.contador"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "applied": "relaunch",
  "watchId": null,
  "status": "guardada (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```

```bash
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
```

## Step 2 — Launch with the inspector and trigger the scenario
We launch with the inspector (not by opening the app by hand) so the watches are armed before `Application.onCreate`.

We ask Claude:
> «Launch the test app with trace and wait until it's ready.»

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"wait":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 85,
  "pid": 5568
}
```
With `wait:true` the response carries `ready:true` and the `sessionId`. Now we trigger the scenario from the terminal:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
```

## Step 3 — What are we watching and is it active?
`list` shows the watches and their status. They go through `guardada` (saved) → `instalada` (installed) (or "will be armed when its class loads") → `activa` (active: at least one event has arrived).

We ask Claude:
> «What am I watching and is it already active?»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"list"}
```

```json
{
  "live": true,
  "sessionId": 85,
  "frameworks": false,
  "frameworksStatus": null,
  "watches": [
    {"id": "com.lordmacu.fixture.estado.Sesion.token", "initial": false, "watchId": 28672, "status": "activa"},
    {"id": "com.lordmacu.fixture.estado.Sesion.contador", "initial": false, "watchId": 28673, "status": "activa"}
  ]
}
```
If you see `activa` on both, the scenario has already written. If one is still at "will be armed when its class loads", the class hasn't been loaded yet.

## Step 4 — Current value and who wrote it
`current` gives, per watch and per object, the current value, how many times it changed and who made the last change.

We ask Claude:
> «Tell me the current value of the token and the counter, how many times they changed and who wrote them.»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"current"}
```

```json
{
  "sessionId": 85,
  "watches": [
    {
      "id": "com.lordmacu.fixture.estado.Sesion.token",
      "hookId": 28672,
      "objects": [
        {"obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-2\"", "changes": 3, "lastTs": 1797101352742, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "tid": 5702}
      ]
    },
    {
      "id": "com.lordmacu.fixture.estado.Sesion.contador",
      "hookId": 28673,
      "objects": [
        {"obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "value": "10000", "changes": 10000, "lastTs": 1797101353044, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)", "tid": 5702}
      ]
    }
  ],
  "truncated": false
}
```
What to look at, for each object in `objects[]`:

- `value`: according to the scenario's code, the token should end at `"tok-2"` and the counter at `10000`.
- `changes`: total writes, including those the grouper summarized (the counter should add up to 10,000).
- `writer`: the method that did the write (`package.Class.method`). Here it will be the one running the scenario.
- `obj`: the object's identity (a JVMTI tag, not the hash).

## Step 5 — The timeline: previous → new
To see each change we use `history`, with the watch id (the same `target` we passed to `watch`).

We ask Claude:
> «Show me the token's history: each previous value and the new one.»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

```json
{
  "sessionId": 85,
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "rows": [
    {"seq": 217, "ts": 1797101352536, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": null, "value": "\"tok-0\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"},
    {"seq": 220, "ts": 1797101352639, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": "\"tok-0\"", "value": "\"tok-1\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"},
    {"seq": 222, "ts": 1797101352743, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "prev": "\"tok-1\"", "value": "\"tok-2\"", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)"}
  ],
  "next": 277,
  "truncated": false,
  "cut": null
}
```
Each row carries `prev` → `value`, thread and writer. We expect three changes: `null → "tok-0"`, `"tok-0" → "tok-1"` and `"tok-1" → "tok-2"`. The first `prev` is `null` because the constructor doesn't count as a change.

Something different happens with the counter:
```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.contador","limit":20}
```

```json
{
  "sessionId": 85,
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "rows": [
    {"seq": 224, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": null, "value": "1", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    {"seq": 225, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": "1", "value": "2", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    {"seq": 226, "ts": 1797101352845, "tid": 5702, "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "contador", "prev": "2", "value": "3", "grouped": 0, "initial": false, "writer": "com.lordmacu.fixture.estado.Sesion.setContador(EstadoScenario.kt)"},
    "… (recortado)"
  ],
  "next": 243,
  "truncated": true,
  "cut": "limite"
}
```
That's 10,000 writes in a fraction of a second. In the real test, the first 50 come out one by one and the last row (`value:"10000"`) carries `grouped:9949`: the remaining ~9,950 were grouped (the second page, `after:243`, is where it shows up). The inspector keeps at most 50 changes per second per (watch, object, field): what's left over is counted in `grouped` ("N grouped changes") instead of being listed. What matters: `changes` still adds up everything and **the current value is always exact**.

```bash
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}'
```

## Step 6 — Where was a value born?
If what you have is a value and not a field, `search` looks for it across the whole watched history: it says when it appeared and under which watch.

We ask Claude:
> «When did `tok-1` appear and who set it?»

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"search","text":"tok-1"}
```

```json
{
  "sessionId": 85,
  "query": "tok-1",
  "matches": [
    {"seq": 220, "ts": 1797101352639, "id": "com.lordmacu.fixture.estado.Sesion.token", "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-1\"", "prev": "\"tok-0\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "nuevo"},
    {"seq": 222, "ts": 1797101352742, "id": "com.lordmacu.fixture.estado.Sesion.token", "obj": 1, "owner": "com.lordmacu.fixture.estado.Sesion", "field": "token", "value": "\"tok-2\"", "prev": "\"tok-1\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "anterior"}
  ],
  "first": [
    {"id": "com.lordmacu.fixture.estado.Sesion.token", "seq": 220, "ts": 1797101352639, "obj": 1, "field": "token", "value": "\"tok-1\"", "writer": "com.lordmacu.fixture.estado.Sesion.setToken(EstadoScenario.kt)", "where": "nuevo"}
  ],
  "total": 2,
  "truncated": false,
  "scannedTo": 277
}
```
The response carries `matches`, `first` (first appearance per watch) and `total`. If `truncated` is `true`, matches are missing: repeat with `after` = `scannedTo`.

## Step 7 — Clean up
With field watches armed, ART deoptimizes the app and makes it slower. When we're done, we remove what we don't use with `unwatch` (the `target` is the watch id).

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.token"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.token",
  "removed": true,
  "applied": "now"
}
```

```text
inspector_state {"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.contador"}
```

```json
{
  "id": "com.lordmacu.fixture.estado.Sesion.contador",
  "removed": true,
  "applied": "now"
}
```

## What we learned
- `watch` + `current` + `history` give a field's current value, previous → new history and writer, without reading code or setting breakpoints.
- Watching **before** `inspector_launch` saves the watch (`applied:"relaunch"`) and arms it before the app starts: you don't lose the startup.
- `changes` counts all writes; the history groups bursts (more than 50/s) but the current value is always exact.
- `search` answers "where was this value born?": it's useful when you start from the value and not from the field.
- Everything is read-only: you don't need *Allow intervene*.

## The technique (in general)
**Problem it solves.** In an obfuscated release app you rarely know which code touches a piece of state: login flags, sessions, retry counters, the current "mode". Reading decompiled code to follow every write is slow, and a breakpoint stops the thread and changes the behavior. What you want is to **observe how the state evolves** and keep three facts: the value now, the previous value and who changed it.

**When to apply it.** When you suspect a value (a token, a boolean, a number) determines what you see on screen or on the network, and you want to know when it gets set and through which code path. If you don't know which field it lives in, start with [`inspector_find_value`](../mcp/traza-y-estado.md) with `where:"heap"` (it tells you which objects contain that text) and watch the field that shows up.

**The lever.** `inspector_state` uses the virtual machine's field-modification events: every write to a watched field is recorded with the new value, the thread and the method that made it, and the inspector reconstructs the previous value. That's why it works without touching the APK or pausing the app. Useful rules:

- For **startup**, `watch` before `inspector_launch`.
- With an obfuscated app, upload its `mapping.txt` and always write real names; responses also come back with real names. Without it, watch the obfuscated names you see in the heap.
- For one specific field use `Class.field`; for all the fields of a class, `Class.*`; for what a method **returns**, `Class.method@return`.
- For StateFlow, LiveData and Compose you don't watch a field: you turn on `frameworks` with `on:true`.

**Limits to keep in mind.** Writes made with `Unsafe`, `VarHandle` or `Atomic*FieldUpdater` don't generate a field event. There's a maximum of 32 watches per app, and while field watches are active the app runs somewhat slower.

## Tips
- If the watch already exists and the app is open, use `"initial":true` in `watch`: it also emits the current value of existing instances (although there's no history from before that moment).
- For a burst field (counters, progress) rely on `current`, not the history: `value` is exact and `changes` counts everything.
- Paginate `history` with `next` as `after`, and filter one object with `obj` when there are many instances (a `Sesion.token` has one row per `Sesion`).
- Don't compare `obj` across sessions: it changes after reconnecting.
- Watch all of a class's fields with `Class.*` (only those declared in it, not inherited ones), but remove what you don't use: the maximum is 32 and they cost performance.
- Use `search` to find out **when a value appeared** and `owner` (with the `obj` of a row) to find out **who holds it**.

## Common errors
- "Ya hay 32 vigilancias (máx. 32 por app)…" (already 32 watches) → too many watches → do `list` and `unwatch` the extras.
- "el campo X no está declarado en Y (¿lo declara una superclase?)" (field X isn't declared in Y) → you watched a subclass → watch the class that declares the field.
- "clase inválida…" / "campo inválido…" (invalid class / invalid field) → the `target` carries `()`, `:` or a signature → use `package.Class.field`, nothing more.
- The watch shows `guardada` and never becomes `activa` → the app was opened outside the inspector or wasn't relaunched → `inspector_launch`.
- The scenario's startup doesn't show up → you watched with the app already open (no prior history) → `watch` before `inspector_launch`.
- "inspector_state watch no está disponible en modo solo lectura" (not available in read-only mode) → the MCP runs with `--read-only` → tell the user: `current`, `list`, `history` and `search` do work.

## Next step
- Watching StateFlow, LiveData and Compose: `inspector_state` with `action:"frameworks"` (the test app's `estado-contenedores` scenario). Manual: [live state](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md).
- Full tool reference: [trace and state](../mcp/traza-y-estado.md).

<!-- VERIFICAR:
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"watch","target":"com.lordmacu.fixture.estado.Sesion.contador"}'
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado --ei n 10000
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"list"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"current"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"history","target":"com.lordmacu.fixture.estado.Sesion.contador","limit":20}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"search","text":"tok-1"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.token"}'
inspector tool inspector_state '{"pkg":"com.lordmacu.fixture","action":"unwatch","target":"com.lordmacu.fixture.estado.Sesion.contador"}'
-->
