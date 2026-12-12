# ctl: native memory, native hooks and hwbp

`ctl` commands for inspecting the native code and memory (`.so`) of the app: list modules, read and search bytes, hook functions, set agentless hardware breakpoints, and download network captures or memory regions. All of them are invoked from Windows with `tools\ctl.ps1 <command> …` (see the [CLI home page](index.md)).

Common concepts:

- **Addresses.** Always hexadecimal with the `0x` prefix, or `module+0xOFF`. The `<module>` is the file name (`libfoo.so`) or a **partial path with `/`** (`conscrypt/lib64/libcrypto.so`) that matches by suffix of the full path and disambiguates two modules with the same name.
- **`--pid N`.** Reads or watches **another process of the app** via root, with no agent and no session (range 1..4194304). In `modules`, `native-read` and `native-find` it is optional: without it the agent's process is queried and a live session is required. `native-hwbp*` (except `poll`/`stop`) and `pdump` require it; `pcap` does not. The pid comes from `modules <pkg> --procs`.
- **Validation.** `ctl` only forwards the line to the app's socket (waiting up to 90 s); syntax, flags and ranges are validated by the server. An unknown flag, a repeated one or one without a value gives a usage error.
- **Allowed arguments.** `tools\ctl.ps1` only lets `A-Z a-z 0-9 _ . : / = , @ % + $ [ ] -` through; it does not accept spaces, `>`, quotes or `*`.
- Background concepts in the MCP reference: [native memory](../mcp/memoria-nativa.md), [native hooks](../mcp/hooks-nativos.md) and [hwbp](../mcp/hwbp.md).

## `ctl modules` — Modules, processes and memory regions

What it is for: lists the loaded `.so` files (with their base and size, to resolve `module+offset`), the app's processes (to get a `pid`) or the memory regions of a process.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 modules <pkg> [--pid N \| --procs]` · `tools\ctl.ps1 modules <pkg> --pid N --regions [--all] [--from 0xA] [--to 0xB]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_modules`](../mcp/memoria-nativa.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (enabled). | `com.example.app` |
| `--pid N` | no | agent process | Pid of another process of the app (1..4194304), via root and without a session. Without `--pid` or `--procs`, the modules of the agent's process are listed (requires a live session). Mutually exclusive with `--procs`. | `--pid 12345` |
| `--procs` | no | — | Lists the app's processes as `{pid, ppid, name, main}` instead of modules. Mutually exclusive with `--pid` and `--regions`. | `--procs` |
| `--regions` | no | — | With `--pid`: lists regions `{address, size, perms, label}` (includes anonymous heap). Requires `--pid`. | `--regions` |
| `--all` | no | writable only | With `--regions`: includes all regions, not just writable ones. | `--all` |
| `--from 0xA` | no | 0 | With `--regions`: start address; resume with the `nextFrom` of the response. | `--from 0x7a00000000` |
| `--to 0xB` | no | no limit | With `--regions`: end address (exclusive); must be greater than `--from`. | `--to 0x7a40000000` |

### Examples

```powershell
tools\ctl.ps1 modules com.example.app --procs
tools\ctl.ps1 modules com.example.app --pid 12345
tools\ctl.ps1 modules com.example.app --pid 12345 --regions --all --from 0x7a00000000
```

The first lists the processes and their `pid`; the second, the `{name, base, size, path}` modules of that process; the third, regions with `address`, `size`, `perms` and `label`. If the regions response comes back `truncated`, repeat with `--from` = `nextFrom`.

### Notes and limits

- `--all`, `--from` and `--to` outside `--regions` are rejected (not ignored); `--regions` requires `--pid`; `--procs` and `--pid` are mutually exclusive.
- Regions come in pages of up to 200 (according to the manual).
- Next step: [`ctl native-read`](ctl-nativo.md), [`ctl native-find`](ctl-nativo.md), [`ctl native-hwbp`](ctl-nativo.md).

## `ctl native-read` — Read native memory

What it is for: reads raw bytes from the native memory of an app process to look at a structure, a constant or a buffer.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-read <pkg> <módulo+0xOFF \| 0xADDR> <len> [--pid N] [--b64]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_read`](../mcp/memoria-nativa.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<módulo+0xOFF \| 0xADDR>` | yes | — | `libfoo.so+0x1a2c` (relative to the base; the module accepts a partial path with `/`) or absolute address `0xADDR` (1 to 16 hex digits). | `libfoo.so+0x1a2c` |
| `<len>` | yes | — | Bytes to read, integer 1..65536. | `64` |
| `--pid N` | no | agent process | Another process of the app, via root and without a session. Without it the agent's process is read (requires a live session). | `--pid 12345` |
| `--b64` | no | — | The output contains only `{address, length, b64}` (no hex or ascii). | `--b64` |

### Examples

```powershell
tools\ctl.ps1 native-read com.example.app libfoo.so+0x1a2c 64 --pid 12345
tools\ctl.ps1 native-read com.example.app 0x7f12345000 4096 --pid 12345 --b64
```

The first returns `{address, module, hex, ascii}`; `module` indicates which `module+offset` the read landed in. The second returns the bytes in base64.

### Notes and limits

- The CLI limit is 64 KiB per read (the MCP limits it to 4096). For huge regions use [`ctl pdump`](ctl-nativo.md).
- It only reads if the whole range falls in mapped, readable memory; otherwise it returns an error.
- The address is normalized without the TBI/MTE tag in the high byte.

## `ctl native-find` — Search bytes or text in native memory

What it is for: searches for a pattern (hex or text) in the readable regions and returns the address of each match with about 16 B of context on each side. Useful for finding keys, strings or headers in memory.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-find <pkg> <patrón> [--text] [--module <lib.so>] [--max n] [--from 0xA] [--to 0xB] [--after 0xC] [--pid N]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_find`](../mcp/memoria-nativa.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<patrón>` | yes | — | Hex in pairs of digits (with or without `0x`; 1..256 bytes). With `--text`, the text (up to 128 characters; `ctl.ps1` encodes it as `%XX`). | `deadbeef` |
| `--text` | no | — | The pattern is UTF-8 text. `tools\ctl.ps1` encodes it as `%XX` for you: type it normally, with spaces or accents (an already-typed `%XX` gets encoded again). | `--text` |
| `--module <lib.so>` | no | all | Restricts to the module (much faster); accepts a partial path with `/`. | `--module libfoo.so` |
| `--max n` | no | 100 | Maximum number of matches, 1..200 (an out-of-range value is clamped). | `--max 50` |
| `--from 0xA` | no | 0 | Scans only from that address. | `--from 0x7a00000000` |
| `--to 0xB` | no | no limit | End address (exclusive); an explicit `0`, or one less than or equal to `--from`/`--after`, is rejected. | `--to 0x7a40000000` |
| `--after 0xC` | no | 0 | Resume: pass the `scannedTo` of the previous response. | `--after 0x7a40000000` |
| `--pid N` | no | agent process | Searches another process of the app, via root and without a session. Without it, uses the agent (live session). | `--pid 12345` |

### Examples

```powershell
tools\ctl.ps1 native-find com.example.app deadbeef --module libfoo.so --pid 12345
tools\ctl.ps1 native-find com.example.app api_key --text --module libfoo.so --pid 12345
tools\ctl.ps1 native-find com.example.app deadbeef --pid 12345 --after 0x7a40000000
```

The response contains `{truncated, scannedBytes, scannedTo, hits:[{module, address, patternOffset, hex, ascii}]}`. With `truncated:true`, repeat with `--after` = `scannedTo`.

### Notes and limits

- Per-call limits (according to the manual): 512 MiB scanned, 15 s and `--max` matches; when one is reached, `truncated:true`.
- An invalid pattern responds «Patrón inválido: hex en pares de dígitos (1..256 bytes) o --text con texto %XX».
- Other transient copies of the pattern (receive buffers) may show up as matches.

## `ctl native-hook` — Arbitrary native hooks

What it is for: hooks **any** function of a `.so` and dumps registers and the memory they point to on every call (inline hook, or hardware breakpoint with `--hw`). The hits are read with `ctl events <pkg> <session|live> --category nhook` (see [observe](ctl-observar.md)).

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hook <pkg> set <módulo> <loc> [--dump <spec>] [--max-hits n] [--hw] [--all]` · `tools\ctl.ps1 native-hook <pkg> list` · `tools\ctl.ps1 native-hook <pkg> clear <id\|all>` |
| **Permission** | `set`: *Allow intervene* («Permitir intervenir» in the app) · `list`, `clear`: none |
| **MCP equivalent** | [`inspector_native_hook`](../mcp/hooks-nativos.md) |

### Subcommands

| Subcommand | What for | Syntax |
|---|---|---|
| `set` | Hooks a function. With a live session it is armed right away (returns `id`, `address`, `where`); without a session it does not fail: it is saved and armed on the next launch (`applied:"relaunch"`, `id:null`). | `native-hook <pkg> set <módulo> <loc> [flags]` |
| `list` | Lists the live hooks: `{sessionId, hooks:[{id, address, where, dump, hits}]}`. | `native-hook <pkg> list` |
| `clear` | Removes a live hook by `id` (0..7) or all of them with `all` (this also deletes the ones saved for future launches). | `native-hook <pkg> clear <id\|all>` |
| `reconstruct` | **Does not exist in `ctl`.** Assembling messages (HMAC, cleartext TLS, UDP) from the `nhook` events is only available in the MCP: [`inspector_native_hook` with `action:"reconstruct"`](../mcp/hooks-nativos.md). | — |

### Arguments and options (`set`)

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<módulo>` | yes | — | Name of the `.so` (`libcrypto.so`) or a partial path with `/`. Pattern `^[A-Za-z0-9_.+/-]{1,128}$`. | `libcrypto.so` |
| `<loc>` | yes | — | Where to hook; see the next table. | `SSL_write` |
| `--dump <spec>` | no | `x0..x7` without deref | Registers and memory to dump; see the grammar below. | `--dump x0,x1:4096,x2` |
| `--max-hits n` | no | 1 | Integer 1..65535 (clamped). If the pattern matches in more than `n` places, it does **not** hook (ambiguous). | `--max-hits 2` |
| `--hw` | no | inline | Hardware breakpoint (`perf`) instead of an inline hook: it does not modify `.text`, so it is invisible to an anti-tamper integrity check. | `--hw` |
| `--all` | no | — | If the symbol/pattern/offset matches in several loaded modules, hooks all of them (one slot per module) instead of rejecting as ambiguous; the `where` of each hit says which `.so` it landed in. | `--all` |

### Forms of `<loc>`

`<loc>` must satisfy the server's `HOOK_LOC` regex:

| Form | Meaning |
|---|---|
| `NAME` | Function exported by the module (`SHA256_Init`, `SSL_write`, `sendto`). Must start with a letter or `_` and accepts letters, digits, `_` and `.` (up to 255 characters). |
| `sym:NAME` | Same, with an explicit prefix; needed if the name is only hex letters (e.g. `sym:face`, which without the prefix would be read as a byte pattern). |
| `aabbccdd…` | Byte pattern in hex (2 to 128 digits = 1..64 bytes); searched in the executable regions of the module. |
| `0xADDR` | Absolute address (1 to 16 hex digits); must fall in an executable region. It changes on every start: not usable pre-armed. |
| `+0xOFF` (or `+OFF` hex) | Offset over the module's load base, for internal non-exported functions. |
| `insn:FAMILY` | Locates the routine by its instruction pattern (lowercase letters and digits, up to 32 characters, e.g. `insn:sha256` for the SHA-256 block of Go/gomobile without a symbol). Use it with `--dump x0,x1:8192,x2`. |

### `--dump` grammar

Comma-separated list of items (`x0..x30`, `sp`, `pc`):

| Form | Meaning |
|---|---|
| `REG` | Only the register value. |
| `REG:N` | Value and `N` bytes read at the address held in the register. |
| `REG+OFF:N` | `N` bytes at `REG+OFF` (no deref). |
| `REG[+OFF](->\|=>)+OFF…:N` | Chained deref, up to 4 hops: `->` reads 8 B (native pointer), `=>` reads 4 B (ART compressed reference). `:N` is mandatory and greater than 0. E.g.: `x0+0xc10->+0:256`, `x2=>+12:256`. |
| `ret` | Only with `--hw`: capture on return. Registers are read on entry and `ret` is the returned value (`w0`); e.g. `--dump x0,x1:4096,ret` for `SSL_read`. |

`OFF` is `+0xHEX` or decimal `+N`. Each `N` goes up to 8192 B (the server accepts 1 to 4 digits and the agent applies the cap); the whole event is ≤ 16 KiB, truncated with `...+N`.

**How it travels in PowerShell.** `tools\ctl.ps1` encodes the `--dump` value as `%XX` (because `->` would be a redirection and `=` pollutes `sh`) and `InspectorCtl` decodes it and validates it again against the grammar; if it does not fit, it responds `err el valor de --dump no es válido (usa x0:32,x0+0xc10->+0:256,x2=>+12:16)`. You do not need to encode it yourself; you **do** need to quote it in PowerShell if it contains `->` or `>`: `--dump 'x0+0xc10->+0:256'`.

### Examples

```powershell
# key and length of an HMAC (BoringSSL, exported symbol)
tools\ctl.ps1 native-hook com.example.app set libcrypto.so HMAC_Init_ex --dump x1:64,x2

# cleartext TLS with a hardware breakpoint (does not touch .text); SSL_read only has the cleartext on return
tools\ctl.ps1 native-hook com.example.app set libssl.so SSL_write --hw --dump x0,x1:4096,x2
tools\ctl.ps1 native-hook com.example.app set libssl.so SSL_read --hw --dump x0,x1:4096,ret

# internal function without a symbol, by offset, in all matching modules
tools\ctl.ps1 native-hook com.example.app set libfoo.so +0x1a2c --all --dump x0:32

# Go primitive without a symbol
tools\ctl.ps1 native-hook com.example.app set libgojni.so insn:sha256 --dump x0,x1:8192,x2

tools\ctl.ps1 native-hook com.example.app list
tools\ctl.ps1 native-hook com.example.app clear all
```

Read the hits with `tools\ctl.ps1 events com.example.app live --category nhook`.

### Notes and limits

- `set` without «Allow intervene» («Permitir intervenir» in the app) responds «Esta app no tiene permiso de intervenir: actívalo con `iv <pkg> allow on` y relánzala». Turn it on with [`ctl iv allow`](ctl-intervenir.md).
- **Pre-arming.** The `set` calls are saved per app (maximum 8; past the cap it says to remove one with `clear`) and are armed on every `app-launch` before the app uses the lib. `clear <id>` only removes the live hook; `clear all` also deletes the saved ones.
- **Live slots only.** `clear <id>` and `list` need a live session (they use the agent); `clear all` works without a session and returns `{sessionId:null, cleared:0}`.
- **Hardware.** With `--hw`, the agent's table has 8 entries shared with `state … --hw`; the CPU limits separately (~6 execution breakpoints on arm64). With `--hw` the breakpoint is per thread and each slot emits at most 5 events/s (burst of 16): what you see is a sample; for ephemeral data use inline.
- Inline mode patches `.text`: an anti-tamper lib may detect it; with `--hw` it cannot.
- Module, `<loc>` and `--dump` cannot contain tabs or line breaks.
- Details and pitfalls in [hooks-nativos.md](https://github.com/lordmacu/app-inspector/blob/main/docs/hooks-nativos.md).

## `ctl native-hwbp` — Agentless hardware breakpoint

What it is for: sets a hardware breakpoint (execute, read or write) at an absolute address of **another process** of the app and synchronously returns the registers of the first hits. It does not inject an agent, needs no session and does not use `ptrace`, so it does not change `TracerPid`. Typical use to extract keys: set the bp on the KDF or encryption function and read the pointers of its arguments.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hwbp <pkg> <0xADDR> --pid N [--type x\|w\|rw] [--count n] [--timeout ms] [--len n] [--deref spec] [--ret] [--filter spec] [--chain spec] [--stack n]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_hwbp`](../mcp/hwbp.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<0xADDR>` | yes | — | Absolute address (module base + offset; the base comes from [`ctl modules`](ctl-nativo.md)). | `0x7a1b2c3d40` |
| `--pid N` | yes | — | Pid of another process of the app. Without it: «native-hwbp exige --pid». | `--pid 12345` |
| `--type x\|w\|rw` | no | `x` | Execute, write or read/write. | `--type w` |
| `--count n` | no | 1 | Hits to collect (from any thread), 1..64. Out of range is rejected. | `--count 3` |
| `--timeout ms` | no | 5000 | Maximum wait in ms, 1..30000. The call blocks until then. | `--timeout 10000` |
| `--len n` | no | 4 | Watched length: 1, 2, 4 or 8 bytes. For `x` use 4. | `--len 8` |
| `--deref spec` | no | — | `reg:off:len[,…]` (up to 16 entries): `reg` = `x0..x30`/`sp`/`pc`, `off` signed hex, `len` 1..256. Dumps that memory on each hit. **Chase:** `reg:off:8@off2:len2` reads a pointer at `reg+off` and then `len2` bytes from `*ptr+off2` (e.g. `x0:0x10:8@0:64` for a long `std::string`). | `--deref x0:0:32,sp:0:16` |
| `--ret` | no | — | Adds a sample on **return** from the function: `x[]` holds the return registers (`x0` = returned value), but `--deref` uses the **entry** registers, so it dumps the already-filled output buffer. | `--ret` |
| `--filter spec` | no | — | `src:cmp:hexval[,…]` (AND; only letters, digits, `:` and `,`, up to 256 characters). `src` = register or `dK` (K-th `--deref`); register `cmp`: `eq ne lt le gt ge mask`; deref `cmp`: `pre` (prefix) or `has` (contains). It only counts and emits the hit if all of them pass. | `--filter x2:eq:20` |
| `--chain spec` | no | — | `reg:off:chase:off2:wtype:wlen:oneshot` (up to 128 characters of `A-Za-z0-9:_-`). On the first base hit that passes the filter, it arms a watchpoint on the computed target; see the MCP. | `--chain x0:0:0:0:w:8:1` |
| `--stack n` | no | 0 | Native stack by frame pointer, 1..64 (clamped to 0..64): adds `stack:["0x..",…]` with the return addresses of the callers. | `--stack 8` |

### Examples

```powershell
# who calls a function and with which arguments (3 hits)
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --count 3 --timeout 10000

# argument of an encryption function (32-byte key in x0)
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --deref x0:0:32,sp:0:16

# the cleartext of an SSL_read on return
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c3d40 --pid 12345 --ret --deref x1:0:256 --count 2

# who writes a data address, with the callers' stack
tools\ctl.ps1 native-hwbp com.example.app 0x7a1b2c9000 --pid 12345 --type w --len 8 --stack 8
```

It returns `{pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], hits, timedout, alive}`. If `opened` is 0 the bp could not be set and `errno` says why (it is not a command error).

### Notes and limits

- **Best-effort.** `perf` does not stop the thread at the instant of the hit: registers and `deref` are read a moment later and memory may have changed. Reliable for persistent state, not for ephemeral stack buffers.
- `--ret` arms one bp per distinct return address; with many call sites the HW bp bank fills up and the response carries `"retBankFull":true`.
- `--stack` requires frame pointers; it works best with an `x` bp at the function's entry.
- For long waits or to avoid blocking, use [`ctl native-hwbp-watch`](ctl-nativo.md).
- The `--filter`, `--chain` and `--stack` flags exist in the parser but `docs/cli-referencia.md` does not list them yet.

## `ctl native-hwbp-watch` — Persistent hardware breakpoint

What it is for: the same as `native-hwbp`, but unattended: it runs in the background in the daemon (up to 10 minutes) and immediately returns a `{token}` that is queried with [`native-hwbp-poll`](ctl-nativo.md). Use it when the function runs when you act in the app, or to freeze the process on the first hit.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hwbp-watch <pkg> <0xADDR> --pid N [flags de native-hwbp] [--follow-threads] [--stop]` |
| **Permission** | None; with `--stop` (freezes the process) it requires *Allow intervene* |
| **MCP equivalent** | [`inspector_native_hwbp_watch`](../mcp/hwbp.md) |

### Arguments and options

It accepts the same arguments and flags as [`ctl native-hwbp`](ctl-nativo.md) (`--pid` required, `--type`, `--count`, `--len`, `--deref`, `--ret`, `--filter`, `--chain`, `--stack`) with these differences and additions:

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `--timeout ms` | no | 5000 | Here the range is 1..600000 (10 min). | `--timeout 120000` |
| `--follow-threads` | no | — | Re-arms the bp on threads born later (every ~40 ms). `perf` is per thread: essential for crypto that runs on a thread created at connect time (e.g. the handshake ECDH). | `--follow-threads` |
| `--stop` | no | — | Freezes the process (`SIGSTOP`) on the first counted hit, to inspect it while stable. Resumed with [`ctl native-hwbp-resume`](ctl-nativo.md). It does not use ptrace. | `--stop` |

### Examples

```powershell
# ECDH on a thread born at connect time; open the connection in the app and query with poll
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --follow-threads --timeout 120000 --deref x1:0:32

# only hits with length 32 (x2 = 0x20)
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --count 5 --timeout 60000 --deref x1:0:16 --filter x2:eq:20

# freeze the process on the first hit
tools\ctl.ps1 native-hwbp-watch com.example.app 0x7a1b2c3d40 --pid 12345 --stop --timeout 60000
```

It returns `{token}` (form `<n>:hwbp-<n>.ndjson`). Keep the token: `poll` and `stop` ask for it.

### Notes and limits

- `--stop` is best-effort: the `SIGSTOP` lands µs to ms after the hit; it works for persistent state (heap, live structures), not for an ephemeral stack buffer.
- `--chain`: the watchpoint is armed a few ms after the hit (perf is asynchronous); it does not work if the write happens µs after the anchor.
- Without «Allow intervene», `--stop` responds with the permission error; without `--stop` it is not needed.
- Always finish with [`native-hwbp-stop`](ctl-nativo.md).

## `ctl native-hwbp-poll` — Query a persistent hwbp

What it is for: reads what a `native-hwbp-watch` has captured so far, without stopping it.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hwbp-poll <pkg> --token t` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_hwbp_poll`](../mcp/hwbp.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--token t` | yes | — | Token returned by `native-hwbp-watch`. | `--token 123:hwbp-456.ndjson` |

### Examples

```powershell
tools\ctl.ps1 native-hwbp-poll com.example.app --token 123:hwbp-456.ndjson
```

It returns `{done, samples:[{tid, pc, sp, x:[31], ret?, deref?, stack?}], retBankFull?}`. `done:true` means it finished (`--count` hits were collected or the timeout expired). You can repeat the query: `samples` is **cumulative**.

### Notes and limits

- `retBankFull:true` (at the end) means that with `--ret` some samples were missed because the HW bp bank filled up.
- The `pc` of each sample is the instruction that triggered the bp; resolve it to module+offset with [`ctl modules`](ctl-nativo.md).

## `ctl native-hwbp-stop` — Stop a persistent hwbp

What it is for: stops the persistent breakpoint and deletes its capture file on the device. Always do this step when you are done.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hwbp-stop <pkg> --token t` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_hwbp_stop`](../mcp/hwbp.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--token t` | yes | — | Token from `native-hwbp-watch`. | `--token 123:hwbp-456.ndjson` |

### Examples

```powershell
tools\ctl.ps1 native-hwbp-stop com.example.app --token 123:hwbp-456.ndjson
```

It returns `{stopped:true}`.

### Notes and limits

- If the watch froze the process (`--stop`), `native-hwbp-stop` **also resumes it** (`SIGCONT`) so the app is not left hanging until an ANR. Read the heap and the state **before** calling it; to keep it frozen, do not call it and use `native-hwbp-resume` when you are done.
- It does not require «Allow intervene» even though it may resume a process.

## `ctl native-hwbp-resume` — Resume a frozen process

What it is for: resumes (`SIGCONT`) the process that a `native-hwbp-watch --stop` left frozen, once you have read the stable state.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 native-hwbp-resume <pkg> --pid N` |
| **Permission** | *Allow intervene* |
| **MCP equivalent** | [`inspector_native_hwbp_resume`](../mcp/hwbp.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `--pid N` | yes | — | Pid of the frozen process (1..4194304). Without it: «native-hwbp-resume exige --pid». | `--pid 12345` |

### Examples

```powershell
tools\ctl.ps1 native-hwbp-resume com.example.app --pid 12345
```

It returns `{resumed:true}`.

### Notes and limits

- It is identified by `--pid`, not by token.
- After resuming, call [`ctl native-hwbp-stop`](ctl-nativo.md) with the token to clean up the watch file.

## `ctl pcap` — Network capture to file

What it is for: captures packets from the device (root) filtered by port and, optionally, by host, and leaves a `.pcap` on the device to open in Wireshark. Useful when the Java stack does not see the traffic and you need the raw transport.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 pcap <pkg> --port n [--host ip] [--iface i] [--seconds s] [--max n] [--out archivo]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_pcap`](../mcp/red.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package (the capture does **not** filter by pid). | `com.example.app` |
| `--port n` | yes | — | Port, 1..65535. Without it: «pcap exige --port». | `--port 443` |
| `--host ip` | no | all | IPv4 host `a.b.c.d`. | `--host 192.0.2.10` |
| `--iface i` | no | `any` | Interface (`A-Za-z0-9_.-`, up to 16 characters), e.g. `wlan0`. | `--iface wlan0` |
| `--seconds s` | no | 20 | Duration, 1..120. | `--seconds 30` |
| `--max n` | no | 2000 | Maximum packets, 1..4000. | `--max 200` |
| `--out archivo` | no | downloads nothing | `.pcap` file **on the PC** where `ctl.ps1` downloads the capture (with `adb pull`, overwrites if it exists). Without it, only `devicePath` is reported. Handled by the wrapper, not the server. | `--out captura.pcap` |

### Examples

```powershell
tools\ctl.ps1 pcap com.example.app --port 443 --seconds 30
tools\ctl.ps1 pcap com.example.app --port 8080 --host 192.0.2.10 --iface wlan0 --max 200
tools\ctl.ps1 pcap com.example.app --port 443 --seconds 30 --out captura.pcap
```

It returns `{devicePath, packets}`: the path of the `.pcap` **on the device** and the number of packets. The command blocks until `--seconds` (or until `--max` packets).

### Notes and limits

- Without `--out`, `ctl` **does not download the file**: it stays on the device (`devicePath`). With `--out <file>`, `tools\ctl.ps1` downloads it to the PC and writes `archivo -> <path> (<n> bytes)`; the original stays on the device.
- The `ctl` client waits for the response up to 90 s: with `--seconds` close to or above 90 you may get «err tiempo de espera agotado» even though the capture keeps going (deduced from the code: socket read cap of 90 000 ms).
- TLS traffic comes out encrypted; for the cleartext use native capture ([`ctl native-hook`](ctl-nativo.md)) or [net](ctl-observar.md).

## `ctl pdump` — Dump a memory region to file

What it is for: dumps a large region (a mapped `.so`, a stack, an anonymous heap) in one go to a file on the device, for emulation or offline analysis. It avoids dozens of `native-read` calls.

| | |
|---|---|
| **Syntax** | `tools\ctl.ps1 pdump <pkg> <0xADDR> <len> --pid N [--out archivo]` |
| **Permission** | None |
| **MCP equivalent** | [`inspector_native_dump`](../mcp/memoria-nativa.md) |

### Arguments and options

| Argument / option | Required | Default | Description | Example |
|---|---|---|---|---|
| `<pkg>` | yes | — | App package. | `com.example.app` |
| `<0xADDR>` | yes | — | Absolute start address (module base + offset; get `base` and `size` from `ctl modules`). | `0x721c78c000` |
| `<len>` | yes | — | Bytes to dump, decimal or `0x` hex, 1..536870912 (512 MiB). | `411784` |
| `--pid N` | yes | — | Process pid. Without it: «pdump exige --pid». | `--pid 12345` |
| `--out archivo` | no | downloads nothing | `.bin` file **on the PC** where `ctl.ps1` downloads the dump (`adb pull`, overwrites if it exists). Without it, only `devicePath` is reported. | `--out region.bin` |

### Examples

```powershell
tools\ctl.ps1 pdump com.example.app 0x721c78c000 411784 --pid 12345
tools\ctl.ps1 pdump com.example.app 0x721c78c000 411784 --pid 12345 --out region.bin
```

It returns `{devicePath, bytes}`: the file stays **on the device**.

### Notes and limits

- Best-effort dump: if the range crosses an unmapped area it stops there and `bytes` will be less than `<len>`.
- It works via root, without an agent or a session (hence it requires `--pid`). It may take a while on large regions; the `ctl` client waits up to 90 s.
- As with `pcap`, without `--out` the file stays on the device (`devicePath`); with `--out <file>` `tools\ctl.ps1` downloads it to the PC.
- For anonymous regions (heap, stack) get `<0xADDR>` and the size from `ctl modules … --regions`.
