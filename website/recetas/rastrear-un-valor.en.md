# Find out where a value you see on screen came from

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_launch`, `inspector_find_value`, `inspector_trace`, `inspector_stop`</small>

Today we'll solve a question that comes up in almost any analysis: "I see this token on screen (or in a request); who made it?". In a release, obfuscated app, reading the code to find out is slow and often impossible. With App Inspector we do the opposite: we search for the value while the app runs and the inspector tells us which method returned it, which layers it went through and in which network response it arrived.

We'll use the test app's `analysis` scenario, which moves two known values: one that is born in a method (`fx-origen-7731`) and another that arrives over HTTPS (`fx-red-5521`).

## What we'll use
- `inspector_launch` — relaunches the app with tracing on, including the main thread ([getting started](../mcp/primeros-pasos.md)).
- `inspector_find_value` — searches for a text in the trace, the network, the heap, the captures and the state, and returns its origin ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_trace` — reads the raw trace events to confirm what `find_value` said ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_stop` — closes the session so the network gets indexed ([getting started](../mcp/primeros-pasos.md)).

None of them requires *Allow call* or *Allow intervene* («Permitir llamar» / «Permitir intervenir» in the app): we only observe.

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector (`inspector_apps` must list it as enabled).
- The scenario is triggered with:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
  ```
  When it opens, the analysis screen "taps" the button by itself and launches four branches: three threads call `Cadena.a(Origen.token())` and a fourth does `GET /token` against a local HTTPS server (gzip). The network value ends up on the main thread, in `Cadena.usar(t)` and `Pantalla.mostrar(t)`.

## Step 1 — Launch with tracing, including the main thread
The network value reaches the screen through the main thread. That thread isn't traced by default (it overloads the app), so here we ask for it with `main:true`.

We ask Claude:
> "Launch the test app with tracing, including the main thread, and wait until it's recording."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 86,
  "pid": 6907
}
```
With `wait:true` the response carries `ready:true` and the `sessionId`: there's already a live session recording.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
```

## Step 2 — Trigger the value
The trace and network hooks activate a few seconds after connecting. Wait ~20 seconds and trigger the scenario (command from *Setup*). When it finishes, the app's logcat says `analysis-done`.

## Step 3 — Ask "where does `fx-origen-7731` come from?"
Imagine that text is the token you see in a request. We know nothing about the code: only the value.

We ask Claude:
> "Search the live session for the value fx-origen-7731 and tell me where it comes from."

Under the hood, Claude calls:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}
```

Response (trimmed):
```json
{
  "origin": {
    "query": "fx-origen-7731",
    "first": {"ts": 158398069226344, "src": 0, "seq": 5763, "role": 255, "tid": 7118, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
    "origin": {"ts": 158398069226344, "src": 0, "seq": 5763, "role": 255, "tid": 7118, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
    "outsideTrace": false,
    "path": [
      {"ts": 158398069297907, "src": 0, "seq": 5764, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.a", "value": "fx-origen-7731"},
      {"ts": 158398069450303, "src": 0, "seq": 5765, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.b", "value": "fx-origen-7731"},
      {"ts": 158398069572021, "src": 0, "seq": 5766, "role": 0, "tid": 7118, "label": "→ arg0 de Cadena.c", "value": "fx-origen-7731"},
      {"ts": 158398071830615, "src": 0, "seq": 5779, "role": 255, "tid": 7120, "label": "← retorno de Origen.token", "value": "fx-origen-7731"},
      "… (recortado)"
    ],
    "total": 12,
    "truncated": false
  },
  "heap": {"sessionId": 86, "pauseMs": 140.5, "total": 0, "truncated": false, "hits": []},
  "captures": {"sessionId": 86, "count": 0, "truncated": false, "next": null, "captures": []},
  "state": {"sessionId": 86, "query": "fx-origen-7731", "matches": [], "first": [], "total": 0, "truncated": false, "scannedTo": 0}
}
```
The response has the shape `{ origin, heap, captures, state }`. What matters is `origin`: according to the scenario's code we expect its label to point to the **return of `Origen.token`** (that's where the value is born) and the path to include `Cadena.a`, `Cadena.b` and `Cadena.c`, where the value travels as the first argument. If `cryptoArg:true` appears, the value entered as the key or data of a crypto operation; it shouldn't here.

```bash
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}'
```

## Step 4 — Confirm in the raw trace
There's no need to blindly trust a summary. We ask for the `Cadena` events and see the value in the `args` and `ret` of each level.

We ask Claude:
> "Show me the calls to the Cadena class in the live session."

Under the hood, Claude calls:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","session":"live","method":"Cadena.","limit":50}
```

Response (trimmed):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "sig": "()V"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.<init>", "sig": "()V"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.a", "sig": "(Ljava/lang/String;)I"},
    {"method": "com.lordmacu.fixture.analisis.Cadena.b", "sig": "(Ljava/lang/String;)I"},
    "… (recortado)"
  ],
  "methodsTotal": 6,
  "events": [
    {"seq": 5754, "ts": 158398068726136, "tid": 7118, "thread": "fx-handler", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "args": [], "ret": null, "threw": false, "sig": "()V"},
    {"seq": 5755, "ts": 158398068777751, "tid": 7118, "thread": "fx-handler", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.analisis.Cadena.<init>", "args": [], "ret": null, "threw": false, "sig": "()V"},
    {"seq": 5756, "ts": 158398068811449, "tid": 7118, "thread": "fx-handler", "kind": "exit", "depth": 4, "method": "com.lordmacu.fixture.analisis.Cadena.<init>", "args": null, "ret": "", "threw": false, "sig": "()V"},
    {"seq": 5757, "ts": 158398068829313, "tid": 7118, "thread": "fx-handler", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Cadena.<clinit>", "args": null, "ret": "", "threw": false, "sig": "()V"},
    "… (recortado)"
  ],
  "next": 14652,
  "truncated": false
}
```
We expect rows for `Cadena.a`, `Cadena.b`, `Cadena.c` with `fx-origen-7731` as the argument, on several threads (the handler, the executor and `fx-hilo`), each one deeper than the last. It's the `a → b → c` chain from the code.
## Step 5 — A value that comes from the network
`fx-red-5521` isn't produced by an app method: it arrives in the response to `GET /token`. First we search for it while the session is still live.

We ask Claude:
> "Search the live session's trace for fx-red-5521."

Under the hood, Claude calls:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}
```

Response (trimmed):
```json
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158398645807282, "src": 0, "seq": 13659, "role": 1, "tid": 7124, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158398645829365, "src": 0, "seq": 13660, "role": 0, "tid": 7124, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646761969, "src": 0, "seq": 13697, "role": 0, "tid": 7124, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646787178, "src": 0, "seq": 13698, "role": 0, "tid": 7124, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646809157, "src": 0, "seq": 13699, "role": 2, "tid": 7124, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398669046969, "src": 0, "seq": 14484, "role": 255, "tid": 7121, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  }
}
```
What you see here is that the value appears as an argument of `Cadena.usar` and `Pantalla.mostrar` on the main thread (thread `6907`, the app's pid). But the fixture's server runs in the same process, and its own argument (`TokenServer.gz`) comes before the TLS read, so the rule may answer "outside the trace" instead of a clean origin. The network piece is missing.

## Step 6 — Close the session so the network gets indexed
The HTTP exchanges of a live session are indexed when it's closed. We stop the app and ask again about the saved session (without `session`, it uses the latest).

We ask Claude:
> "Stop the app and search again for fx-red-5521 in the last saved session."

Under the hood, Claude calls:
```text
inspector_stop {"pkg":"com.lordmacu.fixture"}
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}
```
Wait about eight seconds between the two calls so indexing can finish.

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "stopped": true
}
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158398645807282, "src": 0, "seq": 13659, "role": 1, "tid": 7124, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158398645829365, "src": 0, "seq": 13660, "role": 0, "tid": 7124, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646761969, "src": 0, "seq": 13697, "role": 0, "tid": 7124, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646787178, "src": 0, "seq": 13698, "role": 0, "tid": 7124, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398646809157, "src": 0, "seq": 13699, "role": 2, "tid": 7124, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158398669046969, "src": 0, "seq": 14484, "role": 255, "tid": 7121, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  },
  "heap": {"error": "la sesión de com.lordmacu.fixture terminó (pid 6907 ya no responde; la app pudo reiniciarse sola): relánzala con app-launch para reengancharla"},
  "captures": {"sessionId": 86, "count": 0, "truncated": false, "next": null, "captures": []},
  "state": {"sessionId": 86, "query": "fx-red-5521", "matches": [], "first": [], "total": 0, "truncated": false, "scannedTo": 0}
}
```
In the real test, on the physical device, `origin` is still `null` with `outsideTrace:true` (the first visible hop is `TokenServer.gz`, the local server of the process itself), so `find_value` did not label the network response as the origin. What it does deliver is the full route in `path`: `TokenServer.gz` → `RealBufferedSink.writeUtf8` → … → `ResponseBody.string` → `TokenServer.get` → `AnalisisScenario…` → `Cadena.usar` → `Pantalla.mostrar` (13 hops): "the server wrote it, OkHttp read it as a response body and it ended up in the UI". With that you already know where the token comes from without having opened a single code file. (The `heap` field comes out with an error because the session was already closed, as expected after `inspector_stop`.)

```bash
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}'
```

## What we learned
- `inspector_find_value` answers "where did this come from?" with just the text: it distinguishes the value born in a method (a return) from the one that arrives over the network.
- The value usually travels through several layers; the trace shows each hop as a method argument.
- To see the UI you have to trace the main thread (`main:true`).
- A live session doesn't have the network indexed yet: close the session and query the saved one.

## The technique (in general)
**Problem:** you see a value (token, session ID, signature, parameter) on screen or in a request, and you want the code that produces it. In a release, obfuscated app the names don't help and the code can be huge.

**When to apply it:** whenever you have the *concrete* value and don't know its producer. It's the "follow the provenance" technique: in a real analysis it's repeated for every endpoint and every parameter of a request (where each one comes from: a constant, the return of a method, the response of another endpoint, user input), and that's how the flow map is built.

**Lever:** `inspector_find_value`. Values don't hide well from a dynamic observer: at some point they are a `String` argument or return of a method, a response body or a heap object, and the inspector indexes them across all those layers at once. You don't need to know what the classes are called: it doesn't matter if they're called `a.b.c`.

General recipe:
1. Launch with tracing (`main:true` if the value reaches the UI) and trigger the value.
2. Search for the text with `inspector_find_value`; the `origin` gives you the producing method or the network response.
3. If the origin is a network response, repeat the process with that endpoint: its own parameters also come from somewhere. That's how provenance is chained backwards until you reach a constant or a user input.
4. Confirm the method with `inspector_trace` (filtering by its name, even if obfuscated) and, if needed, with `inspector_state` watch the field where it's stored.

Limits to keep in mind: it searches for the value as is, so if the app transforms it (base64, hash, encryption) you have to search for the value before or after the transformation; and a very short-lived value may no longer be in the heap.

## Tips
- Search for a long, distinctive fragment (a full token or its prefix), not a short number: you avoid false positives.
- If you're searching only one part, use `where`: `trace`, `heap`, `captures` or `state`. It's faster and the response is shorter.
- With `where:"heap"` the response may come back `truncated` with `scannedTo`: repeat with `after` equal to that `scannedTo` to continue the scan.
- If the value is in the heap but no producer shows up, the response carries a `hint`: widen the launch's `include`.
- To avoid flooding the trace, filter `inspector_trace` with `include` (your package prefix) or `sinceSeconds`.
- If you don't know which field the value lives in: find it with `where:"heap"` and then watch it with `inspector_state`.

## Common errors
- `origin` empty or without the UI call → you didn't trace the main thread → relaunch with `main:true`.
- The network doesn't appear in the live session → exchanges are indexed when it's closed → `inspector_stop` and query the saved session.
- Nothing at all right after startup → the hooks take a few seconds after connecting → wait ~20 s before triggering the scenario.
- "Outside the trace" for a network value → the value was produced by code that runs before the TLS read (here, the local server) → also search the network part and use the closed session.
- The app isn't enabled → the tool responds with an error → enable it (see `inspector_apps` and `inspector_permission`).

## Next step
- Reference: [trace and state](../mcp/traza-y-estado.md) (`inspector_find_value`, `inspector_trace`, `inspector_state`) and [network](../mcp/red.md).
- If the value is a field that changes over time, watch it with `inspector_state` to see who writes it.

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
# esperar ~20 s
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
# esperar a "analysis-done" en logcat (-s fixture:I) y ~8 s más
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-origen-7731","session":"live"}'
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Cadena.","limit":50}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
# esperar ~8 s
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521"}'
-->
