# App Inspector

**Español** · [English](README.en.md)

Herramienta de análisis dinámico de apps Android: observa el comportamiento en tiempo de ejecución (métodos, datos, red, pantalla, heap, memoria nativa) sin modificar ni re-firmar el APK. Pensada para desarrolladores que depuran su propia app en producción e investigadores que documentan protocolos de red. Con permiso explícito, también permite intervenir (cambiar valores, puntos de parada, reglas de red). No requiere decompilar la app ni conocer su código fuente. Requiere un dispositivo o emulador **con root**.

## Por qué App Inspector

- **Sin tocar el APK:** agente JVMTI cargado al arrancar o adjuntado al proceso vivo (*late-attach*).
- **Pensado para IA:** 58 herramientas MCP con ayuda integrada (`inspector_help`); Claude inspecciona sin que escribas scripts.
- **Sesiones grabadas y buscables:** SQLite, `inspector_find_value` para rastrear de dónde salió un valor y exportación a Postman.
- **Red desde dentro de la app:** ve las peticiones de la pila Java sin proxy; TLS nativo con `nativeTls`, `memcap` y ganchos nativos.
- **Breakpoints de hardware sin agente** (`perf_event_open`, sin `ptrace`, sin cambiar `TracerPid`) y **intervención con puertas por app**, registro, `inspector_undo_all` y modo `--read-only`.

| | App Inspector | Frida / Objection | Xposed / LSPosed | Proxy MITM | jadx (estático) | Depurador de Android Studio |
|---|---|---|---|---|---|---|
| ¿Necesita root? | ✅ Sí | ⚠️ frida-server sí; el gadget no, pero reempaqueta | ✅ Sí | ❌ No (la CA en Android 7+ suele exigir root o modificar la app) | ❌ No | ⚠️ No, si la app es depurable |
| ¿Modifica el APK? | ❌ No | ⚠️ Solo con el gadget | ❌ No | ⚠️ A veces, para confiar en la CA | ❌ No | ❌ No |
| ¿Hay que escribir scripts? | ❌ No | ⚠️ Scripts JS (Objection trae comandos listos) | ⚠️ Un módulo en Java | ❌ No | ❌ No | ❌ No |
| HTTPS sin CA ni pinning | ✅ Claro de la capa TLS de Java (Conscrypt), antes de cifrar | ⚠️ Posible con scripts | ⚠️ Posible con un módulo | ⚠️ Requiere su CA; el pinning lo impide | ❌ | ⚠️ No es su función |
| Heap y objetos vivos | ✅ | ⚠️ Posible con scripts | ⚠️ Solo lo que enganche el módulo | ❌ | ❌ | ✅ En apps depurables |
| ¿Manejado por IA (MCP)? | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Plataformas | Solo Android | Android, iOS y escritorio | Solo Android | Cualquiera que use proxy | Archivos Android/Java | Android |

✅ = sí, ❌ = no: responden a la pregunta de la fila, no son una valoración. Son herramientas complementarias, no excluyentes. Detalle, límites y cuándo usar cada una: [página completa](https://lordmacu.github.io/app-inspector/que-es/) y [documentación](https://lordmacu.github.io/app-inspector/).

## Piezas

- **Agente C++ JVMTI** (`libinspector.so`): se carga en la app objetivo al arrancar (vía `wrap.<pkg>`, o late-attach en teléfonos físicos con Magisk — el agente se adjunta al proceso ya vivo, sin reiniciar la app) y expone un socket abstracto `@inspector.<pid>`.
- **Daemon root `inspectord`**: no es un binario aparte, es la clase `InspectorDaemon` ejecutada con `app_process` desde el APK. Lanza/detiene apps con el agente, mantiene el `wrap` y atiende `launch`, `stop` y `agents`.
- **App Inspector** (Android, Kotlin/Compose): pantalla *Apps* (qué apps inspeccionar y sus permisos), **burbuja** flotante con panel (Traza, Red, Eventos, Pantallas, Interfaz, Filtros, Memoria, Intervenir) y **servicio de accesibilidad** que detecta la app en primer plano y sirve el socket de consultas `@inspector.app`. Guarda las sesiones en SQLite.
- **CLI y servidor MCP en la PC**: `tools/ctl.ps1` (CLI que corre `InspectorCtl` como root en el dispositivo) y `tools/inspector-cli/` (CLI de Node y servidor MCP `app-inspector` para que Claude inspeccione y maneje apps).

## Mapa de módulos

| Ruta | Qué es |
|---|---|
| `app/` | La app Inspector (UI, burbuja, servicio de accesibilidad, almacenamiento SQLite, servidor de consultas) y el daemon Kotlin `inspectord` + `InspectorCtl`. |
| `agent/` | El agente C++ JVMTI (`src/`, `include/`, `test/`, `third_party/`; `CMakeLists.txt`). |
| `fixture/` | App de prueba sobre la que corren los e2e. |
| `magisk/` | Módulo Magisk para teléfonos físicos (se arma con `tools/build-magisk-module.ps1`). |
| `tools/` | Scripts PowerShell: `ctl.ps1`, `device.ps1`, `start-daemon.ps1`, `inspector.ps1`, `e2e-*.ps1`, `demo-*.ps1`, benchmarks, etc. |
| `tools/inspector-cli/` | CLI `inspector` y servidor MCP (Node): `bin/inspector.js`, `bin/mcp.js`, `lib/`, `test/`. |
| `docs/` | Stub: la documentación vive en https://lordmacu.github.io/app-inspector/ (índice abajo). |

## Compilar

```
./gradlew :app:assembleDebug :fixture:assembleRelease
```

El proyecto Gradle (`AppInspector`) incluye los módulos `:app` y `:fixture`. El agente C++ viaja dentro del APK. Las pruebas del CLI de Node: `npm test` dentro de `tools/inspector-cli/` (Node >= 21).

## Desplegar y usar

No se repite aquí; sigue estos documentos:

- Desplegar en un teléfono físico y depurarlo: [`guias/telefono-fisico.md`](https://lordmacu.github.io/app-inspector/guias/telefono-fisico/).
- Usar la burbuja y la pantalla Apps en el dispositivo: [`guias/en-el-telefono.md`](https://lordmacu.github.io/app-inspector/guias/en-el-telefono/).
- Usar el CLI desde la PC: [`cli/index.md`](https://lordmacu.github.io/app-inspector/cli/).
- Capturar TLS nativo (BoringSSL/Cronet) que los ganchos Java no ven: [`recetas/captura-tls-nativo.md`](https://lordmacu.github.io/app-inspector/recetas/captura-tls-nativo/).
- Enganchar cualquier función nativa de un `.so` por patrón de bytes o dirección y volcar registros + memoria: [`mcp/hooks-nativos.md`](https://lordmacu.github.io/app-inspector/mcp/hooks-nativos/).
- Instalar el MCP en Claude (Code/Desktop): [`website/instalar-mcp.md`](website/instalar-mcp.md).
- Usarlo desde Claude (MCP): [`mcp/index.md`](https://lordmacu.github.io/app-inspector/mcp/) y `tools/inspector-cli/README.md`.

En resumen: instala el APK, activa el permiso de superposición y el servicio de accesibilidad «App Inspector», levanta el daemon (`tools\start-daemon.ps1`), habilita la app en *Apps* y lánzala con inspector.

## Datos: esquema SQLite unificado v9

Cada app tiene su propia base SQLite en el almacenamiento privado del Inspector (`databases/<paquete>.db`), con las sesiones, eventos, red, pantallas, memoria, capturas y registro de intervención. El esquema actual es la **versión 9** (`SessionStore.SCHEMA_VERSION`): incluye las tablas de análisis (v7) y las de intervención. Al cerrar una sesión puede exportarse un archivo `.inspector` a `Documents/AppInspector/<paquete>/`.

## Índice de documentación

| Documento | Qué contiene |
|---|---|
| [`cli/index.md`](https://lordmacu.github.io/app-inspector/cli/) | Referencia completa de todos los comandos y flags de `ctl`. |
| [`guias/en-el-telefono.md`](https://lordmacu.github.io/app-inspector/guias/en-el-telefono/) | Guía de la burbuja, sus pestañas y los interruptores por app. |
| [`website/instalar-mcp.md`](website/instalar-mcp.md) | Cómo instalar el MCP en Claude Code/Desktop y verificarlo. |
| [`mcp/index.md`](https://lordmacu.github.io/app-inspector/mcp/) | Guía del servidor MCP `app-inspector` para agentes. |
| [`recetas/captura-tls-nativo.md`](https://lordmacu.github.io/app-inspector/recetas/captura-tls-nativo/) | Capturar TLS nativo (BoringSSL/Cronet) con el flag `--native-tls`. |
| [`mcp/traza-y-estado.md`](https://lordmacu.github.io/app-inspector/mcp/traza-y-estado/) | Estado en vivo: vigilar campos, contenedores y memoria nativa; valor actual, historial y búsqueda (`state`, `inspector_state`). |
| [`guias/red-nativa.md`](https://lordmacu.github.io/app-inspector/guias/red-nativa/) | Capturar el claro de un cliente nativo que cifra en su propia `.so` (`--memcap`). |
| [`mcp/traza-y-estado.md`](https://lordmacu.github.io/app-inspector/mcp/traza-y-estado/) | Por qué la traza excluye el hilo principal (UI) por defecto y cómo encenderlo (`--main`). |
| [`mcp/memoria-nativa.md`](https://lordmacu.github.io/app-inspector/mcp/memoria-nativa/) | Leer memoria de un `.so` (`modules`, `native-read`). |
| [`mcp/hooks-nativos.md`](https://lordmacu.github.io/app-inspector/mcp/hooks-nativos/) | Enganchar funciones nativas por patrón/dirección y volcar registros + memoria (`native-hook`). |
| [`guias/telefono-fisico.md`](https://lordmacu.github.io/app-inspector/guias/telefono-fisico/) | Runbook para desplegar en un teléfono físico (Redmi, Magisk) y sus trampas. |
| [`guias/protocolo.md`](https://lordmacu.github.io/app-inspector/guias/protocolo/) | Protocolo binario agente ↔ Inspector (v3). |
| [`tools/inspector-cli/README.md`](tools/inspector-cli/README.md) | CLI de Node y servidor MCP: instalación, opciones, tests. |
