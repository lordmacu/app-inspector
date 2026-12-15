# Getting into an app with anti-tamper without hanging it (late-attach)

<small>Level: Advanced · ⏱ ~10 min · Tools: `inspector_apps`, `inspector_launch`, `inspector_reconnect`, `inspector_trace`</small>

Today we'll solve a classic dynamic-inspection problem: many release apps ship an anti-tamper layer that, at startup, scans the process (its own loaded modules, `TracerPid`, etc.) and, if it detects anything odd, aborts or hangs on the splash screen. If the agent enters from startup (`wrap`), that is exactly the moment that check catches it. The solution isn't to hide better at that instant: it's to **not be there**. We let the app start on its own, pass its own check, and only then attach.

## What we'll use
- `inspector_apps` — to see the pid of the already-running app ([reference](../mcp/primeros-pasos.md)).
- `inspector_launch` with `late:true` — attaches to the app ALREADY open, without relaunching it ([reference](../mcp/primeros-pasos.md)).
- `inspector_reconnect` — recovers an already-injected session without relaunching or re-attaching ([reference](../mcp/primeros-pasos.md)).
- `inspector_trace` — confirms that, after attaching, the trace is alive ([reference](../mcp/traza-y-estado.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector.
- We don't need any permission gate: attaching and tracing are observation, not intervention.
- The fixture (`fixture/`) **has no anti-tamper**: there's no way to reproduce the detection itself here (the splash hang, the abort on seeing the agent). What we DO reproduce exactly is the mechanism that avoids it: launching the app outside the inspector and attaching afterwards, with `late:true`, to the already-live process.

## Attach on the fly or restart the app?

This is the decision that matters before touching anything:

| Route | When to use it |
|---|---|
| **Restart** — `inspector_launch` without `late` (with `trace`/`captures`/`preset`: *wrap*, session from startup) | You need to see the **cold start**: the first request, an enrollment/onboarding, an initialization that only happens once. Also when the app simply **has no anti-tamper**: there's no risk there and it's best to record from the very first instant. |
| **Attach on the fly** — `inspector_launch {"late":true}` | (a) the app hangs or aborts if the agent is present from startup (startup anti-tamper); (b) the app is already in a state you **don't want to lose** (a logged-in session, a particular screen) and relaunching throws it away; (c) you have to let the app **settle** first — navigate it by hand past its own gate (splash, login, the anti-tamper check) and **only then** attach, because attaching before passing the gate triggers the same defense. |
| **Reconnect** — `inspector_reconnect {"pid":...}` | You already had an injected session (via *wrap* or `late`) and the agent's connection to the MCP dropped: you recover it **without relaunching or re-attaching**. It doesn't work if the app never had the agent injected — for that use `late:true`, not `reconnect`. |

The pattern that really avoids the defense is always the same: **get in by hand first, let it settle, then attach.** You (or whoever has the phone) open the app and navigate to the state you care about; get its pid (`inspector_apps` or `inspector_modules {procs:true}`); and only then call `inspector_launch {late:true}` (or `inspector_reconnect` if it was already injected and only the connection dropped).

The contrast matters: if what you need is precisely the cold start of an app with anti-tamper, attaching on the fly **won't help** — by the time you attach you've already missed that startup. In that case you have no choice but to restart and accept the risk that the defense fires; that's what the other routes in this recipe are for (the agent's *maps cloak*, or hardware breakpoints without an agent, which inject nothing into the process).

## Step 1 — Start the app outside the inspector
We simulate what any user would do (or, in a real app, what the anti-tamper check itself would do at startup): we launch the fixture with `am start`, without going through the agent. The app stays alive and settled.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity
```

Give it a second to finish `onCreate`/`onResume`. In a real app with anti-tamper, this is the moment when it has already passed its own startup check: the agent doesn't exist yet, so there is nothing to detect.

## Step 2 — Get the pid of the already-live app
We ask Claude:
> "Which apps does the inspector see, and is com.lordmacu.fixture running?"

Under the hood, Claude calls:
```text
inspector_apps {}
```

Response (trimmed):
```json
{
  "inspectorUid": 10506,
  "apps": [
    {"pkg": "com.lordmacu.fixture", "enabled": true, "live": true, "pid": 31030, "versionName": "1.0", "allowCall": false, "intervene": false},
    "… (recortado: el resto de apps)"
  ]
}
```
Look for the `com.lordmacu.fixture` entry: if it's `live`, it carries its `pid`. Careful: the `pid` from `inspector_apps` can lag if the app restarted moments ago (here it showed an earlier pid); confirm it with `adb shell pidof com.lordmacu.fixture` or `inspector_modules {procs:true}`.

## Step 3 — Attach without relaunching (`late:true`)
Now the agent does come in, but into the process **that was already running**: there is no relaunch, so there is no new startup for an anti-tamper to watch.

We ask Claude:
> "Attach to com.lordmacu.fixture with trace, without relaunching it."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"late":true,"wait":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 102,
  "pid": 32748
}
```
What to look at: with `wait:true` you get `ready:true`, `sessionId` and `pid`, and that `pid` is the one of the process that was already alive (here 32748, the one from `pidof`; there was no relaunch). The response doesn't repeat `late:true`. From here on the session is recording.

## Step 4 — Check that the trace is alive
We trigger some activity in the already-attached app and see whether it ends up in the trace.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
```

We ask Claude:
> "Show me the recent trace of com.lordmacu.fixture."

```text
inspector_trace {"pkg":"com.lordmacu.fixture"}
```

```json
{
  "events": [
    {"seq": 1, "thread": "fx-iv", "kind": "enter", "depth": 0, "method": "com.lordmacu.fixture.MainActivity$$ExternalSyntheticLambda1.run", "args": []},
    {"seq": 2, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.<clinit>", "args": []},
    {"seq": 8, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.<init>", "args": ["10"]},
    {"seq": 10, "thread": "fx-iv", "kind": "enter", "depth": 1, "method": "com.lordmacu.fixture.iv.IvScenario.run", "args": []},
    "… (recortado)"
  ]
}
```
You should see methods of `com.lordmacu.fixture.iv.IvScenario` (what the `intervene` scenario triggers): proof that, although the agent arrived late (after the initial `onCreate`/`onResume`), it captures everything that happens from the moment it attaches.

## The technique (in general)

**Problem.** A release app may ship anti-tamper: code that, at startup, scans the process (loaded modules, `/proc/self/maps`, `TracerPid`, timing) looking for an agent, a debugger or a hook. If the JVMTI agent enters with the app from scratch (`wrap.<pkg>`), that scan finds it at the worst moment: during its own initialization. The typical result is a silent hang on the splash screen or an `abort()`.

**How to recognize it.** The app closes or freezes right when launched with trace/agent, but works normally without it; logcat shows a thread or SDK with its own name running at that exact instant and then nothing else; sometimes the symptom is subtler (the app works but one specific function stops responding) when the check is later.

**The tree of routes, from least to most invasive:**

1. **`late`-attach** (`inspector_launch {late:true}`). Let the app start and pass its own check WITHOUT the agent; you attach to the already-settled process. It's the default route on a physical phone with Magisk for packed apps (the Inspector turns it on by itself if it detects a packer). It doesn't avoid a scan that repeats periodically, only the startup one.
2. **`inspector_reconnect {pid}`**. If the agent was already injected (via `late` or via `wrap` in an app without anti-tamper) and the connection to the MCP dropped, you reconnect without relaunching or re-attaching: you recover the session as it was.
3. **The agent's maps cloak** (if the anti-tamper keeps scanning *after* you attach). The agent can hide its own libraries (and the JVMTI machinery) from `/proc/self/maps`: it intercepts reads of that file (both via `fopen` and, specifically for the anti-tamper module, via raw `open`/`openat`/`syscall`) and returns a filtered copy without those lines. That way, even if the anti-tamper reads its own maps looking for signs of the agent, it doesn't find them — without touching the rest of memory or affecting anything else in the process. It's a complement to `late`, not a substitute: it works for post-startup scans, not for the initial check (against that one, the defense is simply not being present yet, which is what `late` does).
4. **Hardware breakpoints without an agent** (when you don't even want to inject anything). If the anti-tamper is so aggressive that any JVMTI agent triggers it, you can observe the process from **outside**, by `pid`, without injecting an agent and without `ptrace` (so `TracerPid` doesn't change). See [Freezing a process on the first hit](congelar-proceso.md) and the [hwbp](../mcp/hwbp.md) reference.

**The lever.** `late:true` in `inspector_launch` is the design decision that makes this possible: it separates "loading the agent" from "starting the app". The weak point of a startup anti-tamper is exactly that: it only looks once, at the beginning; if the agent wasn't there, it has nothing to see.

## What we learned
- `wrap`/relaunching puts the agent in from `Application.onCreate`: the exact moment a startup anti-tamper watches.
- `late:true` attaches the agent to a process that already passed that check, without relaunching or changing the pid.
- `inspector_reconnect` is not the same as `late`: it only works if the agent was ALREADY injected and the connection was lost.
- The pattern that avoids the defense is "get in by hand first, let it settle, then attach" — never the other way around.
- If you need the cold start of an app with anti-tamper, attaching on the fly isn't enough: you have to restart and use maps cloak or hwbp to survive the check.

## Tips
- Before `late:true`, leave the app still on the screen you care about (login, a form): `late` doesn't restart anything, it starts from wherever the app is.
- `late` is automatic if the Inspector detects a known packer; you can still force it by hand with `"late":true`.
- With `captures` in `inspector_launch`, `late` does NOT record the startup (it already happened): use it only to capture what happens after you attach.
- Get the pid with `inspector_apps` before attaching; if it changed in between (the app restarted on its own), get it again.
- If the agent drops after attaching, try `inspector_reconnect {pid}` before repeating the whole `late` flow.
- Don't assume `late` solves periodic scans: if the anti-tamper checks `/proc/self/maps` every few seconds, you also need the agent's maps cloak.

## Common errors
- The app hangs or aborts right when launched with trace → the agent came in with `wrap` and an anti-tamper saw it at startup → relaunch WITHOUT the agent (normal `am start`) and use `late:true`.
- `inspector_launch {late:true}` finds nothing to attach to → the app wasn't running → launch it by hand first and confirm the pid with `inspector_apps`.
- After `late`, the trace shows nothing from startup → expected: `late` doesn't see what happened before attaching, only what comes after.
- `inspector_reconnect` fails with an unknown pid → that pid never had the agent injected → use `inspector_launch {late:true}`, not `reconnect`.
- The anti-tamper keeps firing after you attach with `late` → it's scanning in a loop, not only at startup → you need the agent's maps cloak (or, if injecting anything is unacceptable, hwbp without an agent).

## Next step
- [Freezing a process on the first hit (freeze-on-hit)](congelar-proceso.md)
- [Trace the engine in a child process (`:catalog`)](traza-proceso-hijo.md)
- [Hardware breakpoints without an agent: reference](../mcp/hwbp.md)
- [inspector_launch, late, inspector_reconnect: reference](../mcp/primeros-pasos.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid real de com.lordmacu.fixture (de inspector_apps).
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity
inspector tool inspector_apps '{}'
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true,"late":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
inspector tool inspector_trace '{"pkg":"com.lordmacu.fixture"}'
Nota: el pid del Paso 2 (inspector_apps) y el pid devuelto por inspector_launch con late:true deben coincidir (no hubo relanzamiento). Si el pid cambió, la app se reinició sola entre medio: repite desde el am start inicial.
-->
