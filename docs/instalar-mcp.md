# Instalar y usar el MCP `app-inspector` (para un agente)

Cómo dejar el servidor MCP de App Inspector disponible para Claude (Claude Code o Claude Desktop) y cómo lo usa. Para la referencia de las herramientas, ver [`mcp-app-inspector.md`](mcp-app-inspector.md).

## Qué es
Un servidor MCP local (`tools/inspector-cli/bin/mcp.js`) que Claude lanza por **stdio**. Habla por **adb** con el Inspector del dispositivo (socket `@inspector.app`) y expone las herramientas `inspector_*` (traza, red, memoria, pantalla, llamar métodos, intervenir…). No es un servicio de red: vive mientras Claude lo tiene abierto (ver la última nota sobre los puertos que abre).

## Prerrequisitos
1. **Node** ≥ 18 y **adb** en el `PATH`.
2. Dependencias del server instaladas: `cd tools/inspector-cli && npm ci` (una vez; sin esto, falla al importar `@modelcontextprotocol/sdk`).
3. Un **dispositivo o emulador** con el Inspector funcionando: `inspectord` corriendo, la app `com.lordmacu.inspector` instalada y su **servicio de accesibilidad activo**, y la app objetivo **habilitada**. Para dejarlo así (incluido físico/Redmi) ver [`despliegue-redmi-runbook.md`](despliegue-redmi-runbook.md).
4. El **serial** del dispositivo: `adb devices` (p. ej. `emulator-5556` o `SERIAL`).

## Instalar en Claude Code
**Opción A — por proyecto (recomendada):** crea `.mcp.json` en la raíz del repo (basado en `tools/inspector-cli/mcp.example.json`), cambiando el serial:
```json
{
  "mcpServers": {
    "app-inspector": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js", "--serial", "SERIAL"]
    },
    "app-inspector-lectura": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js", "--serial", "SERIAL", "--read-only"]
    }
  }
}
```
Las rutas de `args` son relativas al directorio del proyecto donde se abre Claude Code. Dos servidores: `app-inspector` (con acciones) y `app-inspector-lectura` (solo lectura). Deja uno solo si prefieres.

**Opción B — por comando:**
```
claude mcp add app-inspector -- node /ruta/abs/tools/inspector-cli/bin/mcp.js --serial SERIAL
```
`-s project` lo guarda en `.mcp.json` del repo; `-s user` lo deja global para todos tus proyectos.

## Instalar en Claude Desktop
Edita el JSON de configuración de Claude Desktop (Ajustes → Desarrollador → Editar config) y agrega el MISMO bloque `mcpServers`, pero con **rutas absolutas** en `args` (Desktop no tiene cwd de proyecto). Reinicia Desktop.

## Flags del servidor
- `--serial <s>` — el dispositivo inicial (o la variable `ANDROID_SERIAL`). Sin ninguno, el único conectado en `adb devices`; con varios, error con la lista hasta que elijas con `inspector_device use <serial>`. En caliente: `inspector_device list` / `use` (también lo sigue el panel `--web`).
- `--read-only` — quita las 11 herramientas de **acción** (`inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all`); quedan 26 (de 37). (También con `APP_INSPECTOR_READ_ONLY=1`.) **Las acciones vienen activadas por defecto** (sin este flag).
- `--no-verify-peer` — salta la verificación del socket (no usar salvo depuración).
- `--web [puerto]` — abre al arrancar el panel web en `http://127.0.0.1:<puerto>` (sin puerto, uno libre; la URL sale por stderr). También con `APP_INSPECTOR_WEB=1` y `APP_INSPECTOR_WEB_PORT=<n>`. Sin este flag el panel se abre solo si el agente llama a `inspector_panel`.
- `--decoders <ruta>` — recetas para descifrar cuerpos de respuesta en la PC (por defecto `~/.inspector/decoders.json`); ver [`mcp-app-inspector.md`](mcp-app-inspector.md#decodificadores-de-respuesta).

Cualquier otra opción da error y el servidor no arranca.

## Verificar que quedó instalado
- Claude Code: `/mcp` debe listar `app-inspector` y sus herramientas. Pruébalo pidiéndole a Claude que use `inspector_apps` → debe listar las apps y cuáles están habilitadas.
- Si no aparece: revisa que `node` y `adb` estén en el PATH, que corriste `npm ci`, y que `node tools/inspector-cli/bin/mcp.js --serial <s>` arranca sin error en una terminal.

## Permisos (antes de usar acciones)
Las herramientas de solo lectura funcionan con la app **habilitada**. Para **llamar métodos** o **intervenir** (breakpoints, reglas, `native_hook`, `tap`, `input`), enciende por app `allow-call` / `allow-intervene`: desde la pantalla Apps del Inspector, con la herramienta `inspector_permission` `{pkg, permission: "call"|"intervene", on: true}` (al instante, sin confirmar en el teléfono; la app debe estar habilitada; no existe con `--read-only`) o con `ctl allow-call <pkg> on` / `ctl iv <pkg> allow on`. Ver [`cli-referencia.md`](cli-referencia.md) y [`mcp-app-inspector.md`](mcp-app-inspector.md).

## Cómo lo usa Claude (flujo típico)
1. `inspector_apps` → ver apps habilitadas.
2. `inspector_launch {pkg, trace:true}` → lanzar con traza (inyección automática: `wrap` en emulador, sigilosa en físico).
3. Observar: `inspector_trace`, `inspector_events`, `inspector_network`, `inspector_screen`, `inspector_find_value`, `inspector_heap_find`.
4. Leer/llamar: `inspector_get`, `inspector_methods`, `inspector_call` (incl. `onNew` para crear una instancia temporal).
5. Intervenir: `inspector_breakpoint`, `inspector_rule`, y `inspector_undo_all` para revertir.

## Varios dispositivos
Un servidor MCP habla con un solo dispositivo a la vez. Con varios conectados, `inspector_device list` muestra los de `adb devices` (serial, estado, modelo, emulador/físico) y cuál está activo; `inspector_device use <serial>` cambia en caliente (el dispositivo debe estar en estado `device`). La elección es de esa sesión MCP: otra sesión no se entera. Sin `--serial` y con más de uno conectado, las herramientas fallan con la lista hasta que elijas.

## Notas
- Un solo dispositivo activo por servidor; para fijar varios a la vez, un bloque `mcpServers` por serial (o cambia con `inspector_device use`).
- En físico bajo SELinux *Enforcing* la sesión no engancha hasta poner `setenforce 0` (ver el runbook; arreglo de fondo pendiente).
- Puertos: el servidor no escucha en la red. Habla con el dispositivo por `adb forward tcp:0 localabstract:inspector.app` (un puerto efímero local que crea adb y se quita al salir). Con `--web` o `inspector_panel` abre además el panel HTTP, pero solo en `127.0.0.1` (rechaza otros `Host`/orígenes); no es accesible desde otra máquina.
