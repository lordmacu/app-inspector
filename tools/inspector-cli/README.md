# app-inspector-cli

CLI `inspector` (y base del servidor MCP) sobre el socket de consultas del Inspector (`adb forward tcp:0 localabstract:inspector.app`).

- Comandos con gramática fijada: `apps`, `launch <pkg> [--trace]`, `screen`, `ui`, `get`, `methods [--inherited]`, `call '<Clase.método>(<args JSON>)'`, `find-value`.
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
