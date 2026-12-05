# app-inspector-cli

CLI `inspector` (y base del servidor MCP) sobre el socket de consultas del Inspector (`adb forward tcp:0 localabstract:inspector.app`).

- Dispositivo: `--serial`, `ANDROID_SERIAL` o, sin ninguno, el único conectado en `adb devices` (con varios, error con la lista). `inspector devices` los lista.
- Ayuda: `inspector help [tema]` (sin tema, el índice; `estado`: dispositivos y apps del Inspector). Es la misma que `inspector_help` del MCP.
- Comandos con gramática fijada: `apps`, `launch <pkg> [--trace] [--wait [segundos]]` (`--wait`: espera a una sesión viva nueva, por defecto 30 s, máx. 120; devuelve `ready`, `sessionId`, `pid` o falla), `screen`, `ui`, `get`, `methods [--inherited]`, `modules`, `native-read <módulo+0xOFF|0xADDR> <len>`, `call '<Clase.método>(<args JSON>)'`, `find-value`.
- Estado en vivo (detalle: `inspector help estado-en-vivo`): `inspector state <pkg> watch Clase.campo [--initial]`, `list`, `current`, `history <id> [--obj n --after n --limit n]`, `search "texto" [--ci --limit n]`, `owner <obj>`, `unwatch <id>`, `frameworks on|off`. No exige "Permitir intervenir"; máx. 32 vigilancias por app. `find-value … --where state` busca en el estado vigilado. Panel: pestaña "Estado".
- Memoria nativa (Fase 3): `inspector state <pkg> watch-native <mód+0xOFF|0xADDR> <len> [--hw|--poll ms]`; `len` es posicional. `--hw`: watchpoint de hardware (len 1/2/4/8 alineado, con escritor, watchpoints: ~4 en la CPU, y la tabla de hardware del agente (8 entradas) se comparte con `native-hook --hw`, que usa breakpoints de ejecución aparte, ~6 según la CPU); `--poll ms`: sondeo (por defecto 100, mín. 20, región <= 4 KiB), sin escritor. `--hw` y `--poll` son excluyentes. MCP: `inspector_state` acción `watch-native` (`target`, `len`, `hw`, `poll`; no está en `--read-only`). Panel: formulario "vigilar memoria" en la pestaña Estado; la línea de tiempo muestra los tramos cambiados (`+0xOFF viejo → nuevo`). Con mapping, un escritor `(ambiguo)` es una lista de candidatos que incluye el real. `state search` admite `--after n` (usa `scannedTo` de una respuesta recortada) y `--limit` hasta 500 (más da error de uso); el panel lo sigue con "seguir buscando".
- Todo lo demás (`sessions`, `trace`, `events`, `net`, `heap`, `bp`, `summary`…): `inspector raw <pkg> <cmd> [args…]`, pedido directo sin interpretar opciones.
- Fase 4: `raw <pkg> exceptions <live|id>` responde `{sessionId, exceptions:[…]}`; `raw <pkg> follow <live|id> <hash>` (o `--method <m> --ret`) incluye `sessionId`. El CLI no reinterpreta la respuesta: se imprime tal cual.
- El CLI crea un `adb forward` por invocación y lo quita al salir (también con SIGINT/SIGTERM). Un proceso largo (MCP) lo mantiene cacheado y llama a `close()` al terminar.
- Verificación del par: antes del primer pedido real se llama a `apps` y se compara `inspectorUid` con el uid de `com.lordmacu.inspector` (`adb shell cmd package list packages -U`, con `pm` de respaldo). `--no-verify-peer` la omite; si el Inspector no soporta `apps` se avisa por stderr y se sigue.
  **Riesgo residual**: un impostor que tome el nombre `@inspector.app` y conteste `apps` con el uid real pasa la comprobación; el cliente TCP no puede ver el uid del servidor.
- `ADB_PATH` acabado en `.js` (ejecutado con `node`) es **solo para tests** (adb falso).
- Tests: `npm test` (Node >= 21 por el glob de `node --test test/*.test.js`).
- `find-value` con un texto que empieza por `--`: `inspector find-value <pkg> -- "--texto"`.
- El cuerpo de `mapping` (hasta 200 MB) se carga entero en memoria antes de enviarse.
- Un `ECONNRESET` nunca se reenvía (un comando que modifica podría ejecutarse dos veces); solo `ECONNREFUSED` reintenta con un forward nuevo.

## Servidor MCP (`bin/mcp.js`)

`node tools/inspector-cli/bin/mcp.js [--serial s] [--read-only] [--no-verify-peer]` (stdio). Sin `--serial` autodetecta el dispositivo en el primer pedido. Copia `mcp.example.json` como `.mcp.json` en la raíz del repo.

- Por defecto expone 36 herramientas: 20 de solo lectura (`readOnlyHint: true`, incluida `inspector_help`), `inspector_launch`, `inspector_reconnect`, `inspector_device`, `inspector_state`, `inspector_capture` (`set`/`list`/`get` de capturas; `set` no está en `--read-only`), `inspector_panel` (abre el panel web: `open`/`status`) y 10 de acción (`inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all`); las de acción llevan `readOnlyHint: false`, así que Claude Code pide permiso en cada llamada.
- `--read-only` (o `APP_INSPECTOR_READ_ONLY=1`) quita las 10 de acción: quedan 26.
- `inspector_device` (`list` / `use <serial>`) cambia de dispositivo en caliente, también el panel `--web` del mismo proceso. La elección es de ese proceso: otra sesión MCP no se entera.
- Instrucciones del servidor: el cliente recibe al conectar un resumen de qué puede y qué no puede hacer (`lib/help.js`, `INSTRUCTIONS`); `inspector_help <tema>` da el detalle desde `docs/*.md` y el catálogo se genera desde `lib/tools.js`.
- Las respuestas se recortan a 24 KB (`lib/compact.js`); `next` sirve de `after` para la página siguiente.
- Comandos que el Inspector conectado no conoce → `isError` "esta versión del Inspector no soporta `<comando>`".

## Panel web (`bin/web.js`)

`node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer]` (o `mcp.js --web [puerto]`, que lo abre en el mismo proceso del MCP y escribe la URL por stderr).

- Página única (`public/index.html`) que consulta `/api/*`; cada ruta se traduce a la misma línea del socket que usa el CLI (`lib/webserver.js`, `routeReq`).
- Solo escucha en `127.0.0.1`. Rechaza con 403 las peticiones cuyo `Host` no sea `127.0.0.1:<puerto>`/`localhost:<puerto>` (DNS rebinding) y los POST sin la cabecera `x-inspector: 1` (CSRF desde otras webs abiertas).
- `--read-only` rechaza las acciones (reglas, puntos de parada, `undo-all`) con 403.
