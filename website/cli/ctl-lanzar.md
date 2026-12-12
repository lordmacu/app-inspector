# ctl: lanzar, administrar y sesiones

Comandos de `ctl` (`InspectorCtl`) para arrancar la app a inspeccionar, ver qué hay vivo, gestionar permisos y sesiones, subir el `mapping.txt` y volcar la traza de un proceso. Se invocan desde Windows con `tools\ctl.ps1 <comando> …`.

## `launch` frente a `app-launch`

Hay dos formas de lanzar una app con el agente cargado, y hablan con piezas distintas:

| | `launch` | `app-launch` |
|---|---|---|
| Habla con | `inspectord` (el daemon root) | la app Inspector (`@inspector.app`) |
| Necesita | daemon corriendo (`tools\start-daemon.ps1`) | **servicio de accesibilidad** del Inspector activo |
| Mecanismo | el daemon prepara el *wrap* de la app y la relanza | pide a la app Inspector que la lance (internamente `launch <pkg> <trace> <main> …` por el socket de consultas) |
| Flags propios | `--exc`, `--include`, `--cfg`, `--procs`, `--webview-dbg` | solo `--trace`, `--main`, `--native-tls`, `--late`, `--memcap` |
| Graba la sesión en el Inspector | no es la ruta pensada para eso | sí: es la ruta que graba (p. ej. `events --category memcap`) |
| Se deshace con | `stop <pkg>` | `stop <pkg>` |

Regla práctica: para el flujo normal de análisis (sesión grabando y consultable con `trace`, `events`, `net`…) usa `app-launch`. Usa `launch` cuando necesites los flags del daemon (filtros `--include`, archivo de arranque `--cfg`, procesos secundarios `--procs`, nivel de excepciones `--exc`).

---

## `ctl launch` — Lanzar una app con el agente (daemon)

Para qué sirve: pide al daemon `inspectord` que mate la app y la arranque con el agente cargado. Responde `ok <pid>`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 launch <pkg> [--trace] [--main] [--exc 0\|1\|2] [--include <prefijo>]... [--cfg <archivo>] [--procs <p1,p2>] [--native-tls] [--webview-dbg] [--late] [--memcap <módulo>]` |
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **Equivalente MCP** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--trace` | no | apagado | Graba la traza de métodos desde el arranque. | `--trace` |
| `--main` | no | apagado | Incluye el hilo principal (UI) en la traza. Por defecto no: trazarlo satura la UI y dispara ANR. | `--main` |
| `--exc 0\|1\|2` | no | `1` | Excepciones: `0` apagado, `1` solo el lanzamiento, `2` lanzamiento y dónde se atrapan (más lento). Cualquier otro valor da el `usage`. | `--exc 2` |
| `--include <prefijo>` | no | — | Prefijo de clases a trazar; se repite. Alfabeto `A-Za-z0-9_.$`, 1 a 128 caracteres, hasta 32 prefijos. | `--include com.example.app.` |
| `--cfg <archivo>` | no | — | Archivo de arranque **en el dispositivo** (líneas `hook <línea>`, `inc <p>`, `exc <p>`; lo escribe `plan`). Máx. 256 KiB, UTF-8 válido, archivo regular. | `--cfg /data/local/tmp/app.cfg` |
| `--procs <p1,p2>` | no | — | Procesos secundarios de la app a inyectar, separados por coma. | `--procs com.example.app:push,com.example.app:sync` |
| `--native-tls` | no | apagado | Captura el TLS nativo (BoringSSL/Cronet). | `--native-tls` |
| `--webview-dbg` | no | apagado | Abre el depurador del WebView en el proceso de la app. | `--webview-dbg` |
| `--late` | no | apagado | Adjunta al proceso ya vivo sin relanzar (para apps con anti-tamper). | `--late` |
| `--memcap <módulo>` | no | — | Captura el claro de un cliente nativo que cifra en su propia lib; ver `app-launch`. Nombre de `.so` con alfabeto `A-Za-z0-9_.+-`, 1 a 128 caracteres, que no empiece por `--`. | `--memcap libnet_core.so` |

### Ejemplos

```powershell
tools\ctl.ps1 launch com.example.app --trace --exc 2 --include com.example.app.
```

Imprime `ok <pid>`. Si el daemon fue por `--late` o por un empaquetador detectado y no atendió `--procs`, la respuesta termina en ` procs-ignored` y se añade un aviso: solo el proceso principal tiene agente.

### Notas y límites
- El código acepta `--late` y `--memcap` en `launch`, aunque el texto de `usage` de `launch` no los lista (el `usage` los muestra en `app-launch`).
- Un valor inválido de cualquier flag (o un flag desconocido) imprime el `usage` y sale con código 2. Un fallo del daemon sale como mensaje con código 1.
- Un fallo de `--cfg` (no existe, demasiado grande, no UTF-8) imprime `err cfg: …` y sale con 1.
- Relacionados: `app-launch`, `stop`, `agents`.

---

## `ctl app-launch` — Lanzar con traza vía la app Inspector

Para qué sirve: pide **a la app Inspector** (no al daemon) que lance la app con el agente. Es la ruta que deja la sesión grabando y la que habilita `--memcap` para grabar.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 app-launch <pkg> [--trace] [--main] [--native-tls] [--late] [--memcap <módulo>]` |
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **Equivalente MCP** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--trace` | no | apagado | Traza de métodos desde el arranque. | `--trace` |
| `--main` | no | apagado | Incluye el hilo principal (UI) en la traza; por defecto no, para no saturar la app (ANR). | `--main` |
| `--native-tls` | no | apagado | Captura el TLS nativo (BoringSSL/Cronet) que los ganchos Java no ven. Se recomienda **sin** `--trace` (modo liviano). Ver [captura TLS nativa](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md). | `--native-tls` |
| `--late` | no | apagado | Adjunta al proceso vivo sin relanzar; el propio flujo lo activa solo en apps con anti-tamper. | `--late` |
| `--memcap <módulo>` | no | apagado | Captura el claro de un cliente nativo que cifra en su propia lib (sin símbolos, donde `--native-tls` no llega). Engancha por GOT `memcpy`/`memmove` **de ese módulo** (p. ej. `libnet_core.so`) y emite los buffers que parecen HTTP/JSON como eventos `events --category memcap` (no van a `net`). El módulo debe cumplir `AgentOptions.validMemCap`: nombre de `.so` con `A-Za-z0-9_.+-`, 1 a 128 caracteres. Sin valor, con un valor inválido o que empiece por `--`, imprime el `usage`. | `--memcap libnet_core.so` |

`app-launch` solo acepta estos cinco flags; cualquier otro imprime el `usage` y sale con 2. Los flags de `launch` (`--exc`, `--include`, `--cfg`, `--procs`, `--webview-dbg`) no existen aquí.

### Ejemplos

```powershell
tools\ctl.ps1 app-launch com.example.app --trace
tools\ctl.ps1 app-launch com.example.app --native-tls --memcap libnet_core.so
tools\ctl.ps1 events com.example.app live --category memcap --limit 50
```

Sale el JSON de la consulta de lanzamiento; la respuesta inmediata indica que arrancó, pero si la app no está habilitada el daemon la rechaza después con `err not-enabled` (no se ve en esta respuesta): confírmalo con `status`/`apps` o mirando que aparezca una sesión en `sessions`.

### Notas y límites
- Espera hasta 120 s la respuesta.
- Sin el servicio de accesibilidad activo responde `err el servicio de accesibilidad del Inspector está apagado: actívalo en Ajustes > Accesibilidad` (código 1).
- `--memcap` solo está cableado en `app-launch` (y en `launch` directo del daemon, pero este último no es la ruta que graba); la tool MCP `inspector_launch` no lo expone. Manual completo: [manual-memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).
- Para recuperar una sesión caída sin relanzar, usa `app-reconnect`.

---

## `ctl app-reconnect` — Reconectar a un agente vivo

Para qué sirve: reconecta el Inspector a un agente **ya inyectado** en un proceso vivo, sin relanzar la app. Recupera una sesión que se cayó. Devuelve `{pkg, pid, started}`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 app-reconnect <pkg> <pid>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_reconnect`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<pid>` | sí | — | Pid entero > 0 de la app ya inyectada (de `sessions` o `apps`). El agente debe seguir vivo en ese pid. | `12345` |

### Ejemplos

```powershell
tools\ctl.ps1 app-reconnect com.example.app 12345
```

### Notas y límites
- Espera hasta 120 s. Pide el servicio de accesibilidad activo.
- Si otro cliente (la burbuja, otra sesión) ya está conectado al agente, no podrá conectarse: el agente atiende a un solo cliente.

---

## `ctl stop` — Detener la app

Para qué sirve: detiene la app y limpia el *wrap* del daemon. Imprime `ok`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 stop <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_stop`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 stop com.example.app
```

### Notas y límites
- Habla con `inspectord`; exige exactamente un argumento (si no, `usage`).

---

## `ctl status` — Estado del daemon

Para qué sirve: pregunta al daemon `inspectord` si responde. Imprime `ok <wraps activos>`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 status` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

Ninguno: con cualquier argumento extra imprime el `usage`.

### Ejemplos

```powershell
tools\ctl.ps1 status
```

### Notas y límites
- Lo usa `tools\start-daemon.ps1` para detectar un daemon viejo tras `install -r`: cualquier respuesta (`ok` o `err ocupado`) cuenta como vivo.
- Si el daemon no responde, el comando sale con código 1 y el mensaje de error.

---

## `ctl agents` — Procesos con agente

Para qué sirve: lista los procesos de la app (el principal y los elegidos con `--procs`) que ya tienen un agente escuchando. Imprime `ok <pid>:<proceso>,<pid>:<proceso>…` (vacío si ninguno).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 agents <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 agents com.example.app
```

### Notas y límites
- Habla con `inspectord`. Útil para obtener el `<pid>` de `dump` o `app-reconnect`.

---

## `ctl apps` — Apps habilitadas

Para qué sirve: lista las apps conocidas por el Inspector, en JSON.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 apps` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_apps`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

Ninguno: con cualquier argumento extra imprime el `usage`.

### Ejemplos

```powershell
tools\ctl.ps1 apps
```

### Notas y límites
- Habla con la app Inspector (necesita el servicio de accesibilidad activo).

---

## `ctl allow-call` — Permiso «Permitir llamar»

Para qué sirve: enciende o apaga el permiso «Permitir llamar métodos» de una app (el mismo interruptor de la pantalla Apps). Se aplica al instante, sin confirmar en el teléfono; la app debe estar habilitada. Si hay sesión viva queda una entrada en `iv log` (origen PC).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 allow-call <pkg> on\|off` |
| **Permiso** | Ninguno (es el que abre *Permitir llamar*) |
| **Equivalente MCP** | [`inspector_permission`](../mcp/primeros-pasos.md) (`permission: call`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `on\|off` | sí | — | Enciende o apaga el permiso; cualquier otro valor da `usage` o error. | `on` |

### Ejemplos

```powershell
tools\ctl.ps1 allow-call com.example.app on
```

### Notas y límites
- El permiso se lee una vez por pedido: apagarlo a media llamada no la cancela.
- Para «Permitir intervenir» usa `iv <pkg> allow on|off` (ver [intervenir](ctl-intervenir.md)).

---

## `ctl sessions` — Sesiones de la app

Para qué sirve: lista las sesiones guardadas de la app (sus ids son los que piden `<sesión|live>` en otros comandos).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 sessions <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_sessions`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 sessions com.example.app
```

La salida es JSON con las sesiones; un id numérico (> 0) o la palabra `live` (la sesión viva) sirven de `<sesión|live>` en `trace`, `events`, `net`, etc. (ver [observar](ctl-observar.md)).

### Notas y límites
- Habla con la app Inspector.

---

## `ctl snapshot` — Instantánea de la interfaz

Para qué sirve: guarda en la sesión una instantánea del árbol de interfaz de la app y, con `--png`, también la captura de pantalla, que `tools\ctl.ps1` baja a tu PC.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 snapshot <pkg> [--png <archivo-en-la-PC>]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_screenshot`](../mcp/pantalla.md) (solo la imagen) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--png <archivo>` | no | sin imagen | Además guarda la captura. **La ruta es de la PC**: `ctl` (en el dispositivo) deja el PNG en un temporal privado (`/data/local/tmp/inspector-shot-<uuid>.png`, permisos `0600`) e imprime `png <ruta>`; el script `ctl.ps1` lo baja con `adb exec-out` a `<archivo>`, borra el temporal del dispositivo e imprime `png -> <ruta> (<n> bytes)`. Sin ruta tras `--png` el script responde `falta la ruta de --png` (código 2). | `--png C:\temp\shot.png` |

### Ejemplos

```powershell
tools\ctl.ps1 snapshot com.example.app --png C:\temp\shot.png
```

Sale el JSON de la instantánea (con su `id`) y la línea `png -> C:\temp\shot.png (… bytes)`. Si la pantalla estaba en negro responde `no se guardó imagen (pantalla en negro)` y no se baja nada.

### Notas y límites
- Espera hasta 60 s por cada paso (instantánea e imagen).
- Necesita sesión grabando y el servicio de accesibilidad activo.
- Sin el wrapper (`ctl` directo en el dispositivo) la imagen queda en el temporal del dispositivo; con `ctl.ps1` no tienes que ocuparte.

---

## `ctl mapping` — Subir el mapping.txt de R8

Para qué sirve: sube el `mapping.txt` de R8 de una versión de la app para desofuscar nombres de clases y métodos en las consultas.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 mapping <pkg> <versión> <mapping.txt>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<versión>` | sí | — | Versión de la app a la que pertenece el mapping. Solo `A-Za-z0-9._+-` y `%XX` (1 a 200 caracteres); cualquier otro carácter (espacios, etc.) va codificado en `%XX`. | `1.2.3` |
| `<mapping.txt>` | sí | — | Ruta **en el dispositivo** de un archivo regular. Si no existe: `err no existe <ruta>`. Tamaño de 1 byte hasta 200 MiB. | `/data/local/tmp/mapping.txt` |

### Ejemplos

```powershell
tools\ctl.ps1 mapping com.example.app 1.2.3 /data/local/tmp/mapping.txt
```

### Notas y límites
- La ruta es del dispositivo, no de la PC. Desde la PC existe `tools\push-mapping.ps1 -Pkg <pkg> -Mapping <archivo-PC> [-Version v]`, que lo copia con `adb push`, codifica la versión y llama a este comando.
- Espera hasta 120 s. Relacionado: `plan` y `dump --mapping` leen un `mapping.txt` local del dispositivo directamente.

---

## `ctl plan` — Ganchos de pantalla desde el mapping.txt

Para qué sirve: planifica los ganchos de pantalla (Fragment, Navigation de androidx) a partir del `mapping.txt` de R8 y escribe un archivo de arranque para `launch --cfg`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 plan <pkg> --mapping <mapping.txt> --out <archivo>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (va en el encabezado del archivo generado). | `com.example.app` |
| `--mapping <mapping.txt>` | sí | — | `mapping.txt` de R8, ruta en el dispositivo. | `--mapping /data/local/tmp/mapping.txt` |
| `--out <archivo>` | sí | — | Archivo de arranque a escribir, ruta en el dispositivo. | `--out /data/local/tmp/app.cfg` |

### Ejemplos

```powershell
tools\ctl.ps1 plan com.example.app --mapping /data/local/tmp/mapping.txt --out /data/local/tmp/app.cfg
tools\ctl.ps1 launch com.example.app --trace --cfg /data/local/tmp/app.cfg
```

Imprime `ok <n> ganchos -> <archivo>` y, antes, un `[aviso] gancho omitido: …` por cada gancho que no se pudo planear.

### Notas y límites
- Los dos flags son obligatorios y van con valor; si falta uno o hay un flag desconocido, `usage` (código 2).
- El archivo contiene líneas `hook <línea>`, `inc <p>`, `exc <p>`.

---

## `ctl dump` — Volcar la traza de un pid

Para qué sirve: vuelca traza y ganchos en texto hablando **directo con el agente de un pid** (sin pasar por la app Inspector). Pensado para pruebas e2e y para ver tráfico en vivo.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace] [--pretty] [--bytes] [--net] [--headers] [--hooks-file <archivo>] [--mapping <mapping.txt>]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pid>` | sí | — | Pid entero del proceso con agente (de `agents` o `sessions`). Si no es un número, `usage`. | `12345` |
| `<segundos>` | sí | — | Cuánto tiempo escucha antes de cerrar (entero). Pasado ese tiempo se cierra la conexión. | `20` |
| `--include <prefijo>` | no | preset de exclusión | Filtro de inclusión; se repite. Sin ningún `--include` se aplica el preset de exclusión de la app (`android.`, `androidx.`, `java.`, `kotlin.`, `com.google.`…). | `--include com.example.app.` |
| `--limits <n>` | no | del agente | Tope de bytes de cadenas (entero). | `--limits 4096` |
| `--no-trace` | no | traza activa | No manda START: solo ganchos (siempre activos). | `--no-trace` |
| `--pretty` | no | formato estable | Ganchos como `[categoría] nombre #obj valores`. | `--pretty` |
| `--bytes` | no | apagado | Bytes completos (`bytes[N] n=K trunc=0\|1 "…"`) y líneas `DROPPED`. | `--bytes` |
| `--net` | no | apagado | Ganchos de red decodificados (HTTP, WebSocket…), una línea por intercambio. | `--net` |
| `--headers` | no | apagado | Implica `--net`; añade las cabeceras (`    > nombre: valor` del pedido, `    < nombre: valor` de la respuesta). | `--headers` |
| `--hooks-file <archivo>` | no | — | Archivo **del dispositivo**: una línea de la gramática de ganchos por renglón (sin vacías ni `#`); se mandan como HOOKS_ADD (hasta 64 líneas y 64 KiB por lote; si hay más, varios lotes con aviso). | `--hooks-file /data/local/tmp/hooks.txt` |
| `--mapping <mapping.txt>` | no | — | Archivo del dispositivo: planea los ganchos de androidx (Fragment, Navigation), traduce los `--include` y desofusca las clases. | `--mapping /data/local/tmp/mapping.txt` |

### Ejemplos

```powershell
tools\ctl.ps1 dump 12345 20 --net --headers
```

Durante 20 segundos imprime una línea por intercambio de red y bajo cada una sus cabeceras; al cerrar, avisa si el agente descartó eventos.

### Notas y límites
- Si el agente no manda HELLO en 10 s falla con un mensaje: el agente atiende a **un solo cliente**; si la burbuja del Inspector está conectada a esa app, ciérrala o detén la sesión. También falla si el agente habla un protocolo más nuevo que el de este `InspectorCtl`.
- No pasa por la app Inspector: no necesita el servicio de accesibilidad.
- Un flag con valor sin valor o desconocido imprime el `usage` (código 2).
- Parientes que hablan directo con un pid: `mem` y `ivs` (con `--steps <archivo>`), documentados en [memoria](ctl-memoria.md) e [intervenir](ctl-intervenir.md).
