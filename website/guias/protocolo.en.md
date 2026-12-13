# Binary protocol (agent ↔ Inspector)

Full specification of the binary format between the JVMTI agent (`agent/src/wire.*`, `emitter.cpp`, `server.cpp`) and the Inspector (`app/.../wire/`). Protocol version: **3**. Everything is **little-endian**.

!!! info "Summary and tools"
    For an overview of the protocol, see [How it works inside](../guias/como-funciona.md). The tools that use it (so you do not have to speak it by hand) are in the [MCP](../mcp/index.md).

## Transport

- **Abstract** Unix socket `@inspector.<pid>` that the agent opens at `VMInit` (only in the requested process).
- Authentication: `SO_PEERCRED`; only the Inspector's uid or root. Anyone else is closed without a reply.
- **One client at a time.** Configuration is per connection: when the client leaves, the agent turns capture off, resets `LIMITS` to its defaults (4096 / 64 KiB) and the filter to the boot one (see [Filters](#filters)). A new client receives `HELLO` again.
- No send timeout in the agent: if the client does not read, the sender keeps draining into a pending send buffer (up to 8 MiB); beyond that it goes back to blocking send and the per-thread rings drop and count (it arrives in `DROPPED`). A dead client gives EOF/EPIPE.
- **Two channels** with their own budgets: *trace* (`ENTER`/`EXIT`/`THREAD`/…) and *hooks* (`HOOK_DEF`/`HOOK`). Each thread has one ring per channel (trace 128 KiB, hooks 256 KiB) and the backlog without a client is bounded per channel (trace 32 MiB, hooks 8 MiB), so a trace "from boot" does not starve the hooks. Drops are counted per channel.
- A hooks frame of 16 KiB or more (or one that does not fit in its thread's ring) goes outside the ring, into its own buffer with a global budget of 8 MiB; the ring keeps a marker in its place, so per-thread order is preserved.

## Frame

```
u32 len | u8 type | payload        (len = 1 + payload size)
```

- `str` = `u32 n` + `n` UTF-8 bytes (no terminator).
- Maximum size: the Inspector rejects `len` < 1 or > 16 MiB; the agent rejects commands > 64 KiB.

## Agent → Inspector

| type | name | payload |
|---|---|---|
| 0x01 | HELLO | `u16 version` (=3; a phase 1 agent sends 1 and a phase 2 one, 2), `u32 pid`, `str proceso`, `u8 captureOn` |
| 0x02 | METHOD_DEF | `u64 key`, `str classSig` (`Lcom/x/Y;`), `str name`, `str sig` (JNI descriptor) |
| 0x03 | ENTER | `u64 ts` (ns, CLOCK_MONOTONIC), `u32 tid`, `u16 depth`, `u64 key`, `u8 argc`, `value × argc` |
| 0x04 | EXIT | `u64 ts`, `u32 tid`, `u16 depth`, `u64 key`, `u8 threw`, `value` (VOID if threw) |
| 0x05 | DROPPED | v2: `u64 total`, `u64 traza`, `u64 ganchos` (total = trace + hooks). v1: only `u64 total` (8 bytes; the Inspector reads it as all trace). Accumulated since process start (not a delta). `ganchos` includes the by-design caps (exceptions 100/s, log/sql/prefs.get per second, ambiguous, busy): a value > 0 does not imply lost network traffic. Unchanged in v3; pending for a future version: a separate network-only counter (`gNetDropped` already exists in the agent) |
| 0x06 | THREAD | `u32 tid`, `str nombre` |
| 0x07 | HOOK_DEF | `u16 hookId`, `str categoría`, `str nombre` (v2; a hook unavailable on this Android version is announced with the name `"(no disponible) …"`; one turned off by an agent option, e.g. `exception.catch` with `exc=1`, with `"(desactivado) …"`, which does not change during the session) |
| 0x08 | HOOK | `u64 ts`, `u32 tid`, `u16 hookId`, `u8 fase` (0 entry, 1 return), `u64 objId` (identity of the socket/object), `u8 n`, `value × n` (v2) |
| 0x09 | HOOKS_RESULT | v3, reply to `HOOKS_ADD`: `u32 reqId`, `u8 status` (0 ok; 1 rejected: more than 64 lines, nothing is installed; 2 no breakpoint capabilities or `hooks=0`), `u16 n`, `(u16 hookId, u8 estado) × n` in the requested order; state 0 installed, 1 pending (class not loaded yet), 2 unavailable, 3 invalid line (`hookId` = `0xFFFF`); a 2 without a `HOOK_DEF` (cap of 256 dynamic ones, string store full or `HOOK_DEF` registry full) also carries `0xFFFF`. Each `hookId` other than `0xFFFF` has its `HOOK_DEF`. A `HOOK_DEF` with no prefix does **not** imply an armed hook: pending fixed hooks do not send `HOOK_DEF` (it goes out when armed), but dynamic ones do (one when they become pending and another when armed or left "(no disponible)"); the real state of a dynamic one is given by `HOOKS_RESULT`. Dynamic hooks use ids from `0x4000` |
| 0x0A | NATIVE_LIBS | v3 (without bumping the version): `u16 n`, `(u8 tipo, str nombre, str ruta) × n` — **always the complete set** and never empty of native network libraries (1 flutter, 2 dart-aot, 3 cronet, 4 own-ssl, 5 unity, 6 webview). It goes out on the hooks channel from the `inspector-scan` thread (at boot, after a `lib.load`, every 30 s and when a client connects; only if the set changed or there is a new client). A library loaded by `dlopen` from native code shows up in the 30 s fallback or on reconnect. An Inspector without support skips it and counts it like any unknown type. Golden frame `[(3,"a","b")]`: `0e000000 0a 0100 03 01000000 61 01000000 62` |

### Phase 5 messages (memory)

| type | name | payload |
|---|---|---|
| 0x0B | AGENT_CAPS | v3 (phase 5): `u32 bits`. Sent right after `HELLO` on **every** connection (and again if they change). Bits: 1 heap (histogram, instances, objects, retained by, statics), 2 allocations, **64 captures** (the agent understands the `capture` category), **128 text search**, **4 intervention**, **8 steps**, **16 return early** (the three from phase 7: only with `allow intervene`, see [Intervention](#intervention-phase-7); 32 belongs to phase 9), **256 live state** (the agent watches fields with `can_generate_field_modification_events`; only announced if the device grants the capability), **512 state commands** (accepts `STATE_WATCH`/`STATE_UNWATCH`, see [Live state](#live-state)), **1024 containers** (accepts `STATE_FRAMEWORKS`; only with the dynamic hooks engine ready and `can_access_local_variables`, without which `this` cannot be read and all containers would fall to `objId` 0). An agent without this message is old: the Inspector sends no memory commands. **`AGENT_CAPS` enables the memory commands**: only those of the announced bit are sent |
| 0x0C | REPLY_STATUS | `u32 reqId`, `u8 status`, `u32 count`, `u64 pausaNs`, `str mensaje`. `status`: 0 ok, 1 busy, 2 unsupported, 3 does not exist (expired handle), 4 JVMTI error (`mensaje` with the code), 5 truncated (limit, time budget or reply queue), 6 invalid argument, **7 not paused**, **8 incompatible type**, **9 not allowed** (phase 7, see [Intervention](#intervention-phase-7)), **10 ambiguous class signature**, **11 the app threw an exception**, **12 timed out** (phase 9, see [API](#api-phase-9)) |
| 0x0D | HEAP_HISTO_RESULT | `u32 reqId`, `u64 pausaNs`, `u64 objetos`, `u64 bytes`, `u16 n`, `(str classSig, u64 count, u64 bytes) × n` |
| 0x0E | HEAP_OBJECT | `u32 reqId`, `u64 handle`, `str classSig`, `u32 hash`, `u64 tamaño`, `u32 largoArreglo` (`0xFFFFFFFF` not an array; **`0xFFFFFFFE` statics view** of a class, with `tamaño` = class state and class `handle` = `1<<62 \| id`), `u32 desde`, `u16 n`, `(str nombre, str tipo, value) × n` |
| 0x0F | HEAP_REFS | `u32 reqId`, `u8 status`, `u16 n`, `(u8 tipo, u64 handle, str classSig, u32 hash, str vía) × n`. `tipo`: 0 object field (`vía` = name or `[i]`), 1 global JNI root, 2 system class, 3 thread, 4 stack local, 5 monitor, 6 other root (`handle` 0) |
| 0x10 | ALLOC_STATS | `u32 reqId`, `u8 status`, `u64 duraciónNs`, `u32 cadaN`, `u64 totalObjetos`, `u64 totalBytes`, `u64 muestreados`, `u64 perdidos`, `u16 nc`, `(str classSig, u64 count, u64 bytes) × nc`, `u16 ns`, `(str classSig, u64 count, u64 bytes, u8 nf, (str clase, str método, i32 línea, i32 pc) × nf) × ns`. `pc` = the frame's `jlocation` (code index in 16-bit units, same as the pc of exceptions); `-1` in natives or if unknown. With `línea ≤ 0` (release APK without a line table) the Inspector recovers it with R8's pc ranges |

Golden frames (`memwire_test` and `WireDecoderTest`):

- `REPLY_STATUS` (reqId 7, status 0, count 3, pause 16, `"ok"`) = `18000000 0c 07000000 00 03000000 1000000000000000 02000000 6f6b`
- `AGENT_CAPS` (bits 3) = `05000000 0b 03000000`
- `HEAP_OBJECT` (reqId 2, handle 5, `"La;"`, hash 9, size 16, not an array, from 0, field `x:I = 7`) = `39000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 01000000 78 01000000 49 02 07000000`

**Reply path (v3, phase 5)**: memory replies do not go through the rings: they go to the same current-client queue as `HOOKS_RESULT`, with their own budget (frame ≤ 1 MiB, queue ≤ 4 MiB, of which 64 KiB are only for `REPLY_STATUS`; the 256 KiB of `HOOKS_RESULT` are untouched). They go out after `HELLO`, `AGENT_CAPS` and the `HOOK_DEF`s, before what was drained from the rings. An agent thread that replies saves the client generation when it receives the command and is discarded if it changed: nothing crosses to the next connection. A client that does not read leaves the queue full and the producer gets "does not fit" (backpressure): the agent closes with `REPLY_STATUS` 5 and sends no more data frames for that request.

**Statics view** (`HEAP_OBJECT` with `largoArreglo = 0xFFFFFFFE`): `tamaño` carries **the raw bits of JVMTI's `GetClassStatus`** (1 verified, 2 prepared, **4 initialized** = `JVMTI_CLASS_STATUS_INITIALIZED`, 8 error, 16 array, 32 primitive). Without bit 4 the class is loaded but uninitialized: the agent reads no static (its `<clinit>` never runs) and every field goes `UNREADABLE`. `handle` = the class tag (`1<<62 | id`); the fields are only the statics declared in that class, in `GetClassFields` order, and `OBJ_OPEN` with that handle and `índice = i` opens static `i` (object or array; primitive, `String`, `null` or uninitialized class → status 6). The view is paged like an object: cap of 512 statics from `desde` (`OBJ_OPEN` with `índice = 0xFFFFFFFF` and `desde = n`); if some were left unsent, the final `REPLY_STATUS` is 5 ("there are more statics").

**Owners tail (optional, without bumping the version)**: an object `HEAP_OBJECT` (not an array, not statics, not a text excerpt) may end with `u16 k`, `str clase × k` (distinct signatures) and `u16 índice × n` (one per field, in order): the class that **declares** each field, needed because R8's mapping lists a renamed field only under its declaring class. An old Inspector ignores the extra bytes; an old agent does not send it and the Inspector translates against the real class (`HeapField.owner = null`). `capture` copies (`CopyCodec`) do not carry it yet.

**Handles and indexes**: an object `HEAP_OBJECT` lists the instance fields of the real class upward (each class in `GetClassFields` order, no statics, cap 512 from `desde`); an array, a page of 100 elements from `desde` (`"[i]"`). `OBJ_OPEN.índice` is the position in that list. The object handles a client saw are deleted when it leaves (before serving the next client's first request); an object that already had a handle keeps it. Cap: 100 000 handles per connection, no LRU; when reached, everything that would tag new objects answers 5 with "cap of 100 000 handles on this connection: close and reopen the session". An object with more than 512 fields from `desde` (or that does not fit in the frame) closes with `REPLY_STATUS` 5. A field's `HEAP_REFS.vía` is resolved with `FollowReferences` numbering (JVMTI spec); if that is not possible, `"campo #n"`.

!!! warning "Side effect"
    The `hash` of each `HEAP_OBJECT`/`HEAP_REFS` comes from `GetObjectHashCode`, which **installs** the object's identity hash if it did not have one yet (in ART it may inflate the lock word of an object locked to a monitor). It does not change the app's behavior, but it is the only thing the query writes into an object besides its JVMTI tag.

**Status codes** (the same in `REPLY_STATUS.status` and `HEAP_REFS.status`):

| status | meaning |
|---|---|
| 0 | ok |
| 1 | busy (another memory query in progress; the server thread answers it instantly) |
| 2 | unsupported (agent without the capability or function from another task, e.g. text or allocations on an agent that does not announce them) |
| 3 | does not exist (expired handle: the collector freed the object; or no class loaded with that signature) |
| 4 | JVMTI error (`mensaje` with the code) |
| 5 | truncated (there was more than `max`, time ran out —10 s per heap walk, 5 s for retained— or the reply queue filled up) |
| 6 | invalid argument (incompatible flags, index out of range, opening a primitive, `String`, `null` or a static of an uninitialized class) |

The full class registry (64 Ki) also gives 5, with its message.

**`REPLY_STATUS` with a full queue**: `inspector-mem` retries sending it every 10 ms while the same client stays connected without reading (no time limit; a reply from another generation is discarded). A client that does not read leaves that thread spinning for the whole connection.

**`OBJ_REFERRERS` always ends in `REPLY_STATUS`**: `HEAP_REFS` (status 0, or 5 if cut by `max`, by time or by the frame cap) followed by `REPLY_STATUS` with the same status, `count` = referrers sent and `pausaNs` = how long `FollowReferences` took (to report the pause). Expired handle → only `REPLY_STATUS` 3, no `HEAP_REFS`. Class handle → only `REPLY_STATUS` 6 ("retained by of a class: not available": ART does not report who references a `Class` object). If the `HEAP_REFS` did not fit in the queue, only `REPLY_STATUS` 5 arrives.

### Text search (`HEAP_FIND` flag 4)

For each match, a `HEAP_OBJECT` followed by its `HEAP_REFS` (same `reqId`), in handle order; then `REPLY_STATUS`. The `HEAP_OBJECT` is the String, `char[]` or `byte[]` that matched and carries four synthetic fields, in this order:

| field | type | value |
|---|---|---|
| `(texto)` (String and `char[]`) or `(bytes)` (`byte[]`) | `Ljava/lang/String;` / `[B` | the **excerpt**: a window of up to 400 units starting 48 before the match; `desde` = its start. The `STRING` is in modified UTF-8; it sets `truncated` if the excerpt does not reach the end of the text or exceeds `LIMITS`. The `BYTES` carries `totalLen` = what remains of the array from `desde` (`truncated` if there is more than the excerpt) |
| `(posición)` | `I` | where it matched, in the whole text: UTF-16 units (String, `char[]`) or **bytes** (`byte[]`). The index within the excerpt is `posición - desde` |
| `(codificación)` | `Ljava/lang/String;` | `utf8`, `utf16le`, `utf16be` or `raw` (`byte[]`: the one that matched; if UTF-16LE and BE fall one byte apart it is the same misaligned text and the even position is kept, otherwise the lower one) or `utf16` (String and `char[]`) |
| `(largo)` | `I` | length of the match in the same units as `(posición)` (in a UTF-16 `byte[]` it is 2 bytes per character) |

Arrays carry the real `largoArreglo`; the String, `0xFFFFFFFF`. Caps: `max` ≤ 1000 matches (default 100) and also `free handles / 9` (each match may tag up to 8 retainers). Each `HEAP_REFS` brings up to 8 retainers; its `status` is 5 if there were more than 8, if the 5 s of `FollowReferences` ran out or if it failed (in that case with no retainers): it only flags the retainers of **that** match, it does not cut the search. Stack and local JNI roots carry the method as `vía`. `REPLY_STATUS.count` = matches found (it may be greater than the pairs sent if the collector freed some before sending); `pausaNs` = heap walk + `FollowReferences`; status 5 if there was more than `max`, 10 s ran out (the cap is measured between objects and also inside large arrays every 64 Ki positions) or the queue filled up. `FollowReferences` failing or running out of its 5 s does **not** set 5 here (each `HEAP_REFS` already says so). `ci` folds ASCII and Latin-1 (`A-Z`, `À-Þ` except `×`) in String, `char[]` and UTF-16 inside `byte[]`; in UTF-8 `byte[]` only ASCII (with a full queue no more pairs go out and the object without its `HEAP_REFS` is discarded).

**No cancellation**: there is no command to cancel a walk. A request already taken by the memory thread continues until it finishes or times out (10 s / 5 s); meanwhile any other memory command receives `REPLY_STATUS` 1 (busy). If the client leaves, whatever that request answers is discarded (client generation), a request not yet taken is skipped without running, and when the thread becomes free it deletes that client's object handles.

### Guaranteed order

Per connection. On each round (every 20 ms or earlier if a ring fills) the sender sends, in this order:

1. **`HELLO`** (only on the first round of the connection).
2. **`HOOK_DEF`** (on the first round the whole registry; afterward, those registered since the previous round).
3. **Replies** (`HOOKS_RESULT`, v3).
4. **Backlog** accumulated without a client (only on the first round: ≤ 32 MiB of trace + ≤ 8 MiB of hooks, complete frames).
5. **Rings** (what was drained in that round, live).

Neither `HOOK_DEF`s nor replies go through rings or backlog: `HOOK_DEF`s go to a registry that is resent after each `HELLO`, and replies go to a queue of the current client (≤ 64 KiB per frame, 256 KiB in total; with no client or when full they are discarded; when the client leaves it is emptied, so a reply never reaches another client). Consequences:

- Each `key` has its `METHOD_DEF` before its first `ENTER`/`EXIT` **on that connection**, and each `hookId` has its `HOOK_DEF` before its first `HOOK` on that connection.
- Every `HOOK_DEF` the agent registered before replying arrives before the reply.
- A `HOOK` from a hook just added with `HOOKS_ADD` **may arrive before** its `HOOKS_RESULT`: the hook is armed before the reply is queued, and if it fires, its event may be drained in an earlier round. Its `HOOK_DEF` always arrives before both. The Inspector must not assume "reply before events".

Hooks are always active (they do not depend on `START`). Each thread emits its `THREAD` before its first event after a client connects and after each `START` (and on birth, if capture is on). Execution order is guaranteed only **within one thread and one channel** (trace or hooks): each channel has its own ring and they drain separately, so a `HOOK` that happened between an `ENTER` and its `EXIT` may arrive after the `EXIT`. Across channels and across threads there is no total order: use `ts`.

### Values (`value` = `u8 tag` + data)

| tag | type | data |
|---|---|---|
| 0 | VOID | — |
| 1 | NULL | — |
| 2 | INT | `i32` |
| 3 | LONG | `i64` |
| 4 | FLOAT | `f32` |
| 5 | DOUBLE | `f64` |
| 6 | BOOL | `u8` |
| 7 | CHAR | `u16` (UTF-16) |
| 8 | STRING | `u8 truncated`, `str` (cut at `LIMITS` bytes without splitting a UTF-8 character) |
| 9 | OBJECT | `str classSig`, `u32 identityHash` |
| 10 | ARRAY | `str classSig`, `u32 length`, `u32 identityHash` |
| 11 | BOXED | `str classSig`, `value` (nested, depth ≤ 8) |
| 12 | UNREADABLE | — (could not be read without running app code) |
| 13 | BYTES | `u8 truncated`, `u32 totalLen` (original length, unsigned), `u32 n`, `n` bytes (n = min(totalLen, maxBytes); the reader rejects n > totalLen; v2) |

Golden frame of `HOOKS_RESULT` (reqId=7, status=0, `[(0x4000, installed), (0x4001, unavailable)]`):

```
0e000000 09 07000000 00 0200 0040 00 0140 02
```

Golden frame of `HOOK` (ts=1, tid=2, hookId=3, fase=1, objId=4, values=[BYTES "hi" not truncated of length 2]):

```
25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869
```

!!! note "The agent does not run app code"
    Values are read only with JNI/JVMTI: the agent never runs the app's Java code (not even `toString()`).

## Inspector → agent (commands)

| type | name | payload |
|---|---|---|
| 0x81 | START | — turns on MethodEntry/Exit |
| 0x82 | STOP | — turns them off |
| 0x83 | FILTERS | `u16 n`, `str × n` (include), `u16 m`, `str × m` (exclude); dotted prefixes (`com.foo.`) |
| 0x84 | LIMITS | `u32 maxStringBytes` [+ `u32 maxBytes`] — cap of STRING and BYTES per value; the agent bounds both to 64 KiB. With the 4-byte payload (v1) `maxBytes` stays as it was; any other length that is not 4 or 8 cuts the connection |
| 0x85 | HOOKS_ADD | v3: `u32 reqId` (≠ 0 by convention; the agent does not validate it and replies with the same `reqId`, also if it is 0), `u16 n` (≤ 64; more → `HOOKS_RESULT` status 1), `str línea × n` (see [Hook grammar](#hook-grammar-v3)). Reply: `HOOKS_RESULT` with the same `reqId`. Idempotent: a line whose (class, method, signature) already exists returns the existing `hookId`. Only to agents that announced v3. The whole frame must fit in 64 KiB (`Commands.hooksAdd` requires it): a bigger one cuts the connection |

Golden frame of `HOOKS_ADD` (reqId=1, lines=`["a"]`):

```
0c000000 85 01000000 0100 01000000 61
```

### Phase 5 commands (memory)

| type | name | payload |
|---|---|---|
| 0x86 | HEAP_HISTO | phase 5: `u32 reqId`, `u16 top`. Reply: `HEAP_HISTO_RESULT` (or `REPLY_STATUS` if it fails) |
| 0x87 | HEAP_FIND | `u32 reqId`, `str classSig`, `u32 max`, `u8 flags` (1 subclasses, 2 filter by hash, **4 text**, **8 classes**), `u32 hash`; **only with flag 4** follow `u8 dónde` (1 `String`, 2 `char[]`, 4 `byte[]`), `u8 modo` (1 case-insensitive, 2 raw-bytes pattern), `u32 n` (1–256), `n` pattern bytes. 4 and 8 are mutually exclusive and with 1/2 (otherwise status 6) and with 4 the `classSig` is empty. One `HEAP_OBJECT` per object and at the end `REPLY_STATUS` (count = total; 5 if there was more than `max`). With flag 4 each match arrives as **a pair** of the same `reqId`: `HEAP_OBJECT` and the `HEAP_REFS` of who retains it. With 8, one "class view" `HEAP_OBJECT` (`largoArreglo = 0xFFFFFFFE`) per loaded class with that signature |
| 0x88 | OBJ_OPEN | `u32 reqId`, `u64 handle` (of an object, or **of a class** with bit 62: statics), `u32 índice` (`0xFFFFFFFF` = the object itself or the class view), `u32 desde`. Ends in `REPLY_STATUS` |
| 0x89 | OBJ_REFERRERS | `u32 reqId`, `u64 handle`, `u16 max`. Reply: `HEAP_REFS` and then always `REPLY_STATUS` (with `pausaNs`); expired handle → only `REPLY_STATUS` 3; class handle → only `REPLY_STATUS` 6 |
| 0x8A | ALLOC_START | `u32 reqId`, `u32 cadaN`, `u32 maxMs`. `REPLY_STATUS` at start and `ALLOC_STATS` at the end, both with their `reqId` |
| 0x8B | ALLOC_STOP | `u32 reqId`. Ends in `REPLY_STATUS` |

Golden frames of `HEAP_FIND`:

- (reqId 1, `"La;"`, max 200, flags 3, hash 42): `15000000 87 01000000 03000000 4c613b c8000000 03 2a000000`
- text (reqId 4, `""`, max 100, flags 4, hash 0, dónde 7, modo 1, pattern `"fx"`): `1a000000 87 04000000 00000000 64000000 04 00000000 07 01 02000000 6678`

All memory commands carry `reqId ≠ 0` and a malformed one (or with `reqId` 0) cuts the connection.

The agent **ignores** commands it does not know (unknown type = no-op); a malformed frame of a known type cuts the connection.

## Intervention (phase 7)

The protocol version **stays at 3**. Messages `0x11-0x14` and commands `0x8C-0x95`, the next free ones after those of phase 5 (phase 9 uses `0x16-0x17` and `0x97-0x98` and leaves `0x15` / `0x96` unused; there are C++ and Kotlin tests that fail if two constants collide).

!!! warning "Only with `allow intervene`"
    Intervention commands are accepted only with `allow intervene` in the boot file (`cfg=`): without that line the agent answers `REPLY_STATUS` 9 "not allowed", does not request the extra capabilities and `AGENT_CAPS` does not announce bits 4/8/16. The Inspector does not send any of this without the app setting either.

All commands carry `u32 reqId ≠ 0`; a malformed one (reqId 0, extra bytes, out-of-range value) cuts the connection, like the memory ones.

### `ivalue` (input value)

`u8 kind` + data. **The `kind`s are their own space: they are not the value tags of `HOOK`.**

| kind | type | data |
|---|---|---|
| 0 | null | — |
| 1 | int | `i32` |
| 2 | long | `i64` |
| 3 | float | `f32` |
| 4 | double | `f64` |
| 5 | boolean | `u8` 0/1 |
| 6 | char | `u16` |
| 7 | byte | `i8` |
| 8 | short | `i16` |
| 9 | String | `str` |
| 10 | handle | `u64` (already tagged object) |
| 11 | boxed | `str classSig` + a single-level **primitive** `ivalue`; the class must be the matching `java.lang` one: `Integer` with int, etc. |

A boxed inside another boxed, or with a non-primitive or mismatching interior, is malformed. Golden frames: String `"hi"` = `09 02000000 6869`, int 42 = `01 2a000000`, handle 5 = `0a 0500000000000000`.

`local` = `str nombre`, `str firma`, `u16 slot`, `u64 handle` (0 if not an object or null), `value` (the one from `HOOK`).

### Agent → Inspector messages

| type | name | payload |
|---|---|---|
| 0x11 | IV_PARKED | `u32 parkId`, `u16 bpId`, `u8 motivo` (0 point, 1 step), `u64 ts`, `u32 tid`, `u32 timeoutMs`, `u64 thisHandle` (0 if static), `u16 nf`, `(str clase, str método, str firma, i64 location, i32 línea) × nf`, `u16 nl`, `local × nl` (frame 0) |
| 0x12 | IV_RESUMED | `u32 parkId`, `u8 motivo` (0 order, 1 timed out, 2 undo all, 3 client disconnected), `u64 pausaNs` |
| 0x13 | IV_FRAME | `u32 reqId`, `u32 parkId`, `u16 depth`, `u16 nl`, `local × nl` — reply to `IV_INSPECT` (it is a `Reply`) |
| 0x14 | IV_EVENT | `u64 ts`, `u32 tid`, `u8 tipo`, `u16 ruleId`, `u64 objId`, `str detalle` |

`IV_EVENT.tipo`:

| tipo | meaning |
|---|---|
| 0 | returned |
| 1 | argument changed |
| 2 | local changed |
| 3 | network response served |
| 4 | ALPN downgraded |
| 5 | main thread blocked by a parked thread |
| 6 | hit without pausing (limit of 4 parked threads) |
| 7 | external call (phase 9) |
| 8 | rule not applied (`detalle` = reason; also "ambiguous connection" if two live connections share `objId`) |

Output paths: `IV_PARKED`, `IV_RESUMED` and `IV_FRAME` go out through the reply queue (`emitterReply(gen, …)`, also from the parked thread; if the client that paused it is gone, they are discarded). `IV_EVENT` goes out through the rings, **hooks channel** (`channelOf(0x14) = Hooks`; drops are counted). A reply frame fits in 64 KiB.

Golden frame of `IV_EVENT` (ts 1, tid 2, tipo 3, ruleId 4, objId 5, `"ok"`): `1e000000 14 0100000000000000 02000000 03 0400 0500000000000000 02000000 6f6b`.

### Inspector → agent commands

| type | name | payload |
|---|---|---|
| 0x8C | IV_BP_SET | `u32 reqId`, `u16 bpId`, `str classSig`, `str método`, `str firma`, `i32 línea` (−1 = entry), `u8 flags` (1 once, 2 main thread only; 0..3), `u32 timeoutMs` (0 = default), `str condición`. `count` = 1 installed / 0 pending |
| 0x8D | IV_BP_CLEAR | `u32 reqId`, `u16 bpId` |
| 0x8E | IV_RESUME | `u32 reqId`, `u32 parkId` (`0xFFFFFFFF` = all), `u8 modo` (0 continue, 1 step into, 2 step over, 3 step out) |
| 0x8F | IV_INSPECT | `u32 reqId`, `u32 parkId`, `u16 depth`. Replies `IV_FRAME` |
| 0x90 | IV_SET_LOCAL | `u32 reqId`, `u32 parkId`, `u16 depth`, `u16 slot`, `ivalue` |
| 0x91 | IV_RULE_SET | `u32 reqId`, `u16 ruleId`, `str classSig`, `str método`, `str firma`, `u8 acción` (0 return, 1 argument), `u8 argIndex`, `ivalue`, `str condición`, `u8 flags` (1 once) |
| 0x92 | IV_RULE_CLEAR | `u32 reqId`, `u16 ruleId` |
| 0x93 | IV_NET_RULE_SET | `u32 reqId`, `u16 ruleId`, `str método` (≤ 16 bytes; empty = any), `str patrón` (≤ 512 bytes), `u8 flags` (1 once), `u32 n`, `n` bytes (complete HTTP/1.1 response, ≤ 4 MiB) |
| 0x94 | IV_NET_RULE_CLEAR | `u32 reqId`, `u16 ruleId` |
| 0x95 | IV_CLEAR_ALL | `u32 reqId` |

All end in a `REPLY_STATUS` except `IV_INSPECT` (`IV_FRAME`). **Own cap of `0x93`**: the agent compares the frame length against a per-type cap (it reads the type byte first): `0x93` admits up to 4 MiB + 64 KiB, all other commands 64 KiB (`kMaxCommand`), and exceeding it cuts the connection. In the Inspector, `Commands.MAX_COMMAND_BYTES` stays at 64 KiB and `Commands.MAX_NET_RULE_COMMAND_BYTES` (4 MiB + 64 KiB) applies only to `ivNetRuleSet`.

Golden frames:

- `IV_RESUME` (reqId 7, all, continue) = `0a000000 8e 07000000 ffffffff 00`
- `IV_RULE_SET` (reqId 1, rule 2, `"La;"`, `"m"`, `"()I"`, return, arg 0, int 99, no condition, flags 0) = `26000000 91 01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 01 63000000 00000000 00`

## API (phase 9)

The protocol version **stays at 3**. Messages `0x16-0x17` and commands `0x97-0x98`. **`0x15` and `0x96` (`GET` / `GET_RESULT`) remain reserved and unused**: the Inspector resolves `GET` with the statics view and `OBJ_OPEN` from phase 5; the agent treats `0x96` as an unknown type (ignored). Bit **32** of `AGENT_CAPS` = `CAP_CALL` (`allow call` in the boot file).

!!! warning "CALL runs app code"
    `CALL` runs app code: only with the `allow call` permission (without it, `REPLY_STATUS` 9).

Arguments use the phase 7 `ivalue`. All commands carry `u32 reqId ≠ 0`; a malformed one (reqId 0, extra bytes, more than 32 arguments, string > 4096 bytes or invalid UTF-8, flags or `timeoutMs` > 60000 out of range) cuts the connection. A command the agent cannot serve (no hook, e.g. before execution exists) receives `REPLY_STATUS` 2, never silence.

### Agent → Inspector messages

| type | name | payload |
|---|---|---|
| 0x16 | CALL_RESULT | `u32 reqId`, `u8 status`, `u64 duraciónNs`, `u64 handle` (returned object, 0 if none), `value`, `str excClase`, `str excMensaje`. `status`: 0 ok, 11 the app threw (class and message in `exc*`), 12 timed out, 10 ambiguous signature, 3 does not exist, 8 incompatible type, 9 not allowed, 1 busy, 6 invalid argument. It is a `Reply` |
| 0x17 | METHODS | `u32 reqId`, `u8 status` (0 ok, 3 the class does not exist, **5 truncated list**: it did not fit in the 64 KiB frame and was cut, 10 ambiguous), `u16 n`, `(str clase, str nombre, str firma, u32 modificadores) × n`. It is a `Reply` |

### Inspector → agent commands

| type | name | payload |
|---|---|---|
| 0x97 | CALL | `u32 reqId`, `u8 flags` (1 on the main thread, 2 static; other bits → malformed), `str classSig`, `str método`, `str firma`, `u64 handle` (receiver; 0 if static), `u32 timeoutMs` (0 = the agent's; ≤ 60000), `u8 n` (≤ 32), `ivalue × n`. Payload ≤ 64 KiB |
| 0x98 | CLASS_METHODS | `u32 reqId`, `str classSig`, `u8 flags` (1 include inherited). It reaches the memory thread; it does not require `allow call`. Payload ≤ 4105 bytes |

The three strings of `CALL` and the one of `CLASS_METHODS` are ≤ 4096 bytes, valid UTF-8 (no overlongs or surrogates) and carry no NUL. The size cap is compared with the type byte read, before storing the body.

Golden frames (`apiwire_test`, `WireDecoderTest`, `CommandsTest`):

- `CALL` (reqId 3, static, `"La;"`, `"s"`, `"(II)I"`, handle 0, timeout 0, int 2 and int 3) = `32000000 97 03000000 02 03000000 4c613b 01000000 73 05000000 2849492949 0000000000000000 00000000 02 01 02000000 01 03000000`
- `CALL_RESULT` (reqId 3, status 0, 1 ns, handle 0, `INT 5`, no exception) = `23000000 16 03000000 00 0100000000000000 0000000000000000 02 05000000 00000000 00000000`
- `METHODS` (reqId 2, status 0, `("La;", "s", "(II)I", 9)`) = `21000000 17 02000000 00 0100 03000000 4c613b 01000000 73 05000000 2849492949 09000000`

## Boot file (`cfg=`) and `inspectord`

The boot file (`hook <line>`, `watch <line>` (see [Live state](#live-state)), `inc <prefix>`, `exc <prefix>`, `#` comment; ≤ 256 KiB, UTF-8) **travels inside the request** to `inspectord` (abstract socket `@inspectord`, only the Inspector's uid or 0 by `SO_PEERCRED`):

```
launch <pkg> 0|1 [exc=N] [cfg=<n>] [prefijos...]\n   seguido de exactamente n bytes (1 ≤ n ≤ 262144, UTF-8 válido)
```

A `cfg=` out of range, with fewer bytes than announced or with invalid UTF-8 is answered `err bad-cfg` without touching anything. The daemon serves up to 8 clients at once (the rest receive `err ocupado`) and each request must arrive whole within 10 s.

!!! warning "Restart the daemon after updating"
    After updating the Inspector you must restart the daemon (`tools/start-daemon.ps1 -Force`): a daemon older than this format takes `cfg=<n>` as a prefix and answers `err bad-include`.

The daemon writes **its own** copy in its root folder (`/data/local/tmp/inspectord/launch-<pkg>.<unique>.cfg`, exclusive creation, 644), passes `cfg=<path>` to the agent and deletes it when the `launch` ends (together with the `wrap`; if the daemon died midway, it deletes it on restart). It never reads or moves files from the Inspector's folders. Between launches no cfg remains on disk, so an old one cannot apply to a later `launch` (for example, one made without the Inspector). The app builds it on each new launch (not on reconnect) and `InspectorCtl launch --cfg <file>` reads it from the local file (without following symlinks, regular file only) and sends it the same way.

### Exceptions hook (`exception.throw` / `exception.catch`)

`HOOK` with `n` = 5 values: `[STRING clase, mensaje (STRING or OBJ/NULL), STRING "a.b.c.método", INT línea, INT pc]`. `línea` is -1 if the method has no LineNumberTable (R8 release). `pc` (5th value) is the dex position in 16-bit units (JVMTI's `location`); old agents send only 4 values (no `pc`). With R8 without a line table the ranges in `mapping.txt` are pcs, so the Inspector uses `pc` only when `línea` ≤ 0. Query `exceptions <pkg> <sesión|live>`: `{sessionId, exceptions:[{ts, kind, cls, message, frames, raw, pc}]}`, with `raw` = `método:línea` (or `método@pc<N>` when `línea` ≤ 0 and there is a pc) and `pc` = -1 if the agent did not send it.

## Hook grammar (v3)

One text line per hook; used by the agent's boot file (`cfg=`) and `HOOKS_ADD`:

```
<clase>|<método>|<firma>|<categoría>|<nombre>|<pasos de entrada>|<pasos de retorno>
```

- `clase`: JVM descriptor (`Landroid/view/View;`, with `/`, no dots). `método`: Java identifier (accepts `$` and the `-` of Kotlin names like `getX-impl`), `<init>` or `<clinit>`. `firma`: JNI descriptor (`(I[J)Z`).
- `categoría`: `[a-z][a-z0-9_]*`; `nombre`: `[a-z][a-z0-9_.]*` (`ui`, `ui.click`).
- Steps separated by commas, up to 8 per side:
    - entry: `this` (`OBJECT` value of `this`: real class + hash), `id` (objId), `argN` (N < number of parameters, no leading zeros) and **path fields** `<origen>.<campo>:<tipo>[.<campo>:<tipo>]…` with origin `this`/`argN` and 1 to 3 hops; `tipo` is a JVM descriptor (`I`, `Ljava/lang/String;`, `[Ljava/lang/String;`).
    - return: only `ret` (value) and `id`. `this`, `argN` and their fields only on entry; `ret.<campo>` does not exist.
- An intermediate `null` hop → `NULL`; a field that does not exist → `UNREADABLE`.
- Always 7 fields separated by `|` (the step ones may be empty); 8 only in a `capture` line.

```
Landroid/view/View;|performClick|()Z|ui|ui.click|this,this.mListenerInfo:Landroid/view/View$ListenerInfo;.mOnClickListener:Landroid/view/View$OnClickListener;,this.mID:I|
Lx/A;|m|(I[J)Z|c|c.n|arg1|ret,id
```

### `capture` category (phase 5)

```
<clase>|<método>|<firma o *>|capture|<nombre>|<pasos de entrada>|<pasos de retorno>[|<opciones>]
Lcom/example/fixture/Sesion;|iniciar|*|capture|cap.Sesion.iniciar|this*1,args*3|ret*3|nodos=128,ms=2,porSeg=20
```

- Only deep-copy steps `<origen>*<n>` with `n` from 1 to 8 (a single digit): `this*n`, `argN*n` and `args*n` (all arguments) on entry (copied at the moment of the call) and `ret*n` on return. No common steps (`id`, `argN` without `*n`, fields).
- Signature `*` (only in `capture`): all overloads of the name with the same `hookId`. An `argN` that an overload does not have → `UNREADABLE`. A capture's `nombre` admits uppercase (`[A-Za-z][A-Za-z0-9_.]*`).
- Optional 8th column (never empty; if there are no options, 7 columns), comma-separated (default / maximum values):

    | option | default / max. | meaning |
    |---|---|---|
    | `nodos=` | 128 / 1024 | nodes per copy |
    | `campos=` | 64 / 512 | fields per object |
    | `elems=` | 32 / 256 | elements per array |
    | `bytes=` | 16 384 / 60 000 | per copy |
    | `ms=` | 2 / 20 | per hit: all copies of a call share that time; from each copy's root the header and its first 32 fields/elements always come out |
    | `porSeg=` | 1000 / 1000 | per-call brake |
    | `rafaga=` | 1000 / 1000 | per-call brake |
    | `off` | — | paused |

    Each ≥ 1. Unknown or out-of-range option → invalid line. `porSeg`/`rafaga` are only a per-call brake (a hot method with empty copies); the real limit is the **byte budget** of each capture hook, fixed in the agent: 32 KiB/s sustained and a 1 MiB burst (the real size of each `HOOK` is charged). The time to prepare a new class (registry and field layout, once per class) does not count toward `ms`.
- A capture `HOOK` carries as values `INT omitidas`, `INT recortadas`, `STRING firma` and `BYTES copia…`; the per-second summary carries only the two `INT`s. The copy is the format below.
- Identity of a `capture` line: (class, method, signature, name). Repeating it (boot file or `HOOKS_ADD`) with other steps or options **updates** the hook (same `hookId`; the agent publishes the new specification, cap of 1024 distinct per process); with another name it is another capture. A capture never coincides with a plain hook on the same method: both fire. If the update cannot be applied (cap of 1024 specifications or store full), that line answers state 2 (unavailable) with `hookId` 0xFFFF, but the capture **stays active with the previous specification**.
- In the agent, per hit with steps: byte budget, one token from the bucket (`porSeg`/`rafaga`) and room for the frame (32 KiB reserve in the thread's hooks ring, or at most 2 MiB pending outside the ring); without budget, without a token, without room, with a foreign Java exception pending or with the frame dropped → `omitidas` +1 (accumulated per hook, never silently); a copy with flags → `recortadas` +1. Signature `*`: native, abstract and bridge/synthetic overloads are not armed. One `BYTES` per copied object, in step order: steps `"this"`, `"arg0"`… (`args*n` = one per argument of the overload that ran, up to 8) and `"ret"`; a primitive is a copy with no nodes and the root by value; an `argN` the overload does not have, or `this` of a static method, is an `UNREADABLE` root. `HOOK.objId` = 0. The summary goes out (phase 0, `objId` 0) at most once per second and hook, only if the counters changed since that hook's last `HOOK`.

**Copy** (content of the `BYTES`): `u8 versión` (=1), `u8 banderas` (2 = something was cut by the byte cap; the others are set by the agent according to what was trimmed), `str paso` (`"ret"`, `"this"`…), `u16 hijoRaíz` (node index of the root; `0xFFFF` = none), `value raíz`, `u16 nNodos`, and for each node: `str classSig`, `u32 hash`, `u32 largoArreglo` (`0xFFFFFFFF` not an array), `u16 nCampos`, `(str nombre, str tipo, u16 hijo, value) × nCampos` (`hijo` = node index, `0xFFFF` = not copied; an index ≥ `nNodos` is also "not copied"). Any prefix is decodable: incomplete nodes are discarded.

Flags: 1 time (`ms`), 2 bytes (`bytes`), 4 nodes (`nodos`), 8 fields/elements (`campos`/`elems`), 16 JNI error (exception cleared or class without layout).

Depth `n`: the root is level 1 and nodes are copied down to level `n` (deeper, the field comes out with its `OBJECT`/`ARRAY` `value` and `hijo` 0xFFFF). Fields of an object: the instance ones of the real class upward (the `OBJ_OPEN` order; a shadowed field repeats the name, without the declaring class); `tipo` = declared descriptor. Elements of an array: name `"[i]"` and `tipo` = component descriptor. `String` and `char[]` → `STRING` (modified UTF-8), `byte[]` → `BYTES`, boxed → `BOXED` (all without a node); other primitive arrays are nodes with up to `elems` elements.

Golden frame (step `"ret"`, root `La;@1` → node 0 with `x:I = 7`, `s:Ljava/lang/String; = "k"` and `yo:La;` → node 0, the cycle; 122 bytes):

```
01 00 03000000 726574 0000 09 03000000 4c613b 01000000 0100 03000000 4c613b 01000000 ffffffff 0300
01000000 78 01000000 49 ffff 02 07000000 01000000 73 12000000 4c6a6176612f6c616e672f537472696e673b ffff 08 00 01000000 6b
02000000 796f 03000000 4c613b 0000 09 03000000 4c613b 01000000
```

Valid (`ok <line>`) and invalid (`bad <line>`) cases shared by the C++ and Kotlin tests: `agent/test/data/hooklines.txt`.

## Filters

- A method matches according to the **longest prefix** that matches its class, between include and exclude; on a tie exclude wins. Without include, everything not excluded matches.
- Boot filter (before the Inspector connects, `trace=1`): the launch's include + the "app" preset's exclusions (`agent/test/data/preset.txt`, shared by the C++ and Kotlin tests). The daemon only carries include; the **user's excludes** (and the muted ones) arrive with `FILTERS` as soon as the Inspector connects.

## Versioning and extension

- `HELLO.version` = the agent's protocol version. The Inspector supports up to `AgentMessage.PROTOCOL_VERSION` (= 3: accepts v1, v2 and v3 agents); if the agent announces a higher one, the session goes to FAILED with "protocol vN not supported".
- v1 → v2: types `HOOK_DEF`/`HOOK`, value tag 13 `BYTES`, `DROPPED` with per-channel breakdown and `LIMITS` with `maxBytes`. A v1 agent does not understand the 8-byte `LIMITS` (it cuts the connection): the Inspector must only send it to agents that announced v2.
- v2 → v3: command `HOOKS_ADD` (0x85) and its reply `HOOKS_RESULT` (0x09), with the hook grammar. No new value tags. A v2 agent ignores `HOOKS_ADD` (it would never reply): the Inspector only sends it if it saw `HELLO ≥ 3`.
- **New message types** (agent → Inspector) do not require bumping the version: the Inspector decodes them as `AgentMessage.Unknown(type, payload)`, skips them and counts them (visible in the session). That is why every new message must be self-contained (nothing in it may be needed to understand the others).
- Changing the format of an existing type or adding **value tags** does require bumping `version` (an unknown tag cannot be skipped without knowing its size).
- New commands (Inspector → agent): an old agent ignores them, so the Inspector must not depend on their effect without having seen the right version in `HELLO`.

### `reqId` convention

Commands that expect a **reply** (`HOOKS_ADD` since v3; the on-demand inspection ones of future phases) carry as the first payload field a `u32 reqId` chosen by the Inspector (nonzero, unique among that connection's pending ones). The reply is an agent → Inspector message whose first field is the same `u32 reqId`, followed by a `u8 status` (0 = ok) and the data (`AgentMessage.Reply` in the Inspector). Replies go through the agent's reply channel (see [Guaranteed order](#guaranteed-order)): they arrive after the `HOOK_DEF`s the agent registered before replying. Commands without a reply (0x81–0x84) carry no `reqId`. With a single client per agent, other tools talk to the agent **through the Inspector's service**, which rewrites the `reqId`s.

## Memory queries from the PC

Socket `@inspector.app` (phase 5, Task 10). `heap-histo|heap|object|referrers|alloc|statics|heap-text` (plus `capture|captures|capture-get`, pending 7b/8b) reply `ok <n>` + JSON with `sessionId` and `pauseMs`.

- Free text (the `heap-text` pattern, `--sig`, `--text`) and array classes (`[I`, `[Ljava/lang/String;`) travel with `%XX` (UTF-8 / printable ASCII); `tools/ctl.ps1` encodes them itself. Max pattern 128 characters.
- `object`/`statics --field` return `{"sessionId","pauseMs","truncated","object":{"handle","class","hash","hashHex","size","arrayLen"?,"from"?,"fields":[…]}}` (the object comes wrapped; it is the same format as an element of `heap`).
- Every `hash` (signed) comes with `hashHex`, which is what `object <Clase>@<hashHex>` accepts.
- Handles last as long as the connection with the agent (they are not reused across connections); otherwise, `err El objeto ya no existe (GC)…`. An unpinned handle may be collected by the GC: `pin <pkg> <handle>` / `unpin <pkg> <handle|all>` (and `call … --pin`) keep it alive until released or the client leaves (max 256 per app).
- If the PC closes the socket mid-query, the query continues to its end (max ~65 s; alloc, its window + 65 s) and holds the slot and the agent.

## Native memory (read-only)

Without bumping the version (stays at 3). Commands `0x99-0x9A` (they reach the memory thread, same `reqId != 0` and the same capabilities as the heap) and messages `0x18-0x19`.

| Type | Name | Payload |
|---|---|---|
| 0x99 | MODULES | `u32 reqId` |
| 0x9A | NATIVE_READ | `u32 reqId`, `u64 dirección`, `u32 largo` (1..65536) |
| 0x18 | MODULES (reply) | `u32 reqId`, `u16 n`, `(str nombre, str ruta, u64 base, u64 tamaño) × n` (`dl_iterate_phdr`; size = extent of the PT_LOADs). It is a `Reply` |
| 0x1A | NATIVE_HITS | `u32 reqId`, `u8 truncated`, `u64 escaneados`, `u16 n`, n x (`u64 dirección`, `u8 offsetPatrón`, `u8 nCtx`, `nCtx` bytes). Reply to NATIVE_FIND (0x9B: `u32 reqId`, `u16 max`, `str módulo` ("" = all), `u16 largo` 1..256, bytes) |
| 0x1E | DEX_HITS | `u32 reqId`, `u8 truncated`, `u64 escaneados`, `u64 nextFrom`, `u16 n`, n x (`u64 dirección`, `u32 size`, `u8 ver` (0 = cdex), `u8 flags` (bit0 checksumOk, bit1 fileBacked), `str región`). Reply to DEX_SCAN (0xA5: `u32 reqId`, `u16 max` 1..64, `u8 flags` (bit0 all), `u64 from`, `u64 to` (0 = no limit)); only with `CAP_DEX_SCAN` (65536) |
| 0x19 | NATIVE_BYTES | `u32 reqId`, `u64 dirección`, `u32 n`, `n` bytes. It is a `Reply`; an error arrives as `REPLY_STATUS` 6 |

`NATIVE_READ` only copies if the WHOLE `[dirección, dirección+largo)` falls within ONE region of `/proc/self/maps` with `r` permission (`rangeReadable`); otherwise, `REPLY_STATUS` 6 without reading. The `module+offset` -> address resolution is done by the PC with `MODULES`.

## Live state

Without bumping the version (stays at 3). Commands `0x9F-0xA1` and the `256`/`512`/`1024` bits of `AGENT_CAPS`. Watching does not require `allow intervene`. An old agent ignores the command; the Inspector only sends it if it saw bit 512.

| Type | Name | Payload |
|---|---|---|
| 0x9F | STATE_WATCH | `u32 reqId` (≠ 0), `u8 tipo`; type 0 (field): `str clase` (`Lpaquete/Clase;` in internal form, ≤ 4096; each segment between `/` is a valid name), `str campo` (1..256 bytes, unqualified JVM name —no `.` `;` `[` `/` `<` `>`, nor `\|` nor spaces or controls; `$`, `_`, digits and unicode are fine— or `*` = all), `str firma` (≤ 4096; `""` = any), `u8 flags` (0, or 1 = read the current value of live objects when arming). No extra bytes; types 1 (hardware watchpoint) and 2 (region polling): `str módulo` (≤ 128, `""` = `valor` is an absolute address), `u64 valor` (offset in the module or address), `u32 largo`, `u32 periodoMs`. Type 1: length 1, 2, 4 or 8 and period 0; type 2: length 1..4096 and period 20..60000. Out of range = `REPLY_STATUS` 6 with the reason (alignment is checked at install) |
| 0xA0 | STATE_UNWATCH | `u32 reqId` (≠ 0), `u16 watchId` |
| 0xA1 | STATE_FRAMEWORKS | `u32 reqId` (≠ 0), `u8 on` (0 or 1; any other value = `REPLY_STATUS` 6; extra bytes cut the connection). Turns the `state` category hooks (standard containers) on or off; replies `REPLY_STATUS` 0 with `count = on`. Only if bit 1024 was seen |

`0xA2` PIN (without bumping the version; it reaches the memory thread; requires the `CAP_HEAP` bit): `u32 reqId` (≠ 0), `u8 modo` (1 pin, 2 release, 3 release all), `u64 handle` (ignored with mode 3). Replies `REPLY_STATUS`: 0 with `count` = objects affected, 3 the object no longer exists (GC), 5 cap of 256 pinned per app, 6 a class is not pinned. The agent keeps a global ref per pinned handle; they are released with `unpin`, `unpin all` or when the client leaves (different generation). `CALL` also admits bit 8 of `flags` (pin the returned object); if pinning fails, the call already ran and the `CALL_RESULT` status 0 carries the reason in `excMessage`.

- Watch ids start at `0x7000` (`kStateWireBase`); cap of 256 watches (`kStateMaxWatches`). Native ones (types 1 and 2) use ids from `0x7100` (`kStateNativeWireBase`), cap 32 (`kStateMaxNative`).
- A `tipo` the agent does not know is accepted without reading the rest and answered `REPLY_STATUS` 2 (unsupported). Only a badly framed frame cuts the connection: `reqId` 0, lengths that do not add up, extra or missing bytes. A well-framed frame with invalid content (class or field with invalid characters, field of more than 256 bytes, module of more than 128, length or period out of range, `flags` > 1) is answered `REPLY_STATUS` 6 with the reason in Spanish and the connection continues: a bad saved watch cannot take the session down on every start.
- Idempotent: the same (class, field, signature) returns the same id, not a new watch. Events of the same field and object above 50/s (cap per watch, object and field: in a `Clase.*` watch each field has its own) are grouped (`agrupados=N`; the current value stays exact).
- Watches survive the client's disconnection: their events go to the backlog and, on reconnect, none is duplicated.
- Each write to a watched field goes out as `HOOK` (category `state`): `hookId` = the watch id, phase 1, `objId` = the object's JVMTI tag (0 if the field is static), values `[nuevo, STRING campo, OBJECT dueño | NULL (static), STRING escritor, INT agrupados]`. The new one uses the hooks encoder with `STRING` bounded to `min(current limit, 4096)`; the writer is the method that did the `putfield` (`paquete.Clase.método`). If two watches look at the same field, one `HOOK` goes out for each. With `flags` 1 on a new (or reactivated) registration with the class already loaded, the agent reads the current value (statics of an initialized class and up to 256 instances per class, 1024 values in total; the rest is omitted and counted in the agent's log) and emits it with the same shape in phase 0 and writer `""`. Known limit: the initial read only sees instances of the watch's exact class (`IterateThroughHeap` with a class, verified on ART: a watch on `Landroid/app/Activity;` does not read the live `MainActivity`); live writes do arrive from subclasses. It walks the whole heap (with the app paused) once per class.
- Side effect: watching tags with JVMTI the objects that write the field (and those the initial read walks). That tag is their identity (`objId`) and is **not** deleted when the client leaves, unlike *Memory* handles; if the object already had a tag (a handle or a class tag) that one is used; a *Memory* handle is deleted when its client leaves, and from then on the object comes out with a new tag.
- Golden frames:
    - `STATE_WATCH` field `("La;", "x", "", flags 1)` = `17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01`
    - `STATE_UNWATCH` (reqId 2, id `0x7000`) = `07000000 a0 02000000 0070`
    - native hw (`"libx.so"`, `0x10`, length 4, period 0, reqId 1) = `21000000 9f 01000000 01 07000000 6c6962782e736f 1000000000000000 04000000 00000000`
    - polling (module `""`, value `0xfffffff700001000`, length 64, 100 ms, reqId 2) = `1a000000 9f 02000000 02 00000000 00100000f7ffffff 40000000 64000000`
- Standard containers (StateFlow, LiveData, Compose `MutableState`): dynamic hooks (`hook` of the cfg or `HOOKS_ADD`) of category `state`, which **only admits entry steps** (empty 7th column; otherwise `"la categoria state solo admite pasos de entrada"`). E.g.: `Lkotlinx/coroutines/flow/StateFlowImpl;|setValue|(Ljava/lang/Object;)V|state|state.flow|arg0,this|`. The category starts **off** (its hooks are armed without breakpoints) until `STATE_FRAMEWORKS` 1. Each hit goes out as `HOOK` with the hook's `hookId`, **phase 1**, `objId` = the JVMTI tag of `this` (0 in a static method), values `[step values (e.g. new, OBJECT owner), STRING escritor, INT agrupados]`; the writer is the real caller: the first stack frame (of the 8 above the hooked method) whose class is not the hooked method's class, or the last of those 8 if all are; (`paquete.Clase.método`); so `StateFlowImpl.updateState` called by `setValue`/`compareAndSet` yields the app's code, even obfuscated. `STRING`/`BYTES` bounded to `min(current limit, 4096)` as in fields. It goes through the same grouper (50/s per hook and object); `state` hooks with the same name (e.g. `setValue` and `compareAndSet` of a `StateFlow`, both `state.flow`) share the cap and last write.
- Golden frame: `STATE_FRAMEWORKS` (reqId 3, on 1) = `06000000 a1 03000000 01`.
- `watch` line of the cfg (one per line, cap 256; what exceeds it counts as a bad line): `watch Lcls;|campo|firma|`, always with 3 bars and the last column empty. Examples: `watch Lcom/x/Y;|token||` (any signature), `watch Lcom/x/Y;|*||` (all fields), `watch Lx;|a|I|`. Invalid lines do not stop startup. The cfg does not request an initial read.
- `frameworks on` line of the cfg: the `state` category is born **on** (the agent turns it on at VMInit before arming the hooks, so the `hook` presets of the same cfg are armed with breakpoints before `Application.onCreate`). Without it it starts off until `STATE_FRAMEWORKS` 1. The Inspector writes it when the app's containers switch is on.
