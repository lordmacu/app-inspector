# Permisos y modo solo lectura

Esta guía reúne en un solo lugar el modelo de permisos del Inspector: las tres puertas que tiene cada app, qué herramienta exige cuál, cómo se registran las intervenciones y cómo arrancar el servidor en modo solo lectura para dar acceso a un agente (por ejemplo Claude) sin que pueda alterar la app. Está pensada para quien va a usar el MCP o el CLI y quiere saber qué puede pasar y qué no.

## Las tres puertas por app

Cada app tiene tres puertas, **apagadas por defecto**:

| Puerta | Qué desbloquea | Cómo se enciende |
|---|---|---|
| **Habilitada** | Que el Inspector la observe: traza, red, pantalla, heap, estado, capturas… | En la app Inspector del teléfono (o con `inspector_analyze` y `apkPath`, que la habilita). No se cambia con `inspector_permission`. |
| **Permitir llamar** | Ejecutar métodos de la app: `inspector_call` y `inspector_webview` con `enable`. | `inspector_permission` con `permission: "call"`. |
| **Permitir intervenir** | Cambiar su comportamiento: puntos de parada, reglas, hooks nativos, toques, deslizamientos y texto. | `inspector_permission` con `permission: "intervene"`. |

`inspector_apps` muestra por app si está habilitada y el estado de `intervene` y `allowCall`. Sin el permiso necesario, la herramienta responde con `isError`.

## Encender y apagar permisos

=== "MCP"

    ```json
    { "pkg": "com.example.app", "permission": "intervene", "on": true }
    ```

    Herramienta: `inspector_permission {pkg, permission: call|intervene, on}`.

=== "CLI"

    ```text
    tools\ctl.ps1 allow-call com.example.app on
    tools\ctl.ps1 iv com.example.app allow on
    ```

    Los equivalentes son `inspector permission`, `ctl allow-call <pkg> on|off` (Permitir llamar) y `ctl iv <pkg> allow on|off` (Permitir intervenir, devuelve `{allowed, relaunch}`).

!!! warning "Relanzar si la app ya estaba viva"
    El ajuste cambia **al instante**, sin confirmar en el teléfono, y queda en el log de intervenciones con origen PC. Pero si la app ya está viva y se lanzó **sin** ese permiso, la respuesta trae `relaunch: true`: hay que relanzarla con `inspector_launch` para que surta efecto. Si no, la llamada falla pidiéndolo. En la pantalla del teléfono esto aparece como «se aplica al próximo lanzamiento».

Al terminar, cierra la puerta con `on: false`.

## Qué herramienta exige qué

Contrastado con la tabla de permisos de cada página de la [referencia del MCP](../mcp/index.md).

### Ninguno (solo observar)

Con la app habilitada, estas herramientas no exigen *Permitir llamar* ni *Permitir intervenir*:

- Sesión y ayuda: `inspector_device`, `inspector_help`, `inspector_panel`, `inspector_apps`, `inspector_sessions`, `inspector_mapping`, `inspector_summary`, `inspector_launch`, `inspector_analyze`, `inspector_reconnect`, `inspector_stop`.
- Traza y estado: `inspector_trace`, `inspector_trace_set`, `inspector_methods_live`, `inspector_events`, `inspector_find_value`, `inspector_state`, `inspector_analysis`.
- Red: `inspector_network`, `inspector_export_postman`, `inspector_pcap`.
- Pantalla (observar): `inspector_screen`, `inspector_ui_tree`, `inspector_screenshot`.
- Heap y capturas: `inspector_heap_find`, `inspector_object`, `inspector_get`, `inspector_methods`, `inspector_classes`, `inspector_pin`, `inspector_dex_dump`, `inspector_capture`.
- Almacenamiento: `inspector_prefs`, `inspector_file`, `inspector_sqlite`.
- Memoria nativa: `inspector_modules`, `inspector_native_read`, `inspector_native_find`, `inspector_native_crypto_scan`, `inspector_native_dump`, `inspector_native_trace_value`.
- HW breakpoints: `inspector_native_hwbp`, `inspector_native_hwbp_watch` (sin `stop:true`), `inspector_native_hwbp_poll`, `inspector_native_hwbp_stop`.
- Registro: `inspector_intervention` e `inspector_undo_all` (funciona aunque «Permitir intervenir» esté apagado).

### «Permitir llamar»

| Herramienta | Alcance |
|---|---|
| `inspector_call` | Siempre. Ejecuta código de la app (puede tener efectos secundarios). |
| `inspector_webview` | Solo la acción `enable`; el resto de acciones no piden permiso. |

### «Permitir intervenir»

| Herramienta | Alcance |
|---|---|
| `inspector_breakpoint` | Siempre. |
| `inspector_rule` | Siempre. |
| `inspector_native_hook` | `set` (parchea código o arma breakpoints). `list`, `clear` y `reconstruct` no lo exigen. Para que un `set` viaje pre-armado, el permiso debe estar encendido al lanzar. |
| `inspector_tap`, `inspector_swipe`, `inspector_input` | Siempre. |
| `inspector_native_hwbp_watch` | Solo con `stop:true` (congelar el proceso). |
| `inspector_native_hwbp_resume` | Siempre (reanuda un proceso congelado). |

!!! note "Reglas de captura de red no son intervención"
    `inspector_network` con `rule-add`/`rule-clear` solo guarda request y response completos en el dispositivo; no está en la lista de permisos. Es distinto de `inspector_rule`, que sí cambia valores y respuestas. Para ver un caso completo de falsear una respuesta, mira la receta [Falsear una respuesta](../recetas/falsear-respuesta.md).

## El registro de intervenciones

Todo lo que cambias queda registrado, incluidos los cambios de permisos y los hechos desde el PC.

- `inspector_intervention` con `action: "status"` da el estado actual de la intervención de la app; con `action: "log"` da el registro de lo que se cambió, cuándo y desde dónde (PC o teléfono). Solo lee y sigue disponible en `--read-only`. El log se pagina con `after` y `limit`.
- Lo que haces desde el MCP queda con origen PC.
- `inspector_undo_all` quita las reglas y los puntos de parada y reanuda los hilos detenidos. No apaga las puertas: para eso usa `inspector_permission` con `on: false`.

## Modo solo lectura

Si arrancas el servidor MCP con `--read-only` (o con la variable `APP_INSPECTOR_READ_ONLY=1`), se quitan **11 herramientas de acción** y quedan **47 de 58**:

| Se quitan |
|---|
| `inspector_call`, `inspector_webview`, `inspector_breakpoint`, `inspector_rule`, `inspector_native_hook`, `inspector_tap`, `inspector_swipe`, `inspector_input`, `inspector_pin`, `inspector_permission`, `inspector_undo_all` |

```text
node tools/inspector-cli/bin/mcp.js --read-only
```

Además, otras herramientas siguen disponibles pero rechazan algunas acciones con un error de uso; por ejemplo `inspector_network` solo admite `rule-list`, `inspector_state` rechaza `watch`/`watch-native`/`unwatch`/`frameworks`, `inspector_capture` rechaza `set` y `clear`, y `inspector_trace_set` no permite encender la traza ni fijar filtros (sí apagarla). Cada ficha lo indica en «En `--read-only`».

**Para qué sirve:** darle acceso a Claude, o a cualquier agente, para que mire la app (traza, red, pantalla, heap, memoria) sin que pueda ejecutar métodos, intervenir ni cambiar permisos.

!!! tip "Combina las dos capas"
    Dejar las puertas de la app apagadas y arrancar el servidor con `--read-only` son defensas independientes: con ambas, el agente no puede alterar la app ni encender permisos.

## Relacionado

- [Referencia del MCP](../mcp/index.md): conceptos, tabla de todas las herramientas y modo `--read-only`.
- [Primeros pasos del MCP](../mcp/primeros-pasos.md): ficha de `inspector_permission` e `inspector_undo_all`.
- [Llamar e intervenir](../mcp/llamar-e-intervenir.md): `inspector_call`, `inspector_breakpoint`, `inspector_rule` e `inspector_intervention`.
- [Falsear una respuesta](../recetas/falsear-respuesta.md): receta con permiso de intervenir.
