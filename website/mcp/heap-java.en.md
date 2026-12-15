# Java heap: instances, objects, classes and dex dump

These tools look at the heap and the Java classes of a live app without running its code (except for the case noted under `annotated`). They are for finding objects, opening them, reading their fields, listing methods and discovering obfuscated classes by their shape. All of them require a **live session** of the app (relaunch it with `inspector_launch` if needed; see [getting started](primeros-pasos.md)).

## Handle model

When a tool returns a heap object, it assigns it a **handle**: a number (`12`, also written `#12`) or a `Class@hash` reference. The `ref` and `target` parameters accept both forms.

- An **unpinned** handle **can expire**: after a GC, reading it gives `ya no existe (GC)` ("no longer exists (GC)"). Pin it with `inspector_pin` if you are going to use it across several calls.
- `inspector_pin` keeps up to 256 app objects alive per app. Release them when you are done; they are released automatically when the session closes.
- A class does not need to be pinned.
- Some actions (`inspector_object` with `read`) require a **numeric** handle, not `Class@hash`.

Typical flow:

1. `inspector_heap_find` (or `inspector_classes` if you do not even know the class name) → handles.
2. `inspector_object` to see their fields; `inspector_get` to read a specific value; `inspector_methods` to see what can be called.
3. `inspector_pin` if the handle must survive.
4. `inspector_call` (see [call and intervene](llamar-e-intervenir.md)) to run a method on that object.

---

## `inspector_heap_find` — Instances on the heap

What it is for: finding live instances of a class on the heap. It returns handles and a summary of each one. It is the starting point of the flow.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `class` | string | yes | — | Fully qualified class name (at least 1 character). | `"class": "com.example.app.net.ApiClient"` |
| `max` | integer | no | 50 | Maximum number of instances to return (1 to 1000). | `"max": 100` |

### Examples

**Find the network client:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient" }
```

You get the handles of the live instances. Use one in `inspector_object`.

**Many instances of a small class:**

```json
{ "pkg": "com.example.app", "class": "java.lang.String", "max": 1000 }
```

### Notes and limits

- Array classes are written as `[I` or `[Ljava/lang/String;`.
- If you do not know the class name (obfuscated), look for it with `inspector_classes`.
- To look for a specific value on the heap, see `inspector_find_value` in [trace and state](traza-y-estado.md).
- The response is truncated to ~24 KB.

---

## `inspector_object` — Inspect an object

What it is for: opening a heap object (seeing its fields) or reading a large value (`String`, `byte[]`, `char[]`, primitive arrays) by ranges, without the usual truncation. With `out` it dumps the whole value to a file on the PC.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `ref` | string | yes | — | Handle (`n` or `#n`) or `Class@hash`. With `action: "read"` it must be numeric. | `"ref": "#12"` |
| `field` | integer | no | — | `fields`: index (≥ 0) of the field to open. | `"field": 3` |
| `action` | `fields` \| `read` | no | `fields` | `fields` shows the fields; `read` reads the large value by ranges. | `"action": "read"` |
| `offset` | integer | no | 0 | `read`: starting byte (0 to 2147483647). | `"offset": 4096` |
| `len` | integer | no | 4096 | `read`: bytes per chunk (1 to 15360). Effective maximum: 10240 with `hex`, 15360 with `base64`, 4000 with `text` or without `enc`. Going over gives a usage error. | `"len": 4096` |
| `enc` | `text` \| `hex` \| `base64` | no | `text` for `String`/`char[]`; `hex` for bytes and arrays | `read`: how the chunk is presented. | `"enc": "hex"` |
| `out` | string | no | — | `read`: path of a file on the PC where the WHOLE value is dumped; it does not return the bytes. | `"out": "dumps/payload.bin"` |

### Actions

| Action | Purpose | Parameters used |
|---|---|---|
| `fields` (default) | Show the fields of an object. | `ref`, `field` |
| `read` | Read a large value by ranges, without truncation. | `ref` (numeric), `offset`, `len`, `enc`, `out` |

### Examples

**See the fields of an object:**

```json
{ "pkg": "com.example.app", "ref": "#12" }
```

**Open field 3 (for example, another nested object):**

```json
{ "pkg": "com.example.app", "ref": "#12", "field": 3 }
```

**Read a large `byte[]` in hexadecimal, in chunks:**

```json
{ "pkg": "com.example.app", "ref": "#40", "action": "read", "offset": 0, "len": 4096, "enc": "hex" }
```

The response carries `{total, offset, len, kind, encoding, chunk, more}`. Keep going with `offset` = `offset` + `len` until `more: false`. In `text`, with `len` ≥ 4, a chunk does not split characters and its `len` may be slightly smaller than requested.

**Dump a whole payload to a file:**

```json
{ "pkg": "com.example.app", "ref": "#40", "action": "read", "out": "dumps/payload.bin" }
```

Returns `{path, total, sha256}` without the bytes. Useful for large ciphertext/plaintext.

### Notes and limits

- An unpinned handle can give `ya no existe (GC)`: pin it with `inspector_pin`.
- `read` only accepts numeric handles; with `Class@hash` it gives a usage error.
- The `out` path is on the PC, relative to the current directory, and does not overwrite existing files (according to the MCP manual).
- The fields of other objects carry their own handle: chain `inspector_object` calls to navigate.

---

## `inspector_get` — Read a value

What it is for: reading a specific value (a static field, a handle) and getting its type, value and a handle if it is an object. It does not run app code.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `target` | string | yes | — | Target: `Class.field`, `#n` or `Class@hash` (alphabet `#A-Za-z0-9_.$@`, up to 500 characters). | `"target": "com.example.app.Config.BASE_URL"` |

### Examples

**Read a static field:**

```json
{ "pkg": "com.example.app", "target": "com.example.app.Config.BASE_URL" }
```

**Read a handle:**

```json
{ "pkg": "com.example.app", "target": "#12" }
```

Returns `{type, value, handle}`.

### Notes and limits

- Read-only: it does not invoke getters. To run methods use `inspector_call` ([call and intervene](llamar-e-intervenir.md)).
- To see all the fields of an object use `inspector_object`.

---

## `inspector_methods` — Methods of a class

What it is for: listing the methods of a class so you know which name and signature to use before calling or capturing them.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `class` | string | yes | — | Fully qualified class name. | `"class": "com.example.app.net.ApiClient"` |
| `inherited` | boolean | no | `false` | If `true`, includes inherited methods. | `"inherited": true` |

### Examples

**The class's own methods:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient" }
```

**Including inherited ones:**

```json
{ "pkg": "com.example.app", "class": "com.example.app.net.ApiClient", "inherited": true }
```

Each method comes as `{name, sig, static, real}`; `sig` is the JNI signature, which you need to pick an overload.

### Notes and limits

- In obfuscated apps the names may be `a`, `b`… but `sig` and the class are still valid for `inspector_call` and `inspector_capture`.
- To see the methods of several classes at once, use `inspector_classes`.

---

## `inspector_classes` — List classes by interface or shape

What it is for: enumerating **loaded** classes (including obfuscated ones) by their shape: which interface they implement, what their methods return, which annotations they carry, etc. It is used to **name** the obfuscated signer and then capture or call it.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

Give **exactly one** of the filters `implements`, `returns`, `assignableTo`, `declares`, `annotated`, `nameContains` or `all`; with more than one (or none) it responds with a usage error.

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `implements` | string | filter | — | Interface with dots (`okhttp3.Interceptor`), 1 to 200 characters. It also resolves by suffix if shading relocated it. | `"implements": "okhttp3.Interceptor"` |
| `returns` | string | filter | — | JNI return type of an armable method: `[B` (`byte[]`), `Ljava/lang/String;`… (1 to 64 characters). | `"returns": "[B"` |
| `assignableTo` | string | filter | — | Class or interface with dots (`android.app.Activity`): lists the loaded classes assignable to it (transitive subclasses), without itself. It resolves by suffix. | `"assignableTo": "android.app.Activity"` |
| `declares` | string | filter | — | Exact method name, without class or `.` (letters, digits, `_`, `$`; 1 to 128). Returns the app classes that declare it. | `"declares": "sign"` |
| `annotated` | string | filter | — | Substring of the annotation TYPE name (`retrofit2.http.`, `SerializedName`) or `*` for any. **Requires `inApp: true`.** | `"annotated": "retrofit2.http."` |
| `nameContains` | string | filter | — | Substring of the class name with dots (`Result`, `com.module.net`), 1 to 200 characters. | `"nameContains": "Result"` |
| `all` | boolean | filter | `false` | Dumps ALL the classes of the app's classloader with their methods, unfiltered (forces `inApp`). | `"all": true` |
| `inApp` | boolean | no | `false` | Limits to the app's classloader: excludes the framework, includes code relocated by shading. Recommended in obfuscated apps. | `"inApp": true` |
| `from` | integer | no | 0 | Index to paginate from (0 to 1000000); use the `scannedTo` of the previous response. | `"from": 500` |
| `max` | integer | no | 100 | Maximum classes per page (1 to 500). | `"max": 100` |

### The filters, one by one

**`implements`: who implements an interface.** Finds OkHttp interceptors even if they are obfuscated.

```json
{ "pkg": "com.example.app", "implements": "okhttp3.Interceptor", "inApp": true }
```

**`returns`: which classes have methods that return a given type.** `[B` is `byte[]`; typical for signers and ciphers.

```json
{ "pkg": "com.example.app", "returns": "[B", "inApp": true }
```

**`assignableTo`: (transitive) subclasses of a class or interface.** Not including itself.

```json
{ "pkg": "com.example.app", "assignableTo": "android.app.Activity", "inApp": true }
```

**`declares`: which classes declare a method with that exact name.** Useful because R8 repeats short names across packages. It includes methods without arguments; it excludes `<init>` and native methods. If there are native methods with that name, the response carries `nativeSkipped` (they are not armed by breakpoint: use `inspector_native_hook`, see [native hooks](hooks-nativos.md)).

```json
{ "pkg": "com.example.app", "declares": "sign" }
```

**`annotated`: classes with an annotation.** It looks at class, method, field and parameter through reflection (only annotations with RUNTIME retention). It returns per class `annotations:[{member, kind, text}]` and in `methods` the annotated methods, which you can pass to `inspector_capture`. Entries with `kind` `omitted`, `incomplete` or `error` are warnings, not matches, and do not count in `total`.

```json
{ "pkg": "com.example.app", "annotated": "retrofit2.http.", "inApp": true }
```

!!! warning
    `annotated` is not pure reading: ART resolves the annotation values of all the app's classes, so an enum or `Class` value initializes that type and runs its `<clinit>` (app code). The response warns about it in `note`.

**`nameContains`: by name fragment.** It works over the whole VM and does **not** require `inApp`, so it sees classes from child classloaders (dex decrypted in memory) that `inApp` would discard. It automatically trims noise by excluding framework and large-library prefixes (`java.`, `android.`, `androidx.`, `com.google.`, `kotlin.`, `anet.`, `com.alibaba.`, `miui.`, `org.`…). It is useful for finding the surface of endpoints and models (`*Result`, `*Req`) in packed apps.

```json
{ "pkg": "com.example.app", "nameContains": "Result" }
```

**`all`: all the classes of the app.** For packed apps where the real classes only exist after decryption. Paginate with `from` = `scannedTo` until `truncated: false`.

```json
{ "pkg": "com.example.app", "all": true, "max": 500 }
```

**Paginating with `from`:**

```json
{ "pkg": "com.example.app", "all": true, "max": 500, "from": 500 }
```

(use the returned `scannedTo`, not a number picked by eye).

### Response

Returns `{total, truncated, scannedTo, classes:[{class, super, interfaces, methods:[{name, sig}]}]}`, with the real JNI signature and the full descriptor of each method (to pin overloads when capturing).

### Notes and limits

- In `all` mode, `total` only counts up to the page cutoff, and the pages are **not a snapshot**: right after launch it may come back empty; while the app is still loading classes, deduplicate by class and repeat the full pass until no new classes appear.
- With startup anti-tamper, use `nameContains` once the app has settled (open for a while), not freshly launched: during startup the anti-tamper may cut the agent's connection.
- The call has a 40 s deadline.
- Next steps: `inspector_methods` to detail a class, `inspector_capture` ([captures](capturas.md)) to observe it.

---

## `inspector_pin` — Pin or release a handle

What it is for: preventing the GC from collecting a handle between calls (or releasing it afterwards), so you can open or call it later.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | It does not change its behavior, but it **keeps alive** up to 256 objects (it may increase its memory) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | `pin` \| `unpin` | yes | — | Pin or release. | `"action": "pin"` |
| `ref` | string | yes | — | Handle (`n` or `#n`); with `unpin` also `all` to release all of them. | `"ref": "#12"` |

### Examples

**Pin a handle:**

```json
{ "pkg": "com.example.app", "action": "pin", "ref": "#12" }
```

**Release all when you are done:**

```json
{ "pkg": "com.example.app", "action": "unpin", "ref": "all" }
```

### Notes and limits

- Cap: 256 pinned per app; going over gives a clear error (release some with `unpin`).
- Pinning an already pinned handle does nothing. Pinned handles are released automatically when the client session closes.
- `inspector_call` with `pin: true` pins the returned object when returning it.

---

## `inspector_class_dump` — Dump ONE live class to the PC

What it is for: downloading the bytes of a single already-loaded class by name (even if obfuscated or coming from a dex decrypted in memory), without fishing out the whole dex. The output is the **DEX representation** of the class (open it with jadx/baksmali), not a JVM `.class`. It needs the class already loaded, a rooted device and an agent for which JVMTI grants class retransformation; unmodifiable classes fail.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `class` | string | yes | — | Dotted class name (inner classes with `$`). | `"class": "com.foo.Bar"` |
| `format` | string | no | `dex` | `dex`: dex representation via RetransformClasses (needs a debuggable runtime). `listing`: readable text (super, interfaces, fields, methods and disassembled dalvik bytecode) via GetBytecodes; works on production physical phones; without a constant pool const-strings show as an index; saves `<Class>.txt`. | `"format": "listing"` |
| `outDir` | string | yes | — | PC directory (relative, without `..`) where `<Class>.dex` is saved; existing files are not overwritten. | `"outDir": "dex-out"` |

### Examples

```json
{ "pkg": "com.example.app", "class": "com.foo.Bar", "outDir": "dex-out" }
```

Returns `{path, total, sha256}` without the bytes.

---

## `inspector_decompile` — Decompile an already-downloaded .dex

What it's for: runs `baksmali` (smali with resolved names, never crashes) or `jadx` (Java, best-effort) on a `.dex` already on the PC (the one from `inspector_dex_dump` or `inspector_class_dump` with `format: dex`) and writes the output to `outDir`. It does not touch the device. The tool is looked up in `INSPECTOR_BAKSMALI` / `INSPECTOR_JADX` (a `.jar` runs with `java -jar`) or in `PATH`; if missing, it errors: "no encontré baksmali: instalalo y ponelo en PATH, o apuntá INSPECTOR_BAKSMALI al .jar". If baksmali is not in env/PATH/cache, the bundled fat-jar is auto-extracted from the installed inspector APK (via adb) the first time.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `dex` | string | yes | — | Relative path (no `..`) of an existing `.dex` on the PC. | `"dex": "dex-out/dex-0x7f000000.dex"` |
| `outDir` | string | yes | — | Relative PC directory where the output is written (created). | `"outDir": "dex-out/smali"` |
| `tool` | string | no | `baksmali` | `baksmali` or `jadx`. | `"tool": "jadx"` |

### Examples

```json
{ "dex": "dex-out/dex-0x7f000000.dex", "outDir": "dex-out/smali" }
```

Returns `{outDir, tool, ok, files}`. 120 s timeout; if the tool exits with an error, its trimmed stderr is returned.

**baksmali is bundled:** the executable baksmali fat-jar (built from source) ships as an asset of the inspector APK; that's why the auto-extract works offline with nothing to install once the app is installed. To update/rebuild it: clone `github.com/google/smali`, run `./gradlew :baksmali:fatJar`, copy the resulting `baksmali-*-fat.jar` into `app/src/main/assets/` and rebuild the APK. jadx is NOT bundled (it's heavier): for `tool: jadx` install it and put it on PATH or point `INSPECTOR_JADX` to it.

---

## `inspector_dex_dump` — Dump in-memory dex to the PC

What it is for: when a packer decrypts the code in memory, it finds those dex files (including anonymous ones and those of `InMemoryDexClassLoader`) and downloads them to the PC so you can open them with jadx.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `outDir` | string | yes, except with `list` | — | PC directory (relative, without `..`) where `dex-<address>.dex` is saved. | `"outDir": "dex-out"` |
| `list` | boolean | no | `false` | Only lists the dex found, without downloading them (does not need `outDir`). | `"list": true` |
| `all` | boolean | no | `false` | Includes regions backed by system/APK files (`/system`, `/apex`, `*.apk`, `*.oat`…): duplicates of what is on disk. | `"all": true` |
| `from` | string | no | — | Start address `0xADDR` (up to 16 hex digits). | `"from": "0x70000000"` |
| `to` | string | no | — | End address, exclusive, `0xADDR`. | `"to": "0x80000000"` |

### Examples

**List without downloading:**

```json
{ "pkg": "com.example.app", "list": true }
```

**Download all the dex to a folder:**

```json
{ "pkg": "com.example.app", "outDir": "dex-out" }
```

Returns `{files:[{path, address, size, version, checksumOk, sha256, region}], skipped, truncated}` without the bytes.

**Restrict to a memory range:**

```json
{ "pkg": "com.example.app", "outDir": "dex-out", "from": "0x70000000", "to": "0x80000000" }
```

### Notes and limits

- Caps per call: 64 dex and 256 MiB (`truncated: true`). Slow in large processes: it cuts at 512 MiB / 15 s per page.
- Dex loaded by `InMemoryDexClassLoader` are **captured at load time** (with the app launched with trace, via the `dex.load` hook): the agent retains a copy of the bytes as soon as the constructor is entered, so you recover them even if the packer frees the `ByteBuffer` or wipes its header right after defining the classes. The retained copy is bounded (32 dex / 256 MiB, it frees the oldest). Launch with trace, and relaunch the app if you changed the agent.
- It does not overwrite files: existing ones go to `skipped`. If memory changed between the scan and the read, the file is deleted (`skipped` with `changed: true`). `cdex` files are reported but not downloaded.
- `outDir` is relative to the current directory.
- Warning: a dex can contain secrets (keys, URLs, tokens). Treat it as sensitive.
- Complement: with `inspector_classes` + `all`/`nameContains` you see the loaded classes without downloading the dex.


---

## `inspector_heap_stats` — Heap statistics (histogram, statics, allocations)

What it is for: seeing the heap as a whole instead of object by object: which classes take up the most space (histogram), what the static fields of a class hold and what gets allocated over a few seconds. It is equivalent to `ctl heap-histo`, `statics` and `alloc`.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | `histo` and `statics`: No. `alloc`: it does not change its state, but the app runs ~3 times slower while recording |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package. | `"pkg": "com.example.app"` |
| `action` | `histo` \| `statics` \| `alloc` | yes | — | `histo` = class histogram; `statics` = static fields of a class; `alloc` = record allocations for a few seconds. | `"action": "histo"` |
| `top` | integer 1–5000 | no | 100 | `histo` only: how many classes to return. | `"top": 200` |
| `class` | string | yes with `statics` | — | `statics` only: fully qualified class name. | `"class": "com.example.app.Config"` |
| `field` | integer 0–2147483647 | no | — | `statics` only: index of a field (the one from the list) to see it in full. | `"field": 2` |
| `seconds` | integer 1–60 | yes with `alloc` | — | `alloc` only: seconds to record. | `"seconds": 10` |
| `every` | integer 1–65536 | no | 64 | `alloc` only: samples 1 out of every N allocations (1 = all, slower). | `"every": 64` |

### Examples

**The 100 classes with the most instances:**

```json
{ "pkg": "com.example.app", "action": "histo" }
```

**Static fields of a class, and one of them in full:**

```json
{ "pkg": "com.example.app", "action": "statics", "class": "com.example.app.Config" }
```

```json
{ "pkg": "com.example.app", "action": "statics", "class": "com.example.app.Config", "field": 2 }
```

**Record 10 seconds of allocations:**

```json
{ "pkg": "com.example.app", "action": "alloc", "seconds": 10, "every": 64 }
```

### Notes and limits

- `alloc` blocks the call for `seconds` seconds plus a margin (deadline of 90 s + `seconds`); while recording, the app runs about 3 times slower. Ask for a small `seconds` and do not use it in the middle of a timing measurement. If you ask for more than 60 s the server trims it to 60; this tool already rejects it.
- Class names are shown deobfuscated if you uploaded the `mapping.txt` with [inspector_mapping](primeros-pasos.md).
- With the histogram, continue with [inspector_heap_find](heap-java.md) to get specific instances and with [inspector_object](heap-java.md) to open them.
- Response truncated to about 24 KB (`truncated:true`).
- Command-line equivalents: [`ctl heap-histo`, `statics`, `alloc`](../cli/ctl-memoria.md).
