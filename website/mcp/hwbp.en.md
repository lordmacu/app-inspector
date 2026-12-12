# Agentless hardware breakpoints (hwbp)

These tools place **hardware breakpoints** (execute, read or write) on an absolute address of another process of the app. A native helper launched by the root daemon opens a `perf_event_open` on the target process's threads and dumps the registers (`x0..x30`, `sp`, `pc`) of every hit. **It injects no agent, needs no session and does not use `ptrace`**, so it does not change `TracerPid` and a ptrace-style anti-tamper does not see it. It only reads registers and memory: it does not write to the process.

**`hwbp` or `native_hook` with `hw`?**

- Use `hwbp` when the JVMTI agent does not get in (packed or anti-tamper apps), when you have no session, or to look at **another process** of the app by its `pid`.
- Use [inspector_native_hook](hooks-nativos.md) when you have a session with an agent and want hooks by name or instruction pattern, with the dump built into the events.

The address is absolute: module base + offset, which you get from [inspector_modules](memoria-nativa.md) (with `procs:true` it lists the app's pids).

Typical flow:

1. `inspector_modules` → pid and `.so` base.
2. `inspector_native_hwbp` (short wait) or `inspector_native_hwbp_watch` (long wait) → `{token}`.
3. Exercise the app and run `inspector_native_hwbp_poll` as many times as needed.
4. `inspector_native_hwbp_stop` to clean up (or `inspector_native_hwbp_resume` if you froze the process).

!!! note "Best-effort"
    `perf` does not stop the thread at the instant of the hit: registers and `deref`s are read a moment later and the memory may have changed. It is reliable for persistent state, not for ephemeral stack buffers.

## `inspector_native_hwbp` — HW breakpoint in another process (agentless)

What it is for: placing a hardware breakpoint on an address of another process and collecting the registers of the first hits, synchronously. Typical for extracting keys: you put the bp on the KDF or encryption function and read the pointers of its arguments (`x0..x7`).

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No (it only reads registers) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | yes | — | Pid of another process of the app (`inspector_modules` with `procs:true` lists it). | `"pid": 12345` |
| `address` | string | yes | — | `0xADDR` string (1 to 16 hex digits): module base + offset. | `"address": "0x7a1b2c3d40"` |
| `type` | string | no | `x` | Values: `x` = execute (default), `w` = write, `rw` = read/write. | `"type": "w"` |
| `count` | integer (1..64) | no | 1 | Hits to collect (from any thread). | `"count": 3` |
| `timeoutMs` | integer (1..30000) | no | 5000 | Maximum wait in ms. The call blocks until then. | `"timeoutMs": 10000` |
| `deref` | string | no | — | `reg:off:len[,…]` (up to 16 entries): `reg` = `x0`..`x30`/`sp`/`pc`, `off` signed hex (with or without `0x`), `len` 1..256. Dumps that memory on every hit. Chase: `reg:off:8@off2:len2` (e.g. `x0:0x10:8@0:64`) reads a pointer at `reg+off` and then `len2` bytes from `*ptr+off2`. | `"deref": "x0:0:32,sp:0:16"` |
| `ret` | boolean | no | — | boolean. Adds a sample **on return** from the function: `x[]` carries the return registers (`x0` = returned value) but the `deref` uses the **entry** registers, so it dumps the output buffer once filled. | `"ret": true` |
| `len` | 1 · 2 · 4 · 8 | no | 4 | Values: `1`, `2`, `4` or `8` (default 4). Watched length in bytes. For `x` use 4. | `"len": 8` |
| `stack` | integer (1..64) | no | — | Unwinds the native stack by frame-pointer (arm64) and adds `stack:["0x..",…]` with the callers' return addresses. | `"stack": 8` |

### Examples

**See who calls a function and with which arguments (3 hits):**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "count": 3, "timeoutMs": 10000 }
```

Returns `{pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], hits, timedout, alive}`. If `opened` is 0 the bp could not be placed and `errno` says why.

**Dump the argument of an encryption function (32-byte key in `x0`):**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "deref": "x0:0:32,sp:0:16" }
```

Each sample carries `deref:[{at, hex}]` with the bytes read (empty hex if it could not be read).

**Read the plaintext of an `SSL_read` on return:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "ret": true, "deref": "x1:0:256", "count": 2 }
```

You get an entry sample and a return sample; in the latter `x[0]` is the length read and the `deref` is the buffer once filled.

**Who writes to a data address, with a caller stack:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c9000", "type": "w", "len": 8, "stack": 8 }
```

Resolve each `stack` address to module+offset with [inspector_modules](memoria-nativa.md).

### Notes and limits

- `ret` arms one hardware bp for each distinct return address (call-site). A function with many call-sites fills the HW bp bank (about 6 to 16 depending on the CPU) and samples go missing; the response warns about it with `"retBankFull":true`. Narrow the scope or hook a point with fewer call-sites.
- `stack` requires frame pointers; in code without them the stack comes out short. It works best with an `x` bp at the function **entry**.
- For waits longer than 30 s, or to avoid blocking, use `inspector_native_hwbp_watch`.
- To read the pointers you get in the registers, use `inspector_native_read` with `pid` ([memoria-nativa.md](memoria-nativa.md)).

## `inspector_native_hwbp_watch` — Persistent HW breakpoint (watch)

What it is for: the same as `inspector_native_hwbp`, but **unattended**. The breakpoint runs in the background in the daemon (up to 10 minutes) and immediately returns a `token` to query with `inspector_native_hwbp_poll`. Use it when the function runs when you act on the app, or to freeze the process on the first hit.

| | |
|---|---|
| **Permission** | None; with `stop:true` (freeze the process) it requires *Allow intervene* («Permitir intervenir» in the app) |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No (with `stop:true` it freezes the process with `SIGSTOP` until you resume it) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | yes | — | Pid of another process of the app. | `"pid": 12345` |
| `address` | string | yes | — | `0xADDR` string (1 to 16 hex digits): module base + offset. | `"address": "0x7a1b2c3d40"` |
| `type` | string | no | `x` | Values: `x` = execute (default), `w` = write, `rw` = read/write. | `"type": "rw"` |
| `count` | integer (1..64) | no | 1 | Hits to collect. | `"count": 5` |
| `timeoutMs` | integer (1..600000) | no | 5000 | Maximum wait in ms (10 min max). | `"timeoutMs": 120000` |
| `deref` | string | no | — | Same as in `inspector_native_hwbp`: `reg:off:len[,…]`, `len` 1..256, up to 16 entries (includes the `reg:off:8@off2:len2` chase). | `"deref": "x1:0:32"` |
| `ret` | boolean | no | — | Same as in `inspector_native_hwbp`. | `"ret": true` |
| `followThreads` | boolean | no | — | Re-arms the bp on threads born afterwards (every ~40 ms). `perf` is per thread: essential for crypto that runs on a thread created at connect time (e.g. the handshake's ECDH). | `"followThreads": true` |
| `stop` | boolean | no | — | boolean. Freezes the process (`SIGSTOP`) on the first counted hit so you can inspect it while stable. Resume with `inspector_native_hwbp_resume`. It does not use ptrace. | `"stop": true` |
| `len` | 1 · 2 · 4 · 8 | no | 4 | Values: `1`, `2`, `4` or `8` (default 4). Watched length in bytes. | `"len": 4` |
| `filter` | string | no | — | `src:cmp:hexval[,…]` (AND; `hexval` in hex). `src` = `x0..x30`/`sp`/`pc` or `dK` (bytes of the K-th `deref`, starting at `d0`). Register `cmp`: `eq ne lt le gt ge mask`; deref `cmp`: `pre` (prefix) or `has` (contains). It only counts and emits the hit if all of them pass. | `"filter": "x2:eq:20"` |
| `chain` | string | no | — | `reg:off:chase:off2:wtype:wlen:oneshot`. On the first base hit that passes the filter it computes `target = chase ? *(reg+off)+off2 : reg+off` (`chase` = `0` or `1`) and arms a watchpoint there (`wtype` `w`/`rw`/`x`, `wlen` 1/2/4/8). Its hits come out with `"chain":true` and `"watch":"0x.."`. `oneshot=1` disarms the base bps. | `"chain": "x0:0:0:0:w:8:1"` |
| `stack` | integer (1..64) | no | — | Native stack by frame-pointer on each hit. | `"stack": 8` |

### Examples

**Capture the ECDH of a thread born at connect time:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "followThreads": true, "timeoutMs": 120000, "deref": "x1:0:32" }
```

Returns `{token}`. Then open the connection in the app and query with `inspector_native_hwbp_poll`.

**Hot function: keep only the hits that matter:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "count": 5, "timeoutMs": 60000, "deref": "x1:0:16", "filter": "x2:eq:20" }
```

Here `x2:eq:20` counts only the calls with length 32 (`0x20`). With `deref` you can also filter by content: `d0:pre:<hex>` requires the first deref to start with those bytes.

**Freeze the process on the first hit:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "stop": true, "timeoutMs": 60000 }
```

When the poll shows the hit, the process is stopped: inspect the heap with `inspector_native_read` or `inspector_modules` and then call `inspector_native_hwbp_resume`.

**Find who writes a buffer whose address is only known at runtime:**

```json
{ "pkg": "com.example.app", "pid": 12345, "address": "0x7a1b2c3d40", "chain": "x0:0:0:0:w:8:1", "timeoutMs": 60000 }
```

On the first base hit it computes `x0 + 0` (no chase) and arms an 8-byte write watchpoint there; the samples with `"chain":true` carry the `pc` of whoever writes.

### Notes and limits

- Freezing is best-effort: the `SIGSTOP` lands µs to ms after the hit. It works for persistent state (heap, live structures), not for an ephemeral stack buffer.
- `chain`: the watchpoint is armed a few ms after the hit (perf is asynchronous). It is no use if the write happens µs after the anchor (inline crypto).
- Query with `inspector_native_hwbp_poll`. To arm an `rw` watchpoint on a specific value in a single step, see `inspector_native_trace_value` in [hooks-nativos.md](hooks-nativos.md).

## `inspector_native_hwbp_poll` — Query a persistent hwbp

What it is for: reading what a `inspector_native_hwbp_watch` has captured so far, without stopping it.

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `token` | string | yes | — | Token returned by `inspector_native_hwbp_watch` (string shaped like `<n>:hwbp-<n>.ndjson`, `<n>` = digits). | `"token": "123:hwbp-456.ndjson"` |

### Examples

**See the watch's progress:**

```json
{ "pkg": "com.example.app", "token": "123:hwbp-456.ndjson" }
```

Returns `{done, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], retBankFull?}`. `done:true` means it finished (`count` hits were collected or the timeout expired). You can repeat the query: `samples` is **cumulative**.

### Notes and limits

- `retBankFull:true` (at the end) means that with `ret` some samples went missing because the HW bp bank filled up.
- The `pc` of each sample is the instruction that triggered the bp; resolve it with [inspector_modules](memoria-nativa.md).

## `inspector_native_hwbp_stop` — Stop a persistent hwbp

What it is for: stopping the persistent breakpoint and deleting its capture file on the device. Always do this step when you are done.

| | |
|---|---|
| **Permission** | None (the app must be enabled) |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | Only if the watch froze the process: `stop` resumes it |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `token` | string | yes | — | Token from `inspector_native_hwbp_watch` (shape `<n>:hwbp-<n>.ndjson`). | `"token": "123:hwbp-456.ndjson"` |

### Examples

**Close and clean up the watch:**

```json
{ "pkg": "com.example.app", "token": "123:hwbp-456.ndjson" }
```

Returns `{stopped:true}`.

### Notes and limits

!!! warning "Read before stopping"
    If the watch froze the process (`stop:true`), `inspector_native_hwbp_stop` **also resumes it** (`SIGCONT`) so the app is not left hanging until an ANR. Read the heap and the state **before** calling stop. To keep it frozen, do not call stop: use `inspector_native_hwbp_resume` when you are done.

## `inspector_native_hwbp_resume` — Resume a frozen process (freeze-on-hit)

What it is for: resuming (`SIGCONT`) the process that an `inspector_native_hwbp_watch` with `stop:true` left frozen, once you have read the stable state.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | Resumes a process that was stopped |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package (string, e.g. `com.example.app`). | `"pkg": "com.example.app"` |
| `pid` | integer (1..4194304) | yes | — | integer 1..4194304. Pid of the frozen process. | `"pid": 12345` |

### Examples

**Resume after inspecting:**

```json
{ "pkg": "com.example.app", "pid": 12345 }
```

Returns `{resumed:true}`.

### Notes and limits

- It is identified by `pid`, not by `token`.
- After resuming, call `inspector_native_hwbp_stop` with the token to clean up the watch's file.
