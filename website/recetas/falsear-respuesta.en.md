# Changing a return value and faking a network response

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_permission`, `inspector_rule`, `inspector_network`, `inspector_intervention`, `inspector_undo_all`</small>

Today we're going to make an app believe things its server never said: a method returns a different value and an HTTP request gets a response we invented. It's the quickest way to see how an app reacts to a premium user, an expired license or a 500 error without touching the server or the APK.

Because this **changes the app's behavior**, it comes with ground rules: it requires explicit permission, everything is logged, and you have to undo it at the end. All three are part of the recipe.

## What we'll use
- `inspector_permission` — turns on the *Allow intervene* door («Permitir intervenir» in the app) ([reference](../mcp/primeros-pasos.md)).
- `inspector_rule` — creates value rules (force a return or an argument) and network rules (fake response) ([reference](../mcp/llamar-e-intervenir.md)).
- `inspector_network` — to see which requests the app makes and pick the pattern ([reference](../mcp/red.md)).
- `inspector_intervention` — the log of what was changed ([reference](../mcp/llamar-e-intervenir.md)).
- `inspector_undo_all` — removes everything when you're done ([reference](../mcp/primeros-pasos.md)).

## Setup
- Test app `com.lordmacu.fixture` installed and enabled in the Inspector.
- The app's `intervene` scenario: every 500 ms it logs to logcat `iv doble=42 texto=hola fx activa=false` (the result of `Calculo.doble(21)`, `Saludo.texto("fx")` and `Bandera.activa()`), and every 2 s it requests local HTTPS `/config` (HTTP/1.1) and `/config2` (HTTP/2), which respond `{"modo":"real"}` and `{"modo":"real2"}`.
- You trigger it with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
```

> **This requires *Allow intervene*.** It's off on every app by default. Without it, `inspector_rule` responds `isError`. Every rule, every permission change and every undo is kept in the app's log (`inspector_intervention`). Use it only on your own apps or with authorization.

## Step 1 — Launch the app and look at the normal state
First we launch with trace and trigger the scenario. Before changing anything you need to know what "normal" looks like.

We ask Claude:
> «Launch the test app with trace and tell me which methods of the intervene scenario are running.»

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
  "sessionId": 93,
  "pid": 14455
}
```
Important (verified on the device): rules are only accepted if *Allow intervene* was already on **when the app was launched**; if you launched before turning it on (step 2), relaunch. And use `wait:true`: without it, a rule sent in the first few seconds responds `Esta app no admite intervenir: relánzala con la intervención activada` ("This app doesn't support intervening: relaunch it with intervention enabled"). After launching, trigger the scenario with the `am start` above. In logcat (`adb logcat -s fixture:I`) you'll see `iv doble=42 texto=hola fx activa=false` and `iv-net modo=real`. Those are our reference values.

## Step 2 — Turn on *Allow intervene*
Now we open the door. It's instant, with no confirmation on the phone, and it's logged.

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
Check that the `intervene` permission shows as on. If the app isn't enabled, this step fails: enable it first.

## Step 3 — Force a method's return value
`Bandera.activa()` always returns `false`: it's our toy "is it premium?". With a value rule we tell it to return `true` without running the method.

We ask Claude:
> «Make Bandera.activa always return true.»

Under the hood, Claude calls:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"return","method":"com.lordmacu.fixture.iv.Bandera.activa","value":"true"}
```

Response (trimmed):
```json
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**Not reproduced on this device.** On the physical Redmi the return rule responds with the error above (the agent started with `intervenir: potenciales devolver=0`, meaning this phone's JVMTI doesn't offer forcing a method's return) and `activa` stays `false`. On a device/emulator with that capability the response is `{"id":N}` and in logcat, in under a second, the line changes to `activa=true` while the rest (`doble=42 texto=hola fx`) stays the same. The **argument** rules (step 4) do work here.
<!-- no reproducido: forzar retorno (can_force_early_return=0 en el Redmi físico) -->

## Step 4 — Change an argument, only if a condition is met
We can also change what **goes into** a method. `Calculo.doble(21)` receives a 21; we change it to 50, but only when the argument is 21 and using the condition as a filter.

We ask Claude:
> «When Calculo.doble receives 21, make it receive 50 instead.»

Under the hood, Claude calls:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"arg","method":"com.lordmacu.fixture.iv.Calculo.doble","argIndex":0,"value":"50","condition":"arg0 == 21"}
```

Response (trimmed):
```json
{
  "id": 2
}
```
The rule's `id` is `2` (`1` was consumed by the failed attempt in step 3). In logcat the line changes to `doble=100`: verified on the device. The condition follows the grammar `<source> (==|!=) <literal>`; if it isn't met, the rule simply doesn't apply.

## Step 5 — Fake a network response
Now the server. Before choosing the pattern we look at which requests the app makes.

We ask Claude:
> «Show me the test app's network requests.»

Under the hood, Claude calls:
```text
inspector_network {"pkg":"com.lordmacu.fixture"}
```

Response (trimmed):
```json
{
  "requests": [
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:38667/config", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 15, "ms": 33.8, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:38667/config", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 15, "ms": 69.1, "modified": false, "cut": false},
    {"id": 7, "method": "GET", "url": "https://127.0.0.1:38667/config2", "status": 200, "protocol": "h2", "reqBytes": 0, "respBytes": 16, "ms": 42.7, "modified": false, "cut": false},
    {"id": 8, "method": "GET", "url": "https://127.0.0.1:38667/config2", "status": 200, "protocol": "h2", "reqBytes": 0, "respBytes": 16, "ms": 84.9, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 39
}
```
This list only came out with the app launched with `nativeTls:true` (on this physical Redmi the Java TLS hooks don't deliver the reads; see [capturing network](capturar-red.md)); without it the list comes out empty. You get GETs to `https://127.0.0.1:38667/config` (the port changes on every run) and `/config2` (h2), each one duplicated: client and local server in the same process. With that we build a fake response for `/config`: a 200 with a different body.

We ask Claude:
> «Respond to GET */config with a 200 and {"modo":"premium"}.»

Under the hood, Claude calls:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"*/config","status":200,"headers":["Content-Type: application/json"],"body":"{\"modo\":\"premium\"}"}
```

Response (trimmed):
```json
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**Not reproduced on this device:** the network rule responded `Esta app no admite intervenir: relánzala con la intervención activada` (tested with a normal launch and with `nativeTls:true`, with the permission already on before launching) and logcat kept showing `iv-net modo=real`. Where it does work, `iv-net modo=real` changes to `iv-net modo=premium`: the app receives our body and the local server never finds out.
<!-- no reproducido: regla de red (net-rule) rechazada en el Redmi físico --> Also try `"status":500` and an empty `body` to see how it handles the error. The `/config2` request goes over HTTP/2; network rules force it down to HTTP/1.1 on new connections, and the fixture opens a new one on every round.

CLI equivalent:
```bash
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"list"}'
```

## Step 6 — Review the log and undo
Everything we did is recorded. We read it and then leave the app clean.

We ask Claude:
> «Show me the test app's intervention log.»

Under the hood, Claude calls:
```text
inspector_intervention {"pkg":"com.lordmacu.fixture","action":"log"}
```

Response (trimmed):
```json
{
  "sessionId": 93,
  "log": [
    {"seq": 1, "ts": 1797102038382, "tid": 0, "kind": 100, "ruleId": 0, "objId": 0, "detail": "deshacer todo"},
    {"seq": 2, "ts": 1797102041861, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 3, "ts": 1797102042718, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 4, "ts": 1797102042852, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 5, "ts": 1797102043372, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    "… (recortado)"
  ],
  "next": 21
}
```
In the real test the log (`kind:1` = rewritten argument) carries dozens of `Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50` rows (one per scenario round) and the `deshacer todo` ("undo all") row from the earlier `undo_all`; rejected rules leave no row. Now we undo:

We ask Claude:
> «Undo everything you changed in the test app.»

Under the hood, Claude calls:
```text
inspector_undo_all {"pkg":"com.lordmacu.fixture"}
```

Response (trimmed):
```json
{
  "undone": true
}
```
In logcat `iv doble=42 texto=hola fx activa=false` and `iv-net modo=real` are back. Finally we close the door:

```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}
```

Response (trimmed):
```json
{
  "allowed": false,
  "relaunch": false
}
```

## The technique (in general)
Many times you need to know **how an app behaves in the face of something the server won't give you on demand**: a premium account, an expired license, an experimental flag, a 500 error, a JSON with a new field. Instead of setting up a proxy server, patching the APK (and breaking the signature) or asking for a test account, you intercept at the exact point where the app makes the decision.

How to recognize when to apply it, in any release or obfuscated app:
- **The decision is a small method** that returns a boolean, a number or a string (`isPremium`, `hasLicense`, `getTier`): a `return` value rule forces it without running the method. Locate it first with the trace or with `inspector_find_value`. In R8 apps use the obfuscated name.
- **The decision comes from the server**: a network rule returns the status, headers and body you choose for the URL pattern. First look at the real traffic with `inspector_network` and copy its shape so your fake response is believable.
- **Only in certain cases**: `condition` limits the rule to a specific call, and `once:true` limits it to one use.
- **A single specific shot**: if you'd rather change a value once, a breakpoint with `set-local`/`force-return` is finer-grained than a persistent rule.

The lever is `inspector_rule` because it acts **inside the app's process**, right where it decides, with no intermediate network or modified APK. The trade-off is discipline: a rule stays alive until you remove it, so always exit with `inspector_undo_all`, and remember the permission and the log are there so you know (and can prove) what you changed.

## What we learned
- Intervening requires *Allow intervene*; without it, `inspector_rule` gives `isError`.
- `inspector_rule` comes in two flavors: `kind:"value"` (return or argument) and `kind:"net"` (fake status, headers and body).
- `condition` and `once` limit the change to what interests you.
- Everything is kept in `inspector_intervention` and removed with `inspector_undo_all`.

## Tips
- Set the permission right before intervening and remove it when you finish; don't leave it on "just in case".
- Change **one thing at a time** and check the effect before adding another rule; that way you know what caused what.
- Use `inspector_rule` with `action:"list"` (by `kind`) to see which rules are still active; `value` and `net` have separate lists.
- Copy the shape of the real body from `inspector_network` and modify only the field you care about; a response with a different shape can break parsing and confuse you.
- For error responses, try several `status` values (401, 403, 500) and an empty body: they're the least-tested paths of an app.
- If you only want a single-use change, add `"once":true` instead of remembering to remove it.

## Common errors
- The tool responds `isError` → *Allow intervene* is missing (or the app isn't enabled) → `inspector_permission` with `permission:"intervene"` and `on:true`.
- "rule value add necesita method" (or another parameter) → a required field for that `kind`/`valueKind` is missing → check the parameter table of [inspector_rule](../mcp/llamar-e-intervenir.md).
- The network rule has no effect → the pattern doesn't match the URL, or the request doesn't go through the Java stack (native TLS, NIO connection) → look at the exact URL in `inspector_network`; NIO connections can't be modified.
- A condition is never met → unreadable source, different types or `argN` miscounted (it starts at 0, without `this`) → an unreadable condition counts as false, even with `!=`.
- The app keeps acting "weird" after testing → rules were left active → `inspector_undo_all`.

## Next step
- Full reference: [Calling methods and intervening](../mcp/llamar-e-intervenir.md).
- To see the network you're going to fake: [Network](../mcp/red.md).
- To stop at a specific execution and change it by hand: `inspector_breakpoint` in the same reference.

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
adb logcat -d -s fixture:I   (esperar "iv doble=42 texto=hola fx activa=false" y "iv-net modo=real")
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"return","method":"com.lordmacu.fixture.iv.Bandera.activa","value":"true"}'
adb logcat -d -s fixture:I   (esperar activa=true)
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"arg","method":"com.lordmacu.fixture.iv.Calculo.doble","argIndex":0,"value":"50","condition":"arg0 == 21"}'
adb logcat -d -s fixture:I   (esperar doble=100)
inspector tool network '{"pkg":"com.lordmacu.fixture"}'
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"*/config","status":200,"headers":["Content-Type: application/json"],"body":"{\"modo\":\"premium\"}"}'
adb logcat -d -s fixture:I   (esperar "iv-net modo=premium")
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"list"}'
inspector tool intervention '{"pkg":"com.lordmacu.fixture","action":"log"}'
inspector tool undo_all '{"pkg":"com.lordmacu.fixture"}'
adb logcat -d -s fixture:I   (esperar de nuevo doble=42 activa=false y modo=real)
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
-->
