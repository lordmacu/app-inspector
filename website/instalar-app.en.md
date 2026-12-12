# Install the app (APK)

The Inspector app runs on the device; the JVMTI agent ships **inside** its APK. You need a **rooted** device or emulator.

First get the APK — **download the release one** (no build needed) or **build your own** — and then follow the setup steps, which are the same in both cases.

## Get the APK

=== "Option A — Download the release (recommended)"

    Download the prebuilt, signed APK from the repository's **[Releases](https://github.com/lordmacu/app-inspector/releases/latest)**:

    - Direct: **[app-release.apk](https://github.com/lordmacu/app-inspector/releases/latest/download/app-release.apk)**

    You don't need the Android SDK or Gradle.

=== "Option B — Build your own"

    Requires a JDK + Android SDK (and the NDK the project declares).

    ```bash
    ./gradlew :app:assembleRelease   # o :app:assembleDebug
    ```

    The APK ends up at `app/build/outputs/apk/release/app-release.apk` (or `.../debug/app-debug.apk`). The C/C++ agent already ships inside it.

## 1. Install on the device

With the APK you got (downloaded or built):

```bash
adb install -r app-release.apk
```

## 2. Grant permissions on the device

Open **App Inspector** once and grant:

- **Overlay** (draw over other apps) — for the floating bubble.
- **"App Inspector" accessibility service** — Settings → Accessibility → App Inspector → turn on. It detects the foreground app and serves the query socket.

## 3. Start the root daemon

From the PC (PowerShell):

```powershell
tools\start-daemon.ps1
```

It starts `inspectord` as root on the device (a Kotlin class run with `app_process`, not a separate binary). It keeps the `wrap` and handles `launch` / `stop`.

## 4. Enable the target app

On the Inspector's **Apps** screen, enable the app you want to inspect. That is also where the per-app permissions *Allow call* («Permitir llamar» in the app) and *Allow intervene* («Permitir intervenir» in the app) are turned on (they start off; read-only tools don't need them).

That's it. You can now launch it with the inspector from Claude ([install the MCP](instalar-mcp.md)) or from the PC with the CLI (`tools/ctl.ps1`).

!!! tip "Physical phone (Magisk, SELinux)"
    A real physical phone needs extra steps: a Magisk module, `setenforce 0` and *late-attach* to the already running process. Follow the [deployment runbook](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md).
