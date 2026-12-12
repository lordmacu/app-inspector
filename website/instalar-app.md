# Instalar la app (APK)

La app Inspector corre en el dispositivo; el agente JVMTI viaja **dentro** de su APK. Necesitas un dispositivo o emulador **con root**.

Primero obtén el APK — **descarga el de release** (sin compilar) o **compila el tuyo** — y luego sigue los pasos de configuración, que son los mismos en ambos casos.

## Obtener el APK

=== "Opción A — Descargar el release (recomendada)"

    Descarga el APK ya compilado y firmado desde las **[Releases](https://github.com/lordmacu/app-inspector/releases/latest)** del repositorio:

    - Directo: **[app-release.apk](https://github.com/lordmacu/app-inspector/releases/latest/download/app-release.apk)**

    No necesitas Android SDK ni Gradle.

=== "Opción B — Compilar el tuyo"

    Requiere JDK + Android SDK (y el NDK que declara el proyecto).

    ```bash
    ./gradlew :app:assembleRelease   # o :app:assembleDebug
    ```

    El APK queda en `app/build/outputs/apk/release/app-release.apk` (o `.../debug/app-debug.apk`). El agente C/C++ ya viaja dentro.

## 1. Instalar en el dispositivo

Con el APK que obtuviste (descargado o compilado):

```bash
adb install -r app-release.apk
```

## 2. Dar permisos en el dispositivo

Abre **App Inspector** una vez y concede:

- **Superposición** (dibujar sobre otras apps) — para la burbuja flotante.
- **Servicio de accesibilidad "App Inspector"** — Ajustes → Accesibilidad → App Inspector → activar. Detecta la app en primer plano y sirve el socket de consultas.

## 3. Levantar el daemon root

Desde la PC (PowerShell):

```powershell
tools\start-daemon.ps1
```

Arranca `inspectord` como root en el dispositivo (una clase Kotlin ejecutada con `app_process`, no un binario aparte). Mantiene el `wrap` y atiende `launch` / `stop`.

## 4. Habilitar la app objetivo

En la pantalla **Apps** del Inspector, habilita la app que quieres inspeccionar. Ahí mismo se encienden, por app, los permisos **Permitir llamar** y **Permitir intervenir** (vienen apagados; las herramientas de solo lectura no los necesitan).

Listo. Ya puedes lanzarla con el inspector desde Claude ([instalar el MCP](instalar-mcp.md)) o desde la PC con el CLI (`tools/ctl.ps1`).

!!! tip "Teléfono físico (Magisk, SELinux)"
    En un teléfono físico real hay pasos extra: módulo Magisk, `setenforce 0` y *late-attach* al proceso ya vivo. Sigue el [runbook de despliegue](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md).
