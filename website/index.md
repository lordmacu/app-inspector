# App Inspector

Inspección **dinámica** de apps Android que corren en un dispositivo **con root** (aunque sean release y estén ofuscadas): qué métodos se ejecutan y con qué datos, red, pantalla, heap y memoria nativa. Con permiso explícito, además llama métodos y cambia valores o respuestas de red. **No modifica ni re-firma el APK.**

Se maneja desde **Claude** a través de un servidor **MCP** (`app-inspector`), o desde la PC con un CLI.

[¿Qué es App Inspector, qué ventajas tiene y cómo se compara con otras herramientas?](que-es.md)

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
3. [**Explorar la referencia del MCP**](mcp/index.md): conceptos comunes y las 53 herramientas con sus parámetros y ejemplos.
4. [**Explorar la referencia del CLI**](cli/index.md): los comandos de `ctl` y del CLI de Node, con sus opciones y ejemplos.

!!! note "Alcance de esta guía"
    Ya está la [referencia completa del MCP](mcp/index.md): las 53 herramientas, con permisos, parámetros y ejemplos, y la [referencia del CLI](cli/index.md) cubre `ctl` y `inspector`. Las guías avanzadas (captura de TLS nativo, hooks nativos, memoria, intervenir…) siguen en el [repositorio](https://github.com/lordmacu/app-inspector/tree/main/docs).
