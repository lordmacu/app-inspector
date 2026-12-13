# Para desarrolladores del inspector

Esta guía es para quien quiere **compilar y contribuir al propio App Inspector** (su código, sus pruebas o este sitio), no para quien inspecciona una app objetivo. Si solo quieres usarlo, empieza por [Instalar la app](../instalar-app.md) y [Instalar el MCP](../instalar-mcp.md). Para entender cómo se hablan las piezas, lee [Cómo funciona por dentro](como-funciona.md).

## Estructura del repo

Código en [GitHub](https://github.com/lordmacu/app-inspector). El mapa de módulos sale del [README](https://github.com/lordmacu/app-inspector/blob/main/README.md):

| Ruta | Qué es |
|---|---|
| `app/` | Kotlin: la app Inspector (UI, burbuja, servicio de accesibilidad, SQLite, servidor de consultas) y el daemon `inspectord` + `InspectorCtl`. |
| `agent/` | El agente C/C++ JVMTI (`src/`, `include/`, `test/`, `third_party/`; `CMakeLists.txt`), para arm64 y x86_64. |
| `tools/inspector-cli/` | Node: CLI `inspector` y servidor MCP (`bin/inspector.js`, `bin/mcp.js`, `lib/`, `test/`). |
| `fixture/` | App de prueba sobre la que corren los e2e. |
| `magisk/` | Módulo Magisk para teléfonos físicos (se arma con `tools/build-magisk-module.ps1`). |
| `tools/` | Scripts PowerShell: `ctl.ps1`, `device.ps1`, `start-daemon.ps1`, `e2e-*.ps1`, `demo-*.ps1`, etc. |
| `docs/` | Manuales; su índice es [`docs/README.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/README.md). |
| `website/` | Este sitio. |

## Compilar

Requisitos: JDK, Android SDK y Node >= 21 (`engines` de `tools/inspector-cli/package.json`).

```bash
./gradlew :app:assembleDebug :fixture:assembleRelease
```

El proyecto Gradle (`AppInspector`) incluye los módulos `:app` y `:fixture` (`settings.gradle.kts`). El agente C++ viaja dentro del APK, así que no hay un paso de compilación aparte.

Para desplegar en un teléfono físico sigue el [runbook de despliegue](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md) y la guía [Teléfono físico](telefono-fisico.md).

## Pruebas

| Área | Comando |
|---|---|
| CLI y MCP (Node) | `cd tools/inspector-cli && npm test` (ejecuta `node --test test/*.test.js`) |
| App Kotlin | `./gradlew :app:testDebugUnitTest` |
| Agente nativo | pruebas propias en `agent/test/` (un `*_test.cpp` por módulo, con `test_main.cpp`) |
| De punta a punta | `tools/e2e-*.ps1`, sobre la app de prueba y un dispositivo o emulador |

Estas mismas líneas están en el [`CLAUDE.md`](https://github.com/lordmacu/app-inspector/blob/main/CLAUDE.md) del repo, que es la guía para agentes.

## La app de prueba (fixture)

`fixture/` (paquete `com.lordmacu.fixture`) es una app con valores conocidos. Cada escenario se dispara con un extra del intent; por ejemplo:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 10
```

El despachador está en [`MainActivity.kt`](https://github.com/lordmacu/app-inspector/blob/main/fixture/src/main/java/com/lordmacu/fixture/MainActivity.kt) (`maybeRunScenario`). Escenarios que reconoce:

| `scenario` | Qué ejercita |
|---|---|
| `api`, `crypto-ops`, `firma`, `retrace`, `bench`, `tracebench`, `native`, `dexmem`, `colision` | API de clases/métodos, operaciones criptográficas, digests, retrace de R8, benchmarks, librería nativa, dex en memoria, colisiones |
| `net`, `events`, `all` | Red local (HTTP/1.1, h2, WebSocket, TLS) y eventos de sistema (`all` corre ambos) |
| `analysis`, `analysis-b`, `screens` | Pantallas de análisis y secuencia de pantallas |
| `intervene` (`--ei seconds`) | Métodos y red local para reglas y puntos de parada |
| `estado`, `estado-contenedores`, `estado-nativo`, `estado-retorno` | Estado en vivo |
| `memory`, `memory-leak`, `memory-free`, `alloc`, `alloc-fast`, `capture`, `capture-burst`, `text`, `statics` | Memoria, asignaciones, capturas, búsqueda de texto y estáticos |

Los e2e (`tools/e2e-*.ps1`) la instalan, la lanzan con el agente y comprueban los resultados; por ejemplo `e2e-trace.ps1 -Build` compila `:app` debug y `:fixture` release en una sola invocación de Gradle. Las [recetas](../recetas/index.md) del sitio usan estos mismos escenarios, así que si cambias uno, revisa las recetas que lo citan.

## Contribuir a la documentación

El sitio es **MkDocs Material** con `docs_dir: website`, bilingüe con `mkdocs-static-i18n` y estructura por sufijo: `pagina.md` es español y `pagina.en.md` es inglés (`mkdocs.yml`).

Para previsualizar:

```bash
pip install mkdocs-material mkdocs-static-i18n
mkdocs serve
```

Al hacer push a `main` con cambios en `website/**` o `mkdocs.yml`, el workflow `.github/workflows/docs.yml` ejecuta `mkdocs build --strict` y publica en GitHub Pages. Con `--strict`, un enlace roto rompe la publicación: compila antes de subir.

Hay pruebas que protegen la documentación (`tools/inspector-cli/test/`):

- `docs-coverage.test.js` y `docs-cli-coverage.test.js`: exigen documentar cada herramienta MCP, comando y parámetro.
- `recetas.test.js`: exige la paridad español↔inglés de las recetas.

Corre `npm test` tras añadir una herramienta, un comando o una receta.

## Relacionado

- [Cómo funciona por dentro](como-funciona.md)
- [Referencia del MCP](../mcp/index.md)
- [Recetas](../recetas/index.md)
- [Repositorio en GitHub](https://github.com/lordmacu/app-inspector)
