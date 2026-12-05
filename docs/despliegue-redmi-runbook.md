# Runbook: desplegar App Inspector en un teléfono físico (Redmi) y depurarlo

Guía para un agente que tenga que **desplegar el build integrado en un celular real** (no emulador) y hacer que Claude inspeccione una app con anti-tamper (p. ej. Kino). Recoge el procedimiento y **todas las trampas** que ya se resolvieron. En el emulador casi nada de esto aplica (ahí SELinux va en Permissive y el `wrap` normal funciona).

> Device de pruebas: **Redmi Note 9 Pro, serial `SERIAL`**, Android 12 (API 31), arm64-v8a, rooteado (Magisk), SELinux **Enforcing**. App objetivo validada: **Kino = `com.arkiv.player.light`**. Turno del device: candado `C:/Users/User/.claude/redmi-SERIAL.lock` (uno a la vez). NUNCA desinstalar Kino ni romper el setup de Magisk/zygote.

## 0. Qué es el producto y dónde está
- Todo el código construido está en la rama **`main`** (worktree `C:\dev\app-inspector`). Esquema SQLite unificado **v8** (= v7 análisis + `createIvTables`). El APK integrado trae: traza, red, memoria/heap/find-value, llamar métodos (API/MCP), intervenir (rule/breakpoint/undo) y la **inyección física**.
- `inspectord` **NO es un binario aparte**: es la clase `com.lordmacu.inspector.daemon.InspectorDaemon` ejecutada con `app_process`, tomando el CLASSPATH del APK. **Desplegar el daemon = reinstalar el APK + reiniciar el proceso.** El agente C++ (`libinspector.so`) viaja dentro del APK (`lib/arm64/`); el daemon lo copia al nativeLibDir de la app objetivo al inyectar.

## 1. Build
En el Mac/PC, desde la raíz del repo (el gate de Gradle permite los builds):
```
./gradlew :app:assembleDebug :fixture:assembleRelease
```
APK integrado → `app/build/outputs/apk/debug/app-debug.apk` (~30 MB, incluye el agente NDK arm64-v8a + x86_64).

## 2. Despliegue al Redmi
Toma el turno (crea el `.lock`) y usa SIEMPRE `$env:ANDROID_SERIAL` / `-Serial SERIAL`.
```
# 1) instalar el APK integrado (misma firma debug lordmacu; -r reinstala, -d permite downgrade)
adb -s SERIAL install -r -d app/build/outputs/apk/debug/app-debug.apk

# 2) reiniciar el daemon desde el APK nuevo (-Force mata el viejo; el módulo Magisk lo relanza tras verificar la firma, ~10-30 s)
powershell -File tools/start-daemon.ps1 -Serial SERIAL -Force
#   verificar: adb -s SERIAL shell "su -c 'cat /proc/net/unix'" | grep @inspectord

# 3) reactivar el servicio de accesibilidad (la reinstalación lo apaga) — da el socket @inspector.app
adb -s SERIAL shell "su -c 'settings put secure enabled_accessibility_services com.lordmacu.inspector/com.lordmacu.inspector.service.ForegroundWatcher'"
adb -s SERIAL shell "su -c 'settings put secure accessibility_enabled 1'"
#   verificar: los DOS sockets deben estar: @inspector.app (accesibilidad/consultas) y @inspectord (daemon root)
```

## 3. SELinux: el bloqueo clave en físico ⚠️
Bajo **Enforcing**, la app Inspector (`untrusted_app`, categorías MLS propias) **no puede `connectto` el socket `@inspector.<pid>` del agente que corre DENTRO de la app objetivo** (otra `untrusted_app` con categorías distintas). Síntoma: el agente inyecta y abre su socket, pero `sessions` queda `[]` y en logcat del proceso Inspector sale:
```
avc: denied { connectto } for path=0069...(=\0inspector.<pid>) ... untrusted_app→untrusted_app tclass=unix_stream_socket permissive=0
```
- **Workaround de pruebas (Redmi):** `adb -s SERIAL shell "su -c 'setenforce 0'"` → la sesión engancha y todo funciona (como en el emulador). Se revierte al reiniciar.
- **Arreglo de fondo pendiente** (para un celular normal en Enforcing, sin bajar SELinux): que el **daemon** (root, sí puede `connectto` a cualquier `untrusted_app`) haga de **proxy** Inspector↔agente; o una regla sepolicy que haga `mlstrustedsubject` al dominio del Inspector. OJO: una regla de tipo custom vía `magiskpolicy` **no persiste** en MIUI (se recarga al boot).

## 4. Habilitar la app y lanzarla con inyección
```
# allowlist: el daemon la lee de /data/data/com.lordmacu.inspector/files/enabled-apps.txt (NO la de /data/local/tmp),
# fresca en cada lanzamiento. El redirect DEBE ir dentro de su (si no, lo corre el shell uid 2000 → Permission denied):
adb -s SERIAL shell "su -c 'grep -q com.arkiv.player.light /data/data/com.lordmacu.inspector/files/enabled-apps.txt || echo com.arkiv.player.light >> /data/data/com.lordmacu.inspector/files/enabled-apps.txt'"

# lanzar con traza (inyección sigilosa en físico; el ctl toma el serial de $env:ANDROID_SERIAL):
$env:ANDROID_SERIAL="SERIAL"; tools/ctl.ps1 app-launch com.arkiv.player.light --trace
#   responde {"started":true,"state":"starting"} AL INSTANTE (es asíncrono). La sesión pasa a "grabando" después.
```
Cómo trabaja la inyección sigilosa (daemon `stealthLaunch`, físico): copia el agente al `nativeLibDir` de la app (contexto `apk_data_file`), crea un symlink de ruta limpia (sin `=`) en `/data/data/<pkg>/iv_N.so` con `chcon -h` al contexto del data dir, hace `cmd activity attach-agent <pid> <link>=<opts>` (con `resetprop ro.debuggable 1` transitorio), y borra ambos tras aparecer el socket. El agente exporta `Agent_OnAttach`; en apps release `GetEnv(0x30010200)` falla → fallback a `kArtTiVersion (0x70010200)`.

## 5. Verificar captura (con SELinux ya permisivo)
```
$env:ANDROID_SERIAL="SERIAL"
tools/ctl.ps1 sessions com.arkiv.player.light        # → una sesión viva con events > 0
tools/ctl.ps1 trace   com.arkiv.player.light live --limit 6   # → eventos enter/exit de métodos
tools/ctl.ps1 net     com.arkiv.player.light live --limit 6   # → peticiones HTTP
tools/ctl.ps1 screen  com.arkiv.player.light          # → snapshot de accesibilidad
```
Para que lo maneje **Claude por el MCP**: ver `docs/mcp-app-inspector.md`. Config: `tools/inspector-cli/bin/mcp.js` con `ANDROID_SERIAL=SERIAL` y, si se quieren acciones (llamar métodos/intervenir), `--allow-actions` + encender `allow-call`/`allow-intervene` para el paquete.

## 6. Troubleshooting (síntoma → causa → arreglo)
- **`sessions` queda `[]` aunque el agente inyectó (socket `@inspector.<pid>` abierto):** SELinux Enforcing bloquea el `connectto` (§3). → `setenforce 0` (pruebas) o el proxy del daemon (fondo). Confirmar con `logcat --pid=<pid-inspector>` buscando `avc: denied {connectto}`.
- **`app-launch` responde `started:true` pero la app NUNCA arranca (no hay `am start` en logcat):** la app no está en la allowlist → el daemon devuelve `err not-enabled` en su hilo asíncrono (la respuesta inmediata siempre es "starting"). → añadir el paquete al archivo correcto (§4).
- **`Permission denied` al escribir la allowlist con `su -c "echo X >> file"`:** las comillas se pierden y el `>>` lo ejecuta el shell uid 2000. → encerrar en comillas simples DENTRO de dobles: `adb shell "su -c 'echo X >> /ruta'"`.
- **`adb push` manda el archivo a `C:/Program Files/Git/...`:** path mangling de MSYS/Git-Bash. → usar PowerShell para el push, o `MSYS_NO_PATHCONV=1` (pero entonces la ruta LOCAL necesita forma Windows). Lo más simple: push por PowerShell.
- **Tras reinstalar el APK no hay socket `@inspector.app` / las consultas fallan:** la reinstalación apagó el servicio de accesibilidad. → reactivarlo (§2 paso 3).
- **El daemon "no está" (`ps -A | grep inspector.daemon` vacío) pero `@inspectord` sí existe:** el daemon corre como `app_process` (comm no coincide con el grep). Está vivo. Para su PID real, buscar por cmdline en `/proc/*/cmdline`.
- **Crash `IOException: Address already in use` en `InspectorDaemon.main`:** arranque duplicado (otro daemon ya tiene `@inspectord`). Inofensivo; el real sigue vivo. `start-daemon.ps1 -Force` mata el viejo antes.
- **ctl con varios dispositivos conectados falla ("hay varios dispositivos"):** `ctl.ps1` no tiene `-Serial`; toma `$env:ANDROID_SERIAL` o, sin ella, el único conectado. → `$env:ANDROID_SERIAL="SERIAL"` antes de llamarlo.
- **`sleep` en foreground bloqueado / Bash agota timeout en loops de `ctl`:** cada `ctl` lanza PowerShell (lento). Usar un script con `run_in_background` o pocas iteraciones.
- **La app objetivo arranca y se cae (SIGSEGV, anti-tamper):** en físico NUNCA usar el `wrap.<pkg>` (lo detecta el anti-tamper); el camino sigiloso (attach-agent + unlink) ya lo evita. Si aun así cae, revisar logcat de la app por el anti-tamper.

## 6b. Módulo Magisk y confianza del daemon
- El módulo (`magisk/app-inspector`) fija la huella del certificado de firma del Inspector (`cert.sha256`) y `service.sh` solo arranca el daemon desde una copia verificada del APK (`/data/adb/inspectord/inspector.apk`). Construir: `.\gradlew.bat :app:assembleDebug` y luego `tools\build-magisk-module.ps1 -Apk <apk firmado>` (sin `-Apk` usa el debug) → `build\magisk\app-inspector.zip`.
- **Si cambia la llave de firma del Inspector hay que reconstruir y reinstalar el módulo** (y reiniciar); si no, el daemon no arranca y el motivo queda en `/data/local/tmp/inspectord/log` ("firma NO coincide").
- El daemon se cierra solo si el Inspector se reinstala/cambia de uid; `service.sh` lo re-verifica y relanza en ≤ ~20 s.
- Camino sigiloso: el cfg de arranque va en `/data/data/<pkg>/iv_<n>.cfg` (contexto del data dir) y se borra tras confirmar el socket.

## 7. Al terminar
- Soltar el turno: borrar `C:/Users/User/.claude/redmi-SERIAL.lock`.
- SELinux quedó permisivo si se usó `setenforce 0` (se revierte al reiniciar; para seguir usándolo, volver a correrlo).
- NO desinstalar Kino ni tocar el setup de Magisk/zygote/`ro.debuggable`.

## 8. Pendiente (aún no construido; no bloquea el uso)
Comparar sesiones, pestaña "Análisis" de la burbuja, marcadores, resumen de sesión, multiproceso en el Inspector, y **el proxy SELinux del daemon** para que funcione en Enforcing sin bajar SELinux (el arreglo de fondo del §3). Estas features tienen ramas/planes aparte.
