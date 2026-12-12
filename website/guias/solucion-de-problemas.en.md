# Troubleshooting and limits

This page gathers in one place the most common problems when using App Inspector and its real limits, in the form **symptom → cause → fix**. It is meant for people who have already installed the app and the MCP ([install the app](../instalar-app.md), [install the MCP](../instalar-mcp.md)) and run into an empty response, an error or something that "does nothing". Quoted messages are exactly as they come out of the code or the repo's manuals, so they stay in Spanish, with an English gloss the first time.

!!! tip "First move"
    When in doubt, call `inspector_help` with no arguments: it returns the full index (flow, all the tools and the topics). `inspector_help estado` shows the Inspector's current situation (device, read-only, apps and permissions).

## Connection and startup

| Symptom | Cause | Fix |
|---|---|---|
| `inspector_trace` or `inspector_methods_live` come back empty; "la sesión no quedó grabando" (the session did not end up recording) | The app was not enabled, or it was launched directly (`am start`, `ctl launch`), which **does not record** | Enable the app (`inspector_apps`) and relaunch with `inspector_launch {trace:true, wait:true}` |
| `inspector_launch` fails with `la app no quedó grabando en <N>s: …` (the app did not end up recording within N s) | The session did not reach "recording" within `waitSeconds` | Raise the timeout (max 120) and check with `inspector_sessions` |
| The launch answers `started:true` but the app never starts | The app is not in the enabled list: the daemon answers `err not-enabled` in its asynchronous thread (the immediate response is always "starting") | Enable it; the message the tool sees is "la app no está habilitada en el Inspector" (the app is not enabled in the Inspector) |
| Queries fail or there is no `@inspector.app` socket | The Inspector's accessibility service is off (a reinstall turns it off) | `inspector_device prepare` forces it; the MCP also tries by itself before the first request, before each launch and after a connection failure |
| "el daemon no responde" (the daemon does not respond) | `inspectord` is not running or does not answer | `inspector_device prepare`; details in the [deployment runbook](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md) |
| "sin sesión viva de `<pkg>`: lánzala con app-launch y espera a que esté grabando" (no live session for pkg: launch it with app-launch and wait until it is recording) | It was never launched with the Inspector | `inspector_launch` |
| "se perdió el enlace con `<pkg>` …: relánzala con app-launch para reengancharla" (the link to pkg was lost: relaunch it to re-hook) / "la sesión de `<pkg>` terminó" (the session of pkg ended) | The session disconnected or the app died or restarted on its own | Relaunch with `inspector_launch` |
| "la sesión de `<pkg>` aún no está grabando: espera un momento" (the session of pkg is not recording yet: wait a moment) | The session is starting | Wait a few seconds and repeat |
| The app hangs or aborts when launched with trace | An anti-tamper saw the agent at startup | Relaunch with `late:true`; see the recipe [Anti-tamper: late-attach](../recetas/anti-tamper-late.md) |
| After `late`, the trace shows nothing from startup | Expected: `late` only sees what happens after attaching | If you need the startup, use the normal launch when the app tolerates it |
| Nothing shows up right after startup | The hooks take a few seconds after connecting | Wait ~20 s before triggering the scenario |

## Physical phone: SELinux and reinstalls

!!! warning "SELinux Enforcing"
    Under **Enforcing**, the Inspector app cannot connect to the `@inspector.<pid>` socket of the agent running inside the target app. Symptom: the agent injects and opens its socket, but `sessions` stays `[]` and the Inspector process's logcat shows `avc: denied { connectto }`. Hw breakpoints (`perf_event_open`) can also fail: empty `samples`, or the message "el breakpoint no se pudo poner (perf_event_open falló; ¿perf_event_paranoid?)" (the breakpoint could not be set: perf_event_open failed; perf_event_paranoid?).

- **Fix (testing):** SELinux to permissive.

    ```bash
    adb -s SERIAL shell "su -c 'setenforce 0'"
    ```

    It reverts when the phone reboots; you have to repeat it. On the emulator almost none of this applies (it already runs in Permissive there).
- **Reinstalling or relaunching the Inspector APK** breaks the session: it turns the accessibility service off (re-enable it, see above) and the daemon shuts down by itself if the Inspector changes uid or is reinstalled; the Magisk module relaunches it in ≤ ~20 s. If you change the Inspector's signing key, you must rebuild and reinstall the module.
- **Do not use `wrap` on a physical phone** with apps that have anti-tamper: the stealthy path (attach-agent) already avoids it.
- **Several devices connected** ("hay varios dispositivos", there are several devices) with `ctl.ps1`: set `ANDROID_SERIAL` before calling it.

Full details in the [deployment runbook on a physical device](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md).

## Honest JVMTI limits on physical release builds

The MCP server itself declares it under "No puede:" (cannot): **guarantee complete trace, heap and calls on release apps of physical phones (limited JVMTI)**. When verifying the recipes on a physical phone we confirmed it:

- **Forcing a return may not be available.** On the physical phone tested, `force-return` could not be reproduced (`can_force_early_return=0`): the capability depends on the runtime. See [Breakpoints](../recetas/breakpoints.md).
- **Value-by-return rules** (forcing the return or an argument) and some network rules do not always reproduce on physical devices; in the recipe [Faking a response](../recetas/falsear-respuesta.md) a network rule was rejected on that device. If a rule has no effect, check with `inspector_help intervenir` and take the alternative route (`set-local` at a breakpoint, or native memory).
- **Java TLS hooks may not deliver the reads** (`tls.read` returned `<?>`), which is why the network comes back empty (next section).
- **An unreadable condition counts as false**, even with `!=` (conditional rules); `argN` starts at 0 and excludes `this`.
- **NIO connections** cannot be modified with network rules.
- **Without root there is nothing:** the Inspector needs a rooted device.

When a JVMTI route is not enough, the alternative is [native memory](../mcp/memoria-nativa.md) and [hw breakpoints](../mcp/hwbp.md), which do not depend on the agent.

## Network: `inspector_network` empty despite traffic

- **Cause:** TLS is native (Cronet, static BoringSSL, Go) and does not go through the Java stack.
- **Fix:** relaunch with `nativeTls:true` ([Native TLS capture](../recetas/captura-tls-nativo.md)). If it is still empty and logcat does not show "SSL_read enganchado" (SSL_read hooked), the app carries its own stripped BoringSSL: use `memcap` ([Crypto in memory](../recetas/cripto-en-memoria.md)). If the app is Go, see [Network through Go](../recetas/red-por-go.md).
- `nativeTls` empty even though logcat says cleartexts are emitted: you launched without a session (`ctl launch` directly) or, on a physical phone, without permissive SELinux. Use `inspector_launch`.
- Requests with `status:0` or missing responses: the hook buffer was saturated, almost always from using `trace` at the same time; relaunch without `trace`.
- Error when using `pin` or `rule-add`: `id` or `pattern` is missing; in `--read-only` mode only `rule-list` is available.
- A `.pcap` is not created: the `out` file already exists (they are not overwritten).
- The network does not appear in the live session with `find_value`: exchanges are indexed when it closes; `inspector_stop` and query the saved session (or `where:"all"`).

See also [Capturing and reading network traffic](../recetas/capturar-red.md) and the [network reference](../mcp/red.md).

## Permissions

- **Symptom:** the tool answers `isError` ("intervención apagada" (intervention off), a permission error when calling, or "Esta app no admite llamar métodos: relánzala con «Permitir llamar» activo" (this app does not support calling methods: relaunch it with *Allow call* on; «Permitir llamar» is the name in the phone UI)).
- **Cause:** the app's *Allow call* and *Allow intervene* («Permitir intervenir») gates come **off by default**; and the app must be enabled.
- **Fix:**

    ```text
    inspector_permission {"pkg":"com.example.app","permission":"call","on":true}
    inspector_permission {"pkg":"com.example.app","permission":"intervene","on":true}
    ```

    It applies instantly, without confirming on the phone, and is recorded in the intervention log. When done, `inspector_undo_all`.
- `inspector_call` with "El método o el objeto ya no existe en la app (GC: fija el objeto con pin …)" (the method or object no longer exists in the app; GC: pin the object): use `inspector_pin`. "Firma ambigua: indica cuál sobrecarga con --sig" (ambiguous signature: say which overload with --sig): add `sig`. "La app está ocupada con otra llamada; reintenta en un momento" (the app is busy with another call; retry in a moment).
- If the MCP runs with `--read-only`, the write tools (`capture set`, `pin`, `rule-add`, …) are not available.

Reference: [Calling methods and intervening](../mcp/llamar-e-intervenir.md).

## Truncated responses and pagination

Responses are truncated to ~24 KB (`truncated:true`). `inspector_trace` and events paginate with `next` → `after`: pass the received `next` as `after` to continue. In memory search, `truncated:true` with few results means the byte, time or `max` cap was reached: repeat with `after` = `scannedTo`, or narrow with `module`/`from`/`to`.

## One device per MCP session

Each MCP session talks to **a single device at a time**. `inspector_device list` shows the connected ones and the active one; `inspector_device use <serial>` switches on the fly. To work with two phones at once, use two MCP sessions.

## Native memory and hw breakpoints: frequent errors

| Message or symptom | What it means |
|---|---|
| "la app no está instalada" (the app is not installed) / "esa app corre con un uid de sistema: no se lee su memoria por pid" (that app runs with a system uid: its memory is not read by pid) | The target app is not valid for reading memory by pid |
| "ese pid no existe" (that pid does not exist) / "ese pid no es de `<pkg>`" (that pid does not belong to pkg) / "el proceso cambió mientras se leía; reintenta" (the process changed while being read; retry) | The pid changed: re-read the pid after every start (ASLR: addresses change) |
| "rango no legible en ese proceso …" (range not readable in that process) | The region is not mapped or not readable; reduce `length` or validate with `inspector_modules` (`regions:true`) |
| "patrón inválido: hex en pares de dígitos (1..256 bytes)" (invalid pattern: hex in digit pairs) | Fix the pattern |
| "módulo no cargado en ese pid: …" (module not loaded in that pid) | Use `inspector_modules` to see the list |
| "ese token no es de una vigilancia viva de esta app …" (that token is not from a live watch of this app) | The watch already stopped or `inspectord` restarted: arm another with `inspector_native_hwbp_watch` |
| The app is left hung after `stop:true` | You forgot to resume: `inspector_native_hwbp_resume` with the `pid` |

## Still stuck

- Ask the `inspector-experto` subagent which tool to use and with what exact invocation.
- Check the "Errores típicos" (typical errors) at the end of each recipe.

## Related

- [Recipes](../recetas/index.md)
- [MCP reference](../mcp/index.md)
- [Getting started with the MCP](../mcp/primeros-pasos.md)
- [Install the MCP](../instalar-mcp.md)
