# Desplegar en un teléfono físico

En un emulador casi todo funciona de fábrica (SELinux va en *Permissive*). En un teléfono real rooteado con Magisk aparecen pasos extra: SELinux en *Enforcing*, un servicio de accesibilidad que se apaga al reinstalar, apps con anti-tamper. Esta guía es un runbook general para dejar App Inspector funcionando en **cualquier** teléfono con Magisk y para diagnosticar los fallos típicos.

En los ejemplos, `SERIAL` es el serial de tu dispositivo (`adb devices`) y `com.example.app` la app que quieres inspeccionar.

## Requisitos

| Requisito | Detalle |
|---|---|
| Root | Magisk. El daemon `inspectord` corre como root. |
| ADB | `adb -s SERIAL ...` funcionando; con varios dispositivos conectados fija `$env:ANDROID_SERIAL="SERIAL"` (el `ctl.ps1` no tiene `-Serial`: toma esa variable o el único dispositivo conectado). |
| APK del Inspector | Instalado ([Instalar la app](../instalar-app.md)). |
| Servicio de accesibilidad | "App Inspector" activo: abre el socket de consultas `@inspector.app`. |
| Daemon | `inspectord` vivo: abre el socket `@inspectord`. |
| SELinux | Ver la sección siguiente: en *Enforcing* hay que aflojarlo o añadir una regla. |

`inspectord` no es un binario aparte: es una clase Kotlin (`InspectorDaemon`) ejecutada con `app_process` desde el CLASSPATH del APK. **Desplegar el daemon equivale a reinstalar el APK y reiniciar el proceso.**

## Desplegar un APK nuevo

```powershell
# 1) instalar (-r reinstala, -d permite downgrade)
adb -s SERIAL install -r -d app/build/outputs/apk/debug/app-debug.apk

# 2) reiniciar el daemon desde el APK nuevo (-Force mata el viejo)
powershell -File tools/start-daemon.ps1 -Serial SERIAL -Force

# 3) reactivar la accesibilidad (la reinstalación la apaga)
adb -s SERIAL shell "su -c 'settings put secure enabled_accessibility_services com.lordmacu.inspector/com.lordmacu.inspector.service.ForegroundWatcher'"
adb -s SERIAL shell "su -c 'settings put secure accessibility_enabled 1'"
```

Verifica que existen **los dos** sockets:

```bash
adb -s SERIAL shell "su -c 'cat /proc/net/unix'" | grep -E "@inspectord|@inspector.app"
```

`@inspector.app` es la accesibilidad (consultas) y `@inspectord` el daemon root.

## SELinux: el punto clave en un teléfono físico

!!! warning "Con SELinux *Enforcing* la sesión no engancha"
    La app Inspector es una `untrusted_app` con sus propias categorías MLS. No puede hacer `connectto` al socket `@inspector.<pid>` del agente que vive **dentro de la app objetivo** (otra `untrusted_app` con categorías distintas). El agente inyecta y abre su socket, pero `sessions` queda `[]`. Los breakpoints de hardware (`perf_event_open`) tienen el mismo problema.

    **Las sesiones ya no dependen de esto.** Lo que bloquea es la constraint MLS `mlsconstrain unix_stream_socket connectto (l1 == l2 or t1 == mlstrustedsubject or t2 == mlstrustedsubject)`, y una regla `allow` no la salta. Cuando el `connectto` directo da `EACCES`, la app pide al daemon un puente (`relay <pid>`). `inspectord` corre en el dominio `magisk`, que es `mlstrustedsubject`; se conecta al agente y copia los bytes en ambos sentidos. No hace falta `setenforce 0`. Lo de abajo sigue valiendo para los breakpoints de hardware.

Síntoma en el logcat del proceso del Inspector:

```text
avc: denied { connectto } for path=... (=\0inspector.<pid>) ... untrusted_app -> untrusted_app tclass=unix_stream_socket permissive=0
```

Dos salidas:

1. **Para pruebas** (se pierde al reiniciar):

    ```bash
    adb -s SERIAL shell "su -c 'setenforce 0'"
    ```

2. **Persistente**: una regla sepolicy dentro de un módulo Magisk, que Magisk re-aplica tras la recarga de política del arranque. El repo trae un módulo mínimo `magisk/app-inspector-selinux` con solo reglas, sin scripts:

    ```text
    allow untrusted_app untrusted_app unix_stream_socket { connectto read write getattr }
    allow untrusted_app untrusted_app perf_event { open read write }
    ```

    La primera permite el `connectto` al agente; la segunda abre breakpoints hw por hilo. Se instala como cualquier módulo Magisk (zip con `module.prop` y `sepolicy.rule` en la raíz) y se reinicia.

!!! note "Reglas con tipos propios"
    En algunos sistemas (p. ej. MIUI/HyperOS) la política se recarga tras el arranque y descarta parches vivos de `magiskpolicy` que definen **tipos nuevos**; las reglas sobre tipos ya existentes, como las de arriba, sí sobreviven. Por eso el daemon no depende de un tipo propio y monta el agente en la carpeta de libs de la propia app.

## Habilitar la app y lanzarla

La allowlist la lee el daemon de `/data/data/com.lordmacu.inspector/files/enabled-apps.txt`, en cada lanzamiento. Lo normal es habilitarla desde la pantalla **Apps** del Inspector. Por línea de comandos, el redirect debe ir **dentro** del `su`:

```bash
adb -s SERIAL shell "su -c 'grep -q com.example.app /data/data/com.lordmacu.inspector/files/enabled-apps.txt || echo com.example.app >> /data/data/com.lordmacu.inspector/files/enabled-apps.txt'"
```

Lanzar con traza:

```powershell
$env:ANDROID_SERIAL="SERIAL"
tools/ctl.ps1 app-launch com.example.app --trace
```

La respuesta (`{"started":true,"state":"starting"}`) llega **al instante**: el lanzamiento es asíncrono. Comprueba que engancha:

```powershell
tools/ctl.ps1 sessions com.example.app             # una sesión viva con events > 0
tools/ctl.ps1 trace    com.example.app live --limit 6
tools/ctl.ps1 net      com.example.app live --limit 6
tools/ctl.ps1 screen   com.example.app
```

Para que lo maneje Claude, usa el [servidor MCP](../instalar-mcp.md); las acciones (llamar métodos, intervenir) exigen `--allow-actions` y encender los permisos del paquete.

En físico, la inyección es sigilosa: el daemon copia el agente a la carpeta de libs de la app, lo adjunta por un symlink de ruta limpia con `cmd activity attach-agent` y borra los rastros cuando aparece el socket. No uses el `wrap.<pkg>` en un teléfono real con apps con anti-tamper: lo detectan.

## Apps empacadas o con anti-tamper: late-attach

Si la app se cuelga en el splash o aborta al detectar el agente desde el arranque, usa **late-attach** como vía por defecto: abre la app a mano, deja que pase su propio chequeo y solo entonces adjunta el agente al proceso ya vivo.

```powershell
tools/ctl.ps1 app-launch com.example.app --late
```

En el MCP es `inspector_launch {late:true}`. Detalle completo, cuándo reiniciar en lugar de adjuntar y cómo reconectar una sesión caída: [receta anti-tamper con late-attach](../recetas/anti-tamper-late.md).

## El módulo Magisk `app-inspector`

`tools/build-magisk-module.ps1` empaqueta `magisk/app-inspector` en `build\magisk\app-inspector.zip`:

```powershell
.\gradlew.bat :app:assembleDebug
tools\build-magisk-module.ps1                      # usa el APK debug
tools\build-magisk-module.ps1 -Apk C:\ruta\inspector-firmado.apk
```

Para qué sirve:

- **`service.sh`** arranca `inspectord` en cada boot (tras `sys.boot_completed`, con el Inspector instalado) y lo relanza si muere. Log en `/data/local/tmp/inspectord/log`.
- **Confianza**: el daemon es root, así que el módulo fija la huella SHA-256 del certificado de firma del Inspector (`cert.sha256`). Antes de cada arranque copia el APK instalado a `/data/adb/inspectord/inspector.apk`, verifica **esa copia** y ejecuta el daemon desde ella, nunca desde la ruta de `pm path`.
- **`post-fs-data.sh`** fija `ro.debuggable=1` antes del arranque, solo si existe el archivo `debuggable` del módulo. Muchos teléfonos ya lo traen en 1 y no hace falta.
- **`sepolicy.rule`** es best-effort con un tipo propio; el módulo `app-inspector-selinux` de la sección anterior es el que resuelve el `connectto`.

Instalar: app Magisk → Módulos → Instalar desde almacenamiento, o `magisk --install-module app-inspector.zip` como root, y reiniciar. Si el teléfono ya tiene `ro.debuggable=1` y el Zygote con JVMTI, no hace falta. Revertir: desactiva el módulo (o borra `/data/adb/modules/app-inspector`) y reinicia.

!!! warning "Si cambia la llave de firma del Inspector"
    Reconstruye e instala de nuevo el módulo y reinicia. Si no, el daemon no arranca y el motivo queda en `/data/local/tmp/inspectord/log` ("firma NO coincide").

## Trampas típicas

| Síntoma | Causa | Arreglo |
|---|---|---|
| `sessions` queda `[]` aunque el agente inyectó | SELinux *Enforcing* bloquea el `connectto` | `setenforce 0` o el módulo de reglas. Confirma con `logcat --pid=<pid-del-inspector>` buscando `avc: denied {connectto}`. |
| `app-launch` responde `started:true` pero la app nunca arranca | No está en la allowlist: el daemon responde `not-enabled` en su hilo asíncrono | Habilitarla (pantalla Apps o `enabled-apps.txt`). |
| `Permission denied` al escribir la allowlist | Las comillas se pierden y el `>>` lo ejecuta el shell (uid 2000) | `adb shell "su -c 'echo X >> /ruta'"` (comillas simples dentro de dobles). |
| Tras reinstalar no hay `@inspector.app` y las consultas fallan | La reinstalación apagó la accesibilidad | Reactivarla (paso 3 del despliegue). Reinstalar también rompe la sesión: relanza la app. |
| El daemon no arranca con el módulo | La firma del APK no coincide con `cert.sha256` | Reconstruir e instalar el módulo; ver el log. |
| `ps -A \| grep inspector.daemon` vacío pero `@inspectord` existe | El daemon corre como `app_process`; el nombre no coincide | Está vivo; busca por cmdline en `/proc/*/cmdline`. |
| `IOException: Address already in use` en `InspectorDaemon.main` | Arranque duplicado | Inofensivo: el real sigue vivo. `start-daemon.ps1 -Force` mata el viejo antes. |
| `adb push` manda el archivo a `C:/Program Files/Git/...` | Conversión de rutas de Git-Bash | Haz el push desde PowerShell o usa `MSYS_NO_PATHCONV=1`. |
| La app arranca y se cae (SIGSEGV) | Anti-tamper detecta el agente | Usa late-attach y revisa el logcat de la app. |

Más casos: [Solución de problemas](solucion-de-problemas.md).

## Al terminar

- Si usaste `setenforce 0`, queda permisivo hasta el próximo reinicio.
- No toques el setup de Magisk/zygote ni `ro.debuggable` salvo que sepas lo que haces.

## Relacionado

- [Instalar la app (APK)](../instalar-app.md)
- [Instalar el servidor MCP](../instalar-mcp.md)
- [Solución de problemas](solucion-de-problemas.md)
- [Receta: anti-tamper con late-attach](../recetas/anti-tamper-late.md)
