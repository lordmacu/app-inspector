# Read this, arguments, return value and stack of a method (captures)

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_launch`, `inspector_capture`, `inspector_permission`, `inspector_call`</small>

Today we observe a method **from the inside, without editing it**: every time it runs, the inspector keeps a copy of `this`, of its arguments, of what it returns and of the stack of whoever called it. It is the most direct way to read an intermediate value (the string about to be signed, a freshly built token) and to see who calls whom, even in a release, obfuscated app.

Unlike [recovering the HMAC key](recuperar-clave-hmac.md), which uses the crypto preset to hunt *any* JCA primitive, here we start from **one specific method**. And unlike [following the breadcrumbs](migas-de-pan.md), which starts from a UI tap, we need no interaction at all: we pick the method and wait for it to be called.

## What we'll use
- `inspector_launch` with `captures` — arms the captures **before** startup, so the first calls aren't lost ([getting started](../mcp/primeros-pasos.md)).
- `inspector_capture` — `set`, `list`, `get`, `diff`, `clear` ([captures](../mcp/capturas.md); heap and object context is in [Java heap](../mcp/heap-java.md)).
- `inspector_permission` and `inspector_call` — only to trigger a call ourselves; **observing needs no permission**, calling does (*Allow call*, «Permitir llamar» in the app).

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector.
- Scenario `estado-retorno`, which loads `Firmada`, sets `campo = "c"` and calls `firmar("d")` once; and scenario `api`, which loads `Calculadora`:
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario api
  ```
- Methods we'll use, all in the package `com.lordmacu.fixture.api`: `Firmada.firmar(String)` (returns `dato + campo`) and `Calculadora.sumar` (overloaded: `(II)I` and `(JJ)J`). Note: `Reloj.tic` (the method the `api` scenario calls every second) can't be captured in this release build: it isn't in the uploaded mapping ("Método no encontrado en el mapping"), so the recipe uses `firmar`.

## Step 1 — Launch with the captures already armed
A method that already ran can't be captured backwards. That's why we pass them in `inspector_launch` itself: they get armed, the app is relaunched and only then does it run. `depth` is how much of each object is copied (1 to 8); `rate` limits captures per second.

We ask Claude:
> "Launch the test app with trace and capture Firmada.firmar with this, arguments and return value, and Calculadora.sumar (II)I with arguments and return value."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}
```

Response (trimmed):
```json
{
  "steps": [
    {"method": "com.lordmacu.fixture.api.Firmada.firmar", "applied": "relaunch", "state": "se armará al cargar su clase", "reason": null},
    {"method": "com.lordmacu.fixture.api.Calculadora.sumar", "applied": "relaunch", "state": "se armará al cargar su clase", "reason": null}
  ],
  "launched": true,
  "launch": {"ready": true, "sessionId": 100, "pid": 28930}
}
```
Look at `steps`: each method must come out with `applied:true`. If a class doesn't exist or is misspelled, the launch stops at the first error without relaunching.

```bash
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}'
```

## Step 2 — Trigger the scenario and list the captures
The hooks take a few seconds after connecting: wait ~20 s and launch the `estado-retorno` scenario (command in *Setup*). Then we list what was captured from `Firmada.firmar`.

We ask Claude:
> "List the latest captures of Firmada.firmar."

Under the hood, Claude calls:
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","limit":5}
```

Response (trimmed):
```json
{
  "sessionId": 99,
  "count": 2,
  "captures": [
    {"id": 637, "tid": 27523, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "sig": "(Ljava/lang/String;)Ljava/lang/String;", "phase": "entry", "summary": "entrada · Firmada{campo=\"c\"}"},
    {"id": 638, "tid": 27523, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "sig": "(Ljava/lang/String;)Ljava/lang/String;", "phase": "return", "summary": "retorno · \"dc\""}
  ]
}
```
There is one entry row (with `this`: `campo="c"`) and one return row (`"dc"` = `"d"` + `"c"`). Note the `id` of the entry.

## Step 3 — A full capture, with its stack
`list` is a summary; `get` brings the whole capture and, with it, the 16 most recent callers.

Under the hood, Claude calls (replace `637` with the id of the entry from the previous step):
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"get","id":637}
```

Response (trimmed):
```json
{
  "sessionId": 99,
  "id": 637,
  "phase": "entry",
  "stack": [
    "com.lordmacu.fixture.estado.RetornoScenario.correr(ILq2/c;)V:-1",
    "com.lordmacu.fixture.MainActivity$$ExternalSyntheticLambda1.run()V:-1",
    "java.lang.Thread.run()V:1571"
  ],
  "copies": [
    {"step": "this", "root": {"class": "com.lordmacu.fixture.api.Firmada", "hash": 117287276, "fields": {"campo": "c"}}},
    {"step": "arg0", "root": "d"}
  ]
}
```
In `stack`, frame 0 is **whoever called** the method. Here `RetornoScenario.correr` shows up (the scenario code): that's how you know who produces the value without having read its code.

## Step 4 — Trigger a call and read `this` + return value
`Firmada.firmar` isn't called by the scenario on its own; we call it. It's the pattern of a real signer: the method receives the data, combines it with instance state (`this.campo`) and returns the result. First the permission (if it answers `relaunch:true`, relaunch the app with `inspector_launch` before calling: an open app without the permission answers "Relanza la app"), then the call on a new instance.

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":true}
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","onNew":true,"args":["hola"],"observe":true}
```

Response (trimmed):
```json
{
  "status": "ok",
  "value": "hola",
  "handle": null,
  "exception": null,
  "ms": 108.8,
  "filtered": true,
  "capturesComplete": true,
  "captures": [
    {"id": 639, "phase": "entry", "summary": "entrada · Firmada{campo=\"\"}"},
    {"id": 640, "phase": "return", "summary": "retorno · \"hola\""}
  ],
  "ops": {"count": 1, "ops": [{"class": "com.lordmacu.fixture.api.Firmada", "steps": [{"method": "firmar", "args": ["hola"], "ret": "hola"}]}]}
}
```
`value` is `hola` (because `campo` is empty). With `observe:true` the captures of that call come in the response itself (`captures` and `ops`); without it the test call left no rows in the store. Now we look for that same call in the captures by its content:

```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","text":"hola","limit":5}
```

Response (trimmed):
```json
{
  "sessionId": 99,
  "count": 2,
  "captures": [
    {"id": 640, "tid": 27186, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "phase": "return", "summary": "retorno · \"hola\""},
    {"id": 639, "tid": 27186, "method": "cap.Firmada.firmar.hc62c946cdd4411da", "phase": "entry", "summary": "entrada · Firmada{campo=\"\"}"}
  ]
}
```
The entry carries `this` (with `campo`), the argument `hola` and, in the return phase, the returned value: the three pieces needed to reconstruct what gets signed.

## Step 5 — An overloaded method and adjusting a capture
`Calculadora.sumar` has two versions. With `sig` we pick the `Int` one; that's why we armed it in the `inspector_launch` of Step 1. Arm a new capture with `inspector_capture set` and, in this build, it ends up "guardada (se aplica al relanzar la app)": the normal approach is to include it in `captures` at launch. Launch the `api` scenario (it loads `Calculadora`) and call:

Under the hood, Claude calls:
```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Calculadora.sumar","args":[2,3],"sig":"(II)I","observe":true}
inspector_capture {"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Calculadora.sumar","limit":4}
```

Response (trimmed):
```json
{
  "sessionId": 100,
  "count": 2,
  "captures": [
    {"id": 637, "method": "cap.Calculadora.sumar.h0afd3f7ca7eacc61", "sig": "(II)I", "phase": "entry", "summary": "entrada · \"<estático>\""},
    {"id": 638, "method": "cap.Calculadora.sumar.h0afd3f7ca7eacc61", "sig": "(II)I", "phase": "return", "summary": "retorno · 5"}
  ]
}
```
Entry and return `5` (the entry is `<estático>` because there is no `this`; the arguments `2` and `3` are in the full copy with `get`).

## Step 6 — Clean up
`clear` empties all stored captures (it doesn't touch the app's data).

```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"clear"}
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":false}
```

## The technique (in general)
**Problem:** in an obfuscated app you don't know what a method does or what data passes through it, and reading the code is slow. What you can know (from the name of a network method, an annotation, the class that contains it) is *which* method is the suspect.

**Technique:** hook that method and copy, on each invocation, `this` (instance state), the arguments, the **return value** and the **caller stack**. It is a method-level "breadcrumb":
- The **return value** gives you the intermediate value already built: typically the *canonical string* that is later hashed or signed. If the method that returns it is different from the one that hashes it, you see it directly.
- The **stack** gives you the call tree: who calls the one that returns the canonical string, and who hashes it afterwards (e.g. `interceptor → build → canonical`). That's how you tell getters from value constructors without reading code.
- `this` gives you the state (keys, configuration fields) that the method combines with the arguments.

**When to apply it:** when you know *one* method but not the flow around it, or when you need the value *before* it is transformed (hash, encryption, serialization). If you don't even know which method, there are two shortcuts: capture by predicate (`where.returns` or `where.declares`, dry-run first) and the crypto preset from [recovering the HMAC key](recuperar-clave-hmac.md).

**Why this lever:** `inspector_capture` only observes (it doesn't require *Allow intervene*), doesn't modify the APK or change behavior, and captures are stored per session so you can re-read them with `list`/`get` or compare them with `diff`. If the canonical value is long, `get` delivers the whole `byte[]` in base64, without the summary truncation.

## What we learned
- `inspector_capture` copies `this`, arguments, return value and stack on every call, without editing the method.
- To capture startup you must arm the captures in `inspector_launch {captures}`.
- `list` summarizes; `get` brings the full stack (frame 0 = whoever called).
- `sig` disambiguates overloads; `text` searches inside the captures.
- Observing needs no permission; triggering the call with `inspector_call` does.

## Tips
- Limit hot methods with `rate` and large objects with a low `depth`; turn off what you don't need with `this:false`, `args:false`, `ret:false` or `stack:false`.
- Use `diff` over N calls of the same method: it tells you which columns vary and tests hash/HMAC hypotheses on its arguments.
- With `inspector_call {observe:true}` the armed captures fire *inside* your call and come in the response, without noise from the rest of the app.
- With obfuscated code, start with `set` using `where` without `arm` (dry-run) to see which methods match; arm only if there are few (max. 64).
- R8 short names repeat across classes: if the set ends up "no disponible", the response carries `candidates`.

## Common errors
- `capture set: method es Clase.método (con el punto)` → you wrote only the name → use the full class name.
- A capture that was turned off or changed doesn't stop recording → changes to an already armed method apply on relaunch; relaunch with `inspector_launch`.
- `inspector_capture set no está disponible en modo solo lectura` → the MCP is in read-only mode → start without `--read-only`.
- No startup captures show up → you armed after it had run → use `captures` in `inspector_launch`.
- `inspector_call` answers a permission error → *Allow call* is off → `inspector_permission` with `permission:"call"`.

## Next step
- [Follow the breadcrumbs](migas-de-pan.md): the same thing, starting from a UI tap.
- [Recover the HMAC key](recuperar-clave-hmac.md): the crypto preset when you don't know which method signs.
- Reference: [captures](../mcp/capturas.md) and [Java heap](../mcp/heap-java.md).

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"captures":[{"method":"com.lordmacu.fixture.api.Firmada.firmar","this":true,"args":true,"ret":true,"depth":2},{"method":"com.lordmacu.fixture.api.Calculadora.sumar","sig":"(II)I","args":true,"ret":true}]}'
(esperar ~20 s; am start ... --es scenario estado-retorno)
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","limit":5}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"get","id":637}'
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":true}'
inspector tool inspector_call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","onNew":true,"args":["hola"],"observe":true}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Firmada.firmar","text":"hola","limit":5}'
(esperar; am start ... --es scenario api)
inspector tool inspector_call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Calculadora.sumar","args":[2,3],"sig":"(II)I","observe":true}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"list","method":"com.lordmacu.fixture.api.Calculadora.sumar","limit":4}'
inspector tool inspector_capture '{"pkg":"com.lordmacu.fixture","action":"clear"}'
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":false}'
-->
