# Native hooks: native_hook and value tracing

These two tools work on native code and memory (`.so`) in the app's process. `inspector_native_hook` hooks **any** function in a `.so` and, on every call, dumps registers and the memory they point to. `inspector_native_trace_value` follows a value in memory to find out **who reads or writes it**.

Typical flow:

1. `inspector_modules` (see [memoria-nativa.md](memoria-nativa.md)) to see modules and paths.
2. `inspector_native_hook {action:"set", …}` on the function you care about (ideally before launching the app).
3. Trigger the traffic or action in the app.
4. Read the hits with `inspector_events {category:"nhook"}` (see [traza-y-estado.md](traza-y-estado.md)) or rebuild them with `action:"reconstruct"`.
5. `inspector_native_hook {action:"clear", id:"all"}` when you are done.

## `inspector_native_hook` — Arbitrary native hooks

What it is for: when you want to see the arguments (and the buffers they point to) of a native function: `SSL_write`/`SSL_read`, `sendto`/`recvfrom`, a `SHA256_Update`, a crypto routine with no symbol… You read the hits with `inspector_events` and, for TLS, UDP and HMAC, `reconstruct` turns them into readable messages.

| | |
|---|---|
| **Permission** | *Allow intervene* («Permitir intervenir» in the app) for `set` (it patches code or arms breakpoints). `list`, `clear` and `reconstruct` do not require it. For a `set` to ship pre-armed, the permission must be on at launch. |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes in inline mode (it patches `.text`; an anti-tamper lib may detect it and degrade the app). With `hw:true` it does not touch `.text`. |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `action` | enum `set` \| `list` \| `clear` \| `reconstruct` | yes | — | Operation to perform. Values: `set`, `list`, `clear`, `reconstruct`. | `"action": "set"` |
| `session` | `"live"` or numeric id | no | the live one or the last saved | Session from which `reconstruct` reads the `nhook` events (`reconstruct` only). Values: `"live"`, a positive numeric id (`12`) or its string form (`"12"`, up to 18 digits, no leading `0`). | `"session": "live"` |
| `module` | string | in `set` | — | File name of the `.so` (`libcrypto.so` matches any module with that name) or a partial path with `/` to disambiguate (`conscrypt/lib64/libcrypto.so`). Pattern `^[A-Za-z0-9_.+/-]{1,128}$`. | `"module": "libcrypto.so"` |
| `pattern` | string | in `set` (or `insn`) | — | `set` only. Where to hook: exported function name, `sym:NAME`, hex byte pattern (1..64 B), `0xADDR` or `+0xOFF`. Mutually exclusive with `insn` (give exactly one). See Ways to locate a function below. | `"pattern": "SSL_write"` |
| `insn` | enum `sha256` | no | — | `set` only, instead of `pattern` (mutually exclusive). Only value: `sha256`. Locates the routine by its ARMv8 instruction pattern (the `crypto/sha256.block` block of Go/gomobile, with no symbol). | `"insn": "sha256"` |
| `algo` | enum `hmac-sha256` \| `tls` \| `udp` | in `reconstruct` | — | `reconstruct` only (required there). Values: `hmac-sha256`, `tls`, `udp`. | `"algo": "tls"` |
| `dump` | string | no | `x0..x7` without deref | `set` only. Comma-separated list of registers (`x0`..`x30`, `sp`, `pc`) and memory to read, with `:N` sizes of 1..8192 and the `ret` token (only with `hw:true`). See Dump syntax below. | `"dump": "x0,x1:4096,x2"` |
| `maxHits` | integer 1..65535 | no | 1 | `set` only. Integer 1..65535 (default 1). If the pattern matches at more than `maxHits` places, it does **not** hook (ambiguous). | `"maxHits": 4` |
| `hw` | boolean | no | `false` | `set` only: hardware breakpoint (perf) instead of an inline hook. It does not modify `.text`; meant for anti-tamper libs. | `"hw": true` |
| `allModules` | boolean | no | `false` | `set` only: if the symbol/pattern/offset matches in several loaded modules, hook all of them (one slot per module) instead of rejecting it as ambiguous. | `"allModules": true` |
| `id` | `0`..`7` or `"all"` | in `clear` | — | `clear` only (required there). Slot to remove: integer `0`..`7` or the string `"all"`. | `"id": "all"` |

### Actions

| Action | What for | Parameters it uses |
|---|---|---|
| `set` | Hooks a function and starts emitting `nhook` events. Returns `{sessionId, id, address, where, category:"nhook", applied:"now"}`. With no live session it does not fail: it saves the hook and returns `applied:"relaunch"` with `id:null` (it is armed on the next launch). | `pkg`, `module`, `pattern` or `insn`, `dump`, `maxHits`, `hw`, `allModules` |
| `list` | Lists the hooks: `{sessionId, hooks:[{id, address, where, dump, hits}]}`. | `pkg` |
| `clear` | Unhooks one slot or all of them. `clear <id>` removes only the live hook; `clear all` also deletes the ones saved for future launches. | `pkg`, `id` |
| `reconstruct` | Post-processing that does not touch the device: reads the session's `nhook` events and builds complete messages. | `pkg`, `algo`, `session` |

### Ways to locate a function

The `pattern` field (with `module`) accepts:

- **Exported function name** (`SHA256_Init`, `SSL_write`, `sendto`): looked up in the `.dynsym` of the already loaded module; you do not need `nm`. If the name is made only of hex letters (e.g. `face`), write `sym:face`.
- **Hex byte pattern** (1..64 bytes, e.g. `0400001e`): the module's executable regions are scanned.
- **`0xADDR`**: absolute address; it must fall inside an executable region. It changes on every start, so it is no use pre-armed.
- **`+0xOFF`**: offset from the module's load base (for internal, non-exported functions).
- **`insn`** (a separate parameter, `insn:"sha256"`): for Go/gomobile primitives with no symbol. It looks for a window with several `SHA256H`/`H2`/`SU0`/`SU1` instructions and walks back to the prologue to hook the entry. Use it with `dump:"x0,x1:8192,x2"`.

If the pattern matches at more than `maxHits` places, `set` does not hook and reports how many matches there are. If two modules share the same name (e.g. conscrypt's `libcrypto.so` and the APK's), use a partial path in `module` or `allModules:true`.

### Dump syntax

`dump` is a comma-separated list. Without `dump`, `x0..x7` are dumped without deref; with `dump` you can also ask for `x8..x30`, `sp` and `pc`.

| Form | Meaning |
|---|---|
| `REG` | Only the register value (`x0`..`x30`, `sp`, `pc`). |
| `REG:N` | The value and `N` bytes read at the address held in the register. |
| `REG+OFF:N` | Reads `N` bytes at `REG+OFF` (base offset, no deref). |
| `REG[+OFF](->\|=>)+OFF…:N` | Chained deref, max. 4 hops. Each hop reads the current value and adds `OFF` to it. `->` reads 8 bytes (native pointer); `=>` reads 4 bytes (ART compressed reference). They can be mixed. `:N` is required and greater than 0. |
| `ret` | Only with `hw:true`: capture on return. Registers are read at entry and `ret` is the returned value (`w0`). |

- `N` goes from 1 to 8192 per deref; the whole event is ≤ 16 KiB, with truncation marked `...+N`.
- `OFF` is `+0xHEX` or decimal `+N`.
- A hop into unmapped memory shows up as `=[?]` and is not followed.
- Examples: `x0:32,x1:16` · `x1+16:32` · `x0+0xc10->+0:256` · `x2=>+12:256` (JNI ref to a `byte[]`; check the offset on the device).
- In inline mode, the deref is resolved inside the hook. With `hw:true` it is read by a perf reader thread after the thread has carried on, so it may see memory that has already changed: for ephemeral data use inline.

### Inline vs `hw:true`

| | Inline (default) | `hw:true` |
|---|---|---|
| Mechanism | Patches the function prologue (Dobby). | Hardware breakpoint (`perf_event_open`). |
| `.text` | Modified: an integrity check (anti-tamper) detects it. | Not touched. |
| `ret` token | No | Yes |
| Capture | Function entry, deref inside the hook. | Entry or return; x0–x30. |
| Limits | 8 slots. | The agent table's 8 entries are **shared** with `inspector_state` in `--hw` mode; the CPU limits separately: ~6 execution breakpoints on arm64 (and ~4 watchpoints for `state`). |

With `hw:true`: the breakpoint is per thread (new threads are rescanned every ~250 ms); each slot emits at most 5 events/s (burst of 16), so what you see is a sample; a low `perf_event_paranoid` is required (the daemon lowers it). If no slot is left, the warning says so: free one with `clear` or with `inspector_state` `unwatch`.

### Examples

**See what gets hashed and the key of an HMAC (BoringSSL, exported symbols):**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libcrypto.so", "pattern": "HMAC_Init_ex", "dump": "x1:64,x2" }
```

`x1` is the key and `x2` its length. Read the hits with `inspector_events {category:"nhook"}`.

**Plaintext TLS (request and response) from a static BoringSSL:**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_write", "hw": true, "dump": "x0,x1:4096,x2" }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_read", "hw": true, "dump": "x0,x1:4096,ret" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "tls" }
```

`SSL_write` carries the plaintext at entry; `SSL_read` only on return (the `ret` token). With the system's `libssl.so` the exported symbol is enough; if the app ships a static BoringSSL with no symbols, use its `0xADDR` or `+0xOFF`. `reconstruct` pairs by connection (`x0` = `SSL*`) and returns `{conns:[{ssl, request, response}]}`.

**UDP / P2P with the peer of every packet (`sendto` + `recvfrom`):**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "sendto", "hw": true, "dump": "x0,x1:1024,x2,x4:28" }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "recvfrom", "hw": true, "dump": "x0,x1:1024,x4:28,ret" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "udp" }
```

`x4:28` covers `sockaddr_in` and `sockaddr_in6`. `reconstruct` groups by `fd` and returns `{flows:[{fd, messages:[{dir, peer, len, text, …}]}]}`, with `peer` as `host:port` (`null` if the family is not IPv4/IPv6). The P2P payload is usually encrypted: you get who/when/how much and the raw buffer.

**HMAC-SHA256 signature inside a symbol-less Go `.so`:**

```json
{ "pkg": "com.example.app", "action": "set", "module": "libnative.so", "insn": "sha256", "dump": "x0,x1:8192,x2" }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "hmac-sha256" }
```

`x0` is the state (`dig`, useful for grouping), `x1` the buffer and `x2` its length. `reconstruct` returns `{digests:[{dig, messageHex, messageLen, verifiedLen}], hmac?:{keyHex, ipadDig, opadDig, crosschecked}}`: it concatenates each context's blocks, trims the padding while verifying the length, and recovers the key with the XOR of the first block.

**List and clear:**

```json
{ "pkg": "com.example.app", "action": "list" }
```

```json
{ "pkg": "com.example.app", "action": "clear", "id": "all" }
```

### Notes and limits

- Hits come out through [inspector_events](traza-y-estado.md) with `category:"nhook"` (the event name includes `nhook#N` and the requested dump). Every hit also goes to `logcat`.
- Up to **8** hooks at a time; the ones saved for pre-arming share those slots.
- **Pre-arming:** a `set` with no live session is saved per app and ships on the next launch, so the hook is in place before the app uses the lib. It requires *Allow intervene* to be on at launch. A `0xADDR` does not work pre-armed; use a symbol, pattern or `+0xOFF`. With a bare basename and a pattern or offset, system modules are ignored.
- **Hook the function entry**, not the middle: a pattern in the middle of a function can land next to a relative jump and corrupt the flow when relocated (crash).
- **Anti-tamper:** if the app degrades after an inline hook, use `hw:true`; if you already placed an inline one, `clear` and relaunch.
- Hooking `malloc`/`memcpy`/`memmove` inline can take the app down from time to time; prefer `hw:true` or the app function that calls them.
- `ret` without `hw:true` is rejected. Capture on return is best-effort (the deref happens after the thread has carried on); it locates the `RET`s heuristically, and a huge function may not be covered entirely (hook the specific `RET` by `0xADDR`).
- `reconstruct` never invents bytes: `verifiedLen:false` (HMAC) or `complete:false` (UDP/TLS) mean some stretch was missing (truncated deref, `...+N` or `[?]`). A single call with a buffer > 8192 B saturates the deref.
- If the lib is in anonymous memory (no named module), locate the functions with [inspector_native_find](memoria-nativa.md) and hook by `0xADDR`.
- For the execution order of ~6 functions: `hw:true` hooks on each entry, and sort the events by `ts`.
- Hooks stay installed when the PC disconnects; remove them with `clear`.
- Related: [memoria-nativa.md](memoria-nativa.md) (`inspector_modules`, `inspector_native_find`), [hwbp.md](hwbp.md), [traza-y-estado.md](traza-y-estado.md).
- Full manual: [docs/hooks-nativos.md](https://github.com/lordmacu/app-inspector/blob/main/docs/hooks-nativos.md).

## `inspector_native_trace_value` — Trace who reads/writes a value in memory

What it is for: when you know a value (a key, a derived secret) in native memory and want to know which code touches it. It locates the value and arms a read/write watchpoint on it; the `pc` of each access points to the consumer.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No, except with `stop:true`, which freezes the process until `inspector_native_hwbp_resume` |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer 1..4194304 | yes | — | Process pid (`inspector_modules procs:true` lists it). | `"pid": 12345` |
| `value` | hex string (≤ 256 characters, digit pairs) | one of `value`/`address` | — | Bytes to locate; searched with `native_find` and the **first** match is taken. | `"value": "a869c8b4e1f0a3d2"` |
| `address` | `0xADDR` string | one of `value`/`address` | — | `0xADDR` string (1 to 16 hex digits). One of `value`/`address`. Absolute address of the value, instead of searching for it. | `"address": "0x7a12345678"` |
| `module` | string | no | — | Restricts the `value` search to one module (basename or partial path; pattern `^[A-Za-z0-9_.+/-]{1,128}$`). | `"module": "libnative.so"` |
| `len` | `1`, `2`, `4` or `8` | no | 8 | Watched width in bytes. | `"len": 8` |
| `count` | integer 1..64 | no | 4 | Accesses to collect. | `"count": 4` |
| `timeoutMs` | integer 1..600000 | no | 60000 | Maximum wait in ms. | `"timeoutMs": 60000` |
| `stop` | boolean | no | — | Freezes the process (SIGSTOP) on the first access; resume with `inspector_native_hwbp_resume`. | `"stop": true` |
| `stack` | integer 1..64 | no | — | Adds the native stack (frame-pointer, best-effort) of each access, as `stack:["0x…"]`; resolve it with `inspector_modules`. | `"stack": 8` |

### Examples

**Who touches a known address:**

```json
{ "pkg": "com.example.app", "pid": 4321, "address": "0x7a12345678", "len": 8 }
```

**Find the value by its bytes and freeze on the first access, with a stack:**

```json
{ "pkg": "com.example.app", "pid": 4321, "value": "a869c8b4e1f0a3d2", "module": "libnative.so", "count": 2, "stop": true, "stack": 8 }
```

Returns `{address, token, matches}`. Then query the accesses with `inspector_native_hwbp_poll {token}` (see [hwbp.md](hwbp.md)): the `pc` of each sample is whoever reads or writes the value.

### Notes and limits

- It needs `value` or `address`; with neither it returns a usage error. If `value` does not show up, it returns `address:null`, `token:null`, `matches:0` and a note.
- With `value` it takes only the first match; `matches` says how many there were (up to 8 searched). Narrow it with `module` if it is ambiguous.
- It composes `inspector_native_find` + `inspector_native_hwbp_watch` (type `rw`, following new threads). See [memoria-nativa.md](memoria-nativa.md) and [hwbp.md](hwbp.md).
- Arm the watchpoint **before** the value is read: for data that is born and consumed within microseconds it may arrive late.
- With `stop:true`, `inspector_native_hwbp_stop` also resumes the process: read the state before stopping it.
