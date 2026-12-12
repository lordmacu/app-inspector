# Pausing in a method: breakpoints and local variables

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_permission`, `inspector_breakpoint`, `inspector_undo_all`</small>

Today we're going to do what a debugger does, but on an app that's already running and without recompiling anything: stop execution right as a method is entered, look at its local variables, change one and let the program continue. We'll also see the two variants that save time: forcing the method's return and leaving an automatic action that doesn't pause.

Because this **pauses threads and alters values**, it requires the *Allow intervene* permission («Permitir intervenir» in the app), everything is kept in the app's log and at the end you have to undo it.

## What we'll use
- `inspector_permission` — turns on the *Allow intervene* door ([reference](../mcp/primeros-pasos.md)).
- `inspector_breakpoint` — `set`, `wait`, `frame`, `set-local`, `force-return`, `resume`, `clear` ([reference](../mcp/llamar-e-intervenir.md)).
- `inspector_undo_all` — removes breakpoints, rules and intervention permissions when you're done ([reference](../mcp/primeros-pasos.md)).

## Setup
- Test app `com.lordmacu.fixture` installed and enabled in the Inspector, launched with `inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"wait":true}` **after** turning on *Allow intervene* (step 1): the agent only arms intervention if the permission was already on at launch.
- `intervene` scenario: every 500 ms it logs to logcat `iv doble=42 texto=hola fx activa=false`. The `42` comes from `Calculo.doble(21)`, a static `(I)I` method that returns `x * 2`. It's our target.
- You trigger it with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
```

> **This requires *Allow intervene*.** It's off on every app by default; without it, `inspector_breakpoint` responds `isError`. A stopped thread doesn't stay that way forever: the breakpoint's `timeoutSeconds` resumes it on its own.

## Step 1 — Turn on *Allow intervene*
We ask Claude:
> «Enable the intervene permission for the test app.»

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Response (trimmed):
```json
{
  "allowed": true,
  "relaunch": false
}
```
Check that `intervene` shows as on.

## Step 2 — Set the breakpoint
We choose `Calculo.doble`. With `once` the breakpoint is deleted after it fires the first time (so we don't stop every 500 ms) and with `timeoutSeconds` the thread resumes on its own if we get distracted.

We ask Claude:
> «Set a one-shot breakpoint on the test app's Calculo.doble, with a 60-second timeout.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}
```

Response (trimmed):
```json
{
  "id": 1,
  "applied": "now",
  "outOfLimit": 0
}
```
It returns the breakpoint's `id`. If there's no live session, it's pre-armed (`applied:"relaunch"`) and gets armed on the next `inspector_launch`.

## Step 3 — Wait for the stop
The scenario calls `doble` twice a second, so the stop arrives right away.

We ask Claude:
> «Wait for a thread to stop.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}
```

Response (trimmed):
```json
{
  "parked": {
    "parkId": 1,
    "bpId": 1,
    "thread": "fx-iv",
    "tid": 16064,
    "method": "com.lordmacu.fixture.iv.Calculo.doble",
    "line": -1,
    "reason": 0,
    "remainingMs": 56962,
    "locals": [
      {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
    ]
  }
}
```
Write down the stopped thread's `parkId`: all the following actions ask for it. In the real run it came out as `parkId:1` (the examples below use it; substitute your own). While the thread is stopped, the `iv doble=…` lines stop appearing in logcat.

## Step 4 — Inspect the frame
`frame` reads the variables of the frame at `depth` (0 = the most recent, the method where we stopped).

We ask Claude:
> «Show me the local variables of frame 0 of the stopped thread.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"frame","parkId":1,"depth":0}
```

Response (trimmed):
```json
{
  "parkId": 1,
  "depth": 0,
  "locals": [
    {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
  ]
}
```
Look for the `locals` list: that's where the argument with value `21` and its slot number (`slot`) show up. In this release build there are no local variable names: it comes out as `v0`, `type:"I"`, `slot:0`. That slot (`0`) is the one we use in the next step; read yours from the response.

## Step 5 — Change a local and continue
We change `x` from 21 to 5 and resume. The method will compute `5 * 2`.

We ask Claude:
> «Change that variable to 5 and continue execution.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set-local","parkId":1,"slot":0,"value":"5"}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"resume","parkId":1}
```

Response (trimmed):
```json
{
  "set": true
}
{
  "resumed": 1
}
```
In logcat (`adb logcat -s fixture:I`) we saw `iv doble=10` (twice in a row) and then `doble=42` again: verified. Since the breakpoint was `once`, the following calls go back to `doble=42`: we only altered **that** execution.

## Step 6 — Force the return instead of changing an argument
Another option is not to let the method compute anything and return a value directly. We arm another breakpoint, wait, and use `force-return`, which sets the return of frame 0 and resumes the thread in a single step.

We ask Claude:
> «Stop in Calculo.doble again and make it return 99 without running the body.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"force-return","parkId":1,"value":"99"}
```

Response (trimmed):
```json
{
  "id": 2,
  "applied": "now",
  "outOfLimit": 0
}
{
  "parked": {
    "parkId": 2,
    "bpId": 2,
    "thread": "fx-iv",
    "tid": 16064,
    "method": "com.lordmacu.fixture.iv.Calculo.doble",
    "line": -1,
    "reason": 0,
    "remainingMs": 57158,
    "locals": [
      {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
    ]
  }
}
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**Not reproduced on this device:** `force-return` responded `Esta app no admite intervenir: relánzala con la intervención activada` ("This app doesn't support intervening: relaunch it with intervention enabled"; the agent started with `intervenir: potenciales devolver=0`: the physical Redmi's JVMTI can't force a method's return), the thread was no longer paused when trying `resume`, and the log stayed at `doble=42`. Where the capability exists, the log shows `iv doble=99` and `force-return` doesn't need `resume`. The alternative path, which does work here, is `set-local` (step 5) or `bpAction` (step 7).
<!-- no reproducido: force-return (can_force_early_return=0 en el Redmi físico) -->

## Step 7 — Automatic action, without pausing
When you don't need to look at anything and just want to apply the change every time, `bpAction` does it without stopping the thread. Here we set slot 0 to 7 on every call.

We ask Claude:
> «Make every call to Calculo.doble use 7 as its argument, without pausing.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","bpAction":"set-local:0:7"}
```

Response (trimmed):
```json
{
  "id": 3,
  "applied": "now",
  "outOfLimit": 0
}
```
The breakpoint's `id` is `3` and the log changes to `iv doble=14` continuously (verified). To remove it, `clear` with its `id` (or `all:true`).

## Step 8 — Undo
We always finish by cleaning up.

We ask Claude:
> «Undo everything you changed in the test app.»

Under the hood, Claude calls:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"list"}
inspector_undo_all {"pkg":"com.lordmacu.fixture"}
```

Response (trimmed):
```json
{
  "breakpoints": [
    {"id": 3, "class": "com.lordmacu.fixture.iv.Calculo", "method": "doble", "sig": "(I)I", "line": -1, "once": false, "main": false, "timeoutMs": 0, "cond": ""}
  ],
  "parked": []
}
{
  "undone": true
}
{
  "breakpoints": [],
  "parked": []
}
```
Before the undo `list` showed breakpoint `3`; after it, `breakpoints:[]` and `parked:[]`, and the log goes back to `iv doble=42` (verified). `inspector_undo_all` works even if the permission is off.

## The technique (in general)
A **breakpoint** lets you look at and alter state *at one specific point in the code*, in one specific execution, without recompiling or re-signing. You apply it when you need to see which values arrive at a method (arguments, intermediate locals) or to try "what if this were something else here?" in a release or obfuscated app: all you need is the name (even if it's `a.b.c.d`) and its signature.

Choose a breakpoint versus a value rule (`inspector_rule`) like this:
- **Rule**: the change is fixed and permanent ("this method always returns `true`"). It doesn't pause, it's cheaper and doesn't depend on your reaction.
- **Breakpoint with pause**: you want to *see before deciding*: read the frame, compare locals, decide the value by hand or change only one specific execution. With `condition` (e.g. `arg0 == 21`) you stop only in the case you care about.
- **Breakpoint with `bpAction`**: rule-like behavior but at a specific line or with a local instead of an argument.

Practical rules: always set `timeoutSeconds` (a thread stopped on the main thread freezes the UI) and `once` if the method is hot; avoid stopping on the main thread for more than a few seconds.

## What we learned
- The full cycle is `set` → `wait` → `frame` → `set-local` / `force-return` → `resume`.
- `frame` shows the locals with their slot; that slot is what `set-local` asks for.
- `force-return` sets the return and resumes in a single step; `bpAction` does the same without pausing.
- Everything requires *Allow intervene* and is undone with `inspector_undo_all`.

## Tips
- Use `sig` to disambiguate overloads (`(I)I`, `(Ljava/lang/String;)V`…).
- `once` + `timeoutSeconds` keep you from getting stuck in a hot method.
- `main:true` to fire only on the main thread; `condition` to filter by value (`arg0 == 21`).
- If you need more time with the thread stopped, `hold` renews the deadline without resuming.
- `list` tells you which breakpoints exist and which threads are stopped; `clear` with `id` removes one.
- For several changes, resume with `resume` and `step` (`over`, `into`, `out`) to advance bit by bit.

## Common errors
- `isError` with "intervención apagada" (intervention off) → *Allow intervene* is missing → `inspector_permission {permission:"intervene", on:true}`.
- `bp set-local necesita slot` (or `parkId`) → a required parameter is missing → add it; the `parkId` comes from `wait`.
- `wait` times out without a stop → the method didn't run or the breakpoint was `once` and already fired → arm it again and trigger the action.
- The thread resumes on its own → `timeoutSeconds` expired → raise the deadline or use `hold`.
- "Sobrecargas" (overloads) when setting the breakpoint → the method has several signatures → add `sig`.

## Next step
- Reference: [Calling methods and intervening](../mcp/llamar-e-intervenir.md).
- Related recipe: [Changing a return value and faking a network response](falsear-respuesta.md).

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
adb logcat -d -s fixture:I   (esperar "iv doble=42 texto=hola fx activa=false")
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}'   (anotar parkId; usar en los siguientes en lugar de 1)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"frame","parkId":1,"depth":0}'   (leer el slot de x; ajustar slot abajo si no es 0)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set-local","parkId":1,"slot":0,"value":"5"}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"resume","parkId":1}'
adb logcat -d -s fixture:I   (esperar "iv doble=10")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}'   (anotar parkId)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"force-return","parkId":1,"value":"99"}'
adb logcat -d -s fixture:I   (esperar "iv doble=99")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","bpAction":"set-local:0:7"}'
adb logcat -d -s fixture:I   (esperar "iv doble=14")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"list"}'
inspector tool undo_all '{"pkg":"com.lordmacu.fixture"}'
adb logcat -d -s fixture:I   (esperar de nuevo doble=42)
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
-->
