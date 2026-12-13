# App Inspector — guía para agentes

Inspección dinámica de apps Android en un dispositivo con root (aunque sean release y ofuscadas): app + daemon en Kotlin, agente JVMTI en C/C++, y un CLI/MCP en Node (`tools/inspector-cli`). No modifica ni re-firma el APK.

## Usar el MCP `app-inspector` — empieza aquí

**Primer gesto ante cualquier duda: llama `inspector_help` SIN argumentos.** Devuelve el índice completo: `primerPaso` (el flujo), `herramientas` (TODAS las tools con su título) e `index` (los temas). Desde ahí:

- **Flujo típico:** `inspector_apps` (elige un pkg habilitado) → `inspector_launch {trace:true}` → observar (`inspector_trace`, `inspector_network`, `inspector_find_value`, `inspector_heap_find`, `inspector_ui_tree`…) → con permiso (`inspector_permission`) intervenir (`inspector_call`, `inspector_breakpoint`, `inspector_rule`, `inspector_tap`…) → `inspector_undo_all` al terminar.
- **Detalle de un tema/tarea:** `inspector_help <tema>` — flujo, permisos, limites, herramientas, red, memoria, api, intervenir, tls-nativo, hooks-nativos, memoria-nativa, memcap, estado-en-vivo, panel, estado.
- **¿Qué tool uso para X?** Pregunta al subagente **`inspector-experto`**: responde qué tool, la invocación exacta y si exige permiso.
- **Analizar un APK de punta a punta:** skill **`analizar-apk`** (instala, habilita, lanza con traza y corre la batería de análisis).

Las puertas de cada app (habilitada, "Permitir llamar", "Permitir intervenir") vienen apagadas; se abren con `inspector_permission {pkg, permission, on}`. Sin permiso, la tool responde `isError`.

## Dónde está qué

- `app/` — Kotlin (app Android + daemon root) · `agent/` — agente JVMTI (C/C++, arm64 y x86_64) · `tools/inspector-cli/` — CLI + servidor MCP (Node) · documentación en el sitio https://lordmacu.github.io/app-inspector/ (el MCP: https://lordmacu.github.io/app-inspector/mcp/); `tools/inspector-cli/help/` son los manuales que lee `inspector_help`.

## Desarrollo

- Tests: `cd tools/inspector-cli && npm test` (Node) · `./gradlew :app:testDebugUnitTest` (Kotlin) · el agente nativo trae sus propios tests.
