# Instalar el MCP

El servidor MCP (`tools/inspector-cli/bin/mcp.js`) es lo que deja las herramientas `inspector_*` disponibles para **Claude** (Claude Code o Claude Desktop). Claude lo lanza por **stdio**; habla con el Inspector del dispositivo por `adb`. No es un servicio de red: vive mientras Claude lo tiene abierto.

Antes de esto, ten lista [la app en el dispositivo](instalar-app.md).

## Prerrequisitos

1. **Node ≥ 18** y **adb** en el `PATH`.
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

## Flags útiles del servidor

- `--serial <s>` — dispositivo inicial (o la variable `ANDROID_SERIAL`). Sin ninguno, usa el único conectado; con varios, cambia en caliente con `inspector_device use <serial>`.
- `--read-only` — quita las herramientas de **acción** (llamar, intervenir, tap…); quedan solo las de lectura. Las acciones vienen **activadas** por defecto.
- `--web [puerto]` — abre el panel web en `http://127.0.0.1:<puerto>` (solo local).

## Verificar

- En Claude Code, `/mcp` debe listar `app-inspector` y sus herramientas. Pídele a Claude que use `inspector_apps`: debe listar las apps y cuáles están habilitadas.
- Si no aparece: revisa que `node` y `adb` estén en el `PATH`, que corriste `npm ci`, y que `node tools/inspector-cli/bin/mcp.js --serial <s>` arranca sin error en una terminal.
- Primer gesto para el agente: `inspector_help` sin argumentos devuelve el índice completo (flujo + todas las herramientas + temas).

## Permisos (antes de usar acciones)

Las herramientas de solo lectura funcionan con la app **habilitada**. Para **llamar métodos** o **intervenir** (breakpoints, reglas, hooks nativos, tap, input), enciende por app `allow-call` / `allow-intervene`: desde la pantalla *Apps*, o con `inspector_permission {pkg, permission: "call"|"intervene", on: true}` (al instante, sin confirmar en el teléfono).

---

Referencia completa de las herramientas: [`docs/mcp-app-inspector.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md) · CLI de la PC: [`docs/cli-referencia.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/cli-referencia.md).
