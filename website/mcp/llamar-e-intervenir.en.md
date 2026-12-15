# Calling methods and intervening: call, breakpoints and rules

This group of tools **acts** on the app instead of just watching it: it runs methods inside its process, stops threads to inspect or change variables, and forces return values, arguments or network responses.

| Tool | Permission required |
|---|---|
| `inspector_call` | *Allow call* («Permitir llamar» in the app) |
| `inspector_breakpoint` | *Allow intervene* («Permitir intervenir» in the app) |
| `inspector_rule` | *Allow intervene* |

Both gates are **off** by default in every app. Turn them on with `inspector_permission` (see [primeros-pasos.md](primeros-pasos.md)); without permission, the tool responds `isError`. Everything you do here is recorded in the app's intervention log (`iv log`).

All three tools are marked as destructive and **do not exist** with `--read-only`. When you finish, `inspector_undo_all` removes all rules and breakpoints and resumes the stopped threads (also [primeros-pasos.md](primeros-pasos.md)).

Typical flow:

1. `inspector_call` to try a method and see what it returns.
2. `inspector_breakpoint` `set` → `wait` → `frame` → `set-local` / `force-return` → `resume` to investigate or alter a specific execution.
3. `inspector_rule` to leave a permanent change (value or network response) in place while you test.
4. `inspector_undo_all` to clean up.

The **conditions** (`condition`) of `inspector_breakpoint` and `inspector_rule` follow the same grammar; it is explained in Conditions (`condition`) at the end of the page.

---

## `inspector_call` — Call a method

What it is for: runs an app method inside its process and returns its result. Use it as an "oracle": try a hash, signature or configuration function with your own arguments, without touching the APK.

| | |
|---|---|
| **Permission** | *Allow call* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it **runs** app code (it may have side effects) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `method` | string (≥ 1 char.) | yes | — | `Class.method`, with the full class name. | `"method": "com.example.app.util.Hash.sha256Hex"` |
| `args` | JSON array | no | `[]` | Arguments. Max. 3500 characters when serialized. Live object: `{"ref":"#n"}` or `{"ref":"Clase@hash"}`. Literal arrays: `{"bytes":"<base64>"}` or `{"hex":"…"}` → `byte[]`; `{"ints":[…]}` → `int[]`; `{"longs":[…]}` → `long[]`; `{"strings":[…]}` → `String[]`. | `"args": ["hola", {"hex": "68656c6c6f"}]` |
| `on` | string | no | — | Instance on which to call a **non-static** method: `#n` (handle) or `Clase@hash`. | `"on": "#12"` |
| `onNew` | boolean | no | — | Creates a temporary instance with the no-argument constructor and calls the method on it. Alternative to `on`; it cannot be combined with it. | `"onNew": true` |
| `construct` | boolean | no | — | Instantiates the class by calling its `<init>`: `method` = full class name, `sig` = constructor descriptor (e.g. `()V`), `args` = constructor args. Returns the new instance's handle (with `pin: true` it stays pinned for reuse). | `"construct": true` |
| `onMain` | boolean | no | — | Runs the call on the main thread. | `"onMain": true` |
| `timeoutSeconds` | integer 1–60 | no | 5 (the agent's) | Maximum time for the call. | `"timeoutSeconds": 10` |
| `sig` | string (≤ 600 chars.) | no | — | JNI signature to choose an overload, e.g. `([BII)[B`. If there are several overloads and you don't give it, the error lists the candidates. | `"sig": "([BII)[B"` |
| `observe` | boolean | no | — | Fires the armed captures **inside** the call (never breakpoints or rules). The response adds `captures` (≤ 50: `id`, `method`, `phase`, `summary`), `ops` (grouped as in `inspector_capture`), `filtered` (only those from the call's thread) and `capturesComplete`. Arm them first with `inspector_capture` `set` ([capturas.md](capturas.md)). | `"observe": true` |
| `pin` | boolean | no | — | Pins the returned object (its handle) so the GC does not collect it between calls. Released with `inspector_pin` `unpin` ([heap-java.md](heap-java.md)). | `"pin": true` |

The response is `{status, value, handle, exception, ms}`.

### Examples

**Static method with simple arguments:**

```json
{ "pkg": "com.example.app", "method": "com.example.app.util.Hash.sha256Hex", "args": ["hola"], "timeoutSeconds": 10 }
```

Look at `value` (what it returned) and `exception` (if the method threw something).

**Instance method on a live object, choosing an overload and passing bytes:**

```json
{
  "pkg": "com.example.app",
  "method": "com.example.app.crypto.Cipher.encrypt",
  "on": "#12",
  "sig": "([BII)[B",
  "args": [{ "hex": "68656c6c6f" }, 0, 5]
}
```

`#12` comes from `inspector_heap_find` or `inspector_get` ([heap-java.md](heap-java.md)).

**New instance (`onNew`) and pinned returned object:**

```json
{ "pkg": "com.example.app", "method": "com.example.app.net.ApiClient.buildHeaders", "onNew": true, "pin": true }
```

The class needs an accessible no-argument constructor. With `pin`, the returned `handle` survives the GC so you can use it later as `on` or as `{"ref":"#n"}`.

### Notes and limits

- In `args`, the text `"#12"` or `"Clase@hash"` is a **String**. To pass a live object use `{"ref":"#12"}`.
- Literal arrays must match the parameter's signature; otherwise the error says so.
- `onNew`: if the class has no no-argument constructor (or it fails), the call gives a semantic error.
- With `pin`, if it cannot be pinned (limit of 256 pins) the call still runs and the response carries `note`.
- If the method is static, you need neither `on` nor `onNew`.
- If the call exceeds `timeoutSeconds`, raise the value (max. 60) or use `onMain` only if the method requires it.
- Responses are truncated to ~24 KB (`truncated:true`).
- Related: `inspector_methods` to see signatures ([heap-java.md](heap-java.md)), `inspector_capture` ([capturas.md](capturas.md)) to use with `observe`.

---

## `inspector_breakpoint` — Breakpoints

What it is for: stops app threads at a method (or line) to inspect their variables, change a local or argument, force the return value or continue step by step. It can also apply an automatic action without pausing.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it **pauses threads** and can change variables and returns |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | enum | yes | — | `set`, `clear`, `list`, `wait`, `resume`, `hold`, `frame`, `set-local`, `force-return`. See the Actions table. | `"action": "set"` |
| `method` | string | `set` | — | `Class.method` where to put the breakpoint. | `"method": "com.example.app.auth.Session.login"` |
| `sig` | string | no | — | JNI signature to disambiguate overloads (`set`). | `"sig": "(Ljava/lang/String;Ljava/lang/String;)V"` |
| `line` | integer ≥ 1 | no | method entry | Line to stop at (`set`). Without it, it stops at the method entry. | `"line": 42` |
| `once` | boolean | no | — | `set`: the breakpoint disappears the first time it fires. | `"once": true` |
| `main` | boolean | no | — | `set`: fires only on the main thread. | `"main": true` |
| `timeoutSeconds` | integer 1–60 | no | — | `set`: deadline (in seconds) after which a stopped thread resumes on its own; it counts from when the thread stops, not from the `set`. `wait`: how long to wait for some thread to stop (default 60). | `"timeoutSeconds": 30` |
| `condition` | string | no | — | `set`: a comparison `<source> (==\|!=) <literal>`; it stops only if it holds. See Conditions (`condition`) at the end of the page. | `"condition": "arg0 == \"user@example.com\""` |
| `bpAction` | string | no | — | `set`: automatic action when it fires, **without pausing**: `set-local:<slot>:<value>` or `force-return:<value>`. Value = `99`, `true`, `false`, `null`, `"text"` or `#handle`. | `"bpAction": "force-return:true"` |
| `all` | boolean | no | — | `clear`: with `true` it removes all breakpoints (including the pre-armed ones). | `"all": true` |
| `id` | integer 1–65535 | `clear` (if no `all`) | — | `clear`: id of the breakpoint to remove. | `"id": 3` |
| `parkId` | integer > 0 or `"all"` | depends on action | — | Id of the stopped thread (given by `wait` or `list`). Used by `resume`, `hold`, `frame`, `set-local`, `force-return`. `"all"` is valid in `resume` and `hold`. | `"parkId": 1` |
| `step` | `over` \| `into` \| `out` | no | — | `resume`: continues stepping over, into or out. Without it, it simply continues. | `"step": "over"` |
| `depth` | integer 0–255 | `frame` | `0` in `set-local` | Stack frame: 0 = the most recent. | `"depth": 0` |
| `slot` | integer 0–65535 | `set-local` | — | Slot of the local variable or argument to change. | `"slot": 2` |
| `value` | string | `set-local`, `force-return` | — | New value: `99`, `true`, `false`, `null`, `"text"` or `#handle` (the same format as `inspector_rule`). | `"value": "\"otra-clave\""` |

### Actions

| Action | What for | Parameters |
|---|---|---|
| `set` | Creates a breakpoint. | `method` (required), `sig`, `line`, `once`, `main`, `timeoutSeconds`, `condition`, `bpAction` |
| `list` | Lists the breakpoints and the stopped threads. | — |
| `clear` | Removes one breakpoint or all of them. | `id`, or `all:true` |
| `wait` | Waits for a thread to stop. | `timeoutSeconds` (default 60) |
| `resume` | Resumes a stopped thread (or all of them). | `parkId` (required; or `"all"`), `step` |
| `hold` | Renews the deadline of a stopped thread without resuming it. | `parkId` (required; or `"all"`) |
| `frame` | Reads the variables of a stack frame of a stopped thread. | `parkId`, `depth` (both required) |
| `set-local` | Changes a local or argument of the stopped frame. | `parkId`, `slot`, `value` (required); `depth` |
| `force-return` | Forces frame 0 to return `value` and resumes the thread. | `parkId`, `value` (required) |

An action that lacks a required parameter responds with a usage error that names the parameter (e.g. `bp set-local necesita slot`).

### Examples

**Set a one-shot breakpoint on the main thread:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "once": true, "main": true, "timeoutSeconds": 30 }
```

Returns the breakpoint `id`. Without a live session it is left pre-armed (`applied:"relaunch"`, `id:null`) and is armed on the next `inspector_launch`.

**With a condition, to stop only for a specific user:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "condition": "arg0 == \"user@example.com\"" }
```

**Automatic action without pausing (force the return `true`):**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.license.Checker.isValid", "bpAction": "force-return:true" }
```

**Full session: stop, inspect, change and continue.**

1. Arm the breakpoint on a method with `login(String user, String pass)`:

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "once": true, "timeoutSeconds": 60 }
```

2. Trigger the action in the app (for example with `inspector_tap`) and wait for the stop:

```json
{ "pkg": "com.example.app", "action": "wait", "timeoutSeconds": 30 }
```

The response carries the `parkId` of the stopped thread.

3. See the variables of frame 0 (replace `1` with the real `parkId`):

```json
{ "pkg": "com.example.app", "action": "frame", "parkId": 1, "depth": 0 }
```

4. Change the local in slot 2 to another text:

```json
{ "pkg": "com.example.app", "action": "set-local", "parkId": 1, "slot": 2, "value": "\"otra-clave\"" }
```

5. Continue:

```json
{ "pkg": "com.example.app", "action": "resume", "parkId": 1 }
```

**Force the return of a stopped method:**

```json
{ "pkg": "com.example.app", "action": "force-return", "parkId": 1, "value": "true" }
```

### Notes and limits

- **Deadlines:** if you do nothing, the stopped thread resumes on its own when the deadline runs out. `wait`, `frame` and `hold` renew it; the hard cap is 5 minutes from the stop.
- `once` makes the breakpoint disappear when it fires.
- **Pre-arming:** a `set` without a live session is saved and armed on every `inspector_launch` until you delete it (`clear` with `all:true`). The mechanism is detailed in the [CLI reference (`bp`)](../cli/index.md).
- With `line`, `argN` in `condition` reads the register as it is at that line; for reliable conditions, stop at the entry.
- Pausing the main thread freezes the app's UI: use short deadlines and `once`.
- See variables without pausing with [inspector_capture](capturas.md) or [inspector_state](traza-y-estado.md); `inspector_undo_all` resumes everything ([primeros-pasos.md](primeros-pasos.md)).

---

## `inspector_rule` — Value and network rules

What it is for: leaves a **persistent** change in place until you remove it: make a method return a fixed value, change one of its arguments, or serve a fake HTTP response for requests that match a pattern. Useful to simulate a premium account, an active flag or a server that answers something else.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it changes the app's behavior until `inspector_undo_all` |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `kind` | `value` \| `net` | yes | — | Rule type: value (method) or network. | `"kind": "value"` |
| `action` | `add` \| `clear` \| `list` | yes | — | Create, remove by `id` or list. | `"action": "add"` |
| `valueKind` | `return` \| `arg` | `kind=value`, `add` | — | `return`: the method returns `value` without running. `arg`: argument `argIndex` is replaced by `value`. | `"valueKind": "return"` |
| `method` | string | `kind=value`, `add` | — | Affected `Class.method`. | `"method": "com.example.app.license.Checker.isPremium"` |
| `argIndex` | integer 0–255 | `valueKind=arg` | — | Argument index (from 0, not counting `this`). | `"argIndex": 0` |
| `value` | string | `kind=value`, `add` | — | `99`, `1.5`, `true`, `false`, `null`, `"text"` or `#handle`. | `"value": "true"` |
| `sig` | string | no | — | JNI signature to choose an overload (`kind=value`). | `"sig": "()Z"` |
| `condition` | string | no | — | A comparison `<source> (==\|!=) <literal>`; the rule applies only if it holds. See Conditions (`condition`) at the end of the page. | `"condition": "arg1 != null"` |
| `once` | boolean | no | — | The rule applies only once. | `"once": true` |
| `id` | integer 1–65534 | `clear` | — | Id of the rule to remove (given by `list` or the `add`). | `"id": 3` |
| `httpMethod` | string | `kind=net`, `add` | — | HTTP method in uppercase (`GET`, `POST`…) or `*` for any. | `"httpMethod": "GET"` |
| `pattern` | string | `kind=net`, `add` | — | URL pattern to intercept. | `"pattern": "example.com/config"` |
| `status` | integer 100–599 | no | 200 | HTTP code of the fake response. | `"status": 200` |
| `headers` | array of strings | no | — | Response headers, each one `"Name: value"`. | `"headers": ["Content-Type: application/json"]` |
| `body` | string | `kind=net`, `add` | — | Response body. Empty string = no body. Long bodies travel separately; you don't have to do anything. | `"body": "{\"premium\":true}"` |

### Actions

| `kind` + `action` | What for | Parameters it uses |
|---|---|---|
| `value` + `add` | Forces a return or an argument. | `valueKind`, `method`, `value`, `argIndex` (if `arg`), `sig`, `condition`, `once` |
| `net` + `add` | Fake network response. | `httpMethod`, `pattern`, `body`, `status`, `headers`, `once` |
| `value`/`net` + `list` | Lists the rules of that kind. | — |
| `value`/`net` + `clear` | Removes a rule. | `id` |

### Examples

**Make a method always return `true`:**

```json
{ "pkg": "com.example.app", "kind": "value", "action": "add", "valueKind": "return", "method": "com.example.app.license.Checker.isPremium", "value": "true" }
```

**Change argument 0 only when a condition holds, once:**

```json
{
  "pkg": "com.example.app",
  "kind": "value",
  "action": "add",
  "valueKind": "arg",
  "method": "com.example.app.net.ApiClient.request",
  "argIndex": 0,
  "value": "\"https://example.com/staging\"",
  "condition": "arg1 != null",
  "once": true
}
```

**Fake network response:**

```json
{
  "pkg": "com.example.app",
  "kind": "net",
  "action": "add",
  "httpMethod": "GET",
  "pattern": "example.com/config",
  "status": 200,
  "headers": ["Content-Type: application/json"],
  "body": "{\"premium\":true}"
}
```

**List and remove:**

```json
{ "pkg": "com.example.app", "kind": "net", "action": "list" }
```

```json
{ "pkg": "com.example.app", "kind": "net", "action": "clear", "id": 3 }
```

### Notes and limits

- `value` and `net` rules have separate lists: `list` and `clear` act on the given `kind`.
- Network rules: HTTP/2 is modified by forcing HTTP/1.1 on **new** connections; NIO connections cannot be modified. To see which requests go through and choose the `pattern`, use `inspector_network` ([red.md](red.md)).
- If a required parameter is missing, the response is a usage error that names it (e.g. `rule value add necesita method`).
- A rule stays active until `clear` or `inspector_undo_all` ([primeros-pasos.md](primeros-pasos.md)); if you want a single-use change, set `once:true`.
- To change a value only in one specific execution, better use `inspector_breakpoint` with `set-local` or `force-return`.

---

## `inspector_intervention` — Intervention status and log

What it is for: query which interventions an app has (status) and the log of what was changed, when and from where (PC or phone). It only reads; to remove what is active use `inspector_undo_all` and for permissions `inspector_permission` ([primeros-pasos.md](primeros-pasos.md)).

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | `"status"` \| `"log"` | yes | — | `status`: current intervention status; `log`: intervention log. | `"action": "log"` |
| `session` | numeric id or `"live"` | no | the live one or the last saved | `log` only: session to read the log from. | `"session": "live"` |
| `after` | integer ≥ 0 | no | 0 | `log` only: returns the entries with a later `seq` (paginate with the response's `next`). | `"after": 120` |
| `limit` | integer 1..1000 | no | 200 | `log` only: entries per page. | `"limit": 50` |

### Examples

**See the status:**

```json
{ "pkg": "com.example.app", "action": "status" }
```

**Read the log page by page:**

```json
{ "pkg": "com.example.app", "action": "log", "limit": 50, "after": 120 }
```

### Notes and limits

- `session`, `after` and `limit` are only used with `action:"log"`.
- The rules, breakpoints and permissions you change with `inspector_rule` and `inspector_breakpoint` are recorded in this log.

---

## Conditions (`condition`)

`inspector_breakpoint` (`set`) and `inspector_rule` (`kind=value`) accept a condition: **a single comparison**, evaluated on every fire before stopping or applying the rule. If it does not hold, the fire is ignored. It goes **unencoded**; the MCP encodes it on its own.

```
<source> (==|!=) <literal>
```

- **Source:** `argN` (parameter N from 0, not counting `this`) · `argN.field:Descriptor` · `this.field:Descriptor` (1 to 3 hops; `this` is not valid in static methods). The field's JNI descriptor is mandatory: `:I`, `:J`, `:Z`, `:Ljava/lang/String;`…
- **Literal:** integer · `true` · `false` · `null` · `"text"`.
- **Unreadable = does not hold**, even with `!=` (hop over `null`, nonexistent field, types that can't be compared).
- There is no `&&`, `||`, `<`, `>`, decimals or hexadecimal.
- In apps with R8, use the field's **obfuscated** name (the one in the dex).

Examples: `arg0 == 21`, `arg1 != null`, `arg0 == "user@example.com"`, `this.token:Ljava/lang/String; != null`, `this.mState:I == 3`. The full grammar is in the [CLI reference](../cli/index.md).
