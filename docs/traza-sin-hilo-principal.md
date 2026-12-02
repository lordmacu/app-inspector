# Manual: trazar con el hilo principal (UI) APAGADO por defecto

Para cualquier agente que lance una app con traza en App Inspector. **Regla: por defecto NO se traza el hilo principal (UI).** Es lo correcto y es lo que ya pasa sin hacer nada; este manual explica por qué, cómo lanzar, y cómo encenderlo solo si de verdad lo necesitas.

## Por qué apagado por defecto
Trazar el hilo principal engancha el trabajo de dibujo por-frame (`doFrame` y todo lo que corre en cada frame). En apps reales eso **satura la UI** y dispara el diálogo **ANR** de Android ("la app no responde — Esperar / Cerrar"). No es un crash: es el hilo principal atrasado por la sobrecarga de la traza. Por eso, por defecto, **el agente descarta los eventos de traza del hilo principal** (lo identifica por `tid == pid`). Todo lo demás se traza normal: otros hilos, corrutinas, red, memoria, llamar métodos, intervenir.

## Cómo lanzar (apagado = por defecto, no hagas nada especial)
- **CLI:** `tools/ctl.ps1 app-launch <pkg> --trace`  → traza SIN el hilo principal (correcto por defecto). Nunca pongas `--main` salvo que lo necesites.
- **MCP (`inspector_launch`):** llama normal (sin el parámetro `main`, o con `main: false`). Por defecto el hilo principal no se traza.
- **Daemon directo:** `tools/ctl.ps1 launch <pkg> --trace` (sin `--main`).
En los tres casos el agente arranca con `main=0` (se ve en logcat: `inspector: activo ... trace=1 main=0 ...`). Eso confirma que el hilo principal NO se está trazando.

## Qué pierdes con el hilo principal apagado (y por qué está bien)
- No ves en la traza la lógica que la app corra **en el hilo de UI** (algunos clics, parsing en el main). Casi siempre no es lo que buscas, y lo evitas justo para que la app no se cuelgue.
- No tienes **análisis de jank / tiempos de frame** (depende del hilo principal).
Lo que SÍ conservas: toda la lógica en hilos de fondo, red, memoria/heap, find-value, llamar métodos e intervenir.

## Encenderlo (solo cuando necesites el hilo de UI, p. ej. jank)
Acepta que puede salir el ANR; si sale, dale **"Esperar"** (no "Cerrar") — el pico es el arranque; tras unos segundos la app sigue.
- **CLI:** `tools/ctl.ps1 app-launch <pkg> --trace --main`
- **MCP:** `inspector_launch` con `main: true`
- **Daemon directo:** `tools/ctl.ps1 launch <pkg> --trace --main`
Confirma en logcat que el agente arrancó con `main=1`.

## Si la app hace ANR aunque el hilo principal esté apagado
- Dale "Esperar" las veces que haga falta: es recuperable, no se pierde la captura (el ANR es de la UI, no de la grabación). El pico de sobrecarga es el **arranque**; una vez pasado, deja de salir.
- Si quieres reducir aún más la sobrecarga, acota el filtro de inclusión (`--include <prefijo>`) para no enganchar tanto.

## Estado / nota de implementación (dic-2026)
- El **apagado por defecto** está en el agente (`Options.traceMain = false`), así que vale en TODOS los caminos sin depender de nada más.
- **Encenderlo** (`--main` / `main: true`): verificado por el **camino directo al daemon** (`ctl launch --main` → el agente arranca con `main=1`). Por el camino de la **app Inspector** (`app-launch` / MCP) el encendido quedó pendiente de afinar (si el proceso de la app corre un build viejo, el `--main` no llega; reinstalar el APK y recargar el proceso de la app lo resuelve). El apagado por defecto NO se ve afectado por esto.
- La feature vive en la rama `feat-trace-main` hasta que se integre a `main`.
