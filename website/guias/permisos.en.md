# Permissions and read-only mode

This guide gathers Inspector's permission model in one place: the three gates each app has, which tool requires which, how interventions are logged, and how to start the server in read-only mode so an agent (for example Claude) can get access without being able to alter the app. It is meant for anyone using the MCP or the CLI who wants to know what can and cannot happen.

## The three gates per app

Each app has three gates, **off by default**:

| Gate | What it unlocks | How to turn it on |
|---|---|---|
| **Enabled** | Lets the Inspector observe it: trace, network, screen, heap, state, captures… | In the Inspector app on the phone (or with `inspector_analyze` and `apkPath`, which enables it). It is not changed with `inspector_permission`. |
| **Allow call** («Permitir llamar» in the app) | Running the app's methods: `inspector_call` and `inspector_webview` with `enable`. | `inspector_permission` with `permission: "call"`. |
| **Allow intervene** («Permitir intervenir» in the app) | Changing its behavior: breakpoints, rules, native hooks, taps, swipes and text. | `inspector_permission` with `permission: "intervene"`. |

`inspector_apps` shows, per app, whether it is enabled and the state of `intervene` and `allowCall`. Without the required permission, the tool responds with `isError`.

## Turning permissions on and off

=== "MCP"

    ```json
    { "pkg": "com.example.app", "permission": "intervene", "on": true }
    ```

    Tool: `inspector_permission {pkg, permission: call|intervene, on}`.

=== "CLI"

    ```text
    tools\ctl.ps1 allow-call com.example.app on
    tools\ctl.ps1 iv com.example.app allow on
    ```

    The equivalents are `inspector permission`, `ctl allow-call <pkg> on|off` (Allow call) and `ctl iv <pkg> allow on|off` (Allow intervene, returns `{allowed, relaunch}`).

!!! warning "Relaunch if the app was already running"
    The setting changes **instantly**, with no confirmation on the phone, and is recorded in the intervention log with origin PC. But if the app is already running and was launched **without** that permission, the response carries `relaunch: true`: you must relaunch it with `inspector_launch` for it to take effect. Otherwise the call fails asking for it. On the phone screen this shows up as «se aplica al próximo lanzamiento» (applies on next launch).

When you are done, close the gate with `on: false`.

## Which tool requires what

Cross-checked against the permissions table on each page of the [MCP reference](../mcp/index.md).

### None (observe only)

With the app enabled, these tools require neither *Allow call* nor *Allow intervene*:

- Session and help: `inspector_device`, `inspector_help`, `inspector_panel`, `inspector_apps`, `inspector_sessions`, `inspector_mapping`, `inspector_summary`, `inspector_launch`, `inspector_analyze`, `inspector_reconnect`, `inspector_stop`.
- Trace and state: `inspector_trace`, `inspector_trace_set`, `inspector_methods_live`, `inspector_events`, `inspector_find_value`, `inspector_state`, `inspector_analysis`.
- Network: `inspector_network`, `inspector_export_postman`, `inspector_pcap`.
- Screen (observe): `inspector_screen`, `inspector_ui_tree`, `inspector_screenshot`.
- Heap and captures: `inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_methods`, `inspector_classes`, `inspector_pin`, `inspector_dex_dump`, `inspector_capture`.
- Storage: `inspector_prefs`, `inspector_file`, `inspector_sqlite`.
- Native memory: `inspector_modules`, `inspector_native_read`, `inspector_native_find`, `inspector_native_crypto_scan`, `inspector_native_dump`, `inspector_native_trace_value`.
- HW breakpoints: `inspector_native_hwbp`, `inspector_native_hwbp_watch` (without `stop:true`), `inspector_native_hwbp_poll`, `inspector_native_hwbp_stop`.
- Log: `inspector_intervention` and `inspector_undo_all` (it works even when "Allow intervene" is off).

### "Allow call"

| Tool | Scope |
|---|---|
| `inspector_call` | Always. Runs app code (it may have side effects). |
| `inspector_webview` | Only the `enable` action; the other actions do not ask for permission. |

### "Allow intervene"

| Tool | Scope |
|---|---|
| `inspector_breakpoint` | Always. |
| `inspector_rule` | Always. |
| `inspector_native_hook` | `set` (patches code or arms breakpoints). `list`, `clear` and `reconstruct` do not require it. For a `set` to ship pre-armed, the permission must be on at launch. |
| `inspector_tap`, `inspector_swipe`, `inspector_input` | Always. |
| `inspector_native_hwbp_watch` | Only with `stop:true` (freezing the process). |
| `inspector_native_hwbp_resume` | Always (resumes a frozen process). |

!!! note "Network capture rules are not an intervention"
    `inspector_network` with `rule-add`/`rule-clear` only stores the full request and response on the device; it is not in the permissions list. It is different from `inspector_rule`, which does change values and responses. For a full example of faking a response, see the recipe [Falsear una respuesta](../recetas/falsear-respuesta.md).

## The intervention log

Everything you change is recorded, including permission changes and those made from the PC.

- `inspector_intervention` with `action: "status"` gives the current intervention state of the app; with `action: "log"` it gives the record of what was changed, when and from where (PC or phone). It only reads and stays available in `--read-only`. The log is paginated with `after` and `limit`.
- What you do from the MCP is recorded with origin PC.
- `inspector_undo_all` removes the rules and breakpoints and resumes stopped threads. It does not turn the gates off: for that, use `inspector_permission` with `on: false`.

## Read-only mode

If you start the MCP server with `--read-only` (or with the variable `APP_INSPECTOR_READ_ONLY=1`), **11 action tools** are removed and **47 of 58** remain:

| Removed |
|---|
| `inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all` |

```text
node tools/inspector-cli/bin/mcp.js --read-only
```

In addition, other tools remain available but reject some actions with a usage error; for example `inspector_network` only accepts `rule-list`, `inspector_state` rejects `watch`/`watch-native`/`unwatch`/`frameworks`, `inspector_capture` rejects `set` and `clear`, and `inspector_trace_set` does not allow turning tracing on or setting filters (turning it off is allowed). Each tool page states this under "In `--read-only`".

**What it is for:** giving Claude, or any agent, access to look at the app (trace, network, screen, heap, memory) without being able to run methods, intervene or change permissions.

!!! tip "Combine both layers"
    Leaving the app's gates off and starting the server with `--read-only` are independent defenses: with both, the agent can neither alter the app nor turn on permissions.

## Related

- [MCP reference](../mcp/index.md): concepts, table of all tools and `--read-only` mode.
- [MCP getting started](../mcp/primeros-pasos.md): page for `inspector_permission` and `inspector_undo_all`.
- [Calling and intervening](../mcp/llamar-e-intervenir.md): `inspector_call`, `inspector_breakpoint`, `inspector_rule` and `inspector_intervention`.
- [Falsear una respuesta](../recetas/falsear-respuesta.md): recipe that uses the intervene permission.
