# Instalar el MCP

El servidor MCP (`tools/inspector-cli/bin/mcp.js`) es lo que deja las herramientas `inspector_*` disponibles para **Claude** (Claude Code o Claude Desktop). Claude lo lanza por **stdio**; habla con el Inspector del dispositivo por `adb`. No es un servicio de red: vive mientras Claude lo tiene abierto.

Antes de esto, ten lista [la app en el dispositivo](instalar-app.md).

## Prerrequisitos

1. **Node ≥ 21** y **adb** en el `PATH`.
2. Dependencias del servidor instaladas (una vez):
   ```bash
   cd tools/inspector-cli && npm ci
   ```
3. El Inspector funcionando en el dispositivo: `inspectord` corriendo, la app `com.lordmacu.inspector` instalada con su **servicio de accesibilidad activo**, y la app objetivo **habilitada**.
4. El **serial** del dispositivo: `adb devices` (p. ej. `emulator-5556`).

## Instalar en Claude Code

**Opción A — por proyecto (recomendada):** crea `.mcp.json` en la raíz del repo (parte de `tools/inspector-cli/mcp.example.json`), cambiando el serial:

```json
{
  "mcpServers": {
    "app-inspector": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js", "--serial", "TU_SERIAL"]
    },
    "app-inspector-lectura": {
      "command": "node",
      "args": ["tools/inspector-cli/bin/mcp.js", "--serial", "TU_SERIAL", "--read-only"]
    }
  }
}
```

Las rutas de `args` son relativas al directorio donde abres Claude Code. Son dos servidores: `app-inspector` (con acciones) y `app-inspector-lectura` (solo lectura). Deja uno solo si prefieres.

**Opción B — por comando:**

```bash
claude mcp add app-inspector -- node /ruta/abs/tools/inspector-cli/bin/mcp.js --serial TU_SERIAL
```

`-s project` lo guarda en el `.mcp.json` del repo; `-s user` lo deja global.

## Instalar en Claude Desktop

Ajustes → Desarrollador → Editar config, y agrega el mismo bloque `mcpServers`, pero con **rutas absolutas** en `args` (Desktop no tiene cwd de proyecto). Reinicia Desktop.

## Flags del servidor

- `--serial <s>` — dispositivo inicial (o la variable `ANDROID_SERIAL`). Sin ninguno, usa el único conectado en `adb devices`; con varios, las herramientas fallan con la lista hasta que elijas con `inspector_device use <serial>`.
- `--read-only` — quita las herramientas de **acción** (`inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all`); quedan solo las de lectura. También con `APP_INSPECTOR_READ_ONLY=1`. Las acciones vienen **activadas** por defecto.
- `--web [puerto]` — abre al arrancar el panel web en `http://127.0.0.1:<puerto>` (sin puerto, uno libre; la URL sale por stderr). También con `APP_INSPECTOR_WEB=1` y `APP_INSPECTOR_WEB_PORT=<n>`. Sin este flag el panel se abre solo si el agente llama a `inspector_panel`.
- `--decoders <ruta>` — recetas para descifrar cuerpos de respuesta en la PC (por defecto `~/.inspector/decoders.json`); ver [decodificadores de respuesta](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md#decodificadores-de-respuesta).
- `--no-verify-peer` — salta la verificación del socket (solo para depurar).

Cualquier otra opción da error y el servidor no arranca.

## Verificar

- En Claude Code, `/mcp` debe listar `app-inspector` y sus herramientas. Pídele a Claude que use `inspector_apps`: debe listar las apps y cuáles están habilitadas.
- Si no aparece: revisa que `node` y `adb` estén en el `PATH`, que corriste `npm ci`, y que `node tools/inspector-cli/bin/mcp.js --serial <s>` arranca sin error en una terminal.
- Primer gesto para el agente: `inspector_help` sin argumentos devuelve el índice completo (flujo + todas las herramientas + temas).

## Permisos (antes de usar acciones)

Las herramientas de solo lectura funcionan con la app **habilitada**. Para **llamar métodos** o **intervenir** (breakpoints, reglas, hooks nativos, tap, input), enciende por app `allow-call` / `allow-intervene`: desde la pantalla *Apps*, o con `inspector_permission {pkg, permission: "call"|"intervene", on: true}` (al instante, sin confirmar en el teléfono).

## Varios dispositivos

Un servidor MCP habla con un solo dispositivo a la vez. `inspector_device list` muestra los de `adb devices` (serial, estado, modelo, emulador/físico) y cuál está activo; `inspector_device use <serial>` cambia en caliente (el dispositivo debe estar en estado `device`). La elección es de esa sesión MCP: otra sesión no se entera. Para fijar varios a la vez, un bloque `mcpServers` por serial.

## Notas

- En un teléfono físico con SELinux *Enforcing* la sesión no engancha hasta poner `setenforce 0` (ver el [runbook de despliegue](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md)).
- Puertos: el servidor no escucha en la red. Habla con el dispositivo por `adb forward tcp:0 localabstract:inspector.app` (un puerto efímero local que crea adb y se quita al salir). Con `--web` o `inspector_panel` abre además el panel HTTP, solo en `127.0.0.1` (rechaza otros `Host`/orígenes).

---

Referencia completa de las herramientas: [`docs/mcp-app-inspector.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md) · CLI de la PC: [`docs/cli-referencia.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/cli-referencia.md).
