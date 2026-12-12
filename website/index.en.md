# App Inspector

**Dynamic** inspection of Android apps running on a **rooted** device (even release and obfuscated ones): which methods run and with what data, network, screen, heap and native memory. With explicit permission, it also calls methods and changes values or network responses. **It does not modify or re-sign the APK.**

You drive it from **Claude** through an **MCP** server (`app-inspector`), or from the PC with a CLI.

[What is App Inspector, what are its advantages and how does it compare with other tools?](que-es.md)

## How it fits together

- **App Inspector** (Android, Kotlin): the app on the device — *Apps* screen, floating bubble with a panel (trace, network, events, screen, memory, intervene) and an accessibility service.
- **JVMTI agent** (C/C++, inside the APK): loaded into the target app, where it observes or intervenes.
- **Root daemon** (`inspectord`): launches the apps with the agent.
- **CLI + MCP server** (Node, on the PC): exposes the `inspector_*` tools to Claude, talking to the device over `adb`.

## Requirements

- An **Android device or emulator with root**.
- **adb** and **Node ≥ 21** on the PC's `PATH`.
- **JDK + Android SDK** to build the app (Gradle).

## Getting started

1. [**Install the app (APK)**](instalar-app.md) on the device and get the daemon and accessibility ready.
2. [**Install the MCP**](instalar-mcp.md) in Claude Code or Claude Desktop.
3. [**Explore the MCP reference**](mcp/index.md): common concepts and the 53 tools with their parameters and examples.
4. [**Explore the CLI reference**](cli/index.md): the `ctl` and Node CLI commands, with their options and examples.

!!! note "Scope of this guide"
    The [complete MCP reference](mcp/index.md) is available: the 53 tools, with permissions, parameters and examples, and the [CLI reference](cli/index.md) covers `ctl` and `inspector`. The advanced guides (native TLS capture, native hooks, memory, intervening…) are still in the [repository](https://github.com/lordmacu/app-inspector/tree/main/docs) (in Spanish).
