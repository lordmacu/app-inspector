# Follow the breadcrumbs: from the tap to the request

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_launch`, `inspector_analysis`, `inspector_trace`, `inspector_find_value`, `inspector_stop`</small>

Today we'll solve a typical situation: you see a button, you tap it and something happens (a request, a new value on screen), but you have no idea which part of the code triggers it. In a release, obfuscated app, reading the code to find out is slow. Here we do the opposite: we let the inspector record the trail and we follow it step by step, **combining several tools**: tap → listener → methods that ran → value → who receives it.

No single tool gives us the complete answer; each one answers one question and its output is the input of the next. That's what we practice.

## What we'll use
- `inspector_launch` — relaunches the app with tracing, including the main thread ([getting started](../mcp/primeros-pasos.md)).
- `inspector_analysis` — with `action:"taps"` it lists the taps; with `action:"tap"` it says what ran after tap `n`; with `action:"follow"` it follows an object through the session ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_trace` — reads the raw events to confirm what the analysis said ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_find_value` — traces a concrete value back to its origin ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_stop` — closes the session ([getting started](../mcp/primeros-pasos.md)).

None of them requires *Allow call* or *Allow intervene* («Permitir llamar» / «Permitir intervenir» in the app): we only observe.

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector.
- The scenario is triggered with:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
  ```
  With `auto:true` the screen "taps" its button by itself. The listener is `AlTocar`: on the main thread it calls `Lento.calcular()` and then launches four branches: a `Handler` (`fx-handler`), an `Executor`, a `Thread` (`fx-hilo`) and a `GET /token` against a local HTTPS server (`fx-red`). Three of them call `Cadena.a(Origen.token())`; the network value ends up on the main thread, in `Cadena.usar` and `Pantalla.mostrar`.
- Imagine you know nothing about any of this: we start only from "I tapped the button".

## Step 1 — Launch with tracing (including the main thread)
The tap's listener runs on the main thread, which isn't traced by default; we ask for it with `main:true`.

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
  "sessionId": 87,
  "pid": 8039
}
```
With `wait:true` the response carries `ready:true` and the `sessionId`: there's already a live session recording.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
```

## Step 2 — Trigger the tap
The hooks activate a few seconds after connecting: wait ~20 seconds and launch the scenario (command from *Setup*). When it finishes, the app's logcat says `analysis-done`.

## Step 3 — List of taps: pick the one we care about
First breadcrumb: which taps and screen changes did the inspector see?

We ask Claude:
> "List the live session's taps."

Under the hood, Claude calls:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}
```

Response (trimmed):
```json
{
  "taps": [
    {"index": 0, "kind": "screen", "ts": 158474059887670, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.MainActivity"},
    {"index": 1, "kind": "screen", "ts": 158494630417766, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.MainActivity"},
    {"index": 2, "kind": "screen", "ts": 158494756225787, "text": null, "viewId": null, "listener": null, "screen": "com.lordmacu.fixture.analisis.AnalisisActivity"},
    {"index": 3, "kind": "click", "ts": 158495588789328, "text": "ANALIZAR", "viewId": "com.lordmacu.fixture:id/boton_analisis", "listener": "com.lordmacu.fixture.analisis.AlTocar", "screen": null}
  ]
}
```
Each entry carries an `index`, a `kind` (`click` for a tap, `screen` for a screen change) and, on clicks, the `listener`. We expect a `click` whose listener is `com.lordmacu.fixture.analisis.AlTocar`. Note its `index`: it's the `n` of the next step (in this run the `click` is `index` 3: indexes 0 to 2 are screen changes, `screen`).

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}'
```

## Step 4 — What ran after that tap?
Second breadcrumb: with the index, we ask for what happened afterwards.

We ask Claude:
> "Tell me what ran after tap 3."

Under the hood, Claude calls:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}
```

Response (trimmed):
```json
{
  "tap": 3,
  "approximate": false,
  "truncated": true,
  "threads": [
    {
      "tid": 8039,
      "name": "main",
      "via": null,
      "hop": 0,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AlTocar.onClick", "calls": 1, "totalNs": 76260729},
        {"name": "com.lordmacu.fixture.analisis.Lento.calcular", "calls": 1, "totalNs": 59507291},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas", "calls": 1, "totalNs": 14080052},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.<clinit>", "calls": 1, "totalNs": 1253646},
        "… (recortado)"
      ]
    },
    {
      "tid": 8170,
      "name": "fx-handler",
      "via": "Thread",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 2294167},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$cv-QCBwcDhGQ_H-9smnw8Ai2N38", "calls": 1, "totalNs": 1959688},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$1", "calls": 1, "totalNs": 1762292},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 641719},
        "… (recortado)"
      ]
    },
    {
      "tid": 8170,
      "name": "fx-handler",
      "via": "Handler",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 2294167},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$cv-QCBwcDhGQ_H-9smnw8Ai2N38", "calls": 1, "totalNs": 1959688},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$1", "calls": 1, "totalNs": 1762292},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 641719},
        "… (recortado)"
      ]
    },
    {
      "tid": 8172,
      "name": "pool-3-thread-1",
      "via": "Thread",
      "hop": 1,
      "methods": [
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario$$ExternalSyntheticLambda0.run", "calls": 1, "totalNs": 658125},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.$r8$lambda$tOoimtYpPYq7DSyegUrJh2LDZ10", "calls": 1, "totalNs": 582344},
        {"name": "com.lordmacu.fixture.analisis.AnalisisScenario.ramas$lambda$2", "calls": 1, "totalNs": 375729},
        {"name": "com.lordmacu.fixture.analisis.Cadena.a", "calls": 1, "totalNs": 171979},
        "… (recortado)"
      ]
    },
    "… (recortado)"
  ],
  "others": [
    {"tid": 8185, "name": "Okio Watchdog", "events": 8}
  ]
}
```
According to the code we expect threads grouped by origin: `main` (the listener itself and `Lento.calcular`), `fx-handler` (via `Handler`), one from the pool (via `Executor`) and `fx-hilo` (via `Thread`), with `Origen.token` and `Cadena.a` inside the last three. There we see that **a single tap is spread across several threads**, something that would be painful to reconstruct from the source code. In the real run, `approximate:false` (it's a `click`) and the groups come out like this: `main` (`AlTocar.onClick`, `Lento.calcular`, `AnalisisScenario.ramas`…), `fx-handler` (via `Handler`), `pool-3-thread-1` (via `Executor`), `fx-hilo`, `fx-red` and `Thread-3` (via `Thread`), plus the local server's threads. If the tap is of the `screen` kind (index 0, for example, which is the startup of `MainActivity`), the response marks `approximate:true`: the anchoring is approximate and the list is dominated by MIUI startup noise.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}'
```

## Step 5 — Confirm in the raw trace
There's no need to blindly trust a summary. Third tool: the trace, narrowed to the method we just discovered.

We ask Claude:
> "Show me the calls to Origen.token and to the Cadena class."

Under the hood, Claude calls:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}
```

Response (trimmed):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.analisis.Origen.token", "sig": "()Ljava/lang/String;"}
  ],
  "methodsTotal": 1,
  "events": [
    {"seq": 5758, "ts": 158495704928443, "tid": 8170, "thread": "fx-handler", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": [], "ret": null, "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5759, "ts": 158495704950213, "tid": 8170, "thread": "fx-handler", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": null, "ret": "\"fx-origen-7731\"", "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5772, "ts": 158495708068182, "tid": 8172, "thread": "pool-3-thread-1", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": [], "ret": null, "threw": false, "sig": "()Ljava/lang/String;"},
    {"seq": 5773, "ts": 158495708078026, "tid": 8172, "thread": "pool-3-thread-1", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.analisis.Origen.token", "args": null, "ret": "\"fx-origen-7731\"", "threw": false, "sig": "()Ljava/lang/String;"},
    "… (recortado)"
  ],
  "next": 14648,
  "truncated": false
}
```
We see the `Origen.token` rows with their thread and their `fx-origen-7731` return. That return is the value that then travels through `Cadena.a → b → c`.

```bash
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
```

## Step 6 — Follow the object to where it goes
Fourth breadcrumb: we know which method produces the value; now we follow what it returns across the whole session.

We ask Claude:
> "Follow the object returned by the HTTP call (`RealCall.execute`) through the session."

Under the hood, Claude calls:
```text
inspector_analysis {"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}
```

Response (trimmed):
```json
{
  "error": "no se encontró un retorno de objeto de com.lordmacu.fixture.analisis.Origen.token en la sesión 87"
}
{
  "sessionId": 87,
  "class": "okhttp3.Response",
  "hash": 191307252,
  "count": 8,
  "truncated": false,
  "screens": ["com.android.internal.policy.DecorView (tipo 1)", "com.lordmacu.fixture.analisis.AnalisisActivity"],
  "occurrences": [
    {"ts": 158496266037505, "src": 0, "seq": 14292, "role": 255, "label": "← retorno de Response$Builder.build"},
    {"ts": 158496266040005, "src": 0, "seq": 14293, "role": 255, "label": "← retorno de BridgeInterceptor.a"},
    {"ts": 158496266044015, "src": 0, "seq": 14294, "role": 255, "label": "← retorno de RealInterceptorChain.proceed"},
    {"ts": 158496266058130, "src": 0, "seq": 14295, "role": 0, "label": "→ arg0 de BridgeInterceptor.b"},
    "… (recortado)"
  ]
}
```
**Important:** `follow` follows *objects*. With `method:"com.lordmacu.fixture.analisis.Origen.token"` (which returns a `String`) the real response was the error `no se encontró un retorno de objeto de … en la sesión 87` (first block above): returned `String`s carry no identity to follow. For that value use `find_value` (step 7). With a method that returns a real object, such as `RealCall.execute` (which returns an `okhttp3.Response`), the list of occurrences does come out (second block): where it was born (return of `Response$Builder.build`) and where it passed through. Remember: with `method` you must set `ret:true`, and it can't be combined with `hash`.

```bash
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}'
```

## Step 7 — From the breadcrumb to the network value
The `fx-red` branch brings another value, `fx-red-5521`, which doesn't come out of any app method: it arrives in the response to `GET /token`. For it we use `find_value`, which cross-references trace and network.

We ask Claude:
> "Search the live session for fx-red-5521 and tell me where it comes from."

Under the hood, Claude calls:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}
```

Response (trimmed):
```json
{
  "origin": {
    "query": "fx-red-5521",
    "first": {"ts": 158496247393703, "src": 0, "seq": 13786, "role": 1, "tid": 8182, "label": "→ arg1 de TokenServer.access$gz", "value": "{\"token\":\"fx-red-5521\"}"},
    "origin": null,
    "outsideTrace": true,
    "path": [
      {"ts": 158496247412974, "src": 0, "seq": 13787, "role": 0, "tid": 8182, "label": "→ arg0 de TokenServer.gz", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248248911, "src": 0, "seq": 13824, "role": 0, "tid": 8182, "label": "→ arg0 de RealBufferedSink.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248266619, "src": 0, "seq": 13825, "role": 0, "tid": 8182, "label": "→ arg0 de Buffer.writeUtf8", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496248284015, "src": 0, "seq": 13826, "role": 2, "tid": 8182, "label": "→ arg2 de Buffer.O", "value": "{\"token\":\"fx-red-5521\"}"},
      {"ts": 158496270713755, "src": 0, "seq": 14483, "role": 255, "tid": 8174, "label": "← retorno de Buffer.readString", "value": "{\"token\":\"fx-red-5521\"}"},
      "… (recortado)"
    ],
    "total": 13,
    "truncated": false
  }
}
```
We expect to see it appear as an argument of `Cadena.usar` and `Pantalla.mostrar`, already on the main thread: the full chain is *tap → `AlTocar` → `fx-red` branch → `GET /token` → `Cadena.usar` → `Pantalla.mostrar`*. If you need the response body, close the session (next step) so the network gets indexed and repeat with `where:"all"`.

```bash
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
```

## Step 8 — Close the session
For tidiness (and to index the network):

```text
inspector_stop {"pkg":"com.lordmacu.fixture"}
```

## The technique (in general)
**Problem:** you want to know which code triggers a UI action (a tap, a screen change) and where the result goes, but the app is release, obfuscated and reading it is unfeasible.

**When to apply it:** whenever the question is "what does this screen do when I tap here?" and you have no readable names. Obfuscated names don't get in the way: the inspector doesn't search by name, it looks at what happens at runtime.

**The lever:** `inspector_analysis` with `taps`/`tap` anchors the chain to an observable fact (the tap) and gives you, without reading code, the methods and threads that ran afterwards, even those that jumped to another thread (`Handler`, `Executor`, `Thread`). From there you pick a suspicious method and switch tools: `inspector_trace` to see its real arguments and return value, `follow` to follow the object it returns, and `inspector_find_value` to reach a concrete value (a token, an id) or the network. The pattern is always the same: **each tool hands you the name or value the next one needs**. Let the inspector give you the trail instead of guessing from the code.

## What we learned
- A tap is not a method: it's a listener that distributes work across several threads; `tap` shows them all.
- The flow is chaining: `taps` (choose) → `tap` (what ran) → `trace`/`follow` (what data) → `find_value` (where it came from or where it went).
- The indexes (`n`) and the method names come from the previous response; you don't need to know them in advance.
- To see the tap's listener you need main thread tracing (`main:true`).

## Tips
- Always launch with `trace:true` and `main:true`: without the main thread you lose the listener and the screen changes.
- Do the tap AFTER a few seconds of connecting; the hooks take a while to activate.
- In `trace`, use `method` (substring, or `regex:true`) to narrow and `limit` to avoid flooding the response.
- If `taps` gives several taps, use the timestamp to tell yours apart; tap only once while it records.
- For a value that comes from the network, close the session with `inspector_stop` and search with `where:"all"`.
- A saved session works just as well: replace `"live"` with the id from `inspector_sessions`.

## Common errors
- `taps` empty → the tap happened before the hooks were ready, or it wasn't launched with `main:true` → relaunch and tap after ~20 s.
- `inspector_analysis tap necesita n` → the index is missing → take the `index` from the `taps` response.
- `follow necesita hash, o method con ret:true (no los dos)` → you combined `hash` and `method`, or `ret:true` is missing → use only one form.
- `find_value` with no results in `trace` for a network value → the network isn't indexed yet → `inspector_stop` and repeat with `where:"all"`.

## Next step
- [Find out where a value came from](rastrear-un-valor.md)
- [A first look at an app](primer-vistazo.md)
- Reference: [trace and state](../mcp/traza-y-estado.md)

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"main":true,"wait":true}'
sleep 20
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario analysis --ez auto true
sleep 10
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"taps","session":"live"}'
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"tap","session":"live","n":3}'
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture","session":"live","method":"Origen.token","limit":20}'
inspector tool inspector_analysis '{"pkg":"com.lordmacu.fixture","action":"follow","session":"live","method":"okhttp3.internal.connection.RealCall.execute","ret":true}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"fx-red-5521","session":"live","where":"trace"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
-->
