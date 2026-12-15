# Deploying on a physical phone

On an emulator almost everything works out of the box (SELinux runs in *Permissive*). On a real phone rooted with Magisk, extra steps appear: SELinux in *Enforcing*, an accessibility service that turns off when you reinstall, apps with anti-tamper. This guide is a general runbook to get App Inspector working on **any** Magisk phone and to diagnose the typical failures.

In the examples, `SERIAL` is your device's serial (`adb devices`) and `com.example.app` is the app you want to inspect.

## Requirements

| Requirement | Detail |
|---|---|
| Root | Magisk. The `inspectord` daemon runs as root. |
| ADB | `adb -s SERIAL ...` working; with several devices connected set `$env:ANDROID_SERIAL="SERIAL"` (`ctl.ps1` has no `-Serial`: it takes that variable or the only connected device). |
| Inspector APK | Installed ([Install the app](../instalar-app.md)). |
| Accessibility service | "App Inspector" active: it opens the query socket `@inspector.app`. |
| Daemon | `inspectord` alive: it opens the `@inspectord` socket. |
| SELinux | See the next section: in *Enforcing* you must loosen it or add a rule. |

`inspectord` is not a separate binary: it is a Kotlin class (`InspectorDaemon`) run with `app_process` from the APK's CLASSPATH. **Deploying the daemon is the same as reinstalling the APK and restarting the process.**

## Deploying a new APK

```powershell
# 1) instalar (-r reinstala, -d permite downgrade)
adb -s SERIAL install -r -d app/build/outputs/apk/debug/app-debug.apk

# 2) reiniciar el daemon desde el APK nuevo (-Force mata el viejo)
powershell -File tools/start-daemon.ps1 -Serial SERIAL -Force

# 3) reactivar la accesibilidad (la reinstalación la apaga)
adb -s SERIAL shell "su -c 'settings put secure enabled_accessibility_services com.lordmacu.inspector/com.lordmacu.inspector.service.ForegroundWatcher'"
adb -s SERIAL shell "su -c 'settings put secure accessibility_enabled 1'"
```

Check that **both** sockets exist:

```bash
adb -s SERIAL shell "su -c 'cat /proc/net/unix'" | grep -E "@inspectord|@inspector.app"
```

`@inspector.app` is the accessibility service (queries) and `@inspectord` the root daemon.

## SELinux: the key point on a physical phone

!!! warning "With SELinux *Enforcing* the session does not hook"
    The Inspector app is an `untrusted_app` with its own MLS categories. It cannot `connectto` the `@inspector.<pid>` socket of the agent living **inside the target app** (another `untrusted_app` with different categories). The agent injects and opens its socket, but `sessions` stays `[]`. Hardware breakpoints (`perf_event_open`) have the same problem.

    **Sessions no longer depend on this.** The block is the MLS constraint `mlsconstrain unix_stream_socket connectto (l1 == l2 or t1 == mlstrustedsubject or t2 == mlstrustedsubject)`, which no `allow` rule can bypass. When the direct `connectto` fails with `EACCES`, the app asks the daemon for a bridge (`relay <pid>`). `inspectord` runs in the `magisk` domain, which is `mlstrustedsubject`; it connects to the agent and copies bytes both ways. No `setenforce 0` needed. What follows still applies to hardware breakpoints.

Symptom in the Inspector process's logcat:

```text
avc: denied { connectto } for path=... (=\0inspector.<pid>) ... untrusted_app -> untrusted_app tclass=unix_stream_socket permissive=0
```

Two ways out:

1. **For testing** (lost on reboot):

    ```bash
    adb -s SERIAL shell "su -c 'setenforce 0'"
    ```

2. **Persistent**: a sepolicy rule inside a Magisk module, which Magisk re-applies after the policy reload at boot. The repo ships a minimal module `magisk/app-inspector-selinux` with rules only, no scripts:

    ```text
    allow untrusted_app untrusted_app unix_stream_socket { connectto read write getattr }
    allow untrusted_app untrusted_app perf_event { open read write }
    ```

    The first allows the `connectto` to the agent; the second opens per-thread hw breakpoints. It is installed like any Magisk module (a zip with `module.prop` and `sepolicy.rule` at the root) and you reboot.

!!! note "Rules with custom types"
    On some systems (e.g. MIUI/HyperOS) the policy is reloaded after boot and discards live `magiskpolicy` patches that define **new types**; rules over already existing types, like the ones above, do survive. That is why the daemon does not depend on a custom type and mounts the agent in the app's own libs folder.

## Enabling the app and launching it

The allowlist is read by the daemon from `/data/data/com.lordmacu.inspector/files/enabled-apps.txt`, on every launch. The normal way is to enable it from the Inspector's **Apps** screen. From the command line, the redirect must go **inside** the `su`:

```bash
adb -s SERIAL shell "su -c 'grep -q com.example.app /data/data/com.lordmacu.inspector/files/enabled-apps.txt || echo com.example.app >> /data/data/com.lordmacu.inspector/files/enabled-apps.txt'"
```

Launch with trace:

```powershell
$env:ANDROID_SERIAL="SERIAL"
tools/ctl.ps1 app-launch com.example.app --trace
```

The response (`{"started":true,"state":"starting"}`) arrives **immediately**: the launch is asynchronous. Check that it hooks:

```powershell
tools/ctl.ps1 sessions com.example.app             # una sesión viva con events > 0
tools/ctl.ps1 trace    com.example.app live --limit 6
tools/ctl.ps1 net      com.example.app live --limit 6
tools/ctl.ps1 screen   com.example.app
```

To have Claude drive it, use the [MCP server](../instalar-mcp.md); actions (calling methods, intervening) require `--allow-actions` and turning on the package's permissions.

On a physical phone, injection is stealthy: the daemon copies the agent into the app's libs folder, attaches it through a clean-path symlink with `cmd activity attach-agent`, and deletes the traces when the socket appears. Do not use `wrap.<pkg>` on a real phone with anti-tamper apps: they detect it.

## Packed apps or apps with anti-tamper: late-attach

If the app hangs at the splash screen or aborts when it detects the agent from startup, use **late-attach** as the default route: open the app by hand, let it pass its own check, and only then attach the agent to the already running process.

```powershell
tools/ctl.ps1 app-launch com.example.app --late
```

In the MCP it is `inspector_launch {late:true}`. Full details, when to restart instead of attaching, and how to reconnect a dropped session: [anti-tamper recipe with late-attach](../recetas/anti-tamper-late.md).

## The `app-inspector` Magisk module

`tools/build-magisk-module.ps1` packages `magisk/app-inspector` into `build\magisk\app-inspector.zip`:

```powershell
.\gradlew.bat :app:assembleDebug
tools\build-magisk-module.ps1                      # usa el APK debug
tools\build-magisk-module.ps1 -Apk C:\ruta\inspector-firmado.apk
```

What it is for:

- **`service.sh`** starts `inspectord` on every boot (after `sys.boot_completed`, with the Inspector installed) and relaunches it if it dies. Log in `/data/local/tmp/inspectord/log`.
- **Trust**: the daemon is root, so the module pins the SHA-256 fingerprint of the Inspector's signing certificate (`cert.sha256`). Before each start it copies the installed APK to `/data/adb/inspectord/inspector.apk`, verifies **that copy** and runs the daemon from it, never from the `pm path` location.
- **`post-fs-data.sh`** sets `ro.debuggable=1` before boot, only if the module's `debuggable` file exists. Many phones already have it at 1 and it is not needed.
- **`sepolicy.rule`** is best-effort with a custom type; the `app-inspector-selinux` module from the previous section is the one that solves the `connectto`.

To install: Magisk app → Modules → Install from storage, or `magisk --install-module app-inspector.zip` as root, and reboot. If the phone already has `ro.debuggable=1` and Zygote with JVMTI, it is not needed. To revert: disable the module (or delete `/data/adb/modules/app-inspector`) and reboot.

!!! warning "If the Inspector's signing key changes"
    Rebuild and install the module again and reboot. Otherwise the daemon does not start and the reason is left in `/data/local/tmp/inspectord/log` ("firma NO coincide", signature does NOT match).

## Typical pitfalls

| Symptom | Cause | Fix |
|---|---|---|
| `sessions` stays `[]` even though the agent injected | SELinux *Enforcing* blocks the `connectto` | `setenforce 0` or the rules module. Confirm with `logcat --pid=<inspector-pid>` looking for `avc: denied {connectto}`. |
| `app-launch` answers `started:true` but the app never starts | It is not in the allowlist: the daemon answers `not-enabled` in its asynchronous thread | Enable it (Apps screen or `enabled-apps.txt`). |
| `Permission denied` when writing the allowlist | The quotes are lost and the `>>` is run by the shell (uid 2000) | `adb shell "su -c 'echo X >> /path'"` (single quotes inside double). |
| After reinstalling there is no `@inspector.app` and queries fail | Reinstalling turned accessibility off | Re-enable it (step 3 of the deployment). Reinstalling also breaks the session: relaunch the app. |
| The daemon does not start with the module | The APK's signature does not match `cert.sha256` | Rebuild and install the module; check the log. |
| `ps -A \| grep inspector.daemon` empty but `@inspectord` exists | The daemon runs as `app_process`; the name does not match | It is alive; search by cmdline in `/proc/*/cmdline`. |
| `IOException: Address already in use` in `InspectorDaemon.main` | Duplicate start | Harmless: the real one is still alive. `start-daemon.ps1 -Force` kills the old one first. |
| `adb push` sends the file to `C:/Program Files/Git/...` | Git-Bash path conversion | Do the push from PowerShell or use `MSYS_NO_PATHCONV=1`. |
| The app starts and crashes (SIGSEGV) | Anti-tamper detects the agent | Use late-attach and check the app's logcat. |

More cases: [Troubleshooting](solucion-de-problemas.md).

## When you are done

- If you used `setenforce 0`, it stays permissive until the next reboot.
- Do not touch the Magisk/zygote setup or `ro.debuggable` unless you know what you are doing.

## Related

- [Install the app (APK)](../instalar-app.md)
- [Install the MCP server](../instalar-mcp.md)
- [Troubleshooting](solucion-de-problemas.md)
- [Recipe: anti-tamper with late-attach](../recetas/anti-tamper-late.md)
