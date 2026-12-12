# App Inspector

Inspección **dinámica** de apps Android que corren en un dispositivo **con root** (aunque sean release y estén ofuscadas): qué métodos se ejecutan y con qué datos, red, pantalla, heap y memoria nativa. Con permiso explícito, además llama métodos y cambia valores o respuestas de red. **No modifica ni re-firma el APK.**

Se maneja desde **Claude** a través de un servidor **MCP** (`app-inspector`), o desde la PC con un CLI.

## Cómo encaja

- **App Inspector** (Android, Kotlin): la app en el dispositivo — pantalla *Apps*, burbuja flotante con panel (traza, red, eventos, pantalla, memoria, intervenir) y un servicio de accesibilidad.
- **Agente JVMTI** (C/C++, dentro del APK): se carga en la app objetivo y la observa o interviene.
- **Daemon root** (`inspectord`): lanza las apps con el agente.
- **CLI + servidor MCP** (Node, en la PC): expone las herramientas `inspector_*` a Claude, hablando con el dispositivo por `adb`.

## Requisitos

- Un **dispositivo o emulador Android con root**.
- **adb** y **Node ≥ 21** en el `PATH` de la PC.
- **JDK + Android SDK** para compilar la app (Gradle).

## Primeros pasos

1. [**Instalar la app (APK)**](instalar-app.md) en el dispositivo y dejar el daemon y la accesibilidad listos.
2. [**Instalar el MCP**](instalar-mcp.md) en Claude Code o Claude Desktop.

!!! note "Alcance de esta guía"
    Por ahora cubre solo la instalación (*Getting Started*). La referencia de herramientas y las guías avanzadas (captura de TLS nativo, hooks nativos, memoria, intervenir…) están en el [repositorio](https://github.com/lordmacu/app-inspector/tree/main/docs).
