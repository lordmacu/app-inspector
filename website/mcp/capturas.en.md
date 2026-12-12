# Captures: copy this, arguments and return value of a method

A capture stores a copy of `this`, the arguments and the return value every time the app calls a method. It is used to see what data goes in and out (a key, a body to sign, a token) without stopping the app. Everything is done with a single tool, `inspector_capture`, which has several actions.

Typical flow:

1. `inspector_capture` `set` on the method you are interested in (or the crypto preset, see below).
2. Use the app so that the method runs.
3. `inspector_capture` `list` to see the captures and `get` to open a complete one (with the caller stack).
4. For crypto: `ops` groups each operation and recomputes HMAC and digest. To compare calls: `diff`.

To capture the app's **startup**, use [inspector_launch](primeros-pasos.md) with `captures` or `preset` (see Capture from startup below).

## `inspector_capture` — Object captures of a method

What it is for: storing a copy of `this`, the arguments and the return value of a method every time it is called. It is useful for seeing what an obfuscated method returns, reconstructing a signature or an HMAC that the app computes in Java, or comparing several calls.

| | |
|---|---|
| **Permission** | None (it only observes; it does not require *Allow intervene* («Permitir intervenir» in the app)) |
| **In `--read-only`** | Only partly available: `list`, `get`, `ops` and `diff` work; `set` and `clear` give an error. The tool is not among the read-only ones (`readOnlyHint` is false). |
| **Restarts or alters the app** | A new method is armed instantly with the app live. A change to an already armed method, or `off`, is applied when the app is relaunched. It does not change the app's behavior: it only copies. |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `action` | `set` \| `list` \| `get` \| `ops` \| `clear` \| `diff` | yes | — | Action to run (see Actions below); each parameter below says which ones it applies to. | `"action": "set"` |
| `session` | `"live"` or integer > 0 | no | the live one, or the last saved | Session to read from (actions `list`, `get`, `ops` and `diff`; `set` and `clear` do not use it). Accepts a numeric id or `"live"`. | `"session": "live"` |
| `method` | string (1–200) | depends on action | — | `set`: `Class.method` (with the dot). `list`: filters by `Class.method`, only the method name (even 1 character) or the hook name of a row (`cap.Foo.m_ab12cd`, `capp.…`). `ops`: one or several `Class.method` separated by commas. `diff`: required. | `"method": "com.example.app.net.ApiClient.sign"` |
| `sig` | string (1–128) | no | — | `set`: JNI signature to disambiguate overloads. | `"sig": "(Ljava/lang/String;)[B"` |
| `depth` | integer 1–8 | no | 3 | `set`: depth of the copy of each object. | `"depth": 3` |
| `rate` | integer 1–1000 | no | no cap | `set`: maximum captures per second. | `"rate": 10` |
| `this` | boolean | no | true | `set`: `false` does not copy `this`. | `"this": false` |
| `args` | boolean | no | true | `set`: `false` does not copy the arguments. | `"args": false` |
| `ret` | boolean | no | true | `set`: `false` does not copy the return value. | `"ret": false` |
| `off` | boolean | no | false | `set`: `true` turns off capture for that method. | `"off": true` |
| `stack` | boolean | no | true | `set`: `false` does not record the Java stack of the callers. | `"stack": false` |
| `limit` | integer 1–200 | no | depends on action | `list`: max rows (1–200). `ops`: operations per page (1–50; if you pass nothing, 20 are requested). `diff`: calls to compare, 2–16 (default 8). | `"limit": 20` |
| `text` | string (1–128) | no | — | `list`: searches for this text inside the captures. | `"text": "Bearer"` |
| `before` | integer > 0 | no | — | `list` with `text`: paginates from newer to older; use the `next` from the previous response. | `"before": 120` |
| `after` | integer ≥ 0 | no | — | `list` without `text`, `ops` and `diff`: paginates forward with the previous `next`. | `"after": 57` |
| `id` | integer > 0 | depends on action | — | `get`: id of the capture (required). | `"id": 12` |
| `bytes` | boolean | no | false | `ops`: includes the `byte[]` in base64. | `"bytes": true` |
| `ids` | array of integers > 0 (2–32) | no | — | `diff`: explicit capture ids (max 32) instead of paginating. | `"ids": [12, 15, 19]` |
| `where` | object | no | — | `set` by predicate (without `method`): `{ returns \| declares, inApp: true }`. See Capture by predicate below. | `"where": { "returns": "[B", "inApp": true }` |
| `arm` | boolean | no | false | `set` by predicate: `true` arms the methods (max 64); without it, it is a dry run. | `"arm": true` |
| `from` | integer ≥ 0 | no | — | `set` by predicate (dry run): from class n. | `"from": 100` |
| `max` | integer 1–500 | no | — | `set` by predicate (dry run): max classes to examine. | `"max": 100` |

Inside `where`:

| Field | Type | Description | Example |
|---|---|---|---|
| `returns` | string (≤200) | JNI descriptor of the return type, e.g. `"[B"` or `"Ljava/lang/String;"`. | `"returns": "[B"` |
| `declares` | string (≤128) | Exact method name, without class (e.g. `"mkSumStrings"`): all the app classes that declare it. Only letters, digits, `_` and `$`. | `"declares": "sign"` |
| `inApp` | boolean | Required and must be `true`. | `"inApp": true` |

`where` carries exactly one of `returns` or `declares`.

### Actions

| Action | Purpose | Parameters used |
|---|---|---|
| `set` | Configures the capture of a method (replaces that method's configuration). | `method`, `sig`, `depth`, `this`, `args`, `ret`, `rate`, `off`, `stack`; or by predicate: `where`, `arm`, `from`, `max`, `stack` |
| `list` | Lists the saved captures. | `session`, `method`, `limit`, `text`, `before`, `after` |
| `get` | Opens a complete capture, with its stack. | `id` (required), `session` |
| `ops` | Groups cryptographic operations by instance. | `session`, `method`, `after`, `limit`, `bytes` |
| `clear` | Empties all the saved captures. | only `pkg` |
| `diff` | Compares several calls of the same method. | `method` (required), `session`, `after`, `limit`, `ids` |

#### `set`

Configures a method with `method` = `Class.method`. If there are overloads, pass `sig`. `depth`, `this`, `args`, `ret`, `rate` and `stack` fine-tune what is copied. `off: true` turns off capture for that method. It also works on framework classes (`java.*`, `android.*`).

A **new** method is armed instantly if the app is live. A configuration change (or `off`) of an already armed method is applied on relaunch; the response indicates it with `applied: "relaunch"`.

#### `list`

Returns the captures (id, method, phase and summary). Without `text`, it paginates forward: pass the response's `next` as `after`. With `text`, it searches inside the captures and goes from newest to oldest: pass the `next` as `before`. `before` is only valid with `text`, and `text` cannot be combined with `after`. If the `method` filter matches nothing, it returns 0 rows.

#### `get`

Returns a complete capture, with `stack`: the 16 callers as `Class.method(signature):line` (with real names if there is a mapping). Frame 0 is whoever called the method. A `byte[]` in the copy comes out **whole** in base64 with `{bytes, len, totalLen, truncated}`, without the 32 B truncation of the list. The agent caps each `byte[]` at 16 KiB; `totalLen` gives the real size.

#### `ops`

For crypto. Instead of N `get` calls, it groups each operation (`init`, `update`…, `doFinal`) by instance into a record `{ id, class, hashHex, tid, algorithm, open, steps, input, output, key, recomputed }`. A `byte[]` comes out as `{len, sha256, head}`; with `bytes: true` the base64 is added.

`recomputed` is `match`, `mismatch` or `n/a`: the PC recomputes the HMAC or digest with the captured key and input. It is `n/a` if the operation is open or partial, is truncated or the algorithm is not standard. First arm `Mac.init`/`update`/`doFinal` or `MessageDigest.digest` with `depth` 2 (or use the crypto preset below).

#### `clear`

Empties **all** the saved captures, including the predicate ones. Live hooks remain active until relaunch. The response includes `applied: "relaunch"`.

#### `diff`

Read-only. Compares N calls that the app itself made to `method` (it pairs entry and return by thread). It returns a table `{entryId, returnId, args, ret}` with `{type, len, view, sha8}`, the constant and variable columns, the common prefix and suffix of the return value, and `matches` with the hypotheses that hold in all the calls (hex or base64 of md5/sha1/sha256/sha512 of an argument or of the concatenation; HMAC-sha1/256 with another argument as the key). If nothing matches, it carries a `hint`. It does not derive signatures with a secret key that is not among the arguments.

### Crypto preset

The MCP ships a preset called `crypto` (it only exists in `inspector_launch`, parameter `preset`). It arms these 13 methods in one go, all with `depth` 2:

- `javax.crypto.Cipher`: `init`, `update`, `doFinal`
- `javax.crypto.Mac`: `init`, `update`, `doFinal`
- `java.security.MessageDigest`: `update`, `digest`
- `java.security.Signature`: `initSign`, `initVerify`, `update`, `sign`, `verify`

`depth` 2 reaches `SecretKeySpec.key` and `(GCM|Iv)ParameterSpec.iv` inside the `init` argument. `this` gives the algorithm and `ret` the output. The stack (on by default) gives the caller. Then you read the result with `inspector_capture` `ops`, which groups the operations and recomputes HMAC and digest. GCM and asymmetric operations come out with key and plaintext, but with `recomputed: "n/a"`.

### Capture from startup

`inspector_capture` `set` on a saved method is left armed for the next startup, but to arm **and relaunch in one step** use `inspector_launch`:

- `captures`: array of 1 to 16 objects `{ method, sig?, depth?, this?, args?, ret?, rate? }`, each equivalent to a `set`.
- `preset: "crypto"`: adds the 13 methods above. It combines with `captures`.
- `resetCaptures: true`: first empties all the saved captures.

With `captures` or `preset` the launch waits by default for the app to be ready (`wait`). It is not available in `--read-only`. It returns `{steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}` and stops at the first error without relaunching.

### Capture by predicate

In obfuscated code you do not know the method name. With `where` you hook all the app methods that meet a criterion:

1. `set` with `where` and without `arm`: dry run. It only lists `{matched, methods:[{class,method,sig}]}` and hooks nothing. Paginate with `from` and `max`.
2. Review the list and repeat with `arm: true`. It returns `{matched, armed, applied}`.

`arm` walks all the class pages (it ignores `from` and `max`) and is **rejected without arming anything** if there are more than 64 methods: narrow it down with another return type. Arming a predicate set **replaces** the previous one (the response carries `replaced`). It requires a live session and is mutually exclusive with `method`. `where.declares` arms that name in all the classes that declare it (exact signature, up to 64); native methods are not armed by breakpoint and are counted in `nativeSkipped` (use [native_hook](hooks-nativos.md)).

### Examples

**Capture a method and read it:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "depth": 3 }
```

Now use the app and list:

```json
{ "pkg": "com.example.app", "action": "list", "method": "com.example.app.net.ApiClient.sign", "limit": 10 }
```

You get the captures with their id. If there are more, pass the response's `next` as `after`.

**Open a complete capture with its stack:**

```json
{ "pkg": "com.example.app", "action": "get", "id": 12 }
```

Look at `stack` to know who called, and at the copies of `this`, arguments and return value.

**Search for a value inside the captures (and paginate backwards):**

```json
{ "pkg": "com.example.app", "action": "list", "text": "Bearer", "limit": 20 }
```

For the next page, repeat with `"before"` equal to the `next` received.

**Capture only the return value, with a rate cap:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "this": false, "args": false, "rate": 10, "stack": false }
```

**Arm by predicate (first a dry run, then arm):**

```json
{ "pkg": "com.example.app", "action": "set", "where": { "returns": "[B", "inApp": true } }
```

```json
{ "pkg": "com.example.app", "action": "set", "where": { "returns": "[B", "inApp": true }, "arm": true }
```

The first lists the candidates; the second arms them if there are 64 or fewer.

**Crypto from startup with the preset, and read the operations:**

```json
{ "pkg": "com.example.app", "preset": "crypto" }
```

This is a call to `inspector_launch`. Afterwards:

```json
{ "pkg": "com.example.app", "action": "ops", "method": "javax.crypto.Mac.doFinal", "limit": 5 }
```

Each record carries algorithm, key, input, output and `recomputed`.

**Compare calls to discover how it is signed:**

```json
{ "pkg": "com.example.app", "action": "diff", "method": "com.example.app.net.ApiClient.sign", "limit": 8 }
```

Look at `matches`: if a hypothesis holds in all the calls, that is the formula.

**Turn off a method and clear everything:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.net.ApiClient.sign", "off": true }
```

```json
{ "pkg": "com.example.app", "action": "clear" }
```

### Notes and limits

- `set` requires `method` with a dot (`Class.method`). If the class is wrong (R8 repeats short names), the response carries `candidates:[{class,sig}]` and a `hint` with the `where.declares` form.
- `list` with `before` without `text`, or with `text` and `after` at once, gives an error. `limit` of `list` is at most 200.
- `diff` requires `limit` between 2 and 16; `ids` accepts 2 to 32.
- `ops` paginates with `after` (= `next`). If a page does not fit in ~24 KB, repeat with half the `limit` and keep the cursor. An operation that does not fit comes out marked, with its steps trimmed.
- Responses are truncated to ~24 KB (`truncated: true`). A predicate capture may turn itself off if the method is very hot.
- To see which text appears in captures, trace, heap and state at once, use `inspector_find_value` (see [traza-y-estado.md](traza-y-estado.md)).
- A capture may contain secrets (keys, tokens). Take it only from your own or authorized apps.
- To read a capture inside a call with side effects, see `observe` in [llamar-e-intervenir.md](llamar-e-intervenir.md).
