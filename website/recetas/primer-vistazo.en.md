# See what an app does right at startup

<small>Level: Basic · ⏱ ~10 min · Tools: `inspector_launch`, `inspector_trace`, `inspector_methods_live`, `inspector_screen`</small>

Today we'll do the most basic and most useful thing with the inspector: open an app "under the agent" and read, method by method, what it runs from the moment it starts. It's the first look worth taking at any app you don't know (or at your own release, obfuscated build): it tells you which of the app's own classes become active, on which thread and with which arguments, before you decide where to look in more detail.

We'll use the test app from the repo (`com.lordmacu.fixture`), so you can repeat every step exactly as written.

## What we'll use
- `inspector_launch` — relaunches the app with tracing and creates the session that records ([getting started](../mcp/primeros-pasos.md)).
- `inspector_trace` — reads the trace: method, thread, arguments and return value ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_methods_live` — a feed without repeats of the distinct methods seen ([trace and state](../mcp/traza-y-estado.md)).
- `inspector_screen` — which screen the app is on ([screen](../mcp/pantalla.md)).

## Setup
- Test app installed and enabled in the Inspector (`inspector_apps` must list `com.lordmacu.fixture` as enabled). Observing requires neither *Allow call* nor *Allow intervene* (in the app: «Permitir llamar» / «Permitir intervenir»).
- The `api` scenario is triggered with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
```

What the scenario does: it loads a few classes from the `com.lordmacu.fixture.api` package (`Config`, `Calculadora`, `Falla`, `Lento`, `Hilo`), starts a local HTTPS server and launches a thread named `fx-api` that calls `Reloj.tic(n)` every second (with `n` = 1, 2, 3…) and, on odd seconds, makes a GET to `/hello`. That repeated `tic` is our "fingerprint" for recognizing the trace.

## Step 1 — Check that the app is enabled
Before launching, we confirm that the Inspector sees the app.

We ask Claude:
> "Is the inspector's test app enabled?"

Under the hood, Claude calls:
```text
inspector_apps {}
```

Response (trimmed):
```json
{
  "inspectorUid": 10506,
  "apps": [
    {"pkg": "com.example.otraapp", "enabled": true, "live": false, "pid": 0, "versionName": "2.1.0", "allowCall": false, "intervene": false},
    {"pkg": "com.lordmacu.fixture", "enabled": true, "live": true, "pid": 17849, "versionName": "1.0", "allowCall": false, "intervene": true}
  ]
}
```
Look for `com.lordmacu.fixture` with the "enabled" gate switched on. If it doesn't appear or is off, enable it on the phone (or with `inspector_permission`, depending on your workflow) before continuing.

## Step 2 — Launch with tracing (and wait for it to record)
This is the key to the recipe: `inspector_launch` is not a plain "open the app". It closes the app and reopens it **under the agent**, and creates the **session that records**. A direct launch (a bare `am start`, or `ctl launch`) opens the app but records nothing: the trace, the network and the events come out empty. That's why we launch with `trace:true` and `wait:true`.

We ask Claude:
> "Launch the test app with tracing and wait until it's recording."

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
  "sessionId": 76,
  "pid": 24087
}
```
With `wait:true` the response also carries `ready:true`, `sessionId` and `pid`: that's your live session. Without `wait` you would only see `state:"starting"` and the app would take about 10 s to start recording.

```bash
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
```

## Step 3 — Trigger the scenario and look at the screen
With the app already recording, trigger the `api` scenario (the `am start` above). The app is already open, so it just receives the command. Then we ask which screen we're on.

We ask Claude:
> "Which screen does the app have open right now?"

Under the hood, Claude calls:
```text
inspector_screen {"pkg":"com.lordmacu.fixture"}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "sessionId": 76,
  "droppedMarks": 0,
  "current": [
    {"kind": "window", "name": "com.android.internal.policy.DecorView (tipo 1)", "realName": "com.android.internal.policy.DecorView (tipo 1)", "since": 157316385572799},
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "since": 157335017338677}
  ],
  "spans": [
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "start": 157316376231497, "end": 157334530898417},
    {"kind": "window", "name": "com.android.internal.policy.DecorView (tipo 1)", "realName": "com.android.internal.policy.DecorView (tipo 1)", "start": 157316385572799, "end": null},
    {"kind": "activity", "name": "com.lordmacu.fixture.MainActivity", "realName": "com.lordmacu.fixture.MainActivity", "start": 157335017338677, "end": null}
  ],
  "taps": []
}
```
You'll see the current activity (`MainActivity`) and the recent spans. It needs the Inspector's accessibility service to be active and the app to be in the foreground.

## Step 4 — Discover which methods it runs
Before reading the full trace, we ask for the feed of distinct methods: it's the quickest way to learn "what's in here" without repetition.

We ask Claude:
> "Give me the distinct methods the app has run so far."

Under the hood, Claude calls:
```text
inspector_methods_live {"pkg":"com.lordmacu.fixture","limit":100}
```

Response (trimmed):
```json
{
  "sessionId": 76,
  "live": true,
  "next": 3637,
  "methods": [
    {"id": 3538, "class": "Lmiui/content/res/ThemeZipFile$MyZipFile$1;", "name": "run", "sig": "()V"},
    {"id": 3539, "class": "Lmiui/content/res/ThemeZipFile$MyZipFile;", "name": "access$000", "sig": "(Lmiui/content/res/ThemeZipFile$MyZipFile;)V"},
    {"id": 3620, "class": "Lcom/lordmacu/fixture/api/ApiScenario;", "name": "a", "sig": "(LY2/a;IILX2/f;)V"},
    {"id": 3621, "class": "Lcom/lordmacu/fixture/api/ApiScenario;", "name": "run$lambda$1", "sig": "(LY2/a;IILX2/f;)V"},
    "… (recortado)"
  ]
}
```
The response carries `next` and `methods:[{class,name,sig}]`. With `limit:100`, the framework and library startup methods come out first (here `miui.*` and classes with short names such as `P0/j`); the test app's own methods come after: in this run `ApiScenario.a` and `ApiScenario.run$lambda$1` (the installed test app is a release build, which is why some names are obfuscated). `Reloj.tic` with signature `(I)I` shows up in the following pages and in the step 5 trace. Keep the `next`: the next time you call with `after` = that value you'll only receive new methods.

## Step 5 — Read the trace narrowed to the app's own classes
A full trace includes a lot of framework noise. With `include` we keep only the package prefixes we care about.

We ask Claude:
> "Show me the trace of the app's classes, only its own."

Under the hood, Claude calls:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20}
```

Response (trimmed):
```json
{
  "events": [
    {"seq": 239012, "ts": 157335018084042, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.api.ApiScenario.a", "args": ["a@b1e3445", "120", "9444", "f@227779a"], "ret": null, "threw": false},
    {"seq": 239013, "ts": 157335018242792, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 2, "method": "com.lordmacu.fixture.api.ApiScenario.run$lambda$1", "args": ["a@b1e3445", "120", "9444", "f@227779a"], "ret": null, "threw": false},
    {"seq": 239700, "ts": 157335070161958, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.<clinit>", "args": [], "ret": null, "threw": false},
    {"seq": 239701, "ts": 157335070170917, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.api.Reloj.<init>", "args": [], "ret": null, "threw": false},
    "… (recortado)"
  ],
  "next": 239702,
  "truncated": true
}
```
(Trimmed here to 4 rows for clarity; in this run the first page was `ApiScenario.a`, `ApiScenario.run$lambda$1` and the start of `Reloj`.) Each row carries `seq`, `ts`, the thread, `kind`, the depth, the method, the arguments, the return value and `threw`. Here you should see calls to `Reloj.tic` on the `fx-api` thread with the argument `n` growing and returning the same value. Also look at `next` and `truncated` at the end.

## Step 6 — Paginate: `next` → `after`
If there are more events than the `limit`, the response carries `next`. We pass it as `after` to continue exactly where we left off, without repeating or missing anything.

We ask Claude:
> "Keep reading the trace from where you left off."

Under the hood, Claude calls (here `239702`, the real `next` from the previous response):
```text
inspector_trace {"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20,"after":239702}
```

Response (trimmed):
```json
{
  "events": [
    {"seq": 239703, "ts": 157335070177427, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.<clinit>", "args": null, "ret": "", "threw": false},
    {"seq": 239704, "ts": 157335070184354, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["1"], "ret": null, "threw": false},
    {"seq": 239705, "ts": 157335070309406, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "1", "threw": false},
    {"seq": 254994, "ts": 157335452020552, "tid": 24192, "thread": "MockWebServer TaskRunner", "kind": "enter", "depth": 4, "method": "com.lordmacu.fixture.api.ApiScenario$run$2.dispatch", "args": ["h@9309d4c"], "ret": null, "threw": false},
    "… (recortado)"
  ],
  "next": 255091,
  "truncated": true
}
```
Repeat until no more events arrive. It's the same pattern in `inspector_events` and `inspector_methods_live`.

## Step 7 — Find a specific method
If you already know which method interests you (or just a piece of its name, useful in obfuscated apps), filter by `method`.

We ask Claude:
> "Who calls `Reloj.tic` and with which values?"

Under the hood, Claude calls:
```text
inspector_trace {"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}
```

Response (trimmed):
```json
{
  "methods": [
    {"method": "com.lordmacu.fixture.api.Reloj.tic", "sig": "(I)I"}
  ],
  "methodsTotal": 1,
  "events": [
    {"seq": 239704, "ts": 157335070184354, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["1"], "ret": null, "threw": false, "sig": "(I)I"},
    {"seq": 239705, "ts": 157335070309406, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "1", "threw": false, "sig": "(I)I"},
    {"seq": 257920, "ts": 157336497188781, "tid": 24187, "thread": "fx-api", "kind": "enter", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": ["2"], "ret": null, "threw": false, "sig": "(I)I"},
    {"seq": 257921, "ts": 157336497220187, "tid": 24187, "thread": "fx-api", "kind": "exit", "depth": 3, "method": "com.lordmacu.fixture.api.Reloj.tic", "args": null, "ret": "2", "threw": false, "sig": "(I)I"}
  ],
  "next": 257921,
  "truncated": true
}
```
The response adds `methods:[{method,sig}]` with the full signature of each match, and the rows carry `sig`. One `tic` per second, with `n` = 1, 2, 3…

```bash
inspector tool trace '{"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}'
```

## What we learned
- `inspector_launch {trace:true}` is what creates the session that records; a direct launch doesn't record.
- `inspector_methods_live` gives the overview (distinct methods) and `inspector_trace` the detail (each call with arguments and return value).
- Pagination is always `next` from the response → `after` of the next call.
- `include` narrows the trace to your packages; `method` searches by text or regex.
- The UI thread trace is off by default, on purpose.

## The technique (in general)
**The problem.** You have an app (often release, obfuscated, with no source code) and you want to know what it does without reading its APK blind. Class names may be `a.b.c`, but runtime behavior can't be obfuscated: methods execute, with real arguments and return values.

**When to apply it.** Always as a first step, and again every time you change hypothesis: "what runs at startup?", "what runs when I tap this?", "which method produces this value?". It's the basis of almost every other technique (network, crypto, state, intervention).

**The lever.** `inspector_launch {trace:true}` puts the JVMTI agent in from startup and leaves a live session that records the entry of every method. `inspector_methods_live` is the "map" (you read, tap the app, read only what's new with `after`), `inspector_trace` is the "magnifying glass" (`include` by package, `method` by name, `sinceSeconds` by time window). In an obfuscated app, filter by the app's root package (the `applicationId` is usually preserved) or by a method you already know, and see which raw names show up.

**Why the UI thread isn't traced by default.** Tracing every method of the main thread overloads it: the app slows down to the point of triggering an ANR. That's why `inspector_launch` skips it; if you really need it, add `main:true`, knowing it means more noise and more risk. Details and reasons in [trace without the main thread](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md).

**Golden rules.** (1) Launch with `inspector_launch`, not with a loose `am start`, or it won't record. (2) Always narrow with `include` or `method`: an unfiltered trace fills up with framework. (3) Observing needs no permissions; only when you want to intervene (call, change values) will you need *Allow call* or *Allow intervene*.

## Tips
- Put `wait:true` on the launch: that way your next call already finds the live session and you don't have to guess the 10 s startup.
- Start with `inspector_methods_live` (cheap, no repeats) and go down to `inspector_trace` only once you have a prefix in hand.
- Use `sinceSeconds` right after tapping something in the app to see only what that action triggered.
- If the response comes back `truncated:true`, don't just raise the `limit`: paginate with `after` = `next` or narrow the `include`.
- If you need to see the early startup (before `Application.onCreate`), arm the captures or watches before relaunching with `inspector_launch` (`captures`/`preset` parameters).
- Apps with anti-tamper or a packer that crash at the splash screen: launch with `late:true` (open it, leave it alone and attach) instead of `trace` from startup.

## Common errors
- `inspector_trace` or `inspector_methods_live` come out empty → the app wasn't launched with tracing or with the inspector's launch (a direct launch doesn't record) → relaunch with `inspector_launch {trace:true,wait:true}`.
- `inspector_launch` errors out while waiting → the app didn't end up recording within `waitSeconds` → raise the timeout (max 120) and check with `inspector_sessions`.
- UI thread calls don't appear → the main thread isn't traced by default → relaunch with `main:true` only if you need it.
- `inspector_screen` returns nothing useful → the Inspector's accessibility service is missing or the app isn't on screen → enable it / bring the app to the front.
- The response is cut off (`truncated:true`) → it's trimmed to ~24 KB → continue with `after` = `next`.

## Next step
- Reference: [trace and state](../mcp/traza-y-estado.md), [getting started](../mcp/primeros-pasos.md) and [screen](../mcp/pantalla.md).
- Once you know which method interests you, continue with the other recipes in the section (network, method captures, live state).

<!-- VERIFICAR:
inspector tool apps '{}'
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
inspector tool screen '{"pkg":"com.lordmacu.fixture"}'
inspector tool methods_live '{"pkg":"com.lordmacu.fixture","limit":100}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","include":["com.lordmacu.fixture."],"limit":20,"after":<next de la respuesta anterior>}'
inspector tool trace '{"pkg":"com.lordmacu.fixture","method":"Reloj.tic","limit":10}'
-->
