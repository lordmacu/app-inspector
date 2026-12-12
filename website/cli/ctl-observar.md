# ctl: traza, red, pantalla y análisis

Comandos de **observación** de `ctl` (`tools\ctl.ps1`): leen la traza, los eventos, la red, la pantalla y el estado de una app ya lanzada. Salvo `ui-tap`, `ui-swipe` y `ui-input` (que necesitan *Permitir intervenir*) no exigen ningún permiso extra, solo que la app esté habilitada. Para lanzar la app y las sesiones, mira [ctl: lanzar y administrar](ctl-lanzar.md); el resto de grupos están en [ctl: memoria](ctl-memoria.md), [ctl: memoria nativa](ctl-nativo.md) y [ctl: intervenir](ctl-intervenir.md).

!!! note "`<sesión|live>`"
    Casi todos estos comandos piden una sesión: un id numérico mayor que 0 (lo da `sessions`) o `live` para la sesión en curso.

!!! note "Texto con `%XX`"
    La línea del socket se parte por espacios y admite pocos caracteres, así que el texto libre viaja codificado `%XX` (UTF-8). `tools\ctl.ps1` lo codifica solo en `find-value`, `net-capture-rule`, `trace --match`/`--match-re`, `ui-input --text`, `state-search`, `state-history` y los ids de `state` (escríbelos normales; un `%XX` ya puesto se codifica otra vez). Con otros comandos pásalo ya en `%XX` (espacio = `%20`, `*` = `%2A`, `:` = `%3A`). Además `ctl.ps1` rechaza cualquier argumento fuera de `A-Za-z0-9_.:/=,@%+$[]-`.

---

## `ctl trace` — Traza de métodos de una sesión

Para qué sirve: lista los eventos de la traza de métodos (clase, método, hilo, argumentos) de una sesión, con paginación por `seq`. El hilo principal no se traza salvo que lanzaras con `--main` (ver [trazar sin el hilo principal](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md)).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 trace <pkg> <sesión\|live> [--after n] [--limit n] [--since-ms n] [--include p]... [--match t \| --match-re re]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_trace`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión (> 0) o `live`. | `live` |
| `--after n` | no | 0 | Solo eventos con `seq` mayor que `n`; para paginar usa el `next` de la respuesta. Entero ≥ 0. | `--after 1200` |
| `--limit n` | no | 200 | Cuántos devolver, 1 a 2000 (un valor fuera de rango se ajusta al límite). | `--limit 50` |
| `--since-ms n` | no | — | Solo los de los últimos `n` ms de la sesión (≥ 0; tope interno 10^12). | `--since-ms 5000` |
| `--include p` | no | — | Prefijo/subcadena de clase o método (`A-Za-z0-9_.$`, hasta 200 caracteres). Se puede repetir, **hasta 8 veces**. | `--include com.example.app.net` |
| `--match t` | no | — | Busca por subcadena (sin distinguir mayúsculas) entre los métodos de la sesión, con su firma: `Firma.firmar` casa clase **y** método. El texto lo codifica `ctl.ps1`. | `--match "ApiClient sign"` |
| `--match-re re` | no | — | Igual pero con expresión regular (sin distinguir mayúsculas); regex inválida da error. El texto lo codifica `ctl.ps1`. | `--match-re "ApiClient\.(login\|sign)"` |

Cada opción se admite una sola vez (salvo `--include`). `--match` y `--match-re` no se combinan entre sí; con `--include` se intersectan. Un valor ausente o una opción desconocida hace que el servidor rechace la línea.

### Ejemplos

```powershell
tools\ctl.ps1 trace com.example.app live --limit 50
tools\ctl.ps1 trace com.example.app 3 --include com.example.app.net --since-ms 5000
tools\ctl.ps1 trace com.example.app live --match ApiClient.login
```

Devuelve JSON con los eventos y un `next`; pide la siguiente página con `--after <next>`.

### Notas y límites
- Tiempo máximo de la consulta: 120 s.
- `--match`/`--match-re` no figuran en el manual `cli-referencia.md` (solo en la tabla de `raw`); existen en el parser.
- Relacionados: `events` (otras categorías), `find-value` (buscar un valor).

---

## `ctl events` — Eventos del sistema de una sesión

Para qué sirve: lista los eventos de los ganchos del sistema (red, UI, logs, SQL, prefs, excepciones, `nhook`…), con filtro por categoría.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 events <pkg> <sesión\|live> [--category c] [--after n] [--limit n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_events`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `--category c` | no | todas | Categoría (1 a 40 caracteres `A-Za-z0-9_.-`; los nombres vienen de los ganchos de la sesión, p. ej. `net`, `nhook`). | `--category net` |
| `--after n` | no | 0 | Solo eventos con `seq` mayor que `n` (≥ 0); usa el `next` de la respuesta. | `--after 1200` |
| `--limit n` | no | 200 | 1 a 2000 (se ajusta al rango). | `--limit 20` |

### Ejemplos

```powershell
tools\ctl.ps1 events com.example.app live --category net --limit 20
```

### Notas y límites
- Tiempo máximo: 120 s. Los disparos de `native-hook` salen aquí con `--category nhook`.

---

## `ctl net` — Intercambios de red decodificados

Para qué sirve: lista los intercambios de red decodificados (HTTP, WebSocket…) de una sesión; el `id` de cada uno sirve para `net-get`, `net-pin`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 net <pkg> <sesión\|live> [--url t] [--limit n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `--url t` | no | — | Solo los que contienen `t` en la URL (hasta 300 caracteres, sin caracteres de control). | `--url api.example.com` |
| `--limit n` | no | 100 | 1 a 500 (se ajusta al rango). | `--limit 20` |

### Ejemplos

```powershell
tools\ctl.ps1 net com.example.app live --url api.example.com --limit 20
```

### Notas y límites
- Tiempo máximo: 120 s.
- La URL con caracteres fuera del alfabeto de `ctl.ps1` se rechaza; para filtros complejos usa el CLI de Node o el MCP.

---

## `ctl net-get` — Detalle de un intercambio de red

Para qué sirve: devuelve un intercambio concreto (cabeceras y cuerpo) por su `id`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 net-get <pkg> <sesión\|live> <id> [--max-body n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) (con `id`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<id>` | sí | — | Id del intercambio, tal como sale en `net` (entero > 0). | `42` |
| `--max-body n` | no | 8192 | Tope de bytes del cuerpo, 1 a 65536 (se ajusta al rango). | `--max-body 65536` |

### Ejemplos

```powershell
tools\ctl.ps1 net-get com.example.app live 42 --max-body 65536
```

### Notas y límites
- Tiempo máximo: 120 s. Si el intercambio ya fue evictado de la ventana de reensamblado no se puede leer: fíjalo antes con `net-pin` o una regla de `net-capture-rule`. Un intercambio fijado se devuelve sin recortar.

---

## `ctl net-pin` — Fijar un intercambio

Para qué sirve: fija un intercambio por id para que **no se evicte** (la ventana suelta los más viejos en apps con mucho tráfico) y `net-get` lo devuelva sin recortar el cuerpo. Útil para no perder un token o una firma que acabas de ver.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 net-pin <pkg> <sesión\|live> <id> [--off]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) (`action:"pin"`/`"unpin"`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<id>` | sí | — | Id del intercambio de `net` (entero > 0, estable en la sesión). | `42` |
| `--off` | no | fija | Suelta el intercambio en vez de fijarlo. | `--off` |

### Ejemplos

```powershell
tools\ctl.ps1 net-pin com.example.app live 42
tools\ctl.ps1 net-pin com.example.app live 42 --off
```

### Notas y límites
- Se persiste por app (`files/netkeep/<pkg>.json`, según el manual).
- Requiere al menos 4 argumentos (`net-pin <pkg> <sesión> <id>`).

---

## `ctl net-capture-rule` — Retención por patrón de URL

Para qué sirve: guarda **petición y respuesta completas** (sin recorte) de las URLs que casen un patrón y las exime de la evición. El patrón casa por subcadena (sin distinguir mayúsculas) o como glob si lleva `*`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 net-capture-rule <pkg> <patrón-URL>` · `net-capture-rule <pkg> list` · `net-capture-rule <pkg> clear [patrón]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) (`action:"rule-add"`, `rule-list`, `rule-clear`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<patrón-URL>` | sí (para añadir) | — | Subcadena o glob con `*`; no vacío, hasta 300 caracteres, sin controles. `ctl.ps1` lo codifica `%XX` solo. | `api.example.com/variants` |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| (añadir) | Añade una regla. | `net-capture-rule <pkg> <patrón-URL>` |
| `list` | Lista las reglas. | `net-capture-rule <pkg> list` |
| `clear` | Quita la regla con ese patrón, o todas si no das patrón. | `net-capture-rule <pkg> clear [patrón]` |

### Ejemplos

```powershell
tools\ctl.ps1 net-capture-rule com.example.app api.example.com/variants
tools\ctl.ps1 net-capture-rule com.example.app list
tools\ctl.ps1 net-capture-rule com.example.app clear
```

### Notas y límites
- No hay forma de añadir un patrón que sea literalmente `list` o `clear` (se interpretan como subcomando).
- No recupera bytes que el ring del agente ya descartó bajo carga (p. ej. `--trace` y `--native-tls` juntos): para no perder respuestas de red, lanza con `--native-tls` **sin** `--trace`.
- Ponla antes de provocar el tráfico que quieres conservar.

---

## `ctl screen` — Pantalla activa

Para qué sirve: dice qué pantalla (Activity/Fragment/destino) tiene la app en primer plano.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 screen <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_screen`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (exactamente un argumento). | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 screen com.example.app
```

### Notas y límites
- Habla con la app Inspector (necesita su servicio de accesibilidad activo).

---

## `ctl ui` — Árbol de vistas

Para qué sirve: devuelve el árbol de interfaz actual (lo lee el servicio de accesibilidad): `screenW`/`screenH` en píxeles y, por nodo, `id`, `viewId`, texto y bounds `l,t,r,b` para decidir dónde tocar.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 ui <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_ui_tree`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (exactamente un argumento). | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 ui com.example.app
```

### Notas y límites
- El `id` de cada nodo es el que usan `ui-tap --id` y `ui-swipe --id`.
- Para guardar el árbol y un PNG en la sesión, mira `snapshot` en [ctl: lanzar y administrar](ctl-lanzar.md).

---

## `ctl ui-tap` — Tocar una vista

Para qué sirve: toca el centro de un nodo por accesibilidad. Más fiable que adivinar coordenadas.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 ui-tap <pkg> (--view <viewId> \| --id <n>) [--long]` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_tap`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--view <viewId>` | uno de los dos | — | `viewId` completo (`pkg:id/foo`, `android:id/...`) o solo el sufijo `foo` (`A-Za-z0-9_.:/-`, hasta 200). | `--view btn_login` |
| `--id <n>` | uno de los dos | — | `id` del nodo en el árbol de `ui` (entero ≥ 0). | `--id 17` |
| `--long` | no | toque corto | Pulsación larga (~600 ms). | `--long` |

Exactamente uno de `--view` o `--id`; con ambos o ninguno da error.

### Ejemplos

```powershell
tools\ctl.ps1 ui-tap com.example.app --view btn_login
tools\ctl.ps1 ui-tap com.example.app --id 17 --long
```

Devuelve el nodo tocado.

### Notas y límites
- Tiempo máximo: 15 s.

---

## `ctl ui-swipe` — Deslizar / hacer scroll

Para qué sirve: desliza el dedo sobre un nodo (scroll) o entre dos puntos.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 ui-swipe <pkg> (--view <viewId> \| --id <n>) --dir up\|down\|left\|right [--frac f] [--dur ms]` · `tools\ctl.ps1 ui-swipe <pkg> --from x,y --to x,y [--dur ms]` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_swipe`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--view <viewId>` / `--id <n>` | por nodo: uno de los dos | — | Nodo desde cuyo centro se desliza (mismas reglas que en `ui-tap`). | `--view list_items` o `--id 5` |
| `--dir up\|down\|left\|right` | por nodo: sí | — | Dirección del **dedo**: para bajar por una lista el dedo va `up`. | `--dir up` |
| `--frac f` | no | 0.6 | Fracción del tamaño del nodo que recorre, 0.05 a 1.0 (fuera de rango = error). | `--frac 0.6` |
| `--from x,y` / `--to x,y` | por coordenadas: sí | — | Puntos en píxeles (enteros ≥ 0). | `--from 540,1600` `--to 540,600` |
| `--dur ms` | no | 300 | Duración del gesto, 50 a 5000 ms (más lento = menos inercia). | `--dur 500` |

Los dos modos (por nodo y por coordenadas) son excluyentes.

### Ejemplos

```powershell
tools\ctl.ps1 ui-swipe com.example.app --id 5 --dir up
tools\ctl.ps1 ui-swipe com.example.app --from 540,1600 --to 540,600 --dur 500
```

### Notas y límites
- Tiempo máximo: 15 s.

---

## `ctl ui-input` — Escribir texto o teclas

Para qué sirve: escribe texto en un campo y/o ejecuta una tecla o acción global.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 ui-input <pkg> [--view <viewId>] [--text <texto>] [--key back\|home\|recents\|notifications\|enter]` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_input`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--view <viewId>` | no | campo con foco de entrada | Campo donde escribir. | `--view et_user` |
| `--text <texto>` | uno de `--text`/`--key` | — | Texto a escribir, normal (`ctl.ps1` lo codifica `%XX`); máximo 300 caracteres decodificados. | `--text "hola mundo"` |
| `--key k` | uno de `--text`/`--key` | — | `back`, `home`, `recents`, `notifications` o `enter`. | `--key back` |

Indica `--text`, `--key` o ambos.

### Ejemplos

```powershell
tools\ctl.ps1 ui-input com.example.app --view et_user --text "hola mundo"
tools\ctl.ps1 ui-input com.example.app --key back
```

### Notas y límites
- Tiempo máximo: 15 s.

---

## `ctl exceptions` — Excepciones de una sesión

Para qué sirve: lista las excepciones capturadas en una sesión.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 exceptions <pkg> <sesión\|live>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — (el resumen de [`inspector_summary`](../mcp/primeros-pasos.md) incluye excepciones) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión (> 0) o `live`. | `live` |

### Ejemplos

```powershell
tools\ctl.ps1 exceptions com.example.app live
```

### Notas y límites
- Exactamente tres argumentos. La captura de excepciones depende de la opción `--exc` del lanzamiento (ver [`launch`](ctl-lanzar.md)).

---

## `ctl follow` — Seguir un objeto en la sesión

Para qué sirve: sigue un objeto por todas sus apariciones en la traza (el servidor limita a las primeras), por su hash o por el objeto que devuelve un método.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 follow <pkg> <sesión\|live> <hash>` · `tools\ctl.ps1 follow <pkg> <sesión\|live> --method <Clase.método> --ret` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — (la traza del MCP lo cubre con filtros) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión (> 0) o `live`. | `live` |
| `<hash>` | forma 1 | — | Hash del objeto, **entero decimal**. | `1234567` |
| `--method <Clase.método>` | forma 2 | — | Método cuyo objeto retornado se sigue (`A-Za-z0-9_.$`, hasta 200). | `--method com.example.app.net.ApiClient.login` |
| `--ret` | forma 2 | — | Obligatorio junto con `--method`; es el único flag admitido en esa forma. | `--ret` |

Las dos formas son exclusivas; cualquier otra combinación da el uso.

### Ejemplos

```powershell
tools\ctl.ps1 follow com.example.app live 1234567
tools\ctl.ps1 follow com.example.app 3 --method com.example.app.net.ApiClient.login --ret
```

### Notas y límites
- Tiempo máximo: 120 s.

---

## `ctl anaperf` — Rendimiento del indexado de análisis

Para qué sirve: muestra la retención de escritura del indexado de análisis de la app (cuánto tarda y cuánto se acumula al guardar los eventos de la sesión). Es diagnóstico del propio Inspector.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 anaperf <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (exactamente un argumento). | `com.example.app` |

### Ejemplos

```powershell
tools\ctl.ps1 anaperf com.example.app
```

### Notas y límites
- Solo lectura; no tiene opciones.

---

## `ctl profile` — Dónde gasta tiempo la app

Para qué sirve: ordena los métodos por tiempo propio en una sesión.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 profile <pkg> <sesión\|live> [--tid t] [--top n] [--app]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión (> 0) o `live`. | `live` |
| `--tid t` | no | todos los hilos | Solo ese hilo (entero > 0). | `--tid 12` |
| `--top n` | no | 20 | Cuántos métodos, 1 a 200 (se ajusta). | `--top 30` |
| `--app` | no | — | Solo código de la app (paquete = `applicationId`); con R8 sin mapping queda vacío. La app va primero. | `--app` |

### Ejemplos

```powershell
tools\ctl.ps1 profile com.example.app live --top 30 --app
```

### Notas y límites
- Tiempo máximo: 120 s. Necesita traza grabada; para el hilo principal lanza con `--main`. Relacionado: `jank`.

---

## `ctl jank` — Tirones del hilo principal

Para qué sirve: árbol de llamadas, tiempos y tirones (jank) del hilo principal.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 jank <pkg> <sesión\|live>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión (> 0) o `live`. No admite más opciones. | `live` |

### Ejemplos

```powershell
tools\ctl.ps1 jank com.example.app live
```

### Notas y límites
- Tiempo máximo: 120 s. Solo tiene datos si la sesión se lanzó con `--trace --main`: sin el hilo principal trazado no hay análisis de jank (ver `profile` y [trazar sin el hilo principal](https://github.com/lordmacu/app-inspector/blob/main/docs/traza-sin-hilo-principal.md)).

---

## `ctl taps` — Toques y cambios de pantalla

Para qué sirve: lista los toques del usuario y los cambios de pantalla de la sesión, numerados; el número sirve para `tap`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 taps <pkg> <sesión\|live>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live` (exactamente tres argumentos). | `live` |

### Ejemplos

```powershell
tools\ctl.ps1 taps com.example.app live
```

### Notas y límites
- Tiempo máximo: 120 s.

---

## `ctl tap` — Qué corrió tras un toque

Para qué sirve: muestra la actividad de la traza que siguió al toque número `n`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 tap <pkg> <sesión\|live> <n>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<n>` | sí | — | Número del toque, como lo lista `taps` (entero ≥ 0). | `3` |

### Ejemplos

```powershell
tools\ctl.ps1 tap com.example.app live 3
```

### Notas y límites
- Tiempo máximo: 120 s. No confundir con `ui-tap`, que **toca** la pantalla.

---

## `ctl find-value` — Dónde salió un valor

Para qué sirve: busca un texto o valor en la traza, la red y las capturas de la sesión y dice dónde apareció.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 find-value <pkg> <sesión\|live> <texto> [--ci]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_find_value`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<texto>` | sí | — | Valor a buscar, 1 a 128 caracteres (no vacío). `ctl.ps1` lo codifica `%XX` solo. | `"Bearer abc123"` |
| `--ci` | no | distingue mayúsculas | Ignora mayúsculas (las capturas siempre las ignoran). | `--ci` |

### Ejemplos

```powershell
tools\ctl.ps1 find-value com.example.app live "Bearer abc123" --ci
```

### Notas y límites
- Tiempo máximo: 120 s. Solo admite exactamente 4 o 5 argumentos (con `--ci`).

---

## `ctl state` — Estado en vivo

Para qué sirve: vigila campos, contenedores (StateFlow/LiveData/Compose) y memoria nativa, y muestra los valores actuales. No exige *Permitir intervenir*; máximo 32 vigilancias por app. Detalle y recetas: [estado en vivo](https://github.com/lordmacu/app-inspector/blob/main/docs/estado-en-vivo.md). Para ver el arranque, vigila **antes** de lanzar la app.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 state <pkg> <sesión\|live>` · `state <pkg> list` · `state <pkg> watch …` · `state <pkg> unwatch <id>` · `state <pkg> frameworks on\|off` · `state <pkg> from-view …` · `state <pkg> watch-native …` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_state`](../mcp/traza-y-estado.md) |

`ctl.ps1` codifica `%XX` los ids (`watch`, `unwatch`, `state-history`), `--sig` y `--class` de estos comandos: escríbelos normales (`Clase.*`, `Clase.m@return`); un `%XX` ya puesto se codifica otra vez.

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | en la forma de valores | — | Valores actuales de lo vigilado. | `live` |
| `--initial` | no | — | (`watch`) emite también el valor actual de las instancias existentes. | `--initial` |
| `--full` | no | — | (`watch`) ese campo emite el valor completo (hasta 64 KiB). | `--full` |
| `--sig <firma>` | no | — | (`watch …@return`) firma JNI para desambiguar sobrecargas. | `--sig "(Ljava/lang/String;)V"` |
| `--class <clase>` | no | RecyclerView | (`from-view`) otra clase; sin `.` se entiende `androidx.recyclerview.widget.<clase>`. | `--class RecyclerView` |
| `--watch` | no | — | (`from-view`) vigila ya los candidatos y, si es `ListAdapter`, enciende `frameworks`. | `--watch` |
| `--hw` | no | sondeo | (`watch-native`) watchpoint de hardware (1/2/4/8 bytes alineados, con escritor). | `--hw` |
| `--poll ms` | no | 100 | (`watch-native`) sondeo cada `ms` (mínimo 20); excluyente con `--hw`. | `--poll 200` |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| (valores) | Valores actuales. | `state <pkg> <sesión\|live>` |
| `list` | Vigilancias y su estado. | `state <pkg> list` |
| `watch` (campo) | Vigila un campo o todos los de una clase. | `state <pkg> watch <Clase.campo\|Clase.*> [--initial] [--full]` |
| `watch` (retorno) | Vigila el valor que devuelve un método. | `state <pkg> watch <Clase.método@return> [--sig <firma>]` |
| `unwatch` | Quita una vigilancia. | `state <pkg> unwatch <id>` |
| `frameworks` | Enciende/apaga la vigilancia de contenedores. | `state <pkg> frameworks on\|off` |
| `from-view` | Busca `RecyclerView` vivos y devuelve candidatos `{recycler, adapter, field, tipo, size, elemento}`. | `state <pkg> from-view [--class <clase>] [--watch]` |
| `watch-native` | Vigila memoria nativa. | `state <pkg> watch-native <módulo+0xOFF\|0xADDR> <len> [--hw \| --poll ms]` |

`<len>` de `watch-native` va de 1 a 4096. El `<módulo>` admite ruta parcial con `/` para desambiguar dos del mismo nombre.

### Ejemplos

```powershell
tools\ctl.ps1 state com.example.app watch com.example.app.ui.MainViewModel.%2A
tools\ctl.ps1 state com.example.app watch com.example.app.ui.MainViewModel.count --initial
tools\ctl.ps1 state com.example.app live
```

### Notas y límites
- Tiempo máximo: 120 s. Una vigilancia con `--full` guarda el valor completo; léelo con `state-value`, que `ctl` no tiene: usa `inspector state <pkg> value <seq>` del [CLI de Node](node.md).
- Siguientes: `state-history` y `state-search`.

---

## `ctl state-history` — Historial de una vigilancia

Para qué sirve: muestra los cambios (anterior → nuevo, y quién los escribió) de una vigilancia.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 state-history <pkg> <sesión\|live> <id> [--obj n] [--after n] [--limit n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_state`](../mcp/traza-y-estado.md) (`history`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<id>` | sí | — | Id de la vigilancia (`Clase.campo`, `Clase.*`, `Clase.método@return`), `ctl.ps1` lo codifica. | `com.example.app.ui.MainViewModel.count` |
| `--obj n` | no | todos | Solo ese objeto (entero). | `--obj 7` |
| `--after n` | no | 0 | El `next` de la respuesta anterior (≥ 0). | `--after 120` |
| `--limit n` | no | 200 | 1 a 2000 (se ajusta; `0` se rechaza). | `--limit 50` |

### Ejemplos

```powershell
tools\ctl.ps1 state-history com.example.app live com.example.app.ui.MainViewModel.count --limit 50
```

### Notas y límites
- Tiempo máximo: 120 s.

---

## `ctl state-search` — Buscar en el historial de estado

Para qué sirve: busca un texto en los valores del historial de estado y dice dónde nació.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 state-search <pkg> <sesión\|live> <texto> [--ci] [--after n] [--limit n]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_state`](../mcp/traza-y-estado.md) (`search`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<texto>` | sí | — | Texto a buscar; `ctl.ps1` lo codifica `%XX` (máx. 128 caracteres). | `"token abc"` |
| `--ci` | no | distingue mayúsculas | No distingue mayúsculas. | `--ci` |
| `--after n` | no | 0 | Continúa desde un `scannedTo` previo (≥ 0). | `--after 120` |
| `--limit n` | no | 50 | 1 a 500 (se ajusta; `0` se rechaza). | `--limit 50` |

### Ejemplos

```powershell
tools\ctl.ps1 state-search com.example.app live "token abc" --ci
```

### Notas y límites
- Si hay más coincidencias que `--limit`, o se agota el plazo de la búsqueda, la respuesta trae `truncated: true` y `scannedTo` (con más coincidencias que el límite, el `seq` de la última devuelta). Sigue con `--after <scannedTo>` hasta que `truncated` sea `false`.
- Tiempo máximo: 120 s.
