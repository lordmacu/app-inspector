# For Inspector developers

This guide is for anyone who wants to **build and contribute to App Inspector itself** (its code, its tests or this site), not for someone inspecting a target app. If you just want to use it, start with [Installing the app](../instalar-app.md) and [Installing the MCP](../instalar-mcp.md). To understand how the pieces talk to each other, read [How it works inside](como-funciona.md).

## Repo structure

Code on [GitHub](https://github.com/lordmacu/app-inspector). The module map comes from the [README](https://github.com/lordmacu/app-inspector/blob/main/README.md):

| Path | What it is |
|---|---|
| `app/` | Kotlin: the Inspector app (UI, bubble, accessibility service, SQLite, query server) and the `inspectord` daemon + `InspectorCtl`. |
| `agent/` | The C/C++ JVMTI agent (`src/`, `include/`, `test/`, `third_party/`; `CMakeLists.txt`), for arm64 and x86_64. |
| `tools/inspector-cli/` | Node: the `inspector` CLI and MCP server (`bin/inspector.js`, `bin/mcp.js`, `lib/`, `test/`). |
| `fixture/` | Test app the e2e tests run against. |
| `magisk/` | Magisk module for physical phones (built with `tools/build-magisk-module.ps1`). |
| `tools/` | PowerShell scripts: `ctl.ps1`, `device.ps1`, `start-daemon.ps1`, `e2e-*.ps1`, `demo-*.ps1`, etc. |
| `docs/` | Manuals; their index is [`docs/README.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/README.md). |
| `website/` | This site. |

## Building

Requirements: JDK, Android SDK and Node >= 21 (`engines` in `tools/inspector-cli/package.json`).

```bash
./gradlew :app:assembleDebug :fixture:assembleRelease
```

The Gradle project (`AppInspector`) includes the `:app` and `:fixture` modules (`settings.gradle.kts`). The C++ agent ships inside the APK, so there is no separate build step.

To deploy to a physical phone, follow the [deployment runbook](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md) and the [Physical phone](telefono-fisico.md) guide.

## Tests

| Area | Command |
|---|---|
| CLI and MCP (Node) | `cd tools/inspector-cli && npm test` (runs `node --test test/*.test.js`) |
| Kotlin app | `./gradlew :app:testDebugUnitTest` |
| Native agent | its own tests in `agent/test/` (one `*_test.cpp` per module, with `test_main.cpp`) |
| End to end | `tools/e2e-*.ps1`, on the test app and a device or emulator |

These same lines are in the repo's [`CLAUDE.md`](https://github.com/lordmacu/app-inspector/blob/main/CLAUDE.md), which is the guide for agents.

## The test app (fixture)

`fixture/` (package `com.lordmacu.fixture`) is an app with known values. Each scenario is triggered with an intent extra; for example:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
```

The dispatcher is in [`MainActivity.kt`](https://github.com/lordmacu/app-inspector/blob/main/fixture/src/main/java/com/lordmacu/fixture/MainActivity.kt) (`maybeRunScenario`). Scenarios it recognizes:

| `scenario` | What it exercises |
|---|---|
| `api`, `crypto-ops`, `firma`, `retrace`, `bench`, `tracebench`, `native`, `dexmem`, `colision` | Class/method API, cryptographic operations, digests, R8 retrace, benchmarks, native library, in-memory dex, collisions |
| `net`, `events`, `all` | Local network (HTTP/1.1, h2, WebSocket, TLS) and system events (`all` runs both) |
| `analysis`, `analysis-b`, `screens` | Analysis screens and screen sequence |
| `intervene` (`--ei seconds`) | Methods and local network for rules and breakpoints |
| `estado`, `estado-contenedores`, `estado-nativo`, `estado-retorno` | Live state |
| `memory`, `memory-leak`, `memory-free`, `alloc`, `alloc-fast`, `capture`, `capture-burst`, `text`, `statics` | Memory, allocations, captures, text search and statics |

The e2e tests (`tools/e2e-*.ps1`) install it, launch it with the agent and check the results; for example `e2e-trace.ps1 -Build` builds `:app` debug and `:fixture` release in a single Gradle invocation. The site's [recipes](../recetas/index.md) use these same scenarios, so if you change one, review the recipes that cite it.

## Contributing to the documentation

The site is **MkDocs Material** with `docs_dir: website`, bilingual with `mkdocs-static-i18n` and a suffix structure: `pagina.md` is Spanish and `pagina.en.md` is English (`mkdocs.yml`).

To preview:

```bash
pip install mkdocs-material mkdocs-static-i18n
mkdocs serve
```

When pushing to `main` with changes in `website/**` or `mkdocs.yml`, the `.github/workflows/docs.yml` workflow runs `mkdocs build --strict` and publishes to GitHub Pages. With `--strict`, a broken link breaks publishing: build before you push.

Some tests protect the documentation (`tools/inspector-cli/test/`):

- `docs-coverage.test.js` and `docs-cli-coverage.test.js`: require documenting every MCP tool, command and parameter.
- `recetas.test.js`: requires Spanish↔English parity of the recipes.

Run `npm test` after adding a tool, a command or a recipe.

## Related

- [How it works inside](como-funciona.md)
- [MCP reference](../mcp/index.md)
- [Recipes](../recetas/index.md)
- [GitHub repository](https://github.com/lordmacu/app-inspector)
