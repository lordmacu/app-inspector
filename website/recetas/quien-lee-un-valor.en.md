# Who reads this value? Hardware watchpoints

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_native_trace_value`, `inspector_native_hwbp_poll`, `inspector_native_hwbp_stop`, `inspector_modules`, `inspector_native_read`</small>

Today we'll change the question. When you look at native memory, the natural thing is to ask "what does this hold?", but in a library without symbols that answer almost never tells you what the code does. The question that does is "who touches it?": if you put a hardware watchpoint on a constant, a key or a flag, the processor hands you the exact `pc` of the instruction that reads or writes it, and with it, the function and the `.so` you were looking for.

## What we'll use
- [`inspector_modules`](../mcp/memoria-nativa.md) — to get the process `pid` and the base of each `.so` (and so translate a `pc` into module + offset).
- [`inspector_native_trace_value`](../mcp/memoria-nativa.md) — locates the value (by address or by bytes) and arms a read/write watchpoint that follows new threads.
- `inspector_native_hwbp_poll` and `inspector_native_hwbp_stop` — query the captured accesses and disarm the watchpoint.
- `inspector_native_read` — to read the value and confirm what we saw.

## Setup
- Test app installed and enabled in the Inspector. Everything in this recipe is read-only (`stop:true` does require *Allow intervene* («Permitir intervenir» in the app); we don't use it here, it's covered in [freeze a process](congelar-proceso.md)).
- A rooted device. The watchpoints use `perf_event_open` from root: no agent is needed, `TracerPid` isn't changed and the app doesn't find out. On a physical phone it usually requires SELinux in `permissive`; the emulator doesn't.
- The `estado-nativo` scenario loads `libcronet_fx.so`, logs the address of its `fx_estado` variable (`estado-nativo dir=0x…`) and writes 1..50 to it every 100 ms. Relaunching it repeats the writes **at the same address**: that's how we arm the watchpoint between two runs.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

## Step 1 — First run: get the address and the pid
We launch the scenario once just so the library loads and the app tells us where the variable lives.

```bash
adb logcat -d | grep "estado-nativo dir="
```

Note the address (`0x…`). Now the pid: `procs:true` lists the app's processes.

We ask Claude:
> "What's the test app's pid?"

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Response (trimmed):
```json
{"processes": [{"pid": 31030, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}]}
```
Keep the `pid` of the main process.

## Step 2 — Locate the variable inside its module
Before watching, let's check that the address falls inside `libcronet_fx.so`. It's the habit that later saves you confusion: every watched address should be "module + offset".

```text
inspector_modules {"pkg":"com.lordmacu.fixture"}
```

```json
{
  "sessionId": null,
  "pid": 31030,
  "modules": [
    {"name": "boot.oat", "base": "0x71b24000", "size": 15945728, "path": "/data/misc/apexdata/com.android.art/dalvik-cache/arm64/boot.oat"},
    "… (recortado: 168 módulos)"
  ],
  "truncated": true
}
```
In this build `libcronet_fx.so` **doesn't appear by name**: it's mapped from `base.apk` (the list is trimmed, and reads come out with `module: null`). If your `.so` does appear, the address from the log should fall between its `base` and `base + size`; note the base to subtract. Here there's no base to subtract, and it's enough to check that the `pc` falls near the library's address.

## Step 3 — Read the value now (just to compare)
We read 4 bytes at that address. After the first run it holds 50 (`0x32`, in little-endian `32 00 00 00`).

We ask Claude:
> "Read 4 bytes at the address of fx_estado in the app's process."

```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a12345000","length":4}
```

```json
{"sessionId": null, "pid": 31030, "address": "0x7b4b8609c0", "length": 4, "module": null, "hex": "32 00 00 00", "ascii": "2..."}
```
(Replace `pid` and `address` with yours.) This is the "what does it hold". The interesting part comes now.

## Step 4 — Arm the watchpoint: "who touches it"
`inspector_native_trace_value` places an `rw` (read and write) watchpoint of 4 bytes on the address, with `followThreads`: the scenario creates a new thread on each run and the watchpoint re-arms on it as soon as it appears. We ask for the stack (`stack`) to also see who called. The call **doesn't block**: it returns a `token` and the capture continues on the device.

We ask Claude:
> "Watch who touches fx_estado in the app's process, 4 bytes, collect 6 accesses and give me the stack."

```text
inspector_native_trace_value {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a12345000","len":4,"count":6,"stack":4,"timeoutMs":30000}
```

Response (trimmed):
```json
{
  "address": "0x7b4b8609c0",
  "token": "31984:hwbp-160207803604300.ndjson",
  "matches": null,
  "note": "consulta los samples con inspector_native_hwbp_poll; el pc de cada uno es quien tocó el valor"
}
```
Save the `token` (shaped like `<n>:hwbp-N.ndjson`; the number is the root helper's, not the app's pid). With `value` instead of `address` the tool would search for those bytes for you and watch the **first** match (`matches` says how many there were): here we give the address because we already have it.

## Step 5 — Relaunch the scenario and query the accesses
Now yes: with the watchpoint armed, we trigger the scenario again. It writes 1..50 to the same address again.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

We ask Claude:
> "What accesses has the watchpoint captured?"

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{
  "done": true,
  "samples": [
    {"tid": 32011, "pc": "0x7b4b85e774", "sp": "0x7b405c7ff0", "x": ["0xb400007bacae4940", "0x6a121068", "0x1", "… (recortado)"], "stack": ["0x7bc634b8e4", "0x7ba2916800"]},
    {"tid": 32011, "pc": "0x7b4b85e774", "sp": "0x7b405c7ff0", "x": ["0xb400007bacae4940", "0x6a121068", "0x2", "… (recortado)"], "stack": ["…"]},
    "… (6 muestras: mismo pc, x2 = 1..6)"
  ]
}
```
Each element of `samples` carries `tid`, `pc`, `sp`, the `x` registers and, with `stack`, the return addresses. When `done` is `true`, it has already gathered the 6 accesses (or time ran out). Here: 6 samples, all with the same `pc`, and `x2` holding 1, 2, 3… (the value being written). `stack` brings only 2 return addresses (`0x7bc634b8e4`, `0x7ba2916800`).

## Step 6 — From the `pc` to the module and the function
If your `.so` appears in `inspector_modules`, subtract its base from a sample's `pc`: that's the offset within the module. With the test app, what we observed is:

- All the `pc` values are the same (`0x7b4b85e774`), about 0x5000 bytes from the variable (`0x7b4b8609c0`), that is, inside the mapping of the same library: it's the native function that stores the value, called from the scenario's thread. It doesn't resolve to a module because the `.so` lives inside `base.apk`.
- The `stack` entries carry the callers as raw addresses (here 2), which fall in ART's code area, not in the `.so`: the JNI bridge from Kotlin.

A hardware watchpoint fires **after** executing the instruction, so the `pc` points to the instruction following the one that touched the value. It doesn't change the conclusion: you're inside the right function.

## Step 7 — Disarm
```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{"stopped": true}
```
The response is `{"stopped":true}`. There's a limited bank of hardware watchpoints per thread (a few): don't leave them armed.

## What we learned
- "Who touches it?" locates code; "what does it hold?" only locates data. A watchpoint's `pc` is the address of the consumer.
- `inspector_native_trace_value` does in one shot what used to be three: search for the value, arm an `rw` watchpoint with `followThreads` and return a `token` to query.
- The watchpoint is armed **before** the value is accessed; that's why the recipe uses two runs with the same address.
- No agent, no `ptrace` and without touching the APK: the app doesn't see the debugger.

## The technique (in general)
**Problem it solves.** In a release native library, without symbols and perhaps obfuscated, you don't know which function does what. But you can recognize **data**: a constants table of a known algorithm (those of SHA-256, AES, CRC…), a key you saw in memory, a flag, a counter. The code that uses them is exactly the one you're after, and you don't need to disassemble anything to find it.

**When to apply it.** When you have an identifiable value in memory and want the routine that consumes it:
- A crypto table (you locate it by its constants; see [crypto in memory](cripto-en-memoria.md)): the `pc` of the accesses falls inside the compression function, and its module tells you which `.so` implements the hash or the cipher, and which of two candidate libraries is the one really used.
- A key or secret you've already found with [search in memory](buscar-en-memoria.md): whoever reads it is the one that signs or decrypts.
- A flag or counter you suspect decides something: whoever writes it is the one that decides.

**The lever.** It's a *reverse dataflow by hardware*: instead of following the data forward from its origin (which requires reading code), you watch the data and let the processor tell you who reaches it. CPU watchpoints don't modify the code or the app; `followThreads` covers threads born after arming them. With `stack` you also get the callers, and with `stop:true` (which requires *Allow intervene*) you freeze the process on the first access to read stable registers and memory ([freeze a process](congelar-proceso.md)). For more control (a single access, register filters, chaining watchpoints) the [persistent hwbp](../mcp/hwbp.md) is the underlying tool.

**Limits to keep in mind.** There are few watchpoints per thread, and each watches at most 8 bytes (pass `len` 1, 2, 4 or 8): watch the first chunk of a table, not all of it. If the value is born and consumed in microseconds, the watchpoint may arrive late: arm earlier. Read accesses to a crypto table can come in bursts of thousands; narrow with `count`. The `pc` is that of the instruction *following* the access.

## Tips
- Watch the most "identifiable" part of the data: the first 8 bytes of a table are usually enough to know who uses it.
- Use a small `count` (4–8): with a crypto table many accesses arrive together and add nothing beyond the first ones.
- When the value has no fixed address between runs, pass `value` (bytes in hex) and `module` to narrow the search; check `matches` to know whether the match was ambiguous.
- To translate a `pc` or a `stack` element always use `inspector_modules` (base of each `.so`): "module + offset" is what you hook afterwards.
- If you need to read stable registers at the access, repeat with `stop:true` (with *Allow intervene*) and remember to resume with `inspector_native_hwbp_resume`.
- On a physical phone, if the watchpoint captures nothing, check SELinux (`permissive`) before blaming the address.

## Common errors
- `value no encontrado…` (`matches:0`) → the process doesn't have those bytes in memory right now → widen the range or check that it's already loaded; better to pass the `address`.
- Empty `samples` and `done:true` → the value wasn't touched while you were watching, or the watchpoint was armed late → arm before triggering the action and rerun it.
- Empty `samples` on a physical phone → SELinux in `enforcing` blocks `perf_event_open` → set it to `permissive`.
- `isError` with `stop:true` → *Allow intervene* is missing → `inspector_permission` with `intervene` and `on:true`.
- Different addresses on each run → ASLR and a new process → read the address again or pass `value`; in this recipe the address stays because the process isn't killed between runs.

## Next step
- Locate the crypto table before watching it: [crypto in memory](cripto-en-memoria.md).
- Freeze the process at the access and read calmly: [freeze a process](congelar-proceso.md).
- Hardware breakpoints with filters and chains: [hwbp](../mcp/hwbp.md).
- Find a value in memory: [search in memory](buscar-en-memoria.md).

<!-- VERIFICAR:
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
(esperar "scenario-done estado-nativo"; DIR = 0x… de "estado-nativo dir=" en logcat)
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
(PID = pid del proceso principal)
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_trace_value '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","len":4,"count":6,"stack":4,"timeoutMs":30000}'
(TOKEN = token de la respuesta)
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
-->
