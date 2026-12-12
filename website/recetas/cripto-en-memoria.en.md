# Locate cryptography in native memory

<small>Level: Advanced · ⏱ ~20 min · Tools: `inspector_modules`, `inspector_native_crypto_scan`, `inspector_native_find`, `inspector_native_read`, `inspector_native_hwbp_watch`</small>

Today we solve a classic problem: the app signs or encrypts something inside a `.so` with no symbols (static, stripped BoringSSL, sometimes obfuscated) and nothing shows up through Java. If we don't know which function it is, we can't hook it. The way out is to look for the crypto by what can't be hidden: its **constants** (SHA tables, AES S-box…), and then observe the memory without touching the app.

We practice with the repo's test app. Note: its `.so` (`libcronet_fx.so`) **contains no crypto**; it only exposes one native variable, `fx_estado`, and it is also mapped from `base.apk`, so it isn't even scanned by name. That's why the recipe teaches the full flow with two sides: what you see when the module is no use (the error is information too) and what you see in a library that does have crypto (`libcrypto.so`, the platform's own), plus how to watch a specific address with a hardware watchpoint.

## What we'll use
- `inspector_modules` — lists the `.so` files with base and size, and the app's pids ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_crypto_scan` — locates SHA/MD5/AES by their constants ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_find` and `inspector_native_read` — search and read bytes in native memory ([reference](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_watch` / `inspector_native_hwbp_poll` / `inspector_native_hwbp_stop` — hardware breakpoint/watchpoint without ptrace, for apps with anti-tamper ([reference](../mcp/hwbp.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector. These tools are read-only: they don't ask for *Allow call* («Permitir llamar» in the app) or *Allow intervene* («Permitir intervenir» in the app).
- Trigger the scenario (it loads `libcronet_fx.so`, logs the address of `fx_estado` and writes 1..50 to it every 100 ms):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

- The scenario lasts about 5 s. To repeat it (the watchpoint in Step 5 needs a second run) launch it again with the same command.

## Step 1 — Get the pid and the modules
With `pid`, reads go through root, with no agent or session: it's what we'll always use. First the app's pid.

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
    {"pid": 22128, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}
  ]
}
```
Look for the process with `main:true`: its `pid` is the one we'll pass to the other tools (in this recipe's examples we use `12345`; replace it with yours).

Now the modules of that process:

```text
inspector_modules {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
{
  "sessionId": null,
  "pid": 21348,
  "modules": [
    {"name": "libcrypto.so", "base": "0x7ba9815000", "size": 1937408, "path": "/apex/com.android.conscrypt/lib64/libcrypto.so"},
    {"name": "libjavacrypto.so", "base": "0x7bac488000", "size": 274432, "path": "/apex/com.android.conscrypt/lib64/libjavacrypto.so"},
    {"name": "libssl.so", "base": "0x7bac505000", "size": 528384, "path": "/apex/com.android.conscrypt/lib64/libssl.so"}
  ],
  "truncated": true
}
```
The list is trimmed (`truncated`); `libcronet_fx.so` doesn't show up by name because it is mapped from `base.apk`. If a `.so` "doesn't show up", it either hasn't loaded yet or is mapped inside the APK: this scenario loads it at startup (`System.loadLibrary`).

## Step 2 — Scan the app's library
We narrow down with `module`: it is much faster than scanning all memory.

We ask Claude:
> "Look for cryptography inside libcronet_fx.so."

Under the hood, Claude calls:
```text
inspector_native_crypto_scan {"pkg":"com.lordmacu.fixture","pid":12345,"module":"libcronet_fx.so"}
```

Response (trimmed):
```json
{
  "error": "módulo no cargado en ese pid: base.apk (usa modules --pid para ver la lista)"
}
```
Since `libcronet_fx.so` is mapped from `base.apk`, it doesn't exist as a module of its own and the tool answers the error above ("módulo no cargado"). It is the negative control: this `.so` only has one variable and there is nothing to scan. If in your real app the suspect `.so` is also inside the APK, scan without `module` and narrow with `after`; a `found: []` with a note on a module that is loaded rules that library out.

## Step 3 — See what a library with crypto looks like
The platform brings its own crypto into the process (Android's security provider). We scan that module to see a positive response. The exact name comes from Step 1 (here `libcrypto.so`, Conscrypt's).

We ask Claude:
> "Scan libcrypto.so for SHA and AES constants."

Under the hood, Claude calls:
```text
inspector_native_crypto_scan {"pkg":"com.lordmacu.fixture","pid":12345,"module":"libcrypto.so","max":2}
```

Response (trimmed):
```json
{
  "found": [
    {"algo": "SHA-256 K-table", "module": "libcrypto.so+0x32f00", "address": "0x7ba9847f00", "patternOffset": 16},
    {"algo": "SHA-256 K-table", "module": "libcrypto.so+0x35e00", "address": "0x7c5eee4e00", "patternOffset": 16},
    {"algo": "SHA-256 init", "module": "libcrypto.so+0x31ba0", "address": "0x7ba9846ba0", "patternOffset": 16},
    {"algo": "SHA-256 init", "module": "libcrypto.so+0x36620", "address": "0x7c5eee5620", "patternOffset": 16},
    {"algo": "SHA-512 init", "module": "libcrypto.so+0x31660", "address": "0x7ba9846660", "patternOffset": 16},
    "… (recortado)"
  ],
  "note": "cripto localizada; la función que usa la tabla está cerca — engánchala con inspector_native_hook/hwbp, o repite con watch:true (y pid) para taparla"
}
```
Here SHA-256 (K-table and init), SHA-512 init and the AES Rcon show up. Each element of `found` carries `algo` (SHA-256, AES…), `module`, `address` and `patternOffset`. That address is the **constants table**; the function that reads it is nearby in the same `.so`. If the response carries `incomplete`, time ran out (~45 s): narrow with `module` and repeat.

## Step 4 — Read what is at that address
We check that the address really is the table: we read a few bytes. We take the `address` of a finding from Step 3 (here an example value).

We ask Claude:
> "Read 32 bytes at the address you found."

Under the hood, Claude calls:
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":32}
```

Response (trimmed):
```json
{
  "sessionId": null,
  "pid": 22128,
  "address": "0x7ba9847f00",
  "length": 32,
  "module": "libcrypto.so+0x32f00",
  "hex": "98 2f 8a 42 91 44 37 71 cf fb c0 b5 a5 db b5 e9 5b c2 56 39 f1 11 f1 59 a4 82 3f 92 d5 5e 1c ab",
  "ascii": "./.B.D7q........[.V9...Y..?..^.."
}
```
You'll recognize the start of SHA-256's K table: the bytes `98 2f 8a 42` are the constant `0x428a2f98` in little-endian. You can also search for a constant by hand with `inspector_native_find` (here, the first value of SHA-256's initial state, `6a09e667`, in little-endian, narrowed to one library):

```text
inspector_native_find {"pkg":"com.lordmacu.fixture","pid":12345,"pattern":"67e6096a","module":"libcrypto.so","max":5}
```

```json
{
  "sessionId": null,
  "pid": 22128,
  "truncated": true,
  "scannedBytes": 1814528,
  "scannedTo": "0x7c5eee5684",
  "hits": [
    {"module": "libcrypto.so+0x31664", "address": "0x7ba9846664", "patternOffset": 16, "hex": "10 00 00 00 0e 00 00 00 0c 00 00 00 08 c9 bc f3 67 e6 09 6a 3b a7 ca 84 85 ae 67 bb 00 19 02 03 04 05 1a 07", "ascii": "................g..j;.....g........."},
    {"module": "libcrypto.so+0x31ba0", "address": "0x7ba9846ba0", "patternOffset": 16, "hex": "17 dd 70 30 5a 01 59 91 39 59 0e f7 d8 ec 2f 15 67 e6 09 6a 85 ae 67 bb 72 f3 6e 3c 3a f5 4f a5 aa b8 85 2c", "ascii": "..p0Z.Y.9Y..../.g..j..g.r.n<:.O....,"},
    {"module": "libcrypto.so+0x3d4fc", "address": "0x7ba98524fc", "patternOffset": 16, "hex": "00 00 00 00 00 08 00 00 00 00 00 00 08 c9 bc f3 67 e6 09 6a 3b a7 ca 84 85 ae 67 bb 2b f8 94 fe 72 f3 6e 3c", "ascii": "................g..j;.....g.+...r.n<"},
    "… (recortado)"
  ]
}
```

## Step 5 — Watch the memory with a hardware watchpoint
We already know where to look; now we want to see **who** touches a piece of data and when. In the fixture, that data is `fx_estado`, whose address the scenario writes to the log (`estado-nativo dir=0x…`). In an app with anti-tamper we can't use ptrace (it changes `TracerPid` and the app closes): `inspector_native_hwbp_watch` uses `perf` from root and doesn't touch it.

First we get the address from the log:

```bash
adb logcat -d | grep "estado-nativo dir="
```

We arm a write watchpoint (`w`) of 4 bytes on that address. The watch runs in the background and returns a `token`.

We ask Claude:
> "Watch the writes to that address and tell me who writes."

Under the hood, Claude calls:
```text
inspector_native_hwbp_watch {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","type":"w","len":4,"count":5,"timeoutMs":60000,"followThreads":true}
```

Response (trimmed):
```json
{
  "token": "23458:hwbp-159526319294977.ndjson"
}
```
With the watch armed, **relaunch the scenario** (the command in Setup): the new thread that writes `fx_estado` is picked up on the next rescan (`followThreads`, ≤ ~250 ms). Then poll:

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"1:hwbp-1.ndjson"}
```

```json
{
  "done": true,
  "samples": [
    {"tid": 23464, "pc": "0x7b3d864774", "sp": "0x7b3bffaff0", "x": ["0xb400007bacae4860", "0x6a120e28", "0x1", "… (recortado)"]},
    {"tid": 23464, "pc": "0x7b3d864774", "sp": "0x7b3bffaff0", "x": ["0xb400007bacae4860", "0x6a120e28", "0x2", "… (recortado)"]},
    {"tid": 23464, "pc": "0x7b3d864774", "sp": "0x7b3bffaff0", "x": ["0xb400007bacae4860", "0x6a120e28", "0x3", "… (recortado)"]},
    "… (recortado)"
  ]
}
```
It captured 5 samples: the same `pc` (inside `base.apk`, where `libcronet_fx.so` lives) and `x2` growing from 1 to 5, the value being written. Each `sample` carries `tid`, `pc` (the instruction that wrote: resolve it to module+offset with the list from Step 1) and the registers `x0..x30`. With a real crypto function, the `pc` points to its code and the registers contain pointers to key, data and output. Finish by cleaning up:

```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"1:hwbp-1.ndjson"}
```

```json
{
  "stopped": true
}
```
The real `token` (with its pid and file name) is the one returned by `inspector_native_hwbp_watch`.

## The technique (in general)
**Problem.** In a release app, the signing or encryption lives in stripped or obfuscated native code: no names, no exported symbols, sometimes with BoringSSL/OpenSSL statically linked inside the `.so` itself. Java hooks see nothing and searching by function name is no use.

**When to apply it.** When the traffic or data comes out already encrypted/signed but in Java you only see a `native` that receives bytes and returns bytes; or when a custom network library (not the system's) encrypts internally.

**The lever.** Standard algorithms have constants that can't be left out: the K table and initial state of SHA-256/SHA-1/SHA-512, the MD5 T table, the AES S-box and Rcon. `inspector_native_crypto_scan` searches for them for you (it composes `inspector_native_find`) and gives you the address of each table; the compression or round function is right next to it, in the same module. That reduces "where is the crypto?" to a handful of addresses.

**How to continue.**
1. Narrow with `module` (and `pid` to read another process of the app without an agent): the full scan is slow.
2. If the table is `rw`-observable, `inspector_native_crypto_scan` with `watch:true` arms a watchpoint on it and the `pc` of the samples is the crypto function, with the context in the registers (exercise the app inside the window).
3. With the function located, hook it: `inspector_native_hook` (if the app tolerates the agent) or `inspector_native_hwbp` / `_watch` (no ptrace, see [hwbp](../mcp/hwbp.md)) and use `deref` on `x0..x7` to dump keys and buffers; with `ret:true` you see the output buffer already filled in.
4. If the crypto is hardware-based (`sha256h`/`aese` instructions) or non-standard, the scan comes back empty: switch to looking for the buffer in memory with `inspector_native_find`.

The fixture is only the reproducible example: the technique is the same in any `.so`.

## What we learned
- Crypto without symbols is located by its constants, not by its name.
- `inspector_modules` gives the pid and the base; with `pid` everything goes through root, with no agent or session.
- A `found: []` on a module is also a useful result: it rules that library out.
- The hardware watchpoint observes who touches a piece of data without ptrace or changing `TracerPid`.

## Tips
- Always narrow with `module`: without it the scan walks all memory (512 MiB per pattern) and may be truncated (`incomplete`).
- If there are several modules with the same name, pass a partial path with `/` or use `0xADDR`.
- After a `truncated:true` in `inspector_native_find`, repeat with `after` = `scannedTo`.
- For a "hot" function use `filter` (e.g. `x2:eq:20`) and `deref` in `inspector_native_hwbp_watch` and keep only the calls that matter.
- To dump a whole module and analyze it offline use `inspector_native_dump` (base and size come from `inspector_modules`).
- `perf` is per thread: if the crypto runs on a thread that is born later (handshake), add `followThreads:true`.

## Common errors
- `módulo no cargado` → the name isn't a module of its own (it is inside `base.apk`) → use `inspector_modules` and scan another module or scan without `module`.
- `found` empty with a note → the library has no standard software crypto (or it is hardware-based) → try another `module` or search for the buffer with `inspector_native_find`.
- `incomplete:[…]` in the scan → the ~45 s limit ran out → narrow with `module` or `pid` and repeat.
- Usage error when reading → you mixed `address` with `module`/`offset`, or the range isn't mapped/readable → use just one form and validate the range with `inspector_modules` (`regions:true`).
- `opened:0` / watch with no samples → the breakpoint couldn't be set, or the write happened before arming → look at `errno` and relaunch the scenario with the watch already armed.
- The address from the log is no longer valid → the process restarted (ASLR) → read the pid and the address again after each startup.

## Next step
- [Native memory: reference](../mcp/memoria-nativa.md)
- [HW breakpoints without ptrace](../mcp/hwbp.md)
- [Native hooks](../mcp/hooks-nativos.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid main, <DIR> por la dirección del log (estado-nativo dir=0x...), <TABLA> por una address de found del scan y <TOKEN> por el token devuelto.
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
inspector tool inspector_native_crypto_scan '{"pkg":"com.lordmacu.fixture","pid":<PID>,"module":"libcronet_fx.so"}'
inspector tool inspector_native_crypto_scan '{"pkg":"com.lordmacu.fixture","pid":<PID>,"module":"libcrypto.so","max":2}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<TABLA>","length":32}'
inspector tool inspector_native_find '{"pkg":"com.lordmacu.fixture","pid":<PID>,"pattern":"67e6096a","module":"libcrypto.so","max":5}'
adb logcat -d | grep "estado-nativo dir="
inspector tool inspector_native_hwbp_watch '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","type":"w","len":4,"count":5,"timeoutMs":60000,"followThreads":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
Nota: el escenario termina a los ~5 s; si el pid cambia al relanzar (no debería, misma app viva), reobtén pid/dir. 
-->
