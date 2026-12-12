# Instalar la app (APK)

La app Inspector corre en el dispositivo; el agente JVMTI viaja **dentro** de su APK. Necesitas un dispositivo o emulador **con root**.

## 1. Compilar

```bash
./gradlew :app:assembleDebug
```

El APK queda en `app/build/outputs/apk/debug/app-debug.apk` (el agente C/C++ ya viaja dentro).

## 2. Instalar en el dispositivo

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 3. Dar permisos en el dispositivo

Abre **App Inspector** una vez y concede:

- **Superposición** (dibujar sobre otras apps) — para la burbuja flotante.
- **Servicio de accesibilidad "App Inspector"** — Ajustes → Accesibilidad → App Inspector → activar. Detecta la app en primer plano y sirve el socket de consultas.

## 4. Levantar el daemon root

Desde la PC (PowerShell):

```powershell
tools\start-daemon.ps1
```

Arranca `inspectord` como root en el dispositivo (una clase Kotlin ejecutada con `app_process`, no un binario aparte). Mantiene el `wrap` y atiende `launch` / `stop`.

## 5. Habilitar la app objetivo

En la pantalla **Apps** del Inspector, habilita la app que quieres inspeccionar. Ahí mismo se encienden, por app, los permisos **Permitir llamar** y **Permitir intervenir** (vienen apagados; las herramientas de solo lectura no los necesitan).

Listo. Ya puedes lanzarla con el inspector desde Claude ([instalar el MCP](instalar-mcp.md)) o desde la PC con el CLI (`tools/ctl.ps1`).

!!! tip "Teléfono físico (Magisk, SELinux)"
    En un teléfono físico real hay pasos extra: módulo Magisk, `setenforce 0` y *late-attach* al proceso ya vivo. Sigue el [runbook de despliegue](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md).
