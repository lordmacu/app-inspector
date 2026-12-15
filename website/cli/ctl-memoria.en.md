# ctl: Java heap, captures and direct memory

`tools\ctl.ps1` commands to inspect the app's VM heap (histogram, instances, objects, retainers, statics, text), save copies of a method's objects (captures), list classes, record allocations, search for dex files in memory and run a series of direct queries against the agent (`mem --steps`).

Concepts and the handle model: [Java heap in the MCP](../mcp/heap-java.md) and [captures](../mcp/capturas.md). Native memory (`modules`, `native-read`, `native-find`…) is covered in [ctl-nativo](ctl-nativo.md).

Common rules:

- They all forward the line to the Inspector app and require a **live session** of an enabled app launched with the agent. A command holds a connection for up to 90 s (`alloc` adds its own duration). Fine-grained validation (ranges, flags) is done by the server: an unknown, repeated or valueless flag returns an error.
- These commands only observe: they require neither *Allow call* nor *Allow intervene* («Permitir llamar» / «Permitir intervenir» in the app) (`capture` copies data, it does not change the app).
- An unpinned handle can stop existing after a GC (`El objeto ya no existe (GC)`); pin it with `pin`.
- Free text (the `heap-text` pattern, `--sig` and `--text` of `capture`/`captures`) is encoded by `tools\ctl.ps1` as `%XX` (UTF-8) before sending; you type the plain text. Array classes (`[I`, `[Ljava/lang/String;`) are also encoded automatically in `heap`, `statics` and `object`.

---

## `ctl heap-histo` — Heap histogram

What it is for: seeing which classes have the most objects and bytes in the heap.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 heap-histo <pkg> [--top n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"histo"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--top n` | no | 100 | How many classes to return. Range 1 to 5000. | `--top 20` |

### Examples

```powershell
tools\ctl.ps1 heap-histo com.example.app --top 20
```

Returns the list of classes with their object and byte counts. Useful for finding the obfuscated class that grows the most, and then following it with `heap`.

### Notes and limits
- It briefly pauses the heap walk; the response includes the pause.
- Related: `heap`, `alloc`.

---

## `ctl heap` — Instances of a class

What it is for: listing the live instances of a class, with a handle and a summary of each one.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 heap <pkg> <Class> [--max n] [--sub]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_heap_find`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Clase>` | yes | — | Full name, e.g. `com.example.app.net.ApiClient`. Arrays: `[I`, `[Ljava/lang/String;`. | `com.example.app.net.ApiClient` |
| `--max n` | no | 200 | Maximum number of instances. Range 1 to 1000. | `--max 10` |
| `--sub` | no | off | Also include subclasses. | `--sub` |

### Examples

```powershell
tools\ctl.ps1 heap com.example.app com.example.app.net.ApiClient --max 10
```

Each instance comes with its numeric handle; use it in `object`, `referrers` or `pin`.

### Notes and limits
- If you don't know the name (obfuscated class), look it up with `classes` or `heap-histo`.

---

## `ctl object` — Open an object

What it is for: viewing the fields of an object (or the elements of an array) by handle or by `Class@hash`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 object <pkg> <handle\|Clase@hash> [--field i] [--from n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_object`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<handle\|Clase@hash>` | yes | — | A numeric handle (> 0), or the class followed by `@` and the hash in hexadecimal (1 to 8 digits). | `42` or `com.example.app.net.ApiClient@1a2b3c` |
| `--field i` | no | — | Opens field number `i` (integer >= 0): the object it holds. | `--field 3` |
| `--from n` | no | 0 | Starting from field or element `n` (pagination for arrays and long lists). Integer >= 0. | `--from 20` |

### Examples

```powershell
tools\ctl.ps1 object com.example.app 42
tools\ctl.ps1 object com.example.app 42 --field 3
tools\ctl.ps1 object com.example.app com.example.app.net.ApiClient@1a2b3c
```

### Notes and limits
- To read a large value (`String`, `byte[]`) without the 8 KB cut, there is `read`, but only in the Node CLI (`inspector read`): see [node](node.md).
- An unpinned handle can expire after a GC.

---

## `ctl referrers` — Who retains an object

What it is for: listing the objects or roots that keep an object alive (useful for finding out who holds a token or a session).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 referrers <pkg> <handle>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_state`](../mcp/traza-y-estado.md) with `action:"owner"` (who retains an object) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<handle>` | yes | — | Numeric handle (> 0). It does not accept `Class@hash`. It takes no further options. | `42` |

### Examples

```powershell
tools\ctl.ps1 referrers com.example.app 42
```

### Notes and limits
- In `mem --steps` the equivalent is the `refs` step.

---

## `ctl pin` — Pin a handle

What it is for: preventing the GC from collecting an object between one query and the next. The agent keeps a global reference; it does not change the app.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 pin <pkg> <handle>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pin`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<handle>` | yes | — | Numeric handle (> 0). | `12` |

### Examples

```powershell
tools\ctl.ps1 pin com.example.app 12
```

### Notes and limits
- Cap of **256 pinned handles per app**; going over it returns a clear error (release some with `unpin`).
- Pinning an already pinned handle does nothing. A class is not pinned (it is not collected while the app uses it).
- Pinned handles are cleared when the client session closes or with `unpin <pkg> all`.
- `call … --pin` (see [ctl-intervenir](ctl-intervenir.md)) pins the returned object as it is returned.

---

## `ctl unpin` — Release a pinned handle

What it is for: releasing a handle pinned with `pin` (or with `call --pin`), or all of them at once.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 unpin <pkg> <handle\|all>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pin`](../mcp/heap-java.md) with the `unpin` action |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<handle\|all>` | yes | — | A numeric handle (> 0) or the word `all` to release them all. | `12` or `all` |

### Examples

```powershell
tools\ctl.ps1 unpin com.example.app 12
tools\ctl.ps1 unpin com.example.app all
```

---

## `ctl statics` — Static fields of a class

What it is for: viewing the `static` fields of a class (singletons, configuration, keys stored in statics).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 statics <pkg> <Class> [--field i]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"statics"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Clase>` | yes | — | Full class name. | `com.example.app.Config` |
| `--field i` | no | — | Opens static field number `i` (integer >= 0). | `--field 2` |

### Examples

```powershell
tools\ctl.ps1 statics com.example.app com.example.app.Config
```

### Notes and limits
- A class that is not yet initialized is reported as such (no values).

---

## `ctl heap-text` — Search for text in the heap

What it is for: searching for a text (or some bytes) inside the `String`, `char[]` and `byte[]` objects of the heap. It is how you find out which object holds a value you saw on screen or on the network.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 heap-text <pkg> <text> [--ci] [--hex] [--in s,c,b] [--max n] [--after n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_find_value`](../mcp/traza-y-estado.md) with `where: heap` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<texto>` | yes | — | Text to search for, up to 128 characters (no empty text or control characters). `ctl.ps1` encodes it as `%XX`. | `"token"` |
| `--ci` | no | off | Ignores upper/lower case. | `--ci` |
| `--hex` | no | off | The pattern is bytes in hexadecimal (`0-9a-f` pairs, 1 to 256 bytes; spaces are ignored). | `--hex` |
| `--in s,c,b` | no | `s,c,b` | Where to search: `s` = `String`, `c` = `char[]`, `b` = `byte[]`; they can be combined with commas. | `--in s,b` |
| `--max n` | no | 100 | Maximum number of matches. Range 1 to 500. | `--max 50` |
| `--after n` | no | 0 | Continues a truncated walk: use the `scannedTo` from the previous response. Integer >= 0. | `--after 1048576` |

### Examples

```powershell
tools\ctl.ps1 heap-text com.example.app "token" --ci --in s
tools\ctl.ps1 heap-text com.example.app 6a7b --hex --in b
```

Each match comes with its handle (for `object`/`referrers`). If the response has `truncated: true` and `scannedTo`, repeat with `--after <scannedTo>` until `truncated` is `false`.

### Notes and limits
- The heap is walked in pages of about 8 s; the order is stable between consecutive requests, but a GC that moves objects can repeat or skip some.
- Text with unusual characters is sent correctly because `ctl.ps1` encodes it; but if you call `InspectorCtl` directly without the wrapper, you must write the `%XX` yourself.

---

## `ctl classes` — List classes by shape

What it is for: finding loaded classes by what they implement, extend, declare, return, or by their name; it is especially useful with obfuscated code.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 classes <pkg> (--implements <interface> \| --assignable-to <class> \| --returns <JNI return> \| --declares <method> \| --annotated <annotation> \| --name-contains <text> \| --all) [--in-app] [--from n] [--max n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_classes`](../mcp/heap-java.md) |

### Arguments and options

Give **exactly one** of the criteria (`--all` counts as one); otherwise the server responds with the list of valid criteria.

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--implements <interfaz>` | one of the criteria | — | Classes that implement that interface. | `--implements java.lang.Runnable` |
| `--assignable-to <clase>` | one of the criteria | — | Classes assignable to a class or interface (transitive subclasses, excluding itself). | `--assignable-to android.app.Activity` |
| `--returns <retorno JNI>` | one of the criteria | — | Classes with methods that return that type, e.g. `[B`. In `ctl.ps1` pass only the return type without `;` (an object type such as `Ljava/lang/String;` breaks the inner shell; use the MCP for those). | `--returns [B` |
| `--declares <método>` | one of the criteria | — | Classes that declare that method: exact name, no class (letters, digits, `_` and `$`; no `<init>`). A native method is not armed by breakpoint: it is counted in `nativeSkipped` (use `native-hook`). | `--declares sign` |
| `--annotated <tipo>` | one of the criteria | — | Classes with that annotation on the class, method, field or parameter (substring of the type, e.g. `retrofit2.http.`). **Requires `--in-app`.** Only RUNTIME-retention annotations. `ctl.ps1` does not let `*` through: use `.` for any. | `--annotated retrofit2.http.` |
| `--name-contains <texto>` | one of the criteria | — | Classes whose name contains the text. | `--name-contains Api` |
| `--all` | one of the criteria | — | Dumps all the app's classes (forces `--in-app`). | `--all` |
| `--in-app` | no | off | Only classes from the app's loader (no framework). | `--in-app` |
| `--from n` | no | 0 | Starting from class `n` (pagination). Range 0 to 1 000 000. | `--from 200` |
| `--max n` | no | 200 | Maximum per page. Range 1 to 500. | `--max 100` |

### Examples

```powershell
tools\ctl.ps1 classes com.example.app --implements java.lang.Runnable --in-app --max 50
tools\ctl.ps1 classes com.example.app --declares sign --in-app
tools\ctl.ps1 classes com.example.app --returns [B --in-app
```

### Notes and limits
- Without `--in-app` the result includes the framework and fills the page right away.
- `--annotated` uses reflection: ART resolves the annotations of all the app's classes and an enum or `Class` value can initialize that type (it runs its `<clinit>`); the response warns about it in `note`. The `omitted`, `incomplete` and `error` entries are warnings and do not count in `total`.
- Pass the class you found to `heap`, `methods` or `capture`.

---

## `ctl capture` — Configure the capture of a method

What it is for: saving a copy of `this`, the arguments and the return value every time a method is called (also for `java.*` and `android.*`), or configuring captures by predicate, or deleting them all.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 capture <pkg> <Class.method> [--sig <signature>] [--depth n] [--rate n] [--no-this] [--no-args] [--no-ret] [--no-stack] [--off]` |
| **Permission** | None (observe only) |
| **MCP equivalent** | [`inspector_capture`](../mcp/capturas.md) |

It has three forms:

| Form | Syntax |
|---|---|
| One method | `capture <pkg> <Class.method> [options]` |
| By predicate | `capture <pkg> (--returns <JNI return> \| --declares <method>) --in-app [--arm] [--no-stack] [--from n] [--max n]` |
| Delete everything | `capture <pkg> --clear` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<Clase.método>` | form 1 | — | Class and method separated by the last dot (`com.example.app.net.ApiClient.sign`). | `com.example.app.net.ApiClient.sign` |
| `--sig <firma>` | no | — | JNI signature to disambiguate overloads, e.g. `([B)[B`. `ctl.ps1` encodes it as `%XX`; maximum 128 characters. | `--sig '([B)[B'` |
| `--depth n` | no | 3 | Depth of the copy of each object. Range 1 to 8. | `--depth 2` |
| `--rate n` | no | no cap | Maximum captures per second. Range 1 to 1000; the value is required. | `--rate 10` |
| `--no-this` | no | copies `this` | Does not copy `this`. | `--no-this` |
| `--no-args` | no | copies the arguments | Does not copy the arguments. | `--no-args` |
| `--no-ret` | no | copies the return value | Does not copy the return value. | `--no-ret` |
| `--no-stack` | no | records the stack | Does not record the callers' Java stack. | `--no-stack` |
| `--off` | no | — | Turns off the capture of that method (applied on relaunch). | `--off` |
| `--returns <retorno JNI>` | form 2 | — | Captures every app method that returns that type, e.g. `[B`. Only `--returns` or `--declares`, not both. | `--returns [B` |
| `--declares <método>` | form 2 | — | Captures that method name (exact, no class) in all the app classes that declare it. | `--declares sign` |
| `--in-app` | form 2 | — | Required in the predicate form. | `--in-app` |
| `--arm` | no | off | In the predicate form: arms the methods (cap of 64, exact signature). Without `--arm` it is a dry run that only lists what it would arm. | `--arm` |
| `--from n` | no | 0 | Dry run: starting from class `n`. Range 0 to 1 000 000. | `--from 100` |
| `--max n` | no | 500 | Dry run: maximum classes to examine. Range 1 to 500. | `--max 100` |
| `--clear` | form 3 | — | Empties the saved captures and the capture configuration (used alone, with no other arguments). Live hooks stay until relaunch. | `--clear` |

### Examples

```powershell
# Capture the input and output of a hash (the signature is written raw; ctl encodes it)
tools\ctl.ps1 capture com.example.app java.security.MessageDigest.digest --sig '([B)[B' --depth 2

# Predicate: dry run, then arm
tools\ctl.ps1 capture com.example.app --returns [B --in-app
tools\ctl.ps1 capture com.example.app --declares sign --in-app --arm

# Turn off one capture / delete them all
tools\ctl.ps1 capture com.example.app com.example.app.net.ApiClient.sign --off
tools\ctl.ps1 capture com.example.app --clear
```

The response describes the configuration (`on`, `depth`, `rate`, `applied`: `now` if it was armed live or `relaunch` if it applies on relaunch, `hooks`, `outOfLimit`). Captures are read with `captures`, `capture-get` and `capture-ops`.

### Notes and limits
- **It works on framework classes and arms at startup.** If you configure the capture **before** `app-launch`, it is saved (`applied: relaunch`) and armed when the VM starts, so it catches the first calls of the boot (for example the input of a hash that happens in `onCreate`). See [ctl-lanzar](ctl-lanzar.md).
- A new method is armed instantly with the app live; a change to one that is already armed, or `--off`, applies on relaunch. `capture` **replaces** that method's configuration.
- Each captured `byte[]` is capped at 16 KiB in the agent (`totalLen` gives the real size).
- `--returns`/`--declares` require `--in-app` and reject more than 64 methods when arming; `--declares` counts native methods in `nativeSkipped`.

---

## `ctl captures` — List captures

What it is for: viewing the capture rows saved for a session, or searching for text inside them.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 captures <pkg> [--session id\|live] [--method m] [--limit n] [--text <t> [--before id] \| --after id]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_capture`](../mcp/capturas.md) with `action: list` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--session id\|live` | no | the live one (or the last saved) | Session to read: numeric id > 0 or `live`. Closed sessions also work. | `--session live` |
| `--method m` | no | all | Filters by `Class.method`, by just the method name, or by a row's hook name (`cap.Foo.m_ab12cd`, `capp.…`). No match gives 0 rows. | `--method java.security.MessageDigest.digest` |
| `--limit n` | no | 50 | Maximum rows. Range 1 to 200. | `--limit 20` |
| `--text <t>` | no | — | Searches for that text inside the captures (up to 128 characters, `ctl.ps1` encodes it). Walks from newest to oldest. | `--text token` |
| `--before id` | no | — | Only with `--text`: paginates with the `next` from the previous response (id > 0). | `--before 120` |
| `--after id` | no | 0 | Only **without** `--text`: paginates forward with the previous `next`. Cannot be combined with `--text`. | `--after 50` |

### Examples

```powershell
tools\ctl.ps1 captures com.example.app --method java.security.MessageDigest.digest --limit 5
tools\ctl.ps1 captures com.example.app --text token --limit 20
```

### Notes and limits
- `--before` without `--text` and `--after` with `--text` return an error explaining which pagination to use.
- To open a full row use `capture-get`.

---

## `ctl capture-ops` — Grouped capture operations

What it is for: grouping captures by operation (typically a cryptographic operation: init, update and doFinal of the same instance) to reconstruct what went in and out.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 capture-ops <pkg> [--session id\|live] [--method m1,m2] [--after id] [--limit n] [--bytes]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_capture`](../mcp/capturas.md) with `action: ops` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--session id\|live` | no | the live one (or the last saved) | Session to read. | `--session 3` |
| `--method m1,m2` | no | all | One or more `Class.method` separated by commas (maximum 8). | `--method javax.crypto.Mac.doFinal,javax.crypto.Cipher.doFinal` |
| `--after id` | no | 0 | Paginates forward with the `next` from the previous response. | `--after 50` |
| `--limit n` | no | 20 | Operations per page. Range 1 to 50. | `--limit 10` |
| `--bytes` | no | off | Includes the `byte[]` values in base64. | `--bytes` |

### Examples

```powershell
tools\ctl.ps1 capture-ops com.example.app --method javax.crypto.Mac.doFinal --limit 10 --bytes
```

### Notes and limits
- If the response is very large it is cut by operations; lower `--limit` or paginate with `--after`.
- Details of what it recomputes (HMAC, digest) in [MCP captures](../mcp/capturas.md).

---

## `ctl capture-get` — A full capture

What it is for: opening a row from `captures` with all its copies (`this`, arguments, return value) and the callers' stack.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 capture-get <pkg> <id> [--session id\|live]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_capture`](../mcp/capturas.md) with `action: get` |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<id>` | yes | — | Capture id (integer > 0), taken from `captures`. | `17` |
| `--session id\|live` | no | the live one (or the last saved) | Session of the capture. | `--session live` |

### Examples

```powershell
tools\ctl.ps1 capture-get com.example.app 17
```

Each `byte[]` in a copy comes out whole as `{bytes: "<base64>", len, totalLen, truncated}`; in `copies[].step` you will see `arg0`, `arg1`, … and the return value.

---

## `ctl alloc` — Record allocations

What it is for: recording which classes are allocated (and from which stack) over a few seconds, to see who generates objects.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 alloc <pkg> <sec> [--every n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_heap_stats`](../mcp/heap-java.md) (`action:"alloc"`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<seg>` | yes | — | Duration in seconds (integer >= 1); clamped to 60. | `10` |
| `--every n` | no | 64 | Samples 1 out of every `n` allocations. Range 1 to 65536. | `--every 128` |

### Examples

```powershell
tools\ctl.ps1 alloc com.example.app 10 --every 64
```

Returns the total allocations and bytes, the most frequent classes and the sites (stack) where they are allocated.

### Notes and limits
- `ctl.ps1` warns before recording: while it lasts, the app runs about 3 times slower (maximum 60 s).
- The command's timeout is 90 s plus the requested duration.

---

## `ctl class-dump` — Dump a live class (byte[] handle)

What it is for: asking the agent for the bytes (DEX representation, not `.class`) of ONE loaded class; it answers `{handle,total}` and the bytes are read with `ctl read` through that handle. To download them straight to the PC use `inspector_class_dump`.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 class-dump <pkg> <JNI signature>` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_class_dump`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<JNI signature>` | yes | — | Class as a JNI signature. | `Lcom/foo/Bar;` |

### Examples

```powershell
tools\ctl.ps1 class-dump com.example.app Lcom/foo/Bar;
```

---

## `ctl dex-scan` — Search for dex files in memory

What it is for: finding dex files loaded in the process memory (for example those decrypted at runtime by a packer): it looks for the `dex` signature with a valid header.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 dex-scan <pkg> [--all] [--from 0xA] [--to 0xB] [--max n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_dex_dump`](../mcp/heap-java.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--all` | no | off | Includes regions beyond the usual ones. | `--all` |
| `--from 0xA` | no | 0 | Start address (hexadecimal with `0x`, up to 16 digits). | `--from 0x70000000` |
| `--to 0xB` | no | no cap | End address; must be greater than `--from` and non-zero. | `--to 0x80000000` |
| `--max n` | no | 64 | Maximum dex files to return. Range 1 to 64. | `--max 8` |

### Examples

```powershell
tools\ctl.ps1 dex-scan com.example.app
```

Returns the list of dex files with address and size; if there are more, paginate with `nextFrom`.

### Notes and limits
- To download the dex files to the PC use `inspector dex-dump <pkg> --out <dir>` from the Node CLI ([node](node.md)).
- Related: [ctl-nativo](ctl-nativo.md) (`modules`, `native-read`).

---

## `ctl mem` — Series of direct queries to the agent

What it is for: running a series of heap, allocation and call queries **directly against a pid's agent**, over a single connection, from a steps file. The handles from one step are reused in later ones with `@k`, without going through the Inspector app.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 mem <pid> --steps <file>` |
| **Permission** | None (the `call` step runs app code: use it only with your explicit permission on that app) |
| **MCP equivalent** | — |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pid>` | yes | — | Pid (number) of the process with the agent. | `12345` |
| `--steps <archivo>` | yes | — | Steps file **on the device** (e.g. `/data/local/tmp/pasos.txt`). It must be the third and fourth arguments: `mem <pid> --steps <file>`. | `--steps /data/local/tmp/pasos.txt` |

### Steps file format

- One step per line. Empty lines and lines starting with `#` are ignored.
- Steps are numbered from 1 in the order they appear (not counting empty lines or comments).
- `@k` is the **first handle** returned by step `k`: a `HEAP_OBJECT` (`find`, `open`), the first retainer with a handle (`refs`) or the object returned by a call (`call`). If step `k` returned none, the step that uses it fails with `el paso k no devolvió ningún handle`.
- Options have the form `name=value` (`top=`, `max=`, `hash=`, `in=`…); flags without a value (`sub`, `ci`, `hex`, `inherited`, `main`, `static`) stand alone.
- Each step waits up to 60 s for its final response. Before anything else the agent must send its greeting (HELLO) within 10 s; the agent serves **a single client**, so if another one is connected it fails.
- An invalid line prints `[mem] paso k inválido: <reason>` and marks the failure, but the other steps still run. The command exits with code 1 if any step fails, does not respond or the connection closes.

Output: `[mem] paso k: <line>` followed by `[mem] …`, `[methods] …` and `[call] …` lines. A step's status comes out as `[mem] status <n> <text>` with the texts: 0 ok, 1 busy, 2 not supported, 3 does not exist, 4 JVMTI error, 5 truncated, 6 invalid argument.

Example file (`/data/local/tmp/pasos.txt` on the device):

```text
# buscar la sesión, abrir su campo token y ver quién la retiene
find Lcom/example/app/Session; max=5
open @1 field=token
refs @1 max=10
pin @1
```

```powershell
tools\ctl.ps1 mem 12345 --steps /data/local/tmp/pasos.txt
```

### Steps

### `histo`

Heap histogram (like `heap-histo`).

| | |
|---|---|
| **Syntax** | `histo [top=N]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `top=N` | 300 | Number of classes to list (integer). | `top=50` |

- Output: `[mem] histo pausa=… objetos=… bytes=… clases=…` and one line per class.

### `find`

Instances of a class (like `heap`).

| | |
|---|---|
| **Syntax** | `find <signature> [max=N] [sub] [hash=H]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `<firma>` | required | The class as a JVM signature, without `=`. | `Lcom/example/app/Session;` |
| `max=N` | 200 | Maximum number of instances (integer). | `max=5` |
| `sub` | off | Includes subclasses (flag without a value). | `sub` |
| `hash=H` | all | Only the instance with that identity hash (decimal or `0x…`). | `hash=0x1a2b3c` |

### `text`

Searches for text or bytes in the heap (like `heap-text`).

| | |
|---|---|
| **Syntax** | `text "<pattern>" [ci] [hex] [in=s,c,b] [max=N]` |

- The pattern goes in double quotes (it can contain spaces and `=`); without quotes it takes the first word. Here it is written as is, **without** `%XX`. It must be 1 to 256 bytes long.

| Option | Default | Description | Example |
|---|---|---|---|
| `"<patrón>"` | required | Text to search for (or bytes in hexadecimal if `hex` is present). | `"Bearer "` |
| `ci` | off | Ignores case (flag without a value). | `ci` |
| `hex` | off | The pattern is bytes in hexadecimal (pairs, spaces allowed). | `hex` |
| `in=s,c,b` | `s,c,b` | Where to search: `s` String, `c` char[], `b` byte[]; combined with commas. | `in=s,b` |
| `max=N` | 100 | Maximum number of matches (integer). | `max=20` |

### `classes`

Classes that match a signature.

| | |
|---|---|
| **Syntax** | `classes <signature>` |

- `<firma>` is required (e.g. `classes Lcom/example/app/Session;`). Unlike `ctl classes`, there are no `--implements` criteria or pagination here: it is the agent's class lookup by signature.

### `open`

Opens the object returned by an earlier step (like `object`).

| | |
|---|---|
| **Syntax** | `open @k [field=i\|name] [from=n]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `@k` | required | Handle returned by step `k`. | `@1` |
| `field=i\|nombre` | — | Field index, or its **name** (resolved with the last view of that object; if the field does not exist, the step fails). | `field=token` |
| `from=n` | 0 | Starting from field or element `n` (integer >= 0). | `from=20` |

### `refs`

Retainers of an object (like `referrers`).

| | |
|---|---|
| **Syntax** | `refs @k [max=N]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `@k` | required | Handle returned by step `k`. | `@1` |
| `max=N` | 100 | Maximum number of retainers (integer). | `max=10` |

- Output: `[mem] refs status=… n=…` and one `ref` line per retainer.

### `alloc-start`

Starts the allocation recording (like `alloc`).

| | |
|---|---|
| **Syntax** | `alloc-start [every=N] [ms=M]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `every=N` | 64 | Samples 1 out of every N allocations (integer). | `every=128` |
| `ms=M` | 10000 | Duration in milliseconds (integer). | `ms=5000` |

- The result (`[mem] alloc …`) arrives when the window ends or with `alloc-stop`; if it arrives during a `sleep`, it is printed when the wait finishes.

### `alloc-stop`

Stops the allocation recording.

| | |
|---|---|
| **Syntax** | `alloc-stop` |

### `pin`

Pins the handle from step `k` (like `pin`).

| | |
|---|---|
| **Syntax** | `pin @k` |

### `unpin`

Releases a pinned handle, or all of them.

| | |
|---|---|
| **Syntax** | `unpin @k` or `unpin all` |

### `methods`

Lists the methods of a class (like `methods`, see [ctl-intervenir](ctl-intervenir.md)).

| | |
|---|---|
| **Syntax** | `methods <signature> [inherited]` |

| Option | Default | Description | Example |
|---|---|---|---|
| `<firma>` | required | The class as a JVM signature. | `Lcom/example/app/Session;` |
| `inherited` | off | Includes inherited methods (flag without a value). | `inherited` |

- Output: `[methods] status … n=…` and one line per method (class, name, signature, modifiers).

### `call`

Calls a method inside the app.

| | |
|---|---|
| **Syntax** | `call [main] [static] <class> <method> <signature> [on=@k] [timeout=ms] [pin=1] <args…>` |

| Option | Default | Description | Example |
|---|---|---|---|
| `main` | off | Runs on the main thread (flag without a value). | `main` |
| `static` | off | Static method (flag without a value). | `static` |
| `<clase>` | required | Class of the method; goes before `<method>`. | `com.example.app.Session` |
| `<método>` | required | Method name. | `getToken` |
| `<firma>` | required | JNI signature of the method. | `(ILjava/lang/String;)V` |
| `on=@k` | 0 (no receiver) | The receiver object is the handle from step `k`. | `on=@1` |
| `timeout=ms` | 0 (the agent's own) | Call deadline in milliseconds (integer). | `timeout=5000` |
| `pin=1` | off | Pins the returned object. | `pin=1` |
| `<args…>` | per the signature | Arguments in order (see below). | `42 hola` |

- `<args…>`: as many as the signature requires, in order: integers for `I`/`J`/`B`/`S`, decimals for `F`/`D`, `true`/`false`/`1` for `Z`, a single character for `C`, text for `Ljava/lang/String;` (a single word, no spaces), and `null` or `@k` for the other objects and arrays. If the count does not match the signature, the step is invalid.
- Output: `[call] status <n> <text> req=… ms=… handle=… <value>` with the typed value (`INT 5`, `LONG 5`, `"texto"`, `OBJ clase@hash`…). Statuses: 0 ok, 1 busy, 3 does not exist, 6 invalid argument, 8 incompatible type, 9 not allowed, 10 ambiguous, 11 threw, 12 timed out.

### `sleep`

Waits, showing whatever arrives in the meantime.

| | |
|---|---|
| **Syntax** | `sleep <ms>` |

| Option | Default | Description | Example |
|---|---|---|---|
| `<ms>` | required | Milliseconds to wait (integer). | `sleep 6000` |

- Useful between `alloc-start` and reading its result.

### Examples

```text
# 1) Instancias de la sesión
find Lcom/example/app/Session; max=3
# 2) Ver el campo "token" del primero
open @1 field=token
# 3) Texto en el heap, sin distinguir mayúsculas
text "Bearer " ci in=s max=20
# 4) Grabar asignaciones 5 s
alloc-start every=64 ms=5000
sleep 6000
```

### Notes and limits
- Documentation for native memory and other flows with `mem`: [native memory](../mcp/memoria-nativa.md).
- Steps in the same style for intervening: `ivs` ([ctl-intervenir](ctl-intervenir.md)).
- `mem` talks to the agent directly: it does not need the Inspector app to have the session registered, but it requires that no other client be connected to the agent.

---

## `ctl read` — Read the contents of a handle

What it is for: reads in chunks the contents of a heap object by its handle (the text of a `String`, the bytes of a `byte[]`…), without the cuts of the [`ctl object`](ctl-memoria.md) view.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 read <pkg> <handle> [--offset n] [--len n] [--enc text\|hex\|base64]` |
| **Permission** | None (live session) |
| **MCP equivalent** | [`inspector_object`](../mcp/heap-java.md) (`read`) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<handle>` | yes | — | Integer > 0 given by `heap`, `heap-text`, `object`… (pin it with `pin` if the GC could take it). | `42` |
| `--offset n` | no | 0 | Start position (integer 0 to 4294967295). | `--offset 4096` |
| `--len n` | no | 4096 | Elements to read, 1 to 16384. | `--len 8192` |
| `--enc e` | no | depends on the object's type | `text`, `hex` or `base64`. | `--enc hex` |

### Examples

```powershell
tools\ctl.ps1 read com.example.app 42 --len 200
tools\ctl.ps1 read com.example.app 42 --offset 4 --len 8 --enc hex
```

Returns `{sessionId, handle, total, offset, len, kind, encoding, chunk, more}`; with `more:true` continue with `--offset <offset+len>`.

### Notes and limits
- If the session ended it responds «la sesión … terminó: relánzala con app-launch».
- Maximum time: 60 s.
