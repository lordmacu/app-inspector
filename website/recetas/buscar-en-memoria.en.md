# Find a key or a word in memory

<small>Level: Intermediate · ⏱ ~15 min · Tools: `inspector_native_find`, `inspector_native_read`, `inspector_find_value`, `inspector_modules`</small>

Today we start from something we already know (a host, a token, a leaked key) and find out **where it lives inside the process**. Knowing that "the app uses `api.ejemplo.test`" says nothing about who stores it or in what structure; knowing the address where it sits in memory does: from there you pull the thread (who reads it, who writes it, what is around it).

We do it by combining three tools: **search** (`inspector_native_find`), **read around** (`inspector_native_read`) and **cross-reference** the finding with the trace, the network and the heap (`inspector_find_value`).

## What we'll use
- `inspector_modules` — gives the process pid so reads go through root, without the agent ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_find` — searches memory for text or hex bytes and returns the addresses ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_read` — reads raw bytes around an address ([reference](../mcp/memoria-nativa.md)).
- `inspector_find_value` — searches the same text in the trace, network, heap, captures and state ([reference](../mcp/traza-y-estado.md)).
- `inspector_launch` — relaunches the app with a recording session, needed for the heap part of `find_value` ([getting started](../mcp/primeros-pasos.md)).

None of them requires *Allow call* («Permitir llamar» in the app) or *Allow intervene* («Permitir intervenir» in the app): everything is read-only.

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector (`inspector_apps` must list it).
- The `text` scenario creates a contact with the email `correo-fx@ejemplo.test` and keeps it retained in a static field: it ends up in memory **twice**, as a `String` and as a UTF-8 `byte[]`. It is our "known word":
  ```bash
  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario text
  ```
  (we'll launch it after Step 1, once the app is already recording).

## Step 1 — Launch with a recording session
The heap part of `find_value` needs a live session. Native searches by `pid` don't need it, but this way we have everything at hand.

We ask Claude:
> "Launch the test app with trace and wait until it is recording."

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
  "sessionId": 89,
  "pid": 10642
}
```
With `wait:true` you get `ready:true`, `sessionId` and `pid`. Now trigger the `text` scenario (command in Setup) and wait a couple of seconds.

## Step 2 — Get the pid
With `pid`, reads go through root and don't depend on the agent: they are more stable. If you already have the `pid` from Step 1, skip this step.

We ask Claude:
> "List the processes of com.lordmacu.fixture."

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Response (trimmed):
```json
{
  "processes": [
    {"pid": 10642, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}
  ]
}
```
Use the `pid` of the process with `main:true`. In the examples below we put `10642` (the one from this run); replace it with yours.

## Step 3 — Search for a word (text)
For strings (URLs, JSON, emails, names) we use `text:true`: the inspector encodes the word in UTF-8 and searches for those bytes.

We ask Claude:
> "Search the app's memory for the text correo-fx@ejemplo.test and give me up to 10 matches."

Under the hood, Claude calls:
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x21ffd600",
  "hits": [
    {"module": null, "address": "0x24c5798", "patternOffset": 16, "hex": "10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f", "ascii": "..tp....,.......correo-fx@ejemplo.test...\"vpwm+.....co"},
    {"module": null, "address": "0x24c57bc", "patternOffset": 16, "hex": "73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 00 00 00 00 d0 0b 76 70 00 00 00 00 05 00", "ascii": "st...\"vpwm+.....correo-fx@ejemplo.test........vp......"}
  ]
}
```
Each `hit` carries `address`, `module` (null or anonymous if it isn't a `.so`), `patternOffset` and ~16 bytes of context in `hex` and `ascii`. We expect at least two matches: in the real run exactly two came out (`0x24c5798` and `0x24c57bc`), the `String` and the `byte[]` (confirmed in step 7). Look at `truncated`, `scannedBytes` and `scannedTo`: they tell you whether the scan finished or was cut off by a limit.

## Step 4 — Continue the scan if it was truncated
The search has limits (512 MiB scanned, 15 s, `max` matches). If `truncated` is `true`, it doesn't mean "there is no more", but "I stopped here": you continue with `after` = `scannedTo` from the previous response.

We ask Claude:
> "Keep searching from where you left off last time."

Under the hood, Claude calls (replace `0x21ffd600` with the real `scannedTo`):
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10,"after":"0x21ffd600"}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x41ffac00",
  "hits": []
}
```
In this real run the first scan was indeed truncated (`scannedTo` `0x21ffd600`, after 512 MiB) and this second call added no matches (`hits:[]`; it truncated again at `0x41ffac00`): both copies of the text were in the first window. It is safe to repeat.

## Step 5 — Search for bytes (hex): the key difference
A key, an IV or a binary header **are not text**: they may contain non-printable bytes, or not be encoded as UTF-8. There you search by hex `pattern`, without `text`. To practice, we search for the same bytes of the word, but written as hex (`636f7272656f2d667840656a656d706c6f2e74657374`); it must give the **same addresses** as Step 3.

We ask Claude:
> "Search the app's memory for these bytes in hex: 636f7272656f2d667840656a656d706c6f2e74657374."

Under the hood, Claude calls:
```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"636f7272656f2d667840656a656d706c6f2e74657374","max":10}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "pid": 10642,
  "truncated": true,
  "scannedBytes": 536870912,
  "scannedTo": "0x21ffd600",
  "hits": [
    {"module": null, "address": "0x24c5798", "patternOffset": 16, "hex": "10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f", "ascii": "..tp....,.......correo-fx@ejemplo.test...\"vpwm+.....co"},
    {"module": null, "address": "0x24c57bc", "patternOffset": 16, "hex": "73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 00 00 00 00 d0 0b 76 70 00 00 00 00 05 00", "ascii": "st...\"vpwm+.....correo-fx@ejemplo.test........vp......"}
  ]
}
```
Rule of thumb: **text** for what you read as a word (host, JSON, ASCII token); **hex** for what you only know as bytes (a 16/32-byte key that leaked to you, an IV, a *magic number*). A pattern can be 1..256 bytes long: use a distinctive prefix if the key is long.

## Step 6 — Read around the finding
An address alone tells you nothing; what surrounds it does (another string stuck next to it, a length, a neighboring field). We take the `address` of a hit and read a few bytes before it.

We ask Claude:
> "Read 96 bytes of memory starting 32 bytes before the first match."

Under the hood, Claude calls (replace the address with yours minus 0x20):
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":10642,"address":"0x24c5778","length":96}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "pid": 10642,
  "address": "0x24c5778",
  "length": 96,
  "module": null,
  "hex": "88 57 4c 02 b0 57 4c 02 d0 13 40 02 00 00 00 00 10 fd 74 70 00 00 00 00 2c 00 00 00 00 00 00 00 63 6f 72 72 65 6f 2d 66 78 40 65 6a 65 6d 70 6c 6f 2e 74 65 73 74 00 00 e8 22 76 70 77 6d 2b 88 16 00 00…",
  "ascii": ".WL..WL...@.......tp....,.......correo-fx@ejemplo.test...\"vpwm+.....correo-fx@ejemplo.test......"
}
```
It returns `hex` and `ascii`. In an ART `String` object you'll see the object header and the length before the text; in the `byte[]`, its length and then the bytes. If the range falls in an unreadable area, the tool responds with an error: shorten `length` or move the address.

## Step 7 — Cross-reference with trace, network and heap
We already know *where* it is. Now we ask *who produced it and who else holds it*: `find_value` searches the same text in the trace (origin), the live Java heap, the captures and the state.

We ask Claude:
> "Where does correo-fx@ejemplo.test come from and which heap objects contain it?"

Under the hood, Claude calls:
```text
inspector_find_value {"pkg":"com.lordmacu.fixture","text":"correo-fx@ejemplo.test","where":"heap"}
```

Response (trimmed):
```json
{
  "heap": {
    "sessionId": 89,
    "pauseMs": 913.5,
    "total": 2,
    "truncated": false,
    "hits": [
      {
        "handle": 1,
        "class": "java.lang.String",
        "kind": "string",
        "offset": 0,
        "excerpt": "correo-fx@ejemplo.test",
        "retainers": [
          {"kind": "field", "handle": 3, "class": "com.lordmacu.fixture.mem.Contacto", "hash": 231144963, "hashHex": "dc6fe03", "via": "correo"}
        ]
      },
      {
        "handle": 2,
        "class": "[B",
        "kind": "byte[]",
        "offset": 0,
        "excerpt": "correo-fx@ejemplo.test",
        "retainers": [
          {"kind": "field", "handle": 3, "class": "com.lordmacu.fixture.mem.Contacto", "hash": 231144963, "hashHex": "dc6fe03", "via": "firma"}
        ]
      }
    ]
  }
}
```
`heap` shows the instances that contain the text (the `String` and the `byte[]` of the `Contacto`, with their handle). With that handle you can continue with `inspector_heap_find`/`inspector_object` to see which object retains it, and with the `origin` (if the method that produced it is traced) find out who made it. If `heap.truncated` carries `scannedTo`, repeat with `after` just like in Step 4.

## What we learned
- `inspector_native_find` turns "I know this exists" into "it is at this address", without needing symbols or code.
- **Text vs. hex**: `text:true` for strings; hex for keys, IVs and any raw byte.
- A Java word is usually in memory **several times** (`String`, `byte[]`, copies). Each hit is a different clue.
- Finding an address is only the start: `native_read` gives the context and `find_value` cross-references it with trace, network and heap.
- Paginating with `after`=`scannedTo` avoids confusing "truncated" with "doesn't exist".

## The technique (in general)
**Problem it solves.** In a release, obfuscated app you can't search for the name of a class or method you don't know. But you almost always know *some piece of data*: a host you saw on the network, a token on screen, a leaked key, an identifier. Data isn't obfuscated the way code is: to be used, it has to exist, sooner or later, in the clear in the process memory.

**How to recognize when to apply it.** When you have a concrete value and are missing the *context*: who stores it, in what structure, whether it is a constant embedded in a `.so` or data computed at runtime. Also when you search by name and find nothing (obfuscated class), but the data is readable.

**The lever.** `inspector_native_find` is the magnifying glass over memory; the text/hex choice decides what you'll find:
- **Text** (`text:true`): URLs, hosts, JSON, ASCII tokens. Easy, but it only sees the UTF-8 encoding; a text stored as UTF-16 won't match (search for the equivalent hex bytes if you suspect that).
- **Hex**: keys, IVs, *magic numbers*, structures. If you only know part of the key, search for a prefix.

**Narrowing down.** With `module` (the suspect `.so`) you search only its data: much faster and with less noise. Without `module` you sweep all readable memory, including the ART heap: useful to see *how many times* it appears. `from`/`to` narrow by range and `after` resumes.

**Pulling the thread.** With the address in hand: `inspector_native_read` for the surroundings; `inspector_find_value` for the Java side (trace, network, heap); and, if the address is data that someone consumes, watching it (`inspector_native_hwbp_watch` / `inspector_state watch-native`) tells you which code reads or writes it.

**Caution.** A single hit proves nothing: it can be the inspector's own copy, a log or a cache. Look at the `module` and the region, and confirm through a second route (the value also shows up in the trace or on the network).

## Tips
- Start with text using a **long, distinctive** word; short ones give dozens of false positives (small `max` at first).
- Use `pid` (from `inspector_modules procs:true`) so the search goes through root and doesn't depend on the agent.
- If you know the `.so`, pass `module`: you go from "512 MiB and 15 s" to milliseconds.
- For a long key, search for an 8–16 byte **prefix**; the pattern accepts up to 256 bytes.
- Repeat the search after running the action that creates the data: if the value doesn't exist in memory yet, it won't show up.
- Hits carry ~16 B of context: it often already tells you whether it is the key, a field name or garbage, without calling `native_read`.

## Common errors
- Empty `hits` even though the value "should be there" → it hasn't been created yet, or it is in another encoding (UTF-16, base64) → run the action first, or search for the hex bytes of the other encoding.
- `truncated:true` and few results → you hit the byte, time or `max` limit → repeat with `after` = `scannedTo`, or narrow with `module`/`from`/`to`.
- Usage error when searching text → the text exceeds 128 characters (or 300 UTF-8 bytes) → use a shorter fragment.
- `native_read` fails → part of the range isn't mapped or isn't readable → reduce `length` or move the address.
- `find_value` without `heap` or with `unavailable` → there is no live recording session → relaunch with `inspector_launch` and `wait:true`.
- Too many identical hits → the value is copied many times (caches, logs) → don't look for "the only one": classify by `module`/region.

## Next step
- [Locate cryptography in native memory](cripto-en-memoria.md): when you don't know the data but you do know the shape of the algorithm.
- [Find out where a value came from](rastrear-un-valor.md): the `find_value` half in detail.
- [Watch a value](vigilar-un-valor.md): once the field is located, see who writes it.
- Reference: [native memory](../mcp/memoria-nativa.md), [Java heap](../mcp/heap-java.md) and [trace and state](../mcp/traza-y-estado.md).

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"wait":true}'
# esperar ~20 s
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario text
# esperar a "text-done" en logcat (-s fixture:I) y ~3 s más
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
# usar el pid con main:true en las siguientes (sustituir 10642)
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10}'
# si truncated:true, usar su scannedTo (sustituir 0x21ffd600); si no, anotar el resultado igualmente
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"correo-fx@ejemplo.test","text":true,"max":10,"after":"0x21ffd600"}'
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":10642,"pattern":"636f7272656f2d667840656a656d706c6f2e74657374","max":10}'
# tomar address del primer hit de texto y restarle 0x20 (sustituir 0x24c5778)
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":10642,"address":"0x24c5778","length":96}'
inspector tool inspector_find_value '{"pkg":"com.lordmacu.fixture","text":"correo-fx@ejemplo.test","where":"heap"}'
inspector tool inspector_stop '{"pkg":"com.lordmacu.fixture"}'
-->
