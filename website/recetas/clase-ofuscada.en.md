# Finding an obfuscated class by its shape

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_classes`, `inspector_methods`, `inspector_heap_find`, `inspector_mapping`</small>

Today we're going to find a class whose name R8 turned into `a`, `b` or `l1.a`. In a release app you can't search for `Firma` or `Signer`: the name no longer exists. What does survive is the **shape**: which methods it declares, what they return and what it implements. And when two classes end up with the same short name, we'll also see how to tell them apart.

## What we'll use
- `inspector_classes` — lists loaded classes filtered by shape: `declares`, `returns`, `implements`, `annotated`, `assignableTo`, `nameContains` (see [Java heap](../mcp/heap-java.md)).
- `inspector_methods` — lists a class's methods with their JNI signature.
- `inspector_heap_find` — finds live instances of the class you've identified.
- `inspector_mapping` — uploads the `mapping.txt` to see the real names (see [getting started](../mcp/primeros-pasos.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed with R8 active (`release` build), enabled in the Inspector.
- None of these tools asks for permissions: they are read-only.
- The `colision` scenario creates two classes called `Firma` in different packages, `colision.uno` and `colision.dos`. R8 leaves them with the same short name. Only `dos.Firma` declares `mkSumStrings(String, String)`; `uno.Firma` declares `otro(int)`. Both instances stay retained in memory. We launch it after `inspector_launch`:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario colision --ei n 20
```

## Step 1 — Launch the app with a live session
These tools require a live session, so we launch with the Inspector before triggering the scenario.

We ask Claude:
> «Launch the fixture with the Inspector.»

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting"
}
```
Check that the session is active. Then trigger the `colision` scenario with the `am start` above, so both classes get loaded.

## Step 2 — Search by what it declares
We know (from the trace, from the behavior or from a hint) that the class we care about has a method called `mkSumStrings`. R8 renames classes and methods, but in this app that method keeps its name. We ask about the shape, not the class name.

We ask Claude:
> «Which classes in the app declare a method called mkSumStrings?»

Under the hood, Claude calls:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","declares":"mkSumStrings","inApp":true}
```

Response (trimmed):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 1,
  "scannedTo": 20472,
  "classes": [
    {
      "class": "Ll1/a;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "mkSumStrings", "sig": "(Ljava/lang/String;Ljava/lang/String;)J"}
      ]
    }
  ]
}
```
We got `total: 1`: a single class with a short obfuscated name, and the method with its full JNI signature `(Ljava/lang/String;Ljava/lang/String;)J`. Write down the full class name (including the short package): we'll use it in the following steps.

## Step 3 — See the other class and understand the collision
Now let's look at the "twin". In the real build R8 also renamed `otro(int)` (to `a`), so you can no longer find it with `declares:"otro"` (it gives `total:0`, we checked); we find it by its package's short name, `m1.a`, with `nameContains`.

We ask Claude:
> «And the twin? Show me the class `m1.a`.»

Under the hood, Claude calls:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"m1.a","inApp":true}
```

Response (trimmed):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 1,
  "scannedTo": 20472,
  "classes": [
    {"class": "Lm1/a;", "super": "Ljava/lang/Object;", "interfaces": [], "methods": []}
  ]
}
```
Compare the two names: `l1.a` and `m1.a` end the same way (`a`) and only the package changes (`l1` versus `m1`). That's why the short name isn't enough to identify a class. The **full** name is, and the shape disambiguates: the one that declares `mkSumStrings` is one class; the other is `m1.a`, whose `otro(int)` method R8 also renamed.

## Step 4 — Search by the type it returns
Sometimes you don't know the method name (it may be obfuscated too). Then you filter by return type. `mkSumStrings` returns `long`, which in JNI is `J`.

We ask Claude:
> «List the app's classes that have methods returning long.»

Under the hood, Claude calls:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","returns":"J","inApp":true,"max":20}
```

Response (trimmed):
```json
{
  "sessionId": 88,
  "truncated": false,
  "total": 11,
  "scannedTo": 20472,
  "classes": [
    {
      "class": "Lx2/g;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "F", "sig": "(Ljava/lang/String;I)J"},
        {"name": "G", "sig": "(La2/b;)J"},
        {"name": "b", "sig": "(II)J"},
        {"name": "q", "sig": "(II)J"}
      ]
    },
    {
      "class": "LA/b1;",
      "super": "Ljava/lang/Object;",
      "interfaces": ["La3/h;"],
      "methods": [
        {"name": "j", "sig": "()J"}
      ]
    },
    {
      "class": "Lw0/b;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "a", "sig": "(IIII)J"},
        {"name": "f", "sig": "(JJ)J"},
        {"name": "g", "sig": "(IIII)J"},
        {"name": "h", "sig": "(JII)J"}
      ]
    },
    {
      "class": "LR2/j;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "a", "sig": "(I)J"},
        {"name": "c", "sig": "(FF)J"},
        {"name": "y", "sig": "(J)J"}
      ]
    },
    {
      "class": "Lt2/a;",
      "super": "Ljava/lang/Object;",
      "interfaces": [],
      "methods": [
        {"name": "E", "sig": "(D)J"},
        {"name": "a", "sig": "(FF)J"}
      ]
    },
    "… (recortado)"
  ]
}
```
More classes come back than before: `J` is a common return type. A return-type filter works best with unusual types (`[B` for `byte[]`) or combined with what you already know about the signature: look in the result for the method with `(Ljava/lang/String;Ljava/lang/String;)J`. If the filter is too broad, narrow it with `max` and paginate with `from`.

## Step 5 — Inspect the class we found
With the full name from Step 2 (in this real run it's `l1.a`; substitute the one your response gave you) we list its methods.

We ask Claude:
> «Show me the methods of that class.»

Under the hood, Claude calls:
```text
inspector_methods {"pkg":"com.lordmacu.fixture","class":"l1.a"}
```

Response (trimmed):
```json
{
  "methods": [
    {"name": "<init>", "sig": "()V", "static": false, "real": "<init>"},
    {"name": "mkSumStrings", "sig": "(Ljava/lang/String;Ljava/lang/String;)J", "static": false, "real": "mkSumStrings"}
  ],
  "truncated": false
}
```
`mkSumStrings` should appear with its signature. If `mkSumStrings` doesn't show up, you took the wrong class (`m1.a`): go back to Step 3 and compare full names.

## Step 6 — Find the live instance
The scenario left one instance of each class retained. With the full name we ask only for the one we care about.

We ask Claude:
> «Find live instances of that class.»

Under the hood, Claude calls:
```text
inspector_heap_find {"pkg":"com.lordmacu.fixture","class":"l1.a","max":5}
```

Response (trimmed):
```json
{
  "sessionId": 88,
  "class": "l1.a",
  "pauseMs": 82.8,
  "total": 1,
  "truncated": false,
  "objects": [
    {"handle": 1, "class": "l1.a", "hash": 203316485, "hashHex": "c1e5d05", "size": 8, "fields": []}
  ]
}
```
We expect one instance with its handle. With that handle you can continue with `inspector_object` or `inspector_call` (see [Java heap](../mcp/heap-java.md) and [calling and intervening](../mcp/llamar-e-intervenir.md)).

## Step 7 — Shortcut: upload the mapping.txt
If you have the `mapping.txt` for that build, the Inspector shows the real names instead of the obfuscated ones, and all the work above becomes a confirmation instead of an investigation.

We ask Claude:
> «Upload the fixture's mapping.txt.»

Under the hood, Claude calls:
```text
inspector_mapping {"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "version": "1.0",
  "classes": 3157
}
```
It returns `{pkg, version, classes}`. From now on, the trace, the heap and the state show `com.lordmacu.fixture.colision.dos.Firma`. But **you usually won't have it** (someone else's APK, no access to the build), and that's why the technique in the previous steps matters.

## The technique (in general)
In a release, obfuscated app **you don't search by name: you search by shape and by behavior**. R8 can rename classes, methods and fields, but it can't change what the code *is*:

- **What it implements or extends**: a library interface (`okhttp3.Interceptor`, `Runnable`) or a framework base class keeps its real name. `implements` and `assignableTo` take you from there to the obfuscated class.
- **What types it returns**: the signer returns `byte[]` or `String`; the encryptor, `byte[]`. `returns` with `[B` or `Ljava/lang/String;` narrows it down to a few classes.
- **What methods it declares and with what signature**: the JNI signature (`(Ljava/lang/String;Ljava/lang/String;)J`) is a fingerprint. If a name survives (`declares`), even better.
- **What annotations it carries** (`annotated`), or a fragment of a class name that survived (`nameContains`).

When two classes share a short name, the real identifier is the **full name with its package**, and the shape tells you which is which. Apply this when you want to capture, call or hook a class but the trace only shows you `a.b.c`. Once it's named, you can pass it to `inspector_capture`, `inspector_call` or `inspector_heap_find`. The lever is `inspector_classes`: it reads the shape of loaded classes without running their code (except `annotated`, which may run initializers).

## What we learned
- The short obfuscated name doesn't identify a class: two different packages can end up the same.
- `declares`, `returns` and `implements` find classes by what they do, not by what they're called.
- The full JNI signature that `inspector_classes` returns is what pins the right overload when capturing.
- With `inspector_heap_find` you go from the class to the live instance.
- Uploading the `mapping.txt` with `inspector_mapping` shows real names, but you don't need it to work.

## Tips
- Start with the most specific filter you know (`declares` with an unusual name, `implements` of a library interface) and leave `returns` for when you have nothing else.
- Always pass `"inApp": true` to exclude the framework and keep only the app's code.
- Narrow with `max` and paginate with `from` if the filter returns many classes.
- Launch the scenario (or use the app) before searching: `inspector_classes` only sees **loaded** classes.
- For classes in dex files decrypted in memory, try `nameContains`, which doesn't require `inApp` (see [Java heap](../mcp/heap-java.md)).
- Write down the full name you found: later builds may change it, and the obfuscated name is only valid for that version.

## Common errors
- Usage error when calling `inspector_classes` → you passed more than one filter (or none) → give exactly one of `implements`, `returns`, `assignableTo`, `declares`, `annotated`, `nameContains` or `all`.
- `total: 0` with `declares` → the class hasn't been loaded yet, or the method is obfuscated → trigger the scenario and repeat, or search by `returns`.
- It says there's no session → the app wasn't launched with the Inspector → `inspector_launch`.
- `inspector_methods` shows you a different method → you took the twin class → compare full names (Step 3).

## Next step
- Reference: [Java heap](../mcp/heap-java.md) and [getting started](../mcp/primeros-pasos.md).
- With the class named, capture its calls with `inspector_capture` (see [captures](../mcp/capturas.md)).

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario colision --ei n 20
inspector tool classes '{"pkg":"com.lordmacu.fixture","declares":"mkSumStrings","inApp":true}'
inspector tool classes '{"pkg":"com.lordmacu.fixture","nameContains":"m1.a","inApp":true}'
inspector tool classes '{"pkg":"com.lordmacu.fixture","returns":"J","inApp":true,"max":20}'
inspector tool methods '{"pkg":"com.lordmacu.fixture","class":"l1.a"}'   # sustituir l1.a por el nombre completo del primer classes
inspector tool heap_find '{"pkg":"com.lordmacu.fixture","class":"l1.a","max":5}'   # idem
inspector tool mapping '{"pkg":"com.lordmacu.fixture","path":"fixture/build/outputs/mapping/release/mapping.txt"}'
-->
