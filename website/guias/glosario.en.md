# Glossary

An alphabetical list of the terms that appear on the site, with a short definition and a link to the page where they are used in depth. It is for anyone who reaches a recipe or the reference and runs into a word they do not know (*wrap*, *memcap*, *handle*…).

Entries keep the order of the original (Spanish) names, which match the UI labels and parameter names; the English term is given first and the original in parentheses where it differs.

!!! note "About the links"
    Each term points to the reference page (MCP or CLI) or the recipe where it is explained in detail. If a definition mentions an `inspector_*` tool, its full entry is in the [tools table](../mcp/index.md).

## A

**JVMTI agent (Agente JVMTI)**
:   Native library (C/C++) loaded inside the target app that observes it using JVMTI, ART's tooling interface. It is what lets you see methods, heap and network without modifying or re-signing the APK. It is loaded when the app starts or attached to an already running process (*late-attach*). See [What is App Inspector](../que-es.md).

**Anti-tamper**
:   App code that, at startup or periodically, looks for signs that someone is inspecting it (loaded modules, `/proc/self/maps`, `TracerPid`, code modifications) and reacts: it hangs at the splash screen or aborts. It is the reason *late-attach* and agentless hardware breakpoints exist. See [Getting into an app with anti-tamper](../recetas/anti-tamper-late.md).

## B

**Breakpoint (software or hardware)**
:   Two different things. The **software breakpoint** is `inspector_breakpoint`: it stops app threads at a method (or line) to view and change variables, force the return or continue step by step; it requires *Allow intervene*. The **hardware breakpoint** is a CPU debug slot (execution, read or write) on a memory address; `inspector_native_hwbp` and `native_hook` with `hw:true` set it. See [calling and intervening](../mcp/llamar-e-intervenir.md), [hwbp](../mcp/hwbp.md) and the recipe [Breakpoints](../recetas/breakpoints.md).

**Bubble (Burbuja)**
:   The Inspector's own floating button, drawn over enabled apps on the phone (it needs the overlay permission and the accessibility service). It is the way to operate the Inspector without a PC. See [Install the app](../instalar-app.md).

## C

**Capture (Captura, `inspector_capture`)**
:   Saves a copy of `this`, the arguments and the return value every time the app calls a method, with the caller stack. It does not change the app's behavior: it only copies. It has a crypto preset and the actions `set`, `list`, `get`, `ops`, `clear` and `diff`. See [Captures](../mcp/capturas.md) and the recipe [Method captures](../recetas/capturas-de-metodo.md).

## D

**Daemon (`inspectord`)**
:   Process that runs as root on the device (a Kotlin class run with `app_process`). It maintains the *wrap*, launches and stops apps with the agent, and launches the hardware helpers. If it does not respond, `inspector_device` with `action: "prepare"` starts it. See [Install the app](../instalar-app.md) and [getting started](../mcp/primeros-pasos.md).

**Deobfuscate (Desofuscar)**
:   Show the real class and method names instead of the short ones R8/ProGuard leaves (`a.b.c`). It is achieved by uploading the `mapping.txt` with `inspector_mapping`; it affects the trace, the heap and the state. See *mapping.txt* below and [getting started](../mcp/primeros-pasos.md).

## H

**Handle (`#n`, `Class@hash`)**
:   Reference to a live app object, returned by the heap tools. It is written as `#3` or as `com.example.app.net.ApiClient@1a2b3c` and is passed as `ref`, `on`, etc. It can stop existing after a GC; `inspector_pin` pins it. See [MCP reference](../mcp/index.md) and [Java heap](../mcp/heap-java.md).

**Heap**
:   Memory where the app's Java objects live. The Inspector searches for instances of a class (`inspector_heap_find`), opens their contents (`inspector_object`, `inspector_get`) and can call methods on them. It is different from native memory. See [Java heap](../mcp/heap-java.md).

**Native hook, inline or hw (Hook nativo)**
:   A hook on a function of a native library (`.so`), created with `inspector_native_hook`. In **inline** mode (the default) it patches the function prologue, so it modifies `.text` and an integrity check can detect it; there are 8 slots. With **`hw:true`** it uses a hardware breakpoint (`perf_event_open`), does not touch `.text` and allows capture on return (`ret` token), with the CPU's own limits. See [native hooks](../mcp/hooks-nativos.md).

## I

**Intervention (Intervención)**
:   Any change that alters the app's behavior: calling methods, breakpoints, rules, native hooks, taps and text. It requires the *Allow call* or *Allow intervene* gates, is kept in a log (`inspector_intervention`) and `inspector_undo_all` undoes whatever is active. The opposite of *observing*. See [calling and intervening](../mcp/llamar-e-intervenir.md).

## L

**Late-attach**
:   Attaching the agent to an app that is already open and settled, without relaunching it (`inspector_launch` with `late:true`). It prevents a startup anti-tamper from seeing the agent; it does not record the startup, only what happens afterwards. It is activated automatically only if a packer is detected. See [Getting into an app with anti-tamper](../recetas/anti-tamper-late.md) and [getting started](../mcp/primeros-pasos.md).

## M

**`mapping.txt` (R8)**
:   File R8/ProGuard generates at build time with the correspondence between original and obfuscated names. It is uploaded with `inspector_mapping` (from 1 byte to 200 MiB), once per app version, and must be the one from **the same build** that is installed. See [getting started](../mcp/primeros-pasos.md).

**`memcap`**
:   Launch mode that rewrites, via the GOT and scoped to one native module, the calls to `memcpy`/`memmove`/`__memcpy_chk` and stores as an event of category `memcap` every buffer that looks like cleartext HTTP or JSON. It is used to see the cleartext of a native client with symbol-less BoringSSL, where `nativeTls` does not reach. See [network](../mcp/red.md) and the [memcap manual](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).

## N

**`nativeTls`**
:   `inspector_launch` option that captures the app's native TLS (BoringSSL/Cronet), so `inspector_network` sees traffic that does not go through the Java stack. It is off by default. See [getting started](../mcp/primeros-pasos.md) and the recipe [Native TLS capture](../recetas/captura-tls-nativo.md).

## O

**Oracle, signature (Oráculo de firma)**
:   Technique to produce valid signatures without reimplementing the algorithm: you locate with `inspector_heap_find` the live instance that signs and ask the app itself, with `inspector_call`, to sign the input you choose. It is enough as long as you have the device at hand. See [Using the app as a signature oracle](../recetas/oraculo-de-firma.md).

## P

**`perf_event_open`**
:   Linux kernel call that lets you place hardware breakpoints and watchpoints on a process's threads. The Inspector uses it from a helper launched by the root daemon: it injects no agent and uses no `ptrace`, so it does not change `TracerPid`. On physical phones it may require permissive SELinux. See [hwbp](../mcp/hwbp.md).

**Pin (`inspector_pin`)**
:   Pins a handle so the GC does not collect it between calls, or releases it afterwards (`unpin`, with `ref:"all"` for all of them). See [Java heap](../mcp/heap-java.md).

## R

**Native network (Red nativa)**
:   Network traffic that does not go through the Java stack observed by `inspector_network`: TLS in a `.so` (Cronet, static BoringSSL) or in Go/gomobile code. It is handled with `nativeTls`, `memcap`, native hooks and `reconstruct`. See [network](../mcp/red.md) and [native hooks](../mcp/hooks-nativos.md).

## S

**SELinux permissive**
:   SELinux mode in which violations are logged but not blocked (`setenforce 0`, reverts on reboot). On a physical phone in *Enforcing* the session does not hook and watchpoints may come back empty until it is set to permissive. See [Install the MCP](../instalar-mcp.md) and the recipe [Who reads a value](../recetas/quien-lee-un-valor.md).

**Accessibility service (Servicio de accesibilidad)**
:   Android service the Inspector needs active (Settings → Accessibility → App Inspector). It detects the foreground app, serves the query socket and allows reading the view tree and tapping nodes. If it is off, the MCP tries to turn it on by itself. See [Install the app](../instalar-app.md) and [screen](../mcp/pantalla.md).

**Session (Sesión)**
:   A recording of an app (the live one and the saved ones). Many tools accept `session`: a numeric id or `"live"`; `inspector_sessions` lists them. The trace, events and captures are recorded while the app runs launched with the agent. See [MCP reference](../mcp/index.md).

## T

**Trace (Traza)**
:   Record of the methods the app runs: which one, on which thread, with which arguments and what it returned. It is turned on by launching with `trace:true` and read with `inspector_trace`, paginating with `next`/`after`. See [trace and state](../mcp/traza-y-estado.md).

## W

**Watchpoint**
:   A hardware breakpoint on a **data address** (read or write), instead of code: it tells you which instruction (`pc`) touches a value. It is used by `inspector_native_trace_value`, the `chain` option of hwbp and `inspector_state` `watch-native` with `hw`. The CPU limits it to about 4. See [native hooks](../mcp/hooks-nativos.md), [hwbp](../mcp/hwbp.md) and the recipe [Who reads a value](../recetas/quien-lee-un-valor.md).

**Wrap (`wrap.<pkg>`)**
:   Preparation the daemon performs to relaunch an app with the agent loaded from startup. `inspector_stop` cleans it up. It is what a startup anti-tamper watches for; that is why *late-attach* exists. See [ctl-lanzar](../cli/ctl-lanzar.md) and [Getting into an app with anti-tamper](../recetas/anti-tamper-late.md).

## Related

- [MCP reference](../mcp/index.md)
- [CLI reference](../cli/index.md)
- [Recipes](../recetas/index.md)
- [What is App Inspector](../que-es.md)
