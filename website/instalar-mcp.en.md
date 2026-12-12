# Install the MCP

The MCP server (`tools/inspector-cli/bin/mcp.js`) is what makes the `inspector_*` tools available to **Claude** (Claude Code or Claude Desktop). Claude launches it over **stdio**; it talks to the device's Inspector through `adb`. It is not a network service: it lives as long as Claude keeps it open.

Before this, have [the app on the device](instalar-app.md) ready.

## Prerequisites

1. **Node ≥ 21** and **adb** on the `PATH`.
2. Server dependencies installed (once):
   ```bash
   cd tools/inspector-cli && npm ci
   ```
3. The Inspector running on the device: `inspectord` running, the `com.lordmacu.inspector` app installed with its **accessibility service on**, and the target app **enabled**.
4. The device **serial**: `adb devices` (e.g. `emulator-5556`).

## Install in Claude Code

**Option A — per project (recommended):** create `.mcp.json` at the repo root (start from `tools/inspector-cli/mcp.example.json`), changing the serial:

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

The `args` paths are relative to the directory where you open Claude Code. These are two servers: `app-inspector` (with actions) and `app-inspector-lectura` (read-only). Keep just one if you prefer.

**Option B — by command:**

```bash
claude mcp add app-inspector -- node /ruta/abs/tools/inspector-cli/bin/mcp.js --serial TU_SERIAL
```

`-s project` saves it in the repo's `.mcp.json`; `-s user` makes it global.

## Install in Claude Desktop

Settings → Developer → Edit config, and add the same `mcpServers` block, but with **absolute paths** in `args` (Desktop has no project cwd). Restart Desktop.

## Server flags

- `--serial <s>` — initial device (or the `ANDROID_SERIAL` variable). With none, it uses the only one connected in `adb devices`; with several, the tools fail with the list until you choose with `inspector_device use <serial>`.
- `--read-only` — removes the **action** tools (`inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all`); only the read tools remain. Also with `APP_INSPECTOR_READ_ONLY=1`. Actions are **enabled** by default.
- `--web [port]` — opens the web panel at startup on `http://127.0.0.1:<port>` (with no port, a free one; the URL is printed to stderr). Also with `APP_INSPECTOR_WEB=1` and `APP_INSPECTOR_WEB_PORT=<n>`. Without this flag the panel only opens if the agent calls `inspector_panel`.
- `--decoders <path>` — recipes to decrypt response bodies on the PC (by default `~/.inspector/decoders.json`); see [response decoders](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md#decodificadores-de-respuesta).
- `--no-verify-peer` — skips socket verification (for debugging only).

Any other option gives an error and the server does not start.

## Verify

- In Claude Code, `/mcp` should list `app-inspector` and its tools. Ask Claude to use `inspector_apps`: it should list the apps and which ones are enabled.
- If it doesn't show up: check that `node` and `adb` are on the `PATH`, that you ran `npm ci`, and that `node tools/inspector-cli/bin/mcp.js --serial <s>` starts without errors in a terminal.
- First move for the agent: `inspector_help` with no arguments returns the full index (flow + all tools + topics).

## Permissions (before using actions)

Read-only tools work with the app **enabled**. To **call methods** or **intervene** (breakpoints, rules, native hooks, tap, input), turn on `allow-call` / `allow-intervene` per app (*Allow call* / *Allow intervene*; «Permitir llamar» / «Permitir intervenir» in the app): from the *Apps* screen, or with `inspector_permission {pkg, permission: "call"|"intervene", on: true}` (instant, no confirmation on the phone).

## Multiple devices

One MCP server talks to a single device at a time. `inspector_device list` shows those from `adb devices` (serial, state, model, emulator/physical) and which one is active; `inspector_device use <serial>` switches on the fly (the device must be in `device` state). The choice belongs to that MCP session: another session doesn't know about it. To pin several at once, use one `mcpServers` block per serial.

## Notes

- On a physical phone with SELinux *Enforcing*, the session doesn't attach until you run `setenforce 0` (see the [deployment runbook](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md)).
- Ports: the server doesn't listen on the network. It talks to the device through `adb forward tcp:0 localabstract:inspector.app` (an ephemeral local port that adb creates and removes on exit). With `--web` or `inspector_panel` it also opens the HTTP panel, only on `127.0.0.1` (it rejects other `Host`/origins).

---

Full tool reference: [`docs/mcp-app-inspector.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md) · PC CLI: [`docs/cli-referencia.md`](https://github.com/lordmacu/app-inspector/blob/main/docs/cli-referencia.md).
