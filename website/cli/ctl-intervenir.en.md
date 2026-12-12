# ctl: read, call and intervene

This page documents the `ctl` commands that **read specific values**, **run methods** of the app and **change its behavior**: `get`, `methods`, `call`, `bp`, `rule`, `iv`, `net-rule` and `ivs`. They are invoked with `tools\ctl.ps1 <command> <pkg> …` (see the CLI reference home page) and talk to the Inspector app on the phone, except `ivs`, which talks directly to the agent of a process.

Background concepts (permissions, handles, conditions) in the MCP reference: [call and intervene](../mcp/llamar-e-intervenir.md) and [getting started](../mcp/primeros-pasos.md).

**Permissions.** `get` and `methods` need no permission. `call` requires *Allow call* («Permitir llamar» in the app) (`ctl allow-call <pkg> on`). `bp`, `rule`, `net-rule` and `ivs` require *Allow intervene* («Permitir intervenir» in the app) (`ctl iv <pkg> allow on`). Both gates come off by default on every app. Everything you change is recorded in the intervention log (`iv log`).

**`%XX` encoding.** `tools/ctl.ps1` only rejects arguments outside `^[A-Za-z0-9_.:/=,@%+$\[\]-]+$` (it responds `argumento no permitido: …` and exits with 2). For `get` and `call` the script encodes only the text (see each command). In `bp`, `rule` and `net-rule` **you encode it yourself**: space `%20`, quote `%22`, `#` `%23`, `*` `%2A`, `;` `%3B`, `(` `%28`. The files for `--body-file` and `ivs --steps` are paths **on the device**, not on the PC.

**Client timeouts.** `get` and `methods` 120 s, `call` 180 s, `bp`/`rule`/`iv` 75 s, `net-rule` 40 s (inside the app, each intervention waits up to 40 s for the agent's response: if it does not arrive, `tiempo agotado: la app no respondió a la intervención`).

**Values** (`<valor>` of `rule`, `bp set-local`, `bp force-return`, `--action`): `99`, `-3`, `1.5`, `true`, `false`, `null`, `"texto"` or `#handle` (live object). Always in `%XX` if it contains quotes or `#`: `%22hola%22`, `%2312`. Inside the quotes the escapes `\n`, `\t`, `\r`, `\"`, `\\` and `\/` are valid. An invalid value responds `Valor inválido «…»: usa 99, 1.5, true, null, "texto" o #handle`.

---

## `ctl get` — Read a value

What it is for: reads a specific value (a static field, a live object by handle) and returns its type, value and a handle if it is an object. It does not run any app code.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 get <pkg> <objetivo>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_get`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<objetivo>` | yes | — | `Class.field`, `#n` (handle) or `Class@hash`. Alphabet `#A-Za-z0-9_.$@`, 1 to 500 characters. Exactly three arguments in total: any other number prints the `usage` and exits with 2. | `com.example.app.Config.BASE_URL` |

`tools/ctl.ps1` encodes the target as `%XX` (`#`, `$` and `@` do not pass raw through the device's `sh`); `InspectorCtl` decodes it (`apiLine`), quotes it for the socket and **rejects** control characters (`err el argumento 2 lleva caracteres de control`). You type the target as is.

### Examples

```powershell
tools\ctl.ps1 get com.example.app com.example.app.Config.BASE_URL
tools\ctl.ps1 get com.example.app '#12'
```

It returns JSON with the type, value and handle of the object. `'#12'` goes in single quotes so PowerShell does not take it for a comment.

### Notes and limits
- Read-only: it does not invoke getters. To see all the fields of an object, use `object`; to run methods, `call`.
- A handle can disappear after a GC (`El objeto ya no existe (GC)`): pin it with `pin` or with `call --pin`.

---

## `ctl methods` — Methods of a class

What it is for: lists the methods of a class so you know which name and signature to use before `call`, `bp` or `rule`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 methods <pkg> <Clase> [--inherited]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_methods`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Clase>` | yes | — | Full class name. An array class (`[I`, `[Ljava/lang/String;`) is accepted encoded as `%XX`; with this command `ctl.ps1` does **not** encode it for you. | `com.example.app.net.ApiClient` |
| `--inherited` | no | off | Also includes inherited methods. | `--inherited` |

### Examples

```powershell
tools\ctl.ps1 methods com.example.app com.example.app.net.ApiClient
tools\ctl.ps1 methods com.example.app com.example.app.net.ApiClient --inherited
```

### Notes and limits
- If the class is not loaded in the app, the error says so: write it in full, with its package.
- With obfuscated apps, write the class as it is in the dex (or resolved with the mapping, if you uploaded it with `mapping`).

---

## `ctl call` — Call a method of the app

What it is for: runs a method **inside the process** of the app and returns its result. Use it as an oracle (testing a hash, a signature, a configuration) with your own arguments.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 call <pkg> <Clase.método> [<args-JSON>] [--on #n\|Clase@hash \| --on-new] [--on-main] [--pin] [--observe] [--timeout s] [--sig firma]` |
| **Permission** | *Allow call* |
| **MCP equivalent** | [`inspector_call`](../mcp/llamar-e-intervenir.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Clase.método>` | yes | — | Full class + `.` + method (alphabet `A-Za-z0-9_.$`, up to 200; must contain a dot). | `com.example.app.util.Hash.sha256Hex` |
| `<args-JSON>` | no | `[]` | JSON array of arguments: must start with `[` and be ≤ 3500 characters. It is the fourth argument and cannot start with `--` (if it does, it is taken as an option and the arguments stay `[]`). | `'["hola"]'` |
| `--on #n\|Clase@hash` | no | — | Receiver: live instance on which to call a non-static method. Without a receiver flag, the method is taken as **static**. | `--on '#12'` |
| `--on-new` | no | off | The agent creates a temporary instance with the no-argument constructor (`<init>()V`) and calls the method on it. Not combinable with `--on`. If the class has no such constructor or it fails, status 6 (`la clase no tiene constructor sin argumentos` / `el constructor falló al crear la instancia`). | `--on-new` |
| `--on-main` | no | off | Runs on the main thread. | `--on-main` |
| `--pin` | no | off | Pins the returned object (its handle survives GCs until `unpin` or until the session closes). If it cannot be pinned (cap of 256), the call still runs and the response carries `note`. | `--pin` |
| `--observe` | no | off | Triggers the armed captures **inside** the call (never breakpoints or rules); the response adds what was observed. Arm them first with `capture`. *(The manual in `docs/` does not list it; it is in the parser.)* | `--observe` |
| `--timeout s` | no | 5 | Maximum call time: integer from 1 to 60. | `--timeout 10` |
| `--sig firma` | no | — | JNI signature to pick an overload, e.g. `([BII)[B` (up to 600 characters). Without it and with several overloads, the error lists the candidates. | `--sig '([B)Ljava/lang/String;'` |

JSON arguments:
- A text `"#12"` or `"Clase@hash"` is **text** for a String/Object parameter. To pass a live object use `{"ref":"#12"}` or `{"ref":"Clase@hash"}`.
- Literal arrays (the agent creates them with JNI; the type must match the signature): `{"bytes":"<base64>"}` or `{"hex":"0102ff"}` → `byte[]`; `{"ints":[1,2]}` → `int[]`; `{"longs":[1,2]}` → `long[]`; `{"strings":["a","b"]}` → `String[]` (no `null` inside). In practice the 3500-character cap of `<args-JSON>` is what binds.

Encoding: `tools/ctl.ps1` converts the `<args-JSON>` (if it does not start with `--`) and the value of `--on` and `--sig` to `%XX`; `InspectorCtl` decodes and quotes them (`apiLine`). Write the JSON in PowerShell single quotes.

### Examples

```powershell
# static, with simple arguments
tools\ctl.ps1 call com.example.app com.example.app.util.Hash.sha256Hex '["hola"]' --timeout 10

# temporary instance, on the main thread
tools\ctl.ps1 call com.example.app com.example.app.Config.valor '[1,"a",{"ref":"#12"}]' --on-main --timeout 10
tools\ctl.ps1 call com.example.app com.example.app.Config.valor '[]' --on-new

# literal byte[] and overload chosen by signature
tools\ctl.ps1 call com.example.app com.example.app.util.Hash.sha '[{"hex":"68656c6c6f"}]' --sig '([B)Ljava/lang/String;'
```

It returns `{status, value, handle, exception, ms}`; if the method throws, `exception` carries it.

### Notes and limits
- It runs real app code: it may have side effects.
- A `--timeout` outside 1–60, a `--sig` longer than 600 characters, an `--on` that is not `#n` or `Clase@hash`, or an `<args-JSON>` that does not start with `[`, make the command be rejected as invalid usage.
- With a thread blocked at a breakpoint, the call may not return: use `bp resume` or `iv undo-all`.

---

## `ctl bp` — Breakpoints

What it is for: stops a thread on entering a method (or at a line), lets you see and change its local variables or force its return, and resumes it. It also supports an **automatic action** applied on its own when it fires.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 bp <pkg> <subcomando> …` (see table) |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_breakpoint`](../mcp/llamar-e-intervenir.md) |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| `set` | Creates a breakpoint | `bp <pkg> set <Clase.método> [--sig s] [--line n] [--once] [--main] [--timeout s] [--if c] [--action a]` |
| `list` | Lists breakpoints and stopped threads | `bp <pkg> list` |
| `clear` | Removes a breakpoint (or all) | `bp <pkg> clear <id\|all>` |
| `wait` | Waits for a thread to stop | `bp <pkg> wait [--timeout s]` |
| `frame` | Local variables of a frame of a stopped thread | `bp <pkg> frame <parkId> <n>` |
| `set-local` | Changes a local variable | `bp <pkg> set-local <parkId> <n> <slot> <valor>` |
| `force-return` | Makes the method finish right now with a value | `bp <pkg> force-return <parkId> <valor>` |
| `resume` | Continues a stopped thread | `bp <pkg> resume <parkId\|all> [over\|into\|out]` |
| `hold` | Renews the deadline of a stopped thread | `bp <pkg> hold <parkId\|all>` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<Clase.método>` | yes (`set`) | — | Class + `.` + method (`A-Za-z0-9_.$`, ≤ 200, with a dot). | `com.example.app.Auth.login` |
| `--sig s` | no | — | JNI signature to disambiguate overloads; in `%XX`. Without it and with several overloads, the method is not resolved. | `--sig %28Ljava%2Flang%2FString%3B%29Z` |
| `--line n` | no | method entry | Stop at line `n` (integer ≥ 1). | `--line 42` |
| `--once` | no | off | Fires only once. | `--once` |
| `--main` | no | off | Only on the main thread. | `--main` |
| `--timeout s` | no | 0 | Seconds before the thread is released on its own: 0 to 600; `0` = the agent's default deadline. In `wait`: 1 to 60 s, default 60. | `--timeout 30` |
| `--if c` | no | — | Condition (see below); in `%XX`. | `--if arg0%20%3D%3D%2021` |
| `--action a` | no | — | Automatic action on firing (see below); the value in `%XX`. | `--action force-return:true` |
| `<id>` | yes (`clear`) | — | Breakpoint id: 1 to 65535, or `all`. Ids 65472 to 65535 are the pre-armed ones. | `all` |
| `<parkId>` | yes | — | Id of the stopped thread (given by `wait` or `list`). `resume` and `hold` also accept `all`; `frame`, `set-local` and `force-return` require a specific parkId (> 0). | `1` |
| `<n>` | yes (`frame`, `set-local`) | — | Frame (depth), 0 to 255. | `0` |
| `<slot>` | yes (`set-local`) | — | Local variable number: 0 to 65535 (out of range: `El slot debe estar entre 0 y 65535`). | `2` |
| `<valor>` | yes (`set-local`, `force-return`) | — | See "Values" at the top of the page. | `99` |
| `over\|into\|out` | no | continue | Step mode of `resume`: step over, into or out. Without a mode, it continues normally. | `over` |

### Automatic action (`--action`)
An action that the agent applies **on its own** every time the breakpoint fires, without you having to run `wait`/`frame`/`set-local`:
- `--action set-local:<slot>:<valor>` — changes local `slot` (0 to 65535) of frame 0.
- `--action force-return:<valor>` — forces the method to return with that value.

`<valor>` in `%XX`. The action only travels to the **live** breakpoint: without a recording session, `bp set --action` is rejected (`la acción del breakpoint requiere una sesión viva…`), because what is saved/pre-armed does not carry it.

### Conditions (`--if`) of `bp` and `rule`
A single comparison, evaluated on every firing **before** stopping or applying the rule; if it is not met, the firing is ignored.

```
<origen> (==|!=) <literal>
origen  = argN                                    parámetro N del método, desde 0 (sin contar this)
        | argN.<campo>:<tipo>[.<campo>:<tipo>…]    campo de un parámetro objeto (1 a 3 saltos)
        | this.<campo>:<tipo>[.<campo>:<tipo>…]    campo de la instancia (1 a 3 saltos; no vale en métodos static)
literal = entero (int/long) | true | false | null | "texto"
```

- Fields carry the **JNI descriptor** (`:I`, `:J`, `:Z`, `:Ljava/lang/String;`, `:[I`…). They are looked up by name and descriptor in the object's real class and its superclasses (instance fields only). In apps with R8 use the obfuscated name from the dex.
- How it compares: integer against `int/long/short/byte/char` or `float/double` (by value); `true`/`false` only against `boolean`; `"texto"` against `java.lang.String` by content; `null` against any object.
- **Unreadable = not met, also with `!=`** (hop over `null`, nonexistent field, `this` in a static method, types that cannot be compared).
- There is no `&&`, `||`, `<`, `>`, decimals or hexadecimal. An out-of-range `argN` is rejected at registration (`condición: el método no tiene el argumento N`).
- With `--line n`, `argN` reads the register as it is at that line (it may have been reassigned): for reliable conditions use the method entry.
- In the CLI the condition goes in `%XX`: space `%20`, `"` `%22`, `;` `%3B`, `(` `%28`, `[` `%5B`. Each firing looks up the fields with JVMTI without a cache: on very hot methods a field condition costs more than an `argN` one.

Examples (unencoded): `arg0 == 21` · `arg1 != null` · `arg0 == "user@x.com"` · `this.mState:I == 3` · `this.token:Ljava/lang/String; != null`.

### Examples

```powershell
# stop once, only on the main thread, and wait
tools\ctl.ps1 bp com.example.app set com.example.app.Auth.login --once --main
tools\ctl.ps1 bp com.example.app wait --timeout 30

# look at frame 0 of the stopped thread, change local 2 and release it
tools\ctl.ps1 bp com.example.app frame 1 0
tools\ctl.ps1 bp com.example.app set-local 1 0 2 99
tools\ctl.ps1 bp com.example.app resume 1

# force the return of a stopped method
tools\ctl.ps1 bp com.example.app force-return 1 true

# only when arg0 == 21 (condition "arg0 == 21" in %XX)
tools\ctl.ps1 bp com.example.app set com.example.app.Auth.check --if arg0%20%3D%3D%2021

# automatic action: force return true every time it fires
tools\ctl.ps1 bp com.example.app set com.example.app.license.Checker.isPremium --action force-return:true

# list and clear
tools\ctl.ps1 bp com.example.app list
tools\ctl.ps1 bp com.example.app clear all
```

`list` returns `breakpoints` and `parked`; `wait` returns `{parked: …}` or `{parked:null, timedOut:true}`; `set` returns `{id, applied, …}`. (`%3D` is `=`; writing it literally in the argument is allowed, but it is best to encode the whole condition.)

### Notes and limits
- **Pre-arming**: `set` and `clear all` work **without a live session**. Each `set` is saved per app (max 64; same method+signature+line replaces) and travels in the startup file of every `app-launch`, translated to dex names with the mapping. Without a session, `set` returns `{id:null, applied:"relaunch"}`; with a session, `applied:"now"` (and it is saved too). With the cap reached: `Ya hay 64 puntos de parada guardados (el tope): quita uno con clear`. A breakpoint that cannot be resolved (several overloads without `--sig`, or without a mapping) does not travel and the session warns «Punto de parada X sin pre-armar».
- `clear <id>` removes only the live breakpoint; `clear all` also deletes the saved ones.
- A stopped thread is released on its own when its deadline expires; the hard cap is 5 min. `hold` renews the deadline; `wait` and `frame` also renew it.
- If the thread stops before the PC connects, the notice is repeated on connect: `list`/`wait` see it and `resume` releases it.
- `wait` without permission responds immediately with the permission error (it does not wait the 60 s).
- Related: `iv undo-all` resumes everything; `ivs` does the same by talking directly to the agent.

---

## `ctl rule` — Value rules

What it is for: leaves a **persistent** change on a method: it always returns a value without running, or it receives another value in one of its arguments.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 rule <pkg> return <Clase.método> <valor> [--sig s] [--if c] [--once]` · `rule <pkg> arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once]` · `rule <pkg> list` · `rule <pkg> clear <id>` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_rule`](../mcp/llamar-e-intervenir.md) (`kind=value`) |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| `return` | The method returns `<valor>` without running | `rule <pkg> return <Clase.método> <valor> [--sig s] [--if c] [--once]` |
| `arg` | Changes argument `n` to `<valor>` | `rule <pkg> arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once]` |
| `list` | Lists the value rules | `rule <pkg> list` |
| `clear` | Removes a rule | `rule <pkg> clear <id>` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<Clase.método>` | yes | — | Affected method (`A-Za-z0-9_.$`, ≤ 200, with a dot). | `com.example.app.Auth.login` |
| `<n>` | yes (`arg`) | — | Argument index from 0, not counting `this`: 0 to 254. | `0` |
| `<valor>` | yes | — | See "Values" at the top; always in `%XX` if it contains quotes or `#`. | `%22hola%22` |
| `--sig s` | no | — | JNI signature to choose an overload; in `%XX`. | `--sig %28I%29Z` |
| `--if c` | no | — | Condition (same grammar as in `bp`; "Conditions" section above); in `%XX`. The rule is only applied if it is met. | `--if arg1%20%21%3D%20null` |
| `--once` | no | off | The rule is applied only once. | `--once` |
| `<id>` | yes (`clear`) | — | Rule id: 1 to 65535 (given by `list` or by `return`/`arg`, which respond `{id}`). | `3` |

### Examples

```powershell
# the method always returns true
tools\ctl.ps1 rule com.example.app return com.example.app.license.Checker.isPremium true

# change argument 0, only once and if arg1 != null ("arg1 != null" in %XX)
tools\ctl.ps1 rule com.example.app arg com.example.app.net.ApiClient.request 0 %22https%3A%2F%2Fexample.com%2Fstaging%22 --if arg1%20%21%3D%20null --once

tools\ctl.ps1 rule com.example.app list
tools\ctl.ps1 rule com.example.app clear 3
```

### Notes and limits
- With the app recording, the rule is applied instantly; the method is resolved against the methods the session has already seen (with a mapping, by real name). Without a live session, the command fails asking for a session.
- To change a value in only **one** specific execution, prefer `bp` with `set-local` or `force-return`.
- `iv undo-all` or `iv status` see and remove everything; network rules have their own list (`net-rule`).

---

## `ctl iv` — Intervention status and permission

What it is for: check what is armed (rules, breakpoints, stopped threads), read the intervention log, undo everything, and turn the *Allow intervene* permission on or off from the PC.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 iv <pkg> status\|undo-all\|log […]\|allow on\|off` |
| **Permission** | None for `status`, `undo-all` and `log` (`undo-all` also works with the permission off) · `allow` is the gate itself |
| **MCP equivalent** | [`inspector_undo_all`](../mcp/primeros-pasos.md) and [`inspector_permission`](../mcp/primeros-pasos.md) |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| `status` | Current rules, breakpoints and stopped threads | `iv <pkg> status` |
| `undo-all` | Removes all rules and breakpoints and resumes the threads | `iv <pkg> undo-all` (returns `{undone:true}`) |
| `log` | Intervention log | `iv <pkg> log [--session id\|live] [--after seq] [--limit n]` |
| `allow` | Turns *Allow intervene* on or off | `iv <pkg> allow on\|off` (returns `{allowed, relaunch}`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `--session id\|live` | no | live session | Session whose log to read (numeric id > 0 or `live`). | `--session live` |
| `--after seq` | no | 0 | Only entries with a greater sequence (integer ≥ 0), for paging. | `--after 100` |
| `--limit n` | no | 200 | Entries to return: 1 to 1000. | `--limit 50` |
| `on\|off` | yes (`allow`) | — | State of the permission. | `on` |

### Examples

```powershell
tools\ctl.ps1 iv com.example.app allow on
tools\ctl.ps1 iv com.example.app status
tools\ctl.ps1 iv com.example.app log --limit 50
tools\ctl.ps1 iv com.example.app undo-all
tools\ctl.ps1 iv com.example.app allow off
```

### Notes and limits
- `allow` takes effect **instantly** from the PC, without confirming on the phone, and is recorded in the log with origin PC. `relaunch` in the response is `true` if, after turning it on, relaunching the app is still pending for the agent to pick up the permission.
- Do `undo-all` when finishing any test; it leaves the app clean (the saved pre-armed breakpoints are deleted with `bp clear all`).

---

## `ctl net-rule` — Fake network responses

What it is for: serves an invented HTTP response to the requests that match a method and a URL pattern. Useful to simulate a server that answers something else (premium account, different configuration).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 net-rule <pkg> <MÉTODO\|%2A> <patrón> [--status n] [--header K:%20V]… [--body t \| --body-file <ruta>] [--once]` · `net-rule <pkg> list` · `net-rule <pkg> clear <id>` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_rule`](../mcp/llamar-e-intervenir.md) (`kind=net`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<MÉTODO\|%2A>` | yes | — | HTTP method in uppercase (`GET`, `POST`…, up to 16 letters `A-Z`), or `%2A` (`*`) for any. | `GET` |
| `<patrón>` | yes | — | URL pattern, in `%XX`. Accepts `*`. If it contains `://`, the `*` in the authority (host) does not cross into the path; a trailing `*` after the authority (`https://*`) does take the path too. A URL longer than 8 KiB matches nothing. | `example.com%2Fconfig` |
| `--status n` | no | 200 | HTTP code: 100 to 599. | `--status 404` |
| `--header K:%20V` | no | — | `Name: value` header with the space encoded (the decoded header must contain `": "`). Repeat for several. | `--header Content-Type:%20application%2Fjson` |
| `--body t` | no | empty body | Body as text, in `%XX`. | `--body %7B%22premium%22%3Atrue%7D` |
| `--body-file <ruta>` | no | — | Body from a file **on the device**: from 1 byte to 1 MiB. Mutually exclusive with `--body`. | `--body-file /data/local/tmp/resp.json` |
| `--once` | no | off | The response is served only once. | `--once` |
| `list` | — | — | Lists the network rules (`netRules`). | `list` |
| `clear <id>` | — | — | Removes the rule (id 1 to 65535). | `clear 2` |

### How `--body-file` travels
The socket line is limited, so `InspectorCtl` (`netRule`) opens the file, checks that it exists (if not: `err no existe el archivo del cuerpo`, exit 1) and replaces `--body-file <ruta>` with `--body-len <bytes>`, sending the bytes after the line. Do not write `--body-len` by hand: it is internal (the parser does accept it, but expects the bytes after the line). The rest of the arguments pass through as is.

### Examples

```powershell
# GET to example.com/config responds with fixed JSON ({"premium":true} in %XX)
tools\ctl.ps1 net-rule com.example.app GET example.com%2Fconfig --status 200 --header Content-Type:%20application%2Fjson --body %7B%22premium%22%3Atrue%7D

# any method, body from a file on the device, only once
tools\ctl.ps1 net-rule com.example.app %2A https%3A%2F%2Fexample.com%2Fapi%2F%2A --body-file /data/local/tmp/resp.json --once

tools\ctl.ps1 net-rule com.example.app list
tools\ctl.ps1 net-rule com.example.app clear 2
```

### Notes and limits
- HTTP/2 is modified by forcing HTTP/1.1 on **new** connections; NIO connections cannot be modified. To choose the pattern, first look at which URLs go through with `net`.
- The pattern cannot exceed the agent's byte cap and the rule is stored with the intervention state: `iv undo-all` removes it.
- App-less variant (straight to the agent): the `net-rule` step of `ivs`, which takes a **complete** HTTP/1.1 response from a file.

---

## `ctl ivs` — Intervention steps straight to the agent

What it is for: runs a script of intervention steps (rules, breakpoints, waits, frame inspection) against the agent of a **pid**, over a single connection, without going through the Inspector app. Useful for reproducible tests.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 ivs <pid> --steps <archivo>` |
| **Permission** | *Allow intervene* (the agent's startup cfg must have `allow intervene`) |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pid>` | yes | — | Pid of the process with an agent (positive integer, from `modules <pkg> --procs`). It must exist in `/proc`. | `12345` |
| `--steps <archivo>` | yes | — | Steps file **on the device**. Exactly three arguments after `ivs`; any other form prints the `usage` (exit 2). | `--steps /data/local/tmp/iv.txt` |

No other clients: the agent serves only one. If the bubble or an Inspector session is connected, it fails with `err no se pudo conectar al agente de <pid> (@inspector.<pid>)…`. If the agent does not send HELLO within 10 s: `el agente no respondió (sin HELLO)`.

### File format
One step per line, fields separated by spaces; empty lines and those starting with `#` are ignored. Steps are numbered 1, 2, … in file order. Rules (and network rules) are numbered 1, 2, … in a shared counter; breakpoints have their own. `@k` = the parkId saved by the `wait-park` of step `k`; a literal numeric `<parkId>` and `all` are also valid.

Values (`<valor>`): `99`, `-3`, a long, `1.5`, `true`, `false`, `null`, `"texto"` (with `%XX` inside the quotes) or `#handle`. `key=value` options can go in any position after the step name; `if=<cond>` goes in `%XX`.

### Steps

| Step | Syntax | What it does |
|---|---|---|
| `rule-return` | `rule-return <clase> <método> <firma> <valor> [if=<cond>] [once]` | Return rule. |
| `rule-arg` | `rule-arg <clase> <método> <firma> <n> <valor> [if=<cond>] [once]` | Argument rule; `n` 0 to 255. |
| `rule-clear` | `rule-clear <id>` | Removes value rule `id`. |
| `net-rule` | `net-rule <MÉTODO\|*> <patrón> <archivo> [once]` | Fake response; `<archivo>` is the **complete** HTTP/1.1 response, on the device (must exist). The pattern goes as is, without `%XX`. |
| `net-rule-clear` | `net-rule-clear <id>` | Removes network rule `id`. |
| `bp` | `bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>]` | Breakpoint. `line` defaults to −1 (entry); `timeout` in **milliseconds**, 0 = default. |
| `bp-clear` | `bp-clear <id>` | Removes breakpoint `id`. |
| `wait-park` | `wait-park` | Waits up to 30 s for the next stopped thread and saves its parkId as `@k`. |
| `resume` | `resume @k\|all\|<parkId> [continue\|into\|over\|out]` | Resumes a thread (default mode `continue`). |
| `frame` | `frame @k [depth=<n>]` | Shows the local variables of frame `depth` (default 0). |
| `set-local` | `set-local @k slot=<n> [depth=<n>] <valor>` | Changes local `slot` of frame `depth` (default 0). |
| `clear-all` | `clear-all` | Removes everything armed. |
| `sleep` | `sleep <ms>` | Waits `ms` milliseconds, printing whatever arrives (intervention events). |

Here `<clase>`, `<método>` and `<firma>` are three separate fields (class with dots, method, JNI signature such as `(I)Z`), not `Clase.método`.

### Examples

File `/data/local/tmp/iv.txt` on the device:

```text
# hacer que isPremium devuelva true y parar en login
rule-return com.example.app.license.Checker isPremium ()Z true
bp com.example.app.Auth login (Ljava/lang/String;)Z once
wait-park
frame @3 depth=0
set-local @3 slot=2 99
resume @3
sleep 2000
clear-all
```

```powershell
tools\ctl.ps1 ivs 12345 --steps /data/local/tmp/iv.txt
```

Output: one `[iv] paso k: <línea>` line per step followed by what the agent responds (`[iv] status … req=k`, `[iv] parked park=… bp=…`, `[iv] frame …`, `[iv] resumed …`, `[iv] evento …`) and `[net] net.iv.read …` when a fake response is served.

### Notes and limits
- Each step waits for its response up to **30 s** (`sin respuesta en 30 s`); `wait-park` waits 30 s for the stop notice (`no llegó IV_PARKED en 30 s`).
- A malformed step prints `[iv] paso k inválido: <motivo>` and is skipped; the command exits with code 1 if any step failed or the agent closed the connection.
- `@k` is only valid if step `k` was a `wait-park` that did receive a stop (`el paso k no pausó ningún hilo`).
- `rule-arg` accepts `n` up to 255 (the regular CLI `rule` only up to 254).
- Similar to `mem` (direct steps for memory), but for intervention.
