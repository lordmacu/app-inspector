# The web panel

The web panel is a browser view of what the Inspector captures: trace, events, network, exceptions, heap, objects and watched values. This guide explains what it is, how to open it (from the agent, alongside the MCP or on its own) and what security limits it has. It is for anyone using the MCP or the CLI who prefers to look at the data on screen instead of reading JSON.

## What it is

It is a single page served by a local Node process, at `http://127.0.0.1:<port>`. Nothing else needs installing: it is served by the same `tools/inspector-cli` you already use.

- Among others, it shows tabs for trace, events, network, exceptions, heap, object and **State** (watched values with their history, search and "who holds it?"). When decoders are loaded, a request's detail adds a **Decrypted** tab (**Descifrado** in the panel).
- **It follows the active device**: if you switch with `inspector_device use <serial>`, the panel of the same MCP process switches with it.

!!! warning "Your machine only"
    The panel listens **only on `127.0.0.1`** and rejects with 403 any request whose `Host` is not `127.0.0.1:<port>` or `localhost:<port>`. In addition, every non-GET request must carry the header `x-inspector: 1`. This stops DNS rebinding and prevents another web page open in your browser from using it. It is not reachable from another machine. If you need to see it remotely, use an SSH tunnel (`ssh -L <port>:127.0.0.1:<port> host`).

## The tabs

Real screenshots of the panel against the repo's test app (`com.lordmacu.fixture`).

### Summary
State of the live session: pid, version, when it started, captured events, installed hooks, network requests and total sessions.

![Panel — Summary](../assets/panel/resumen.png)

### Network
Lists the requests (method, type, status, ms, URL), with filters by domain and type, search in headers/body, export and capture rules. A live session's network is indexed when you close it, so it may show "no requests" until then or when you pick a saved session.

![Panel — Network](../assets/panel/red.png)

### Trace
The method trace in real time: thread, entry (`→`) and return (`←`), arguments and returned values; it auto-scrolls.

![Panel — Trace](../assets/panel/traza.png)

### Events
System events by category (network, UI, logs, SQL, prefs, exceptions, native hooks…).

![Panel — Events](../assets/panel/eventos.png)

### Screen and Views
**Screen** shows the current activity and screenshot; **Views** gives the accessible view tree (class, viewId, text, bounds).

![Panel — Screen](../assets/panel/pantalla.png)

![Panel — Views](../assets/panel/vistas.png)

### Heap
Live instances by class, to open an object and read its fields.

![Panel — Heap](../assets/panel/heap.png)

### State
Watched values live, with their current value, the previous → new history and who changed it.

![Panel — State](../assets/panel/estado.png)

### Tools
Run the MCP tools from the panel, picking them from a list.

![Panel — Tools](../assets/panel/herramientas.png)

## How to open it

### From the agent: `inspector_panel`

| Parameter | Values | Example |
|---|---|---|
| `action` | `open` or `status` (required) | `"open"` |
| `port` | integer 0..65535, only for `open`; defaults to a free one | `8765` |

```json
{ "action": "open" }
```

`open` returns `{open, url, readOnly, serial}` and is idempotent: opening it twice gives the same URL. `status` says whether it is open (`{open: false}` if not). Give the URL to the user so they can open it in the browser. The tool stays available even if the MCP is in `--read-only`.

### Alongside the MCP server

```bash
node tools/inspector-cli/bin/mcp.js --web [puerto]
```

Equivalent to `APP_INSPECTOR_WEB=1` (and optionally `APP_INSPECTOR_WEB_PORT=<n>`). The URL is printed on stderr as `panel web: …`. Inside the MCP, the panel closes when the process ends.

### Standalone binary

```bash
node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]
```

| Option | Effect |
|---|---|
| `--serial s` | Device to use (if missing, the only connected one is resolved). |
| `--port n` | Port (0..65535; 0 = a free one, the default). |
| `--read-only` | Read-only mode (also `APP_INSPECTOR_READ_ONLY=1`). |
| `--no-verify-peer` | Skips verification of the device's Inspector. |
| `--decoders ruta` | Response decryption recipes. |

On startup it prints `Panel del Inspector: http://127.0.0.1:<puerto>`; exit with Ctrl+C.

## Read-only mode

With `--read-only`, actions that modify things (for example undoing interventions) respond **403** «el panel está en modo solo lectura» (the panel is in read-only mode), and the panel cannot call methods or intervene. Without it, the panel can call the app's methods and set rules, breakpoints or watches, just like the MCP, and each app's permissions still apply.

!!! note
    `inspector_panel` and `inspector_analyze` do not appear inside the panel: they make no sense from there.

## Related

- [Installing the MCP](../instalar-mcp.md)
- [CLI reference](../cli/index.md)
