# Referencia del CLI `ctl`

Referencia de todos los comandos de `InspectorCtl` (el CLI que corre como root en el dispositivo) tal como los acepta el código. Para el mismo trabajo desde un agente de IA usa el servidor MCP: [`mcp-app-inspector.md`](mcp-app-inspector.md). Para el formato binario agente ↔ Inspector, [`protocol.md`](protocol.md).

## 1. Cómo se invoca

`InspectorCtl` es la clase `com.lordmacu.inspector.daemon.InspectorCtl`; se ejecuta en el dispositivo con `app_process` tomando el CLASSPATH del APK del Inspector. Desde la PC se usa el envoltorio `tools/ctl.ps1`:

```powershell
$env:ANDROID_SERIAL = "SERIAL"      # serie del dispositivo (no hay parámetro -Serial)
tools\ctl.ps1 <comando> <pkg> [argumentos...]
```

- El dispositivo se elige con `$env:ANDROID_SERIAL`. Si no está definida, el script usa el único dispositivo listo de `adb devices`; con varios conectados falla y los nombra (`Resolve-DeviceSerial` en `tools/device.ps1`, misma regla que el CLI de Node y `start-daemon.ps1 [-Serial s]`). El `adb` sale de `$env:ANDROID_HOME` (o `%LOCALAPPDATA%\Android\Sdk`).
- Cada argumento debe cumplir `^[A-Za-z0-9_.:/=,@%+$-]+$`; si no, el script responde `argumento no permitido: ...` y sale con 2. Todo lo demás (espacios, comillas, `#`, `*`, `[`, `;`, `"`) viaja **codificado en `%XX`** (bytes UTF-8 en hexadecimal; `%20` = espacio, `%22` = comilla, `%23` = `#`, `%2A` = `*`).
- `ctl.ps1` codifica solo estos argumentos (el resto los pones tú ya codificados). Codifica en `%XX` todos los bytes UTF-8 salvo letras, dígitos, `.`, `-` y `_`:
  - `heap-text <pkg> <texto>`: el texto (máx. 128 caracteres; vacío da `Escribe qué buscar`).
  - `find-value <pkg> <sesión> <texto>`: el texto (máx. 128).
  - `heap`, `statics`, `object` cuya clase (tercer argumento) lleva `[` o `;` (`[I`, `[Ljava/lang/String;`): la clase, conservando el `@hash` final.
  - `capture` y `captures`: el valor de `--sig` y de `--text`.
  - `net-capture-rule <pkg> <patrón>`: el patrón de URL (no `list` ni `clear`); con `clear <patrón>`, también ese patrón.
  - `get <pkg> <objetivo>`: el objetivo.
  - `call <pkg> <Clase.método> <args-JSON>`: los argumentos JSON (si el cuarto argumento no empieza por `--`) y el valor de `--on` y de `--sig`.
  - `read-file <pkg> <ruta>` y `sqlite <pkg> <db> <SQL>`: la ruta, la base y el SQL.
  - `native-hook … --dump <valor>`: el valor (`->` sería una redirección en el `sh` del dispositivo).
  - `native-find <pkg> <texto> --text`, `ui-input … --text`, `trace … --match`/`--match-re`, `state-search <pkg> <sesión> <texto>`, `state-history <pkg> <sesión> <id>`, `state watch|unwatch <id>`, `state … --sig`/`--class`: el texto o id. Escríbelo normal: un `%XX` ya puesto se codifica otra vez.
- Todo lo demás se codifica a mano, por ejemplo: valor de `rule`, patrón/cabeceras/cuerpo de `net-rule`, `--sig` y `--if` de `bp`/`rule`, `*` de `net-rule` (como `%2A`).
- Los archivos que reciben `--steps`, `--cfg`, `--hooks-file`, `--mapping`, `--out`, `--body-file` y el `mapping.txt` de `mapping` son **rutas en el dispositivo**, no en la PC (ctl corre allí).
- `snapshot <pkg> --png <archivo-en-la-PC>`: la ruta de la PC la maneja el script (ctl deja la imagen en un temporal del dispositivo, el script la baja con `adb exec-out` y la borra).
- `alloc` imprime antes un aviso: mientras se graban asignaciones la app va unas 3 veces más lenta (máx. 60 s).
- Las respuestas de las consultas son JSON. Un error sale como `err <motivo>` con código de salida 1; un uso incorrecto imprime el `usage` y sale con 2.

### Sesiones: `<sesión|live>`

Muchos comandos piden `<sesión|live>`: un id numérico de sesión (> 0, el de `sessions`) o `live` para la sesión viva de esa app.

### De qué hablan los comandos

| Grupo | Habla con | Necesita |
|---|---|---|
| `launch`, `stop`, `agents` | `inspectord` (daemon root) | daemon corriendo (`tools\start-daemon.ps1`) |
| `dump`, `mem`, `ivs` | el agente de un **pid** directamente (`@inspector.<pid>`) | que ningún otro cliente esté conectado a ese agente (la burbuja, p. ej.) |
| el resto | la app Inspector (`@inspector.app`) | **servicio de accesibilidad activo**; si no, `err el servicio de accesibilidad del Inspector está apagado: actívalo en Ajustes > Accesibilidad` |

Los comandos que cambian la app (`call`, `bp`, `rule`, `net-rule`, `iv`) exigen además el permiso por app: «Permitir llamar» (`allow-call`) o «Permitir intervenir» (`iv allow`); ver [`burbuja-guia.md`](burbuja-guia.md). `ui-tap`, `ui-swipe`, `ui-input` y `native-hook set` también exigen «Permitir intervenir».

### El CLI de Node (`inspector`)

Segundo CLI, sobre el mismo socket de consultas: `node tools/inspector-cli/bin/inspector.js [--serial s] [--human] [--no-verify-peer] <comando> …` (ver [`tools/inspector-cli/README.md`](../tools/inspector-cli/README.md)). Codifica él mismo los textos (no hay lista de `%XX` que recordar) y responde JSON, o texto indentado con `--human` (solo Node). Sin `--serial` usa `ANDROID_SERIAL` o el único dispositivo conectado. Casi todo coincide con `ctl`; lo que difiere:

| `inspector` (Node) | `ctl.ps1` |
|---|---|
| `devices`, `help [tema] [sección]`, `permission <pkg> <call\|intervene> <on\|off>` | no existen (`permission` = `allow-call <pkg> on\|off` / `iv <pkg> allow on\|off`) |
| `launch <pkg> [--trace] [--main] [--native-tls] [--webview-dbg] [--memcap <módulo>] [--procs <p1,p2>] [--late] [--wait [s]]` (`--wait`: espera a una sesión viva nueva, 30 s por defecto, máx. 120, y devuelve `ready`, `sessionId`, `pid`) | `app-launch <pkg> [--trace] [--main] [--native-tls]` (sin `--wait`) |
| `reconnect <pkg> <pid>` | `app-reconnect <pkg> <pid>` |
| `screenshot <pkg> [--out f.png]` | `snapshot <pkg> --png <archivo>` |
| `tap <pkg> (--view v\|--id n) [--long]`, `swipe <pkg> …`, `input <pkg> [--view v] [--text t] [--key k]` | `ui-tap`, `ui-swipe`, `ui-input`; **ojo**: el `tap <pkg> <sesión> <n>` de `ctl` es otro comando (qué corrió tras el toque `n`) |
| `call <pkg> '<Clase.método>(<args JSON>)' [--on …\|--on-new] [--on-main] [--pin] [--timeout s] [--sig firma]` | `call <pkg> <Clase.método> <args-JSON> [mismas opciones]` |
| `find-value <pkg> "<texto>" [--where all\|trace\|heap\|captures\|state] [--after n] [--session s]` (cuatro partes) | `find-value <pkg> <sesión> <texto> [--ci]` (solo el origen) |
| `state <pkg> <sub> …` (incluye `value`, `owner`) | `state`, `state-history`, `state-search` (ver §5; `owner` = `referrers`, sin `value`) |
| `capture <pkg> --clear` (vía `raw`): vacía todas las capturas guardadas y devuelve `{cleared, applied:"relaunch"}` | igual |
| `pin`, `unpin`, `net-pin <pkg> <sesión\|live> <id> [--off]`, `net-capture-rule` | iguales |
| `raw <pkg> <cmd> [args…]`: línea directa al socket (`sessions`, `trace` con `--match <texto>` / `--match-re <regex>` (texto con %XX) para buscar métodos con su firma, `events`, `net`, `heap`, `bp`, `summary`…) | cada comando tiene su gramática |

---

## 2. Lanzar y administrar

### `launch`
Lanza una app con el inspector (la mata y la arranca con el agente cargado). Habla con `inspectord`.

```
launch <pkg> [--trace] [--main] [--exc 0|1|2] [--include <prefijo>]... [--cfg <archivo>] [--procs <p1,p2>] [--native-tls] [--webview-dbg] [--memcap <módulo>]
```

- `--trace`: grabar la traza de métodos desde el arranque.
- `--main`: incluye el hilo principal (UI) en la traza; por defecto no (trazarlo satura la UI y dispara ANR). Ver [`traza-sin-hilo-principal.md`](traza-sin-hilo-principal.md).
- `--native-tls`: captura el TLS nativo (BoringSSL/Cronet); ver [`captura-tls-nativa.md`](captura-tls-nativa.md).
- `--webview-dbg`: abre el depurador del WebView en el proceso de la app.
- `--exc 0|1|2`: excepciones. 0 apagado; 1 solo el lanzamiento (valor por defecto); 2 lanzamiento y dónde se atrapan (más lento). Cualquier otro valor da el `usage`.
- `--include <prefijo>`: prefijo de clases a trazar; se repite. (El daemon admite hasta 32, con alfabeto `A-Za-z0-9_.$`, máx. 128 caracteres.)
- `--cfg <archivo>`: archivo de arranque en el dispositivo (líneas `hook <línea>`, `inc <p>`, `exc <p>`; lo escribe `plan`). Máx. 256 KiB, UTF-8 válido, archivo regular.
- `--procs <p1,p2>`: procesos secundarios de la app a inyectar, separados por coma.
- `--memcap <módulo>`: captura el claro HTTP de un cliente **nativo que cifra en su propia lib** (Cronet/BoringSSL sin símbolos, donde `--native-tls` no llega). Engancha por GOT `memcpy`/`memmove` **de ese módulo** (p. ej. `libapp2_.so`) y emite los buffers que parecen HTTP/JSON como eventos **`events --category memcap`** (no van a `net`). Para que se graben usa **`app-launch --memcap`**, no `launch` directo. Nombre de `.so` con alfabeto `A-Za-z0-9_.+-`, máx. 128. Validado en dispositivo. Ver [`captura-tls-nativa.md`](captura-tls-nativa.md).

```powershell
tools\ctl.ps1 launch com.arkiv.player.light --trace --exc 2 --include com.arkiv.
```

### `app-launch`
Pide **a la app Inspector** (no al daemon) que lance una app; necesita el servicio de accesibilidad activo.

```
app-launch <pkg> [--trace] [--main] [--native-tls] [--late] [--webview-dbg] [--memcap <módulo>] [--procs <p1,p2>]
```

- `--trace`: traza desde el arranque (internamente `launch <pkg> 1`; sin el flag, `0`).
- `--native-tls`: captura el TLS **nativo** (BoringSSL/Cronet) que los ganchos Java no ven; apagada por defecto. Úsala **sin** `--trace` (modo liviano). Ver [`captura-tls-nativa.md`](captura-tls-nativa.md).
- `--memcap <módulo>`: captura el claro de un cliente nativo que cifra en su propia lib (GOT hook de `memcpy`), como eventos `events --category memcap`. Ver [`captura-tls-nativa.md`](captura-tls-nativa.md). Esta es la ruta que **graba** (el `launch` directo no).
- `--procs <p1,p2>`: además del principal, inyecta el agente en esos procesos hijo (nombre completo, hasta 8) y **graba cada uno como otra sesión de la app** (`sessions <pkg>`: el nombre lleva el proceso).
- `--webview-dbg`: depuración del WebView desde el arranque.
- `--late`: adjunta a la app ya abierta sin relanzarla (anti-tamper); no atiende `--procs`.
- `--main`: incluye el hilo principal (UI) en la traza; por defecto no, para no saturar la app (ANR).

```powershell
tools\ctl.ps1 app-launch com.arkiv.player.light --trace
```

### `app-reconnect`
Reconecta el Inspector a un agente **ya inyectado** en un proceso vivo, **sin relanzar** la app: recupera una sesión que se cayó (p. ej. tras una desconexión). Devuelve `{pkg, pid, started}`.

```
app-reconnect <pkg> <pid>
```

- `<pid>`: el pid de la app ya inyectada (de `sessions` o `apps`). El agente debe seguir vivo en ese pid.

```powershell
tools\ctl.ps1 app-reconnect com.arkiv.player.light 5848
```

### `stop`
Detiene la app y limpia el `wrap` del daemon.

```
stop <pkg>
```

Imprime `ok`.

### `agents`
Lista los procesos de la app (principal y los elegidos con `--procs`) que ya tienen un agente escuchando.

```
agents <pkg>
```

Imprime `ok <pid>:<proceso>,<pid>:<proceso>...` (vacío si ninguno).

### `status`
Pregunta al daemon (`inspectord`) si responde. Imprime `ok <wraps activos>`. Lo usa `tools/start-daemon.ps1` para relanzar un daemon que quedó viejo tras `install -r`: cualquier respuesta (`ok` o `err ocupado`) cuenta como vivo; en un teléfono con el módulo Magisk nunca ejecuta como root la APK de `pm path` ni lanza un daemon propio: sondea con la copia verificada (`/data/adb/inspectord/inspector.apk`) y, con `-Force` o si no responde, lo mata y espera hasta 30 s a que `service.sh` lo relance tras verificar la firma.

```
status
```

### `apps`
Lista las apps habilitadas/conocidas por el Inspector (JSON).

```
apps
```

### `prefs`, `read-file` y `sqlite`
Existen en el socket de consultas, en `ctl.ps1` y en el CLI de Node (`inspector prefs`, `inspector read-file`, `inspector sqlite`). `ctl.ps1` codifica solo `%XX` la ruta de `read-file` y la ruta y el SQL de `sqlite`: escríbelos normales (el SQL entre comillas, en una línea). Solo lectura del data dir de **una app habilitada** (el daemon, que es root, lee; el servidor de consultas no toca esos archivos). Nada fuera de `/data/data/<pkg>/`: se rechazan `..`, rutas absolutas ajenas y symlinks que salgan (se compara la ruta real). No escriben nada. Pueden contener secretos: pide solo el rango que necesites.

```
prefs <pkg> [<nombre>]
read-file <pkg> <ruta> [--offset n] [--len n] [--enc text|hex|base64]
```

- `prefs` sin nombre: `{"files":["main_prefs",...]}` (los XML de `shared_prefs/`). Con nombre: `{"name","values":{clave: valor}}` (string, número, boolean; los `set` salen como arreglo). Un XML con DOCTYPE/ENTITY se rechaza.
- `read-file`: `<ruta>` relativa al data dir (`files/x.json`, `databases/a.db`, `shared_prefs/p.xml`). `--len` 1..65536 (por defecto 4096). Respuesta: `{"pkg","path","offset","len","total","enc","data"}`; `total` = tamaño del archivo, para seguir con `--offset`. MCP: `inspector_prefs` e `inspector_file` (ambas `readOnlyHint:true`).

```
sqlite <pkg> <db> <query SQL> [--max n]
```

- `sqlite`: SQL de **solo lectura** sobre una BD del data dir, corrido **en el dispositivo** con el SQLite de Android. No baja la BD al PC: el daemon copia la BD y su `-wal` a un temporal privado y consulta la copia (la del app no se toca, se ven las escrituras aún en el WAL, y una escritura en la `query` falla por `query_only`; tope 256 MiB). `<db>` relativa al data dir (`databases/app.db`); `<query>` ≤1000 car. (schema: `SELECT name,sql FROM sqlite_master WHERE type='table'`). Respuesta `{columns, rows (máx. `--max`, def. 100), rowCount, truncated}`; texto largo recortado, BLOB como `{blob,hex}`. MCP: `inspector_sqlite` (`readOnlyHint:true`).

### `allow-call`
Enciende o apaga el permiso «Permitir llamar métodos» de una app (el mismo interruptor de la pantalla Apps). Se lee una vez por pedido: apagarlo a media llamada no la cancela.

**Apagar** (`off`) y **encender** (`on`) se aplican al instante, también desde la PC, sin confirmar en el teléfono; la app debe estar habilitada. Queda una entrada en `iv log` (origen PC) si hay sesión viva.

```
allow-call <pkg> on|off
```

---

## 3. Traza y consulta de sesiones

### `trace`
Eventos de la traza de métodos de una sesión.

```
trace <pkg> <sesión|live> [--after n] [--limit n] [--since-ms n] [--include p]
```

- `--after n`: solo eventos con seq mayor que `n` (paginación; usa el `next` de la respuesta). Por defecto 0.
- `--limit n`: cuántos devolver (1 a 2000, por defecto 200).
- `--since-ms n`: solo los de los últimos `n` ms (≥ 0).
- `--include p`: prefijo de clase/método (alfabeto `A-Za-z0-9_.$`); se puede repetir hasta 8 veces.

Cada opción se admite una vez (salvo `--include`).

### `events`
Eventos del sistema (red, UI, logs, SQL, prefs, excepciones...).

```
events <pkg> <sesión|live> [--category c] [--after n] [--limit n]
```

- `--category c`: filtra por categoría (hasta 40 caracteres `A-Za-z0-9_.-`; los nombres vienen de los ganchos de la sesión, p. ej. `net`).
- `--after n` y `--limit n`: como en `trace` (límite 1 a 2000, por defecto 200).

### `net`
Intercambios de red decodificados (HTTP, WebSocket...).

```
net <pkg> <sesión|live> [--url t] [--limit n]
```

- `--url t`: solo los que contienen `t` en la URL (hasta 300 caracteres, sin caracteres de control).
- `--limit n`: 1 a 500, por defecto 100.

### `net-get`
Detalle de un intercambio de red.

```
net-get <pkg> <sesión|live> <id> [--max-body n]
```

- `--max-body n`: tope de bytes del cuerpo (1 a 65536, por defecto 8192).

### `net-pin` (retención de una petición)
Fija un intercambio por id para que **no se evicte** del reensamblado (la ventana suelta las más viejas en apps con mucho tráfico) y `net-get` lo devuelva **sin recortar** el cuerpo. Útil para no perder un token/firma que acabas de ver.

```
net-pin <pkg> <sesión|live> <id> [--off]
```

- Sin `--off`: fija. Con `--off`: suelta.
- El id es el de `net` (estable entre consultas de la misma sesión). Se persiste por app en `files/netkeep/<pkg>.json`.

### `net-capture-rule` (retención por patrón de URL)
Guarda **req+resp completos** (sin recorte) de las URLs que casen un patrón, y las exime de la evición. El patrón casa por **subcadena** (sin distinguir mayúsculas) o como **glob** si trae `*` (viaja `%XX` desde `tools/ctl.ps1`).

```
net-capture-rule <pkg> <patrón-URL>     # añadir
net-capture-rule <pkg> list             # listar
net-capture-rule <pkg> clear [patrón]   # quitar uno (o todos sin patrón)
```

- Ejemplo: `net-capture-rule com.x api.example.com/variants` → los cuerpos de ese endpoint no se recortan ni se evictan aunque la app haga mucho tráfico después.
- Nota: no recupera bytes que el **ring** del agente ya descartó bajo carga (p. ej. `--trace` + `--native-tls` juntos); para no perder respuestas de red, usa `--native-tls` **sin** `--trace`.

### `screen`
Pantalla activa de la app (Activity/Fragment/destino).

```
screen <pkg>
```

### `ui`
Árbol de interfaz actual de la app (lo lee el servicio de accesibilidad). Trae `screenW`/`screenH` (tamaño de pantalla en píxeles) y, por nodo, `l,t,r,b` (bounds en esos píxeles) para resolver dónde tocar.

```
ui <pkg>
```

### `ui-tap`, `ui-swipe` y `ui-input`
Tocar, deslizar o escribir texto/teclas por el servicio de accesibilidad (dispatchGesture / performAction). Necesitan «Permitir intervenir» de la app (como los breakpoints y reglas). Más fiable que adivinar coordenadas: el nodo se resuelve por `viewId` o por el `id` del árbol de `ui`, y se toca/desliza desde el centro de su bounds.

```
ui-tap <pkg> (--view <viewId> | --id <n>) [--long]
ui-swipe <pkg> (--view <viewId> | --id <n>) --dir up|down|left|right [--frac 0.0-1.0] [--dur ms]
ui-swipe <pkg> --from x,y --to x,y [--dur ms]
ui-input <pkg> [--view <viewId>] [--text <texto>] [--key back|home|recents|notifications|enter]
```

- `ui-tap`: exactamente uno de `--view` (viewId completo `pkg:id/foo` o solo el sufijo `foo`) o `--id` (el `id` del nodo de `ui`). `--long` = pulsación larga (~600 ms). Devuelve el nodo tocado.
- `ui-swipe`: dos formas. **Por nodo** (`--view`/`--id` + `--dir`): desliza desde el centro del nodo en la dirección del **dedo** (`--dir`), recorriendo `--frac` del tamaño del nodo (0.05..1, por defecto 0.6) — así se hace scroll dentro de una lista/scrollview (para **bajar** por la lista el dedo va `--dir up`). **Por coordenadas** (`--from x,y --to x,y`): deslizar entre dos puntos en píxeles. `--dur` = duración del gesto (50..5000 ms, por defecto 300; más lento = menos inercia). Los dos modos son excluyentes.
- `ui-input`: `--text` escribe en el campo (con `--view` ese campo; sin él, el que tiene el foco de entrada); `--key` ejecuta una tecla/acción global. Indica `--text`, `--key`, o ambos.
- Desde la PC con el CLI de Node: `inspector tap <pkg> --id <n>`, `inspector input <pkg> --text "hola"`; captura de pantalla a un archivo: `inspector screenshot <pkg> --out shot.png` (ruta relativa al directorio actual; no pisa archivos existentes).

### `snapshot`
Instantánea de la interfaz de la app (árbol de nodos) guardada en la sesión.

```
snapshot <pkg> [--png]
```

- `--png`: además guarda la captura de pantalla. Con `ctl.ps1`: `snapshot <pkg> --png <archivo-en-la-PC>` y el PNG se baja a esa ruta. Si la pantalla estaba en negro responde `no se guardó imagen (pantalla en negro)`.

```powershell
tools\ctl.ps1 snapshot com.arkiv.player.light --png C:\temp\shot.png
```

### `sessions`
Sesiones guardadas de la app.

```
sessions <pkg>
```

### `mapping`
Sube el `mapping.txt` de R8 de una versión de la app (para desofuscar nombres).

```
mapping <pkg> <versión> <mapping.txt>
```

`<mapping.txt>` es una ruta **en el dispositivo** (archivo regular, tope `MAX_MAPPING_BYTES` del servidor). Desde la PC existe `tools\push-mapping.ps1`.

### `exceptions`
Excepciones de una sesión.

```
exceptions <pkg> <sesión|live>
```

### `follow`
Sigue un objeto por todas sus apariciones en la sesión (las primeras que el servidor limita).

```
follow <pkg> <sesión|live> <hash>
follow <pkg> <sesión|live> --method <Clase.método> --ret
```

- `<hash>`: el hash del objeto, como entero decimal.
- `--method <Clase.método> --ret`: sigue el **objeto retornado** por ese método.

### `anaperf`
Retención de escritura del indexado de análisis de la app.

```
anaperf <pkg>
```

### `dump`
Volca la traza/ganchos en texto hablando **directo con el agente de un pid** (sin pasar por la app Inspector). Útil para pruebas e2e.

```
dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace] [--pretty] [--bytes] [--net] [--headers] [--hooks-file <archivo>] [--mapping <mapping.txt>]
```

- `<segundos>`: cuánto tiempo escucha antes de cerrar.
- `--include <prefijo>`: filtro de inclusión (se repite). Sin `--include` se aplica el preset de exclusión de la app (`android.`, `androidx.`, `java.`, `kotlin.`, `com.google.`...).
- `--limits <n>`: tope de bytes de cadenas.
- `--no-trace`: no manda START: solo ganchos (siempre activos).
- `--pretty`: ganchos como `[categoría] nombre #obj valores`.
- `--bytes`: BYTES completos (`bytes[N] n=K trunc=0|1 "..."`) y líneas `DROPPED`.
- `--net`: ganchos de red decodificados, una línea por intercambio.
- `--headers`: implica `--net`; añade las cabeceras (`    > nombre: valor` pedido, `    < nombre: valor` respuesta).
- `--hooks-file <archivo>`: una línea de la gramática de ganchos por renglón (sin vacías ni `#`), se mandan como HOOKS_ADD (hasta 64 líneas y 64 KiB por lote).
- `--mapping <mapping.txt>`: planea los ganchos de androidx (Fragment, Navigation), traduce los `--include` y desofusca las clases.

Si el agente no manda HELLO en 10 s falla con un mensaje (el agente atiende a un solo cliente). Si el agente habla un protocolo más nuevo que el de este `InspectorCtl`, también falla.

```powershell
tools\ctl.ps1 dump 4242 20 --net --headers
```

### `plan`
Genera un archivo de arranque con los ganchos de pantalla planeados a partir del `mapping.txt`.

```
plan <pkg> --mapping <mapping.txt> --out <archivo>
```

Escribe `<archivo>` (líneas `hook <línea>`) y imprime `ok <n> ganchos -> <archivo>`; úsalo luego con `launch --cfg`. Ambos flags son obligatorios.

---

## 4. Memoria

Estos comandos (`heap-histo`, `heap`, `object`, `referrers`, `statics`, `heap-text`, `capture`, `captures`, `capture-get`, `alloc`) hablan con la app Inspector y exigen una **sesión viva**. Un comando ocupa una conexión hasta 60 s. Las clases se escriben con su nombre; en el sitio de las clases de arreglo se usa `[I`, `[Ljava/lang/String;` (con `ctl.ps1` se codifican solas).

### `heap-histo`
Histograma del heap: clases con más objetos/bytes.

```
heap-histo <pkg> [--top n]
```
- `--top n`: 1 a 5000, por defecto 100.

### `heap`
Instancias de una clase.

```
heap <pkg> <Clase> [--max n] [--sub]
```
- `--max n`: 1 a 1000, por defecto 200.
- `--sub`: incluye subclases.

### `object`
Abre un objeto por handle o por `Clase@hash`.

```
object <pkg> <handle|Clase@hash> [--field i] [--from n]
```
- `--field i`: abre el campo número `i` (entero ≥ 0).
- `--from n`: desde el elemento/campo `n` (paginación de arreglos o listas largas; por defecto 0).

### `referrers`
Quién retiene un objeto.

```
referrers <pkg> <handle>
```

### `pin` y `unpin`
Fijan un handle para que el GC no lo recolecte entre llamadas. Un handle **sin fijar** puede dejar de existir tras un GC: leerlo da `El objeto ya no existe (GC): fíjalo con pin o con call --pin`.

```
pin <pkg> <handle>
unpin <pkg> <handle|all>
```
- El agente guarda una referencia global del objeto; no cambia la app, solo evita que se recolecte. Tope de **256 fijados por app** (error claro al pasarlo: suelta alguno con `unpin`).
- Todo se suelta con `unpin <pkg> all` y solo al cerrar la sesión del cliente (cuando el cliente se va, el agente borra sus handles y sus fijados).
- Una clase no se fija (no se recolecta mientras la app la use). Fijar un handle ya fijado no hace nada.
- `call … --pin` fija el objeto devuelto al devolverlo. MCP: `inspector_call` con `pin: true`; `inspector_pin` {action `pin`|`unpin`, ref (o `all`)}, que no existe en `--read-only`.

```powershell
tools\ctl.ps1 call com.x com.x.Cfg.crear '[]' --pin     # devuelve handle 12, fijado
tools\ctl.ps1 unpin com.x 12
```

### `read`
En `ctl.ps1` es `read <pkg> <handle> [--offset n] [--len n] [--enc …]` (sin `--out`); `--out` es del CLI de Node (`inspector read …` o `inspector raw <pkg> read …`). Lee un valor grande de un handle (`String`, `byte[]`, `char[]` o arreglo primitivo) por rangos, sin el recorte de 8 KB.

```
read <pkg> <handle> [--offset n] [--len n] [--enc text|hex|base64]
read <pkg> <handle> --out <ruta-en-el-PC>
```
- Devuelve `{total, offset, len, kind, encoding, chunk, more}`: `total` en bytes; pagina con `--offset` hasta `more: false`. `--len` 1..16384 (por defecto 4096). `--enc` por defecto `text` para `String`/`char[]`, `hex` para `byte[]`/arreglos.
- `--out <ruta>`: vuelca TODOS los bytes a un archivo del PC (bucle de trozos en base64 que hace el cliente) y devuelve `{path, total, sha256}` sin pasar los bytes por la respuesta. La ruta se resuelve contra el directorio actual; nunca una ruta del dispositivo.

### `statics`
Campos estáticos de una clase.

```
statics <pkg> <Clase> [--field i]
```

### `heap-text`
Busca un texto dentro del heap (String, char[], byte[]).

```
heap-text <pkg> <texto-%XX> [--ci] [--hex] [--in s,c,b] [--max n] [--after n]
```
- `--ci`: ignora mayúsculas.
- `--hex`: el patrón son bytes en hexadecimal (pares `0-9a-f`, 1 a 256 bytes).
- `--in s,c,b`: dónde buscar: `s` String, `c` char[], `b` byte[] (por defecto los tres).
- `--max n`: 1 a 500, por defecto 100.
- `--after n`: sigue un recorrido recortado. El heap se recorre por páginas de unos 8 s: si la respuesta trae `truncated: true` y `scannedTo`, repite el pedido con `--after <scannedTo>` hasta que `truncated` sea `false` (sin `scannedTo`, la página llegó al máximo `--max` o falló al enviar). El orden del heap es estable entre pedidos seguidos; un GC que mueva objetos puede repetir o saltarse alguno.

```powershell
tools\ctl.ps1 heap-text com.arkiv.player.light "token" --ci --in s
```

### `capture`
Configura la captura de objetos de un método (guarda copia de `this`, argumentos y retorno cada vez que se llama).

```
capture <pkg> <Clase.método> [--sig <firma-%XX>] [--depth n] [--no-this] [--no-args] [--no-ret] [--rate n] [--off]
```
- `--sig <firma>`: desambigua sobrecargas.
- `--depth n`: profundidad de la copia, 1 a 8 (por defecto 3).
- `--no-this`, `--no-args`, `--no-ret`: no copiar `this`, los argumentos o el retorno.
- `--rate n`: tope de capturas por segundo (1 a 1000; el valor es obligatorio).
- `--off`: apaga la captura de ese método.

**Funciona en clases del framework y se arma en el arranque.** `capture` no se limita a las clases de la app: engancha también `java.*`/`android.*` (p. ej. `java.security.MessageDigest.digest`, `java.security.Signature.update`). Y si la configuras **antes** de `app-launch`, queda guardada (`applied:relaunch`) y se arma en VMInit, así que atrapa las primeras llamadas **durante el arranque** — sin "Permitir intervenir" (solo observa). Es la forma de ver el input de un hash/firma que ocurre en `onCreate`, antes de que dé tiempo a armar un `bp` o un `native-hook`.

```powershell
# 1) ANTES de lanzar (la firma cruda; ctl la codifica %XX sola en --sig de capture):
tools\ctl.ps1 capture com.x.app java.security.MessageDigest.digest --sig '([B)[B' --depth 2
# 2) lanzar: la captura dispara durante el arranque
tools\ctl.ps1 app-launch com.x.app
# 3) leer: en capture-get, copies[].step == "arg0" trae los bytes en claro que entran al hash
tools\ctl.ps1 captures   com.x.app --method java.security.MessageDigest.digest --limit 5
tools\ctl.ps1 capture-get com.x.app <id>
```

En `capture-get` cada `byte[]` de una copia sale **entero** como `{bytes:"<base64>", len, totalLen, truncated}` (no el preview de 32 B): así se reconstruye un HMAC/firma calculado en Java sin tocar BoringSSL. Engancha `javax.crypto.Mac.init` (la clave va en los args), `update` (los datos) y `doFinal` (la salida en el retorno) —o `MessageDigest.digest`/`Signature.update`— y correlaciona las tres llamadas por el `hash` de la instancia del nodo `this`. Límite: el agente topa cada `byte[]` en 16 KiB (`totalLen` dice el tamaño real; para payloads mayores usa un `bp` + `read` sobre el handle vivo).

### `captures`
Lista las capturas hechas.

```
captures <pkg> [--session id|live] [--method m] [--limit n] [--text <t-%XX> [--before id] | --after id]   # --method: Clase.método, solo el método, o el nombre de gancho de una fila (cap.Foo.m_ab12cd / capp.…); sin coincidencia = 0 filas
```
- `--session id|live`: sesión (por defecto la viva).
- `--method m`: solo ese método.
- `--limit n`: 1 a 200, por defecto 50.
- `--text <t>`: busca texto dentro de las capturas; recorre de las más nuevas a las más viejas, y la página siguiente usa `--before <next>`.
- `--after id`: paginación **sin** texto (ascendente, con el `next` de la respuesta). No se combina con `--text`; `--before` solo se usa con `--text`.

### `capture-get`
Una captura completa.

```
capture-get <pkg> <id> [--session id|live]
```

### `alloc`
Graba asignaciones de objetos durante un tiempo (la app va ~3× más lenta).

```
alloc <pkg> <seg> [--every n]
```
- `<seg>`: duración en segundos (se recorta a 60).
- `--every n`: muestrear 1 de cada `n` asignaciones (1 a 65536, por defecto 64).

### `mem` (pasos directos al agente)
Ejecuta una serie de consultas de memoria **directamente al agente de un pid**, en una sola conexión, desde un archivo de pasos.

```
mem <pid> --steps <archivo>
```

El archivo (en el dispositivo) tiene un paso por línea; se ignoran las vacías y las que empiezan por `#`. `@k` es el primer handle que devolvió el paso `k` (1 = primer paso). Cada paso espera su respuesta hasta 60 s; sale con código 1 si alguno falla.

| Paso | Sintaxis | Significado |
|---|---|---|
| `histo` | `histo top=N` | histograma (N por defecto 300) |
| `find` | `find <firma> max=N [sub] [hash=H]` | instancias de la clase (firma JVM); `max` por defecto 200; `hash` en decimal o `0x..` |
| `text` | `text "<patrón>" [ci] [hex] [in=s,c,b] [max=N]` | busca texto o bytes (patrón entre comillas; 1 a 256 bytes; `max` 100) |
| `classes` | `classes <firma>` | clases que coinciden |
| `open` | `open @k [field=i\|nombre] [from=n]` | abre el objeto del paso `k`; el campo puede ser índice o nombre |
| `refs` | `refs @k [max=N]` | retenedores (`max` 100) |
| `alloc-start` | `alloc-start every=N ms=M` | inicia grabación de asignaciones (por defecto 64 y 10000 ms) |
| `alloc-stop` | `alloc-stop` | la detiene |
| `methods` | `methods <firma> [inherited]` | métodos de la clase |
| `call` | `call [main] [static] <clase> <método> <firma> [on=@k] [timeout=ms] <args>` | llama un método; los args se leen según la firma (enteros, `true`/`false`, `null`, `@k` para objetos, texto para String) |
| `sleep` | `sleep <ms>` | espera, mostrando lo que llegue |

Salida: líneas `[mem] ...`, `[methods] ...`, `[call] ...`.

```text
# pasos.txt
find Lcom/arkiv/Sesion; max=5
open @1 field=token
```
```powershell
tools\ctl.ps1 mem 4242 --steps /data/local/tmp/pasos.txt
```

### Memoria nativa: `modules`, `native-read`, `native-find`
Leer y buscar en la memoria de cualquier `.so` del proceso (solo lectura). Detalle y ejemplos en [`memoria-nativa.md`](memoria-nativa.md).

```
modules <pkg> --pid N --regions [--all] [--from 0xA] [--to 0xB]   # regiones de memoria {address,size,perms,label} de otro proceso (solo escribibles salvo --all; tope 200, sigue con --from nextFrom)
modules <pkg> [--pid N | --procs]                          # .so cargados: name, base, size, path; --pid = otro proceso de la app; --procs = lista procesos {pid, ppid, name, main}
native-read <pkg> <módulo+0xOFF | 0xADDR> <len> [--pid N]  # leer bytes (len 1..65536); --pid: otro proceso de la app (vía root, sin agente ni sesión)
native-find <pkg> <patrón> [--text] [--module <lib.so>] [--max n] [--from 0xA] [--to 0xB] [--after 0xC (= scannedTo previo)] [--pid N]   # buscar hex/texto (1..256 B)
native-hwbp <pkg> <0xADDR> --pid N [--type x|w|rw] [--count 1..64] [--timeout 1..30000] [--len 1|2|4|8]   # HW bp agentless por pid; vuelca registros por hit
native-hwbp ... [--deref reg:off:len,…] [--ret]            # v2: vuelca memoria por hit / sample al retorno (deref usa regs de ENTRADA → vuelca el buffer de salida)
#   chase: --deref reg:off:8@off2:len2  = en reg+off hay un PUNTERO; vuelca len2 bytes desde *ptr+off2 (std::string larga en x0: x0:0x10:8@0:64)
native-hwbp-watch <pkg> <0xADDR> --pid N [flags] [--follow-threads] [--stop]   # persistente (timeout hasta 600000) -> {token}; --stop = congela (SIGSTOP) en el 1er hit
native-hwbp-poll <pkg> --token t                            # -> {done, samples}
native-hwbp-stop <pkg> --token t                            # -> {stopped:true}
native-hwbp-resume <pkg> --pid N                            # reanuda (SIGCONT) un proceso congelado por --stop -> {resumed:true}
pcap <pkg> --port n [--host ip] [--iface i] [--seconds 1..120] [--max 1..4000] [--out <archivo-en-la-PC>]   # captura de red -> {devicePath, packets}; con --out ctl.ps1 baja el .pcap al PC
pdump <pkg> <0xADDR> <len> --pid N [--out <archivo-en-la-PC>]   # volcado de una región -> {devicePath, bytes}; con --out ctl.ps1 lo baja al PC
dex-scan <pkg> [--all] [--from 0xA] [--to 0xB] [--max n]  # dex en memoria (magic + cabecera válida); pagina con nextFrom
native-read <pkg> <0xADDR> <len> --b64                      # solo {address,length,b64} (sin hex/ascii)
inspector dex-dump <pkg> --out <dir> [--list] [--all] [--from 0xA] [--to 0xB]   # (CLI de Node) baja cada dex a <dir>/dex-<addr>.dex; sin bytes en la salida
classes <pkg> --assignable-to <clase|interfaz> [--in-app] [--from n] [--max n]   # clases cargadas asignables (subclases transitivas, sin la propia); alternativas excluyentes: --implements <interfaz> | --returns <retorno JNI> | --declares <método> | --annotated <tipo de anotación>
classes <pkg> --declares <método> [--in-app] [--from n] [--max n]   # qué clases declaran ese método (nombre exacto, sin clase; con 0 argumentos también; sin <init>); un nativo no se arma por breakpoint: se cuenta en nativeSkipped (usa native-hook)
capture <pkg> --declares <método> --in-app [--arm] [--from n] [--max n]   # dry-run / arma ese método en todas las clases de la app que lo declaran (tope 64, firma exacta); comparte conjunto con --returns (armar uno reemplaza al otro)
classes <pkg> --annotated <tipo de anotación (subcadena)> --in-app [--from n] [--max n]   # clases del loader de la app con esa anotación en clase, método, campo o parámetro (p. ej. retrofit2.http. o SerializedName); salida annotations:[{member, kind class|method|field|parameter, text}] por clase, y en methods los métodos anotados. Solo retención RUNTIME; por reflexión: ART resuelve los valores de las anotaciones de TODAS las clases de la app al leerlas, así que un valor enum o Class inicializa ese tipo (corre su <clinit>, código de la app; verificado en e2e); la respuesta lo avisa en `note`. Si una clase tiene demasiadas anotaciones, una entrada kind `omitted` lo indica. Los kinds `incomplete` (plazo agotado) y `error` (la reflexión falló en esa clase, p. ej. por una dependencia ausente) son avisos, no coincidencias: no cuentan en `total`, y distinguen "no casa" de "no se pudo inspeccionar". tools/ctl.ps1 no deja pasar `*` (usa `.` para cualquiera)
```

En `native-read` y `native-find --module`, el `<módulo>` es el basename (`libfoo.so`) o una **ruta parcial con `/`** (`conscrypt/lib64/libcrypto.so`) para desambiguar dos del mismo nombre; con `/` casa por sufijo de la ruta completa (que ves en `modules`).

---

## 5. Análisis

### `find-value`
Dónde salió un valor en la sesión (traza, red, capturas).

```
find-value <pkg> <sesión|live> <texto> [--ci]
```
- `--ci`: ignora mayúsculas (las capturas siempre las ignoran). Texto máx. 128 caracteres; con `ctl.ps1` se codifica solo.

### `profile`
Dónde gasta tiempo la app (métodos por tiempo propio).

```
profile <pkg> <sesión|live> [--tid t] [--top n] [--app]
```
- `--tid t`: solo ese hilo (> 0).
- `--top n`: cuántos métodos (1 a 200, por defecto 20).
- `--app`: solo código de la app (paquete = applicationId); con R8 y sin mapping queda vacío. La app va primero.

### `jank`
Árbol de llamadas, tiempos y tirones del hilo principal.

```
jank <pkg> <sesión|live>
```

### `taps`
Lista de toques y cambios de pantalla de la sesión.

```
taps <pkg> <sesión|live>
```

### `tap`
Qué corrió tras el toque número `n`.

```
tap <pkg> <sesión|live> <n>
```

### `state`, `state-history`, `state-search` (estado en vivo)
Vigilar campos, contenedores y memoria nativa, y leer su historial. No exigen «Permitir intervenir»; máx. 32 vigilancias por app. Detalle y recetas: [`estado-en-vivo.md`](estado-en-vivo.md). `ctl.ps1` codifica solo los ids, el texto, `--sig` y `--class` de estos comandos: escríbelos normales (`Clase.*`, `Clase.m@return`, `token abc`).

```
state <pkg> <sesión|live>                                   # valores actuales
state <pkg> list                                            # vigilancias y su estado
state <pkg> watch <Clase.campo|Clase.*> [--initial] [--full]
state <pkg> watch <Clase.método@return> [--sig <firma>]
state <pkg> unwatch <id>
state <pkg> frameworks on|off
state <pkg> from-view [--class <clase>] [--watch]
state <pkg> watch-native <módulo+0xOFF|0xADDR> <len> [--hw | --poll ms]
state-history <pkg> <sesión|live> <id> [--obj n] [--after n] [--limit n]
state-search <pkg> <sesión|live> <texto> [--ci] [--after n] [--limit n]
```

- `watch --initial` emite también el valor actual de las instancias existentes; `--full` hace que ese campo emita el valor completo (hasta 64 KiB). `@return` vigila el valor que devuelve un método; `--sig` (firma JNI) desambigua sobrecargas.
- `from-view`: busca los `RecyclerView` vivos (`--class` = otra clase; sin `.` se entiende `androidx.recyclerview.widget.<clase>`) y devuelve candidatos `{recycler, adapter, field, tipo, size, elemento}` leyendo solo campos del adapter; con `--watch` los vigila ya y, si es un `ListAdapter`, enciende `frameworks`.
- `watch-native`: `<len>` 1 a 4096; `--hw` watchpoint de hardware (1/2/4/8 bytes alineados, con escritor); `--poll ms` sondeo (mínimo 20, por defecto 100); son excluyentes. El `<módulo>` del `módulo+0xOFF` admite ruta parcial con `/` para desambiguar dos del mismo nombre.
- `state-history`: `--limit` 1 a 2000 (por defecto 200); `--obj` filtra un objeto; `--after` = el `next` de la respuesta.
- `state-search`: `--limit` 1 a 500 (por defecto 50); `--ci` no distingue mayúsculas. Si hay más coincidencias que `--limit`, o se agota el plazo de la búsqueda, devuelve `truncated: true` y `scannedTo`; con más coincidencias que `--limit`, `scannedTo` es el `seq` de la última devuelta. Se sigue con `--after <scannedTo>` hasta que `truncated` sea `false`.
- El valor completo de un evento (`--full`) se lee por trozos con `state-value <pkg> <sesión|live> <seq> [--offset n] [--limit 1..16384]` (por defecto 4096).

### `summary`, `trace-set`, `methods-live`

```
summary <pkg> <sesión|live>                                  # resumen de la sesión
trace-set <pkg> [--on | --off] [--include p1,p2] [--exclude p1,p2]   # traza en vivo; al menos uno; hasta 32 prefijos por lista
methods-live <pkg> [--after n] [--limit 1..500]              # métodos vistos (def. 200); pagina con next -> --after
```

---

## 6. API para la PC: leer y llamar

### `get`
Lee el valor de un objetivo (campo estático, objeto vivo...).

```
get <pkg> <objetivo>
```
El objetivo (`#n`, `Clase@hash` o un nombre de campo; alfabeto `#A-Za-z0-9_.$@`, hasta 500) se codifica solo con `ctl.ps1`.

### `methods`
Métodos de una clase.

```
methods <pkg> <Clase> [--inherited]
```
- `--inherited`: incluye los heredados.

### `call`
Llama a un método de la app dentro de su proceso (exige «Permitir llamar»).

```
call <pkg> <Clase.método> [<args-JSON>] [--on #n|Clase@hash | --on-new] [--on-main] [--pin] [--timeout s] [--sig firma]
```
- `<args-JSON>`: arreglo JSON de argumentos (empieza por `[`, hasta 3500 caracteres).
- Receptor del método (uno de tres): **estático** (sin flag) · **instancia existente** (`--on #n` o `--on Clase@hash`, un objeto vivo) · **instancia nueva** (`--on-new`).
- `--on-new`: el agente crea una instancia temporal de la clase con su constructor sin argumentos (`<init>()V`) y llama el método sobre ella. Alternativa a `--on` cuando no tienes un handle vivo. La clase debe tener constructor público sin argumentos; si no lo tiene o falla, error de semántica (status 6: "la clase no tiene constructor sin argumentos" / "el constructor falló al crear la instancia"). No se combina con `--on`; para métodos estáticos no hace falta ninguno.
- `--on-main`: ejecuta en el hilo principal.
- `--pin`: fija el objeto devuelto (su handle sobrevive a los GC hasta `unpin` o hasta cerrar la sesión; ver `pin`). Si no se puede fijar (tope de 256), la llamada igual corre y la respuesta trae `note`.
- `--timeout s`: 1 a 60 s (por defecto 5).
- `--sig firma`: desambigua sobrecargas (hasta 600 caracteres).
- En los argumentos, un texto `"#12"` o `"Clase@hash"` es **texto** para parámetros String/Object. Para pasar un objeto vivo usa `{"ref":"#12"}` o `{"ref":"Clase@hash"}`.
- Arreglos literales (el agente los crea con JNI antes de llamar; el tipo debe casar con la firma, si no hay un error claro): `{"bytes":"<base64>"}` o `{"hex":"0102ff"}` → `byte[]`; `{"ints":[1,2]}` → `int[]`; `{"longs":[1,2]}` → `long[]`; `{"strings":["a","b"]}` → `String[]` (sin null dentro). Tope de 1 MiB decodificado por argumento; en la práctica manda el de 3500 caracteres de `<args-JSON>` (unos 2,6 KB de bytes en base64 o 1,7 KB en hex). Ejemplo: `call <pkg> com.x.Hash.sha '[{"hex":"68656c6c6f"}]'`.

```powershell
tools\ctl.ps1 call com.arkiv.player.light com.arkiv.Cfg.valor '[1,"a",{"ref":"#12"}]' --on-main --timeout 10
tools\ctl.ps1 call com.arkiv.player.light com.arkiv.Cfg.valor '[]' --on-new
```

---

### WebView por CDP (`inspector_webview`, solo MCP)

No es un comando de `ctl`: lo ofrece la herramienta MCP `inspector_webview` (ver [mcp-app-inspector.md](mcp-app-inspector.md)). Sirve para **cualquier app con WebView**, parametrizada por `pkg` o por `pid` (el del proceso del WebView, que puede no ser el principal): hace `adb forward` al socket DevTools (`webview_devtools_remote_<pid>`, o `<proceso>_devtools_remote`) y habla CDP. **Requiere el depurado del WebView habilitado** (`action=enable`, que usa `call`, o que la app ya lo active). Acciones: `enable`, `targets`, `eval`, `network`, `navigate`, `reload`, `close`.

## 7. Intervenir

Todo esto exige «Permitir intervenir» de esa app (se aplica al relanzar). `iv allow on|off` se aplica al instante desde la PC, sin confirmar en el teléfono, y queda en `iv log` (origen PC). Los textos van en `%XX`. Los comandos `bp`/`rule`/`iv` esperan hasta 75 s; `net-rule`, 40 s.

### `bp` (puntos de parada)

```
bp <pkg> set <Clase.método> [--sig s] [--line n] [--once] [--main] [--timeout s] [--if c]
bp <pkg> list
bp <pkg> clear <id|all>
bp <pkg> resume <parkId|all> [over|into|out]
bp <pkg> hold <parkId|all>          # renueva el plazo de un hilo detenido (tope duro 5 min); wait y frame también lo renuevan
bp <pkg> frame <parkId> <n>
bp <pkg> set-local <parkId> <n> <slot> <valor>
bp <pkg> wait [--timeout s]
```

- `set`: crea un punto de parada. `--sig s` desambigua; `--line n` (≥ 1) para parar en una línea (sin él, en la entrada); `--once` se dispara una sola vez; `--main` solo en el hilo principal; `--timeout s` segundos antes de soltarlo solo (0 a 600; 0 = por defecto); `--if c` condición (ver [Condiciones](#condiciones---if-de-bp-y-rule)).
- `list` / `clear <id>`: listar / quitar (`id` 1 a 65535; 65472 a 65535 son los pre-armados).
- **Pre-armado**: `set` y `clear all` funcionan sin sesión viva. Cada `set` queda guardado por app (máx. 64; mismo método+firma+línea reemplaza) y viaja en el archivo de arranque de cada `app-launch`, ya traducido a nombres del dex con el mapping. El agente lo pone en VMInit si la clase ya está preparada, o en su `ClassPrepare`; recibe ids desde 65535 hacia abajo. Sin sesión, `set` devuelve `{id:null, applied:"relaunch"}`; con sesión, `applied:"now"` (y también queda guardado). Si el hilo se detiene antes de que conecte la PC, el aviso de pausa se repite al conectar: `list`/`wait` lo ven y `resume` lo suelta. Uno que no se puede resolver (sin `--sig` y con varias sobrecargas, o sin mapping) no viaja y la sesión avisa «Punto de parada X sin pre-armar». `clear <id>` quita el vivo; solo `clear all` borra los guardados. Requiere «Permitir intervenir» al lanzar.
- `resume <parkId|all> [over|into|out]`: continúa un hilo detenido (o todos con `all`). Sin modo continúa; `over` paso por encima, `into` entrar, `out` salir.
- `frame <parkId> <n>`: variables del marco `n` (0 a 255) de un hilo detenido.
- `set-local <parkId> <n> <slot> <valor>`: cambia la variable local `slot` (0 a 65535) del marco `n`. `<valor>`: `99`, `1.5`, `true`, `null`, `"texto"` o `#handle` (en `%XX`).
- `wait [--timeout s]`: espera a que un hilo se detenga (1 a 60 s, por defecto 60).

```powershell
tools\ctl.ps1 bp com.arkiv.player.light set com.arkiv.Auth.login --once --main
tools\ctl.ps1 bp com.arkiv.player.light wait --timeout 30
tools\ctl.ps1 bp com.arkiv.player.light resume all
```

### `rule` (reglas de valores)

```
rule <pkg> return <Clase.método> <valor> [--sig s] [--if c] [--once]
rule <pkg> arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once]
rule <pkg> list
rule <pkg> clear <id>
```

- `return`: hace que el método devuelva `<valor>` sin ejecutarse.
- `arg <n>`: cambia el argumento `n` (0 a 254) por `<valor>`.
- `--sig s`, `--if c`, `--once`: como en `bp`.
- `<valor>`: `99`, `1.5`, `true`, `null`, `"texto"` o `#handle`, siempre en `%XX` (por ejemplo `%22hola%22`, `%2312`).

### Condiciones (`--if`) de `bp` y `rule`

Una sola comparación, evaluada en cada disparo **antes** de parar o aplicar la regla. Si no se cumple, el disparo se ignora.

```
<origen> (==|!=) <literal>
origen  = argN                                   parámetro N del método, desde 0 (sin contar this)
        | argN.<campo>:<tipo>[.<campo>:<tipo>…]   campo de un parámetro objeto (1 a 3 saltos)
        | this.<campo>:<tipo>[.<campo>:<tipo>…]   campo de la instancia (1 a 3 saltos; no vale en métodos static)
literal = entero (int/long) | true | false | null | "texto" (escapes \" \ 
 	)
```

- **Leer campos del objeto:** `this.x` o `argN.x` siempre llevan el **descriptor JNI** del campo (`:I`, `:J`, `:Z`, `:Ljava/lang/String;`, `:[I`, `:La/B$C;`…). El campo se busca por nombre **y** descriptor en la clase real del objeto y sus superclases, y solo entre los campos de instancia (no estáticos). Los saltos intermedios deben ser objetos: `this.mItems:Ljava/util/List;.size:I==0`.
- **Nombres ofuscados:** el campo se busca con el nombre que tiene en el dex. En una app con R8 usa el nombre ofuscado (`this.a:I`), no el del `mapping.txt`. Para ver los nombres reales usa `inspector_object`/`object` sobre una instancia, o `statics`.
- **Cómo compara:**
  - Entero contra `int/long/short/byte/char` (el `char` como su código) o contra `float/double` (por valor).
  - `true`/`false` solo contra `boolean`.
  - `"texto"` contra un `java.lang.String` (por contenido; contra `null` da falso).
  - `null` contra cualquier objeto o String.
- **Ilegible = no se cumple, también con `!=`.** Cuenta como ilegible un salto sobre `null`, un campo que no existe con ese nombre y descriptor, `this` en un método static, o tipos que no se comparan (un objeto contra `"texto"`, un `boolean` contra un entero).
- **No existen** `&&`, `||`, `<`, `>`, decimales (`1.5`) ni hexadecimal (`0x10`). Mayúsculas y minúsculas importan (`TRUE` no es un literal).
- `argN` fuera de rango se rechaza al dar de alta: "condición: el método no tiene el argumento N".
- **Con `--line n`:** `argN` lee el registro del parámetro tal como está en esa línea. Si el método lo reasignó, o el compilador reutilizó ese registro para otra variable, se lee eso (o resulta ilegible). Para condiciones fiables usa la entrada del método (sin `--line`).
- **En el CLI** la condición va en `%XX` (espacios → `%20`, `"` → `%22`, `;` → `%3B`, `(` → `%28`, `[` → `%5B`). El MCP (`condition`) y el panel web la codifican solos.
- **Costo:** los campos se buscan con JVMTI en cada disparo, sin caché. En métodos muy calientes, una condición sobre campos cuesta más que una sobre `argN`.

Ejemplos (sin codificar):

```
arg0 == 21
arg1 != null
arg0 == "user@x.com"
this.token:Ljava/lang/String; != null
this.mState:I == 3
arg0.headers:Lokhttp3/Headers;.namesAndValues:[Ljava/lang/String; != null
```

Casos válidos e inválidos completos (compartidos por las pruebas de C++ y Kotlin): `agent/test/data/conditions.txt`.

```powershell
tools\ctl.ps1 rule com.arkiv.player.light return com.arkiv.Premium.activo true
```

### `net-rule` (respuestas de red falsas)

```
net-rule <pkg> <MÉTODO|%2A> <patrón> [--status n] [--header K:%20V]... [--body t | --body-file <ruta>] [--once]
net-rule <pkg> list
net-rule <pkg> clear <id>
```

- `<MÉTODO|%2A>`: método HTTP en mayúsculas (`GET`, `POST`...) o `%2A` (`*`) para cualquiera.
- `<patrón>`: patrón de la URL, en `%XX`.
- `--status n`: código (100 a 599, por defecto 200).
- `--header K:%20V`: cabecera (`nombre: valor` con el espacio codificado); se repite.
- `--body t`: cuerpo en texto (`%XX`). `--body-file <ruta>`: cuerpo desde un archivo **del dispositivo** (hasta 1 MiB; no cabe en la línea). Son excluyentes.
- `--once`: se sirve una sola vez.

HTTP/2 se modifica forzando HTTP/1.1 en conexiones nuevas; las conexiones NIO no se pueden modificar.

### `native-hook` (ganchos nativos arbitrarios)
Engancha **cualquier** función nativa de un `.so` y vuelca sus registros en cada llamada (salen por `events --category nhook`). Detalle, patrones y trampas en [`hooks-nativos.md`](hooks-nativos.md).

```
native-hook <pkg> set <módulo> <símbolo|patrón|0xADDR|+0xOFF> [--dump x0:32,...] [--max-hits n] [--hw] [--all]
native-hook <pkg> list
native-hook <pkg> clear <id|all>
```

- `<módulo>`: basename del `.so` (`libcrypto.so`) o una **ruta parcial con `/`** para desambiguar dos con el mismo nombre (`conscrypt/lib64/libcrypto.so`; casa por sufijo de la ruta completa, estable entre arranques). El mismo selector vale en `native-read`, `native-find --module` y `state watch-native`.
- `<símbolo>`: nombre de una función exportada por el módulo (`SHA256_Init`; `sym:NOMBRE` si es solo hex). Las internas sin exportar van con `+0xOFF`.
- `--all`: si el símbolo/patrón/offset casa en **varios** módulos (mismo nombre en apex y en el APK), engancha en **todos** (una ranura por módulo) en vez de rechazar por ambiguo; el `where` de cada disparo dice en qué `.so` cayó. Ver [`hooks-nativos.md` → Varios módulos](hooks-nativos.md#varios-módulos-con-el-mismo-nombre).
- `--dump`: registros a volcar: `REG`, `REG:bytes`, `REG+OFF:bytes` o `REG[+OFF](->|=>)+OFF[(->|=>)+OFF...]:bytes` (`REG+OFF` = el valor arranca en REG+OFF; hasta 4 saltos; cada salto lee el valor actual y suma OFF: `->` lee 8 B, `=>` lee 4 B = ref de ART; `x0+0xc10->+0:256` = 256 B en `*(u64*)(x0+0xc10)`; `x2=>+12:256` = slot → objeto → datos de un `byte[]`, verifícalo en el dispositivo), deref ≤ 8192 B, evento ≤ 16 KiB con recorte `...+N`. `x0..x30`, `sp`, `pc` (inline y `--hw`). Token **`ret`** (solo `--hw`): captura-EN-RETORNO — los registros del `--dump` se leen a la ENTRADA y `ret` es el valor devuelto (`w0`) al salir; para funciones cuyo buffer de salida solo tiene el claro al retornar (p. ej. `SSL_read`: `--dump 'x0,x1:4096,ret'`). En PowerShell cita el valor: `--dump 'x0:256,x24'`. Gramática completa en [`hooks-nativos.md`](hooks-nativos.md).
- `--hw`: breakpoint de **hardware** (no modifica `.text`, invisible al chequeo de integridad de libs anti-tamper). Sin él, inline-hook (rápido pero detectable).
- **Reconstruir** desde los eventos `nhook` de la sesión (HMAC, TLS en claro request/response de `SSL_write`+`SSL_read`, o datagramas UDP) se hace con el **tool MCP** `inspector_native_hook` (`action:"reconstruct"`, `algo:"hmac-sha256"|"tls"|"udp"`), sin tocar el dispositivo; no hay subcomando `ctl` equivalente. Ver [`hooks-nativos.md`](hooks-nativos.md).
- **Pre-armado**: `set` funciona sin sesión viva (devuelve `applied:"relaunch"`, `id:null`); cada `set` queda guardado por app (máx. 8) y se arma en cada `app-launch` antes de que la app use la lib (VMInit, al volver `loadLibrary` o por sondeo). `clear all` borra los guardados; `clear <id>` solo el vivo. Ver [`hooks-nativos.md` → Pre-armar](hooks-nativos.md#pre-armar-antes-de-lanzar).
- Hw: hasta 8 entradas en total (tabla del agente) compartidas por `native-hook --hw` y `state … --hw`; la CPU limita cada tipo por separado: `state --hw` usa watchpoints (~4; el 5º se rechaza con «sin ranura de depuración libre…») y `native-hook --hw` usa breakpoints de ejecución (banco aparte, ~6 en arm64 según la CPU). Varios `--hw` (unos 6, según la CPU) + `events --category nhook` por timestamp = traza nativa ordenada.

### `iv` (estado de la intervención)

```
iv <pkg> status
iv <pkg> undo-all
iv <pkg> log [--session id] [--after seq] [--limit n]
iv <pkg> allow on|off
```

- `status`: reglas, puntos y hilos detenidos actuales.
- `undo-all`: quita todo y reanuda los hilos.
- `log`: registro de intervención (`--session` id o `live`; `--after seq`; `--limit` 1 a 1000, por defecto 200).
- `allow on|off`: cambia el permiso «Permitir intervenir» de la app.

### `ivs` (pasos directos al agente)
Igual que `mem`, pero para intervención; **solo funciona si el cfg tiene `allow intervene`**.

```
ivs <pid> --steps <archivo>
```

Un paso por línea (sin vacías ni `#`). Cada comando espera su respuesta hasta 30 s; las reglas y puntos se numeran 1, 2, ... por tipo. `<valor>` = `99`, `true`, `null`, `"texto"` (con `%XX` dentro de las comillas) o `#handle`; `@k` = parkId que guardó el `wait-park` del paso `k`.

| Paso | Sintaxis |
|---|---|
| `rule-return` | `rule-return <clase> <método> <firma> <valor> [if=<cond>] [once]` |
| `rule-arg` | `rule-arg <clase> <método> <firma> <n> <valor> [if=<cond>] [once]` (`n` 0 a 255) |
| `rule-clear` | `rule-clear <id>` |
| `net-rule` | `net-rule <MÉTODO\|*> <patrón> <archivo> [once]` (`<archivo>` = respuesta HTTP/1.1 completa, en el dispositivo) |
| `net-rule-clear` | `net-rule-clear <id>` |
| `bp` | `bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>]` |
| `bp-clear` | `bp-clear <id>` |
| `wait-park` | espera el próximo hilo detenido |
| `resume` | `resume @k\|all\|<parkId> [continue\|into\|over\|out]` |
| `frame` | `frame @k [depth=<n>]` |
| `set-local` | `set-local @k slot=<n> [depth=<n>] <valor>` |
| `clear-all` | quita todo |
| `sleep` | `sleep <ms>` |

Salida: líneas `[iv] ...` (y `[net] net.iv.read ...` al servirse una respuesta falsa).

```powershell
tools\ctl.ps1 ivs 4242 --steps /data/local/tmp/iv.txt
```

---

## 8. Resumen de límites por defecto

| Comando | Opción | Rango | Por defecto |
|---|---|---|---|
| `trace`, `events` | `--limit` | 1 a 2000 | 200 |
| `net` | `--limit` | 1 a 500 | 100 |
| `net-get` | `--max-body` | 1 a 65536 | 8192 |
| `heap-histo` | `--top` | 1 a 5000 | 100 |
| `heap` | `--max` | 1 a 1000 | 200 |
| `heap-text` | `--max` | 1 a 500 | 100 |
| `capture` | `--depth` | 1 a 8 | 3 |
| `capture` | `--rate` | 1 a 1000 | sin tope si no se da |
| `captures` | `--limit` | 1 a 200 | 50 |
| `state-history` | `--limit` | 1 a 2000 | 200 |
| `state-search` | `--limit` | 1 a 500 | 50 |
| `alloc` | `<seg>` / `--every` | 1 a 60 / 1 a 65536 | — / 64 |
| `profile` | `--top` | 1 a 200 | 20 |
| `call` | `--timeout` | 1 a 60 s | 5 |
| `bp set` | `--timeout` | 0 a 600 s | 0 |
| `bp wait` | `--timeout` | 1 a 60 s | 60 |
| `iv log` | `--limit` | 1 a 1000 | 200 |
