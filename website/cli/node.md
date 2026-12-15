# CLI de Node: `inspector`

`inspector` es el CLI de la PC (Node >= 21) que habla con el Inspector del dispositivo por `adb`. Usa las mismas operaciones que el [MCP](../mcp/index.md) (`lib/ops.js`, `lib/tools.js`), así que casi cada comando tiene una herramienta MCP equivalente. Para la memoria, hooks nativos, breakpoints y reglas usa el CLI `ctl` (Kotlin, en el dispositivo) o el MCP; este CLI cubre lo que está documentado abajo, más `raw` para cualquier otro pedido del socket.

Se invoca así (o `inspector` si lo enlazaste con npm):

```bash
node tools/inspector-cli/bin/inspector.js [--serial s] [--human] [--no-verify-peer] <comando> [args…]
```

## Opciones globales

Van **antes** del comando (el comando es la primera palabra que no empieza por `--`). `--serial`, `--human` y `--no-verify-peer` también se aceptan después del comando, salvo con `raw`, donde todo lo que sigue se manda tal cual.

| Opción | Por defecto | Descripción | Ejemplo |
|---|---|---|---|
| `--serial s` | autodetección | Serial de `adb` del dispositivo. Falta el valor: error de uso (2). | `--serial 0123456789ABCDEF` |
| `--human` | apagado | Salida en texto con sangría (`clave: valor`) en vez de JSON. Los errores salen como `error: <mensaje>`. | `--human` |
| `--no-verify-peer` | apagado | Omite la comprobación de que el socket `inspector.app` pertenece al Inspector (uid). Por defecto se verifica antes del primer pedido real. | `--no-verify-peer` |
| `--` | — | Fin de opciones: lo que sigue son posicionales aunque empiece por `--` (p. ej. un texto de `find-value`). | `find-value com.example.app -- "--token"` |

**Cómo elige dispositivo.** `--serial`; si no, la variable `ANDROID_SERIAL`; si no, el único dispositivo en estado `device` de `adb devices`. Sin dispositivos: error 3. Con varios: error 2 que los nombra (elige uno con `--serial` o `ANDROID_SERIAL`). Para localizar `adb` se prueban `ADB_PATH`, `ANDROID_HOME/platform-tools` y `%LOCALAPPDATA%\Android\Sdk\platform-tools`, y por último `adb` en el `PATH`.

**Salida.** Por defecto, un objeto JSON en una línea por la salida estándar. Con `--human`, el mismo contenido en texto. Un error sale también por la salida estándar: `{"error":"<mensaje>"}` (o `error: <mensaje>` con `--human`).

**Códigos de salida** (los fija `InspectorError`):

| Código | Significado |
|---|---|
| 0 | Éxito. |
| 2 | Error de uso: opción desconocida, argumento faltante o no válido, ruta de salida no permitida, varios dispositivos sin elegir. |
| 3 | Sin dispositivo o sin Inspector: `adb` falla, tiempo agotado esperando al Inspector, accesibilidad apagada, el socket no es del Inspector, la app no quedó grabando a tiempo. También cualquier error de Node con `code` de texto (red, sistema de archivos). |
| 4 | Error devuelto por la app o el agente (`err …` del socket), respuesta no válida, o error interno. Si una versión vieja del Inspector rechaza el pedido (`pedido no válido`), el mensaje dice que esa versión no soporta o no acepta el comando. |
| 130 / 143 | Interrumpido con Ctrl+C (SIGINT) / SIGTERM. |

**Opciones comunes de comandos.** Las opciones con valor son `--serial`, `--where`, `--on`, `--timeout`, `--session`, `--obj`, `--after`, `--limit`, `--poll`, `--sig`, `--offset`, `--len`, `--enc`, `--class`, `--out`, `--view`, `--id`, `--text`, `--key`, `--from`, `--to`, `--port`, `--host`, `--iface`, `--seconds`, `--max`, `--pid`, `--filter`, `--chain`. Las banderas sin valor son `--trace`, `--main`, `--on-main`, `--on-new`, `--human`, `--no-verify-peer`, `--inherited`, `--native-tls`, `--initial`, `--ci`, `--hw`, `--pin`, `--observe`, `--watch`, `--full`, `--off`, `--all`, `--list`, `--reinstall`, `--late`. Una opción fuera de esas listas da error de uso (`opción desconocida`). `--wait` es aparte (valor opcional). `--timeout`, si se da, debe ser un número positivo.

**Rutas de salida (`--out`).** Siempre una ruta **relativa** dentro del directorio actual; una absoluta, una que se escape con `..` o un enlace simbólico que saque del directorio da error 2. Nunca se pisa un archivo existente.

**Tiempos.** Cada pedido espera 30 s, salvo `launch` y `reconnect` (120 s), `sqlite` (20 s) y `call` (su `--timeout`, por defecto 5 s, más 10 s).

**Lista completa.** Los comandos de este CLI son: `devices`, `help`, `apps`, `launch`, `analyze`, `reconnect`, `screen`, `ui`, `screenshot`, `tap`, `input`, `get`, `methods`, `methods-live`, `call`, `pin`, `unpin`, `find-value`, `read`, `dex-dump`, `state`, `prefs`, `read-file`, `sqlite`, `net-pin`, `net-capture-rule`, `permission`, `pcap`, `pdump`, `raw`. Un comando desconocido da error 2 con el texto de uso.

---

## `inspector devices` — Dispositivos de adb

Para qué sirve: listar los dispositivos que ve `adb devices -l` (serial, estado, modelo, tipo). No necesita Inspector ni app.

| | |
|---|---|
| **Sintaxis** | `inspector [--human] devices` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_device`](../mcp/primeros-pasos.md) con `action: list` |

### Argumentos y opciones

No tiene argumentos. Cada elemento trae `serial`, `state` (`device`, `unauthorized`, `offline`…), `model` y `kind` (`emulador` si el serial empieza por `emulator-`, si no `físico`).

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js devices
```

Sale `{"devices":[…]}`. Mira que el estado sea `device`; con `unauthorized` hay que aceptar la depuración en el teléfono.

### Notas y límites
- Con varios dispositivos listos, los demás comandos exigen `--serial` o `ANDROID_SERIAL`.

---

## `inspector help` — Ayuda

Para qué sirve: la misma ayuda que el MCP. Sin tema da el índice; con tema, el manual de ese tema.

| | |
|---|---|
| **Sintaxis** | `inspector help [<tema> [<sección>]]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_help`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<tema>` | no | índice | Un tema de ayuda (`flujo`, `permisos`, `red`, `estado-en-vivo`…), `herramientas` (catálogo de tools) o `estado` (dispositivos y apps del serial resuelto). Un tema desconocido da error 2 con la lista de temas. | `estado-en-vivo` |
| `<sección>` | no | todo el tema | Título o inicio del título de una sección `##` del tema. Si no existe, error 2 con las secciones disponibles. | `0` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js help
node tools/inspector-cli/bin/inspector.js help estado-en-vivo 0
```

Sin tema sale `{"index":…}`; con tema, `{"topic","text"}`.

### Notas y límites
- `help estado` sí consulta al dispositivo; los demás temas se leen de archivos locales y no necesitan dispositivo.

---

## `inspector apps` — Apps inspeccionables

Para qué sirve: lista las apps que el Inspector puede observar, con su estado (habilitada, permisos).

| | |
|---|---|
| **Sintaxis** | `inspector apps` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_apps`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

No tiene argumentos.

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js --human apps
```

Sale la lista de apps. Es el primer paso del flujo: elige un paquete habilitado.

### Notas y límites
- Es la misma respuesta que usa el CLI para verificar el socket antes de cualquier otro pedido.

---

## `inspector launch` — Relanzar la app

Para qué sirve: relanza la app con (o sin) el agente de traza. Con `--wait` espera a que haya una sesión grabando.

| | |
|---|---|
| **Sintaxis** | `inspector launch <pkg> [--trace] [--main] [--native-tls] [--late] [--wait [segundos]]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_launch`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (formato `a.b.c`; si no, error 2). | `com.example.app` |
| `--trace` | no | apagado | Lanza con el agente de traza de métodos. | `--trace` |
| `--main` | no | apagado | Incluye el hilo UI en la traza. | `--main` |
| `--native-tls` | no | apagado | Captura TLS nativo (Cronet/BoringSSL). | `--native-tls` |
| `--late` | no | apagado | Se adjunta a la app ya abierta sin relanzarla (para apps anti-tamper). | `--late` |
| `--wait [segundos]` | no | sin espera; sin valor, 30 | Espera hasta que haya una sesión nueva sin cerrar. Debe estar en (0, 120] s o error 2. Devuelve `ready`, `sessionId` y `pid` (o error 3 si vence). | `--wait 60` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js launch com.example.app --trace --wait
```

Sin `--wait` sale la respuesta inmediata del lanzamiento; con él, además `ready: true`, el id de sesión y el pid.

### Notas y límites
- Tiempo de espera del pedido: 120 s.
- Sin `--trace` no se graba traza ni red de la sesión.
- Relacionados: `reconnect`, `analyze`.

---

## `inspector analyze` — Analizar una app (instalar, habilitar, lanzar)

Para qué sirve: lanza con traza y espera la sesión; si le pasas un `.apk`, antes lo instala (si falta) y lo habilita. Además crea el subagente `inspector-experto` en `.claude/agents/`.

| | |
|---|---|
| **Sintaxis** | `inspector analyze <pkg\|ruta.apk> [--reinstall] [--main] [--native-tls]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_analyze`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg\|ruta.apk>` | sí | — | Paquete, o ruta a un `.apk` existente. | `./app-release.apk` |
| `--reinstall` | no | apagado | Con `.apk`: reinstala aunque ya esté instalada. | `--reinstall` |
| `--main` | no | apagado | Traza también el hilo UI. | `--main` |
| `--native-tls` | no | apagado | Captura TLS nativo. | `--native-tls` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js analyze com.example.app --main
node tools/inspector-cli/bin/inspector.js analyze ./app-release.apk
```

Sale el resultado del lanzamiento con traza (siempre con `--trace` y espera de hasta 30 s), `helper` (el subagente provisionado) y `directive`. Con `.apk` salen además `pkg`, `justInstalled` y `enabled`.

### Notas y límites
- Con `.apk` hace falta `aapt2` (Android SDK build-tools, vía `ANDROID_HOME`) para leer el paquete; si falta, error 3.
- Si la app no queda grabando en 30 s, error 3.

---

## `inspector reconnect` — Reconectar a la app

Para qué sirve: volver a conectar el agente a un proceso que ya corre (pid conocido).

| | |
|---|---|
| **Sintaxis** | `inspector reconnect <pkg> <pid>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_reconnect`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<pid>` | sí | — | Pid del proceso (por ejemplo `12345`). | `12345` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js reconnect com.example.app 12345
```

### Notas y límites
- Tiempo de espera del pedido: 120 s.

---

## `inspector permission` — Permisos de la app

Para qué sirve: enciende o apaga una de las puertas de una app (*Permitir llamar* o *Permitir intervenir*). Se aplica al instante, sin confirmar en el teléfono; la app debe estar habilitada.

| | |
|---|---|
| **Sintaxis** | `inspector permission <pkg> <call\|intervene> <on\|off>` |
| **Permiso** | Ninguno (es lo que abre las demás puertas) |
| **Equivalente MCP** | [`inspector_permission`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `call` \| `intervene` | sí | — | `call` = *Permitir llamar* (equivale a `allow-call`); `intervene` = *Permitir intervenir* (equivale a `iv allow`). | `intervene` |
| `on` \| `off` | sí | — | Encender o apagar. | `on` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js permission com.example.app intervene on
```

### Notas y límites
- Cualquier otro valor da error de uso (2).

---

## `inspector screen` — Pantalla actual

Para qué sirve: describe la pantalla actual (actividad y vista de la app en primer plano).

| | |
|---|---|
| **Sintaxis** | `inspector screen <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_screen`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js screen com.example.app
```

---

## `inspector ui` — Árbol de vistas

Para qué sirve: árbol de vistas de la pantalla (clase, `viewId`, texto, límites, si es tocable) y tamaño de pantalla.

| | |
|---|---|
| **Sintaxis** | `inspector ui <pkg>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_ui_tree`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js ui com.example.app
```

Los `id` y `viewId` que salen sirven para `tap` e `input`.

---

## `inspector screenshot` — Captura de pantalla (PNG)

Para qué sirve: guarda un PNG de la pantalla de la app en la PC. Necesita una sesión grabando.

| | |
|---|---|
| **Sintaxis** | `inspector screenshot <pkg> [--out <archivo.png>]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_screenshot`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. Sin él, error 2. | `com.example.app` |
| `--out archivo.png` | no | `inspector-<pkg>-<ms>.png` en la carpeta temporal del sistema | Ruta relativa dentro del directorio actual. No se pisa un archivo existente. | `--out captura.png` |
| `--no-verify-peer` | no | apagado | Omite la verificación del socket (global). | `--no-verify-peer` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js screenshot com.example.app --out captura.png
```

Sale `{path, bytes, screenW, screenH}` y, si hay, `note`.

### Notas y límites
- Sin sesión grabando falla: lanza antes con `launch --trace`.

---

## `inspector tap` — Tocar una vista

Para qué sirve: toca el centro de una vista del árbol de `ui`, por `viewId` o por id del árbol.

| | |
|---|---|
| **Sintaxis** | `inspector tap <pkg> (--view <viewId> \| --id <n>)` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_tap`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--view viewId` | uno de los dos | — | `viewId` de la vista. | `--view com.example.app:id/search` |
| `--id n` | uno de los dos | — | Id numérico del nodo en el árbol de `ui`. Entero. | `--id 14` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js tap com.example.app --id 14
```

### Notas y límites
- Indicar los dos o ninguno da error de uso (2). Sin permiso, el pedido falla (error 4).

---

## `inspector input` — Escribir texto o teclas

Para qué sirve: escribe texto en una vista y/o pulsa una tecla de sistema.

| | |
|---|---|
| **Sintaxis** | `inspector input <pkg> [--view <viewId>] [--text <t>] [--key back\|home\|recents\|notifications\|enter]` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_input`](../mcp/pantalla.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--view viewId` | no | — | Vista donde escribir. | `--view com.example.app:id/search` |
| `--text t` | uno de `--text` / `--key` | — | Texto a escribir. Cadena; con espacios, entre comillas. | `--text "hola mundo"` |
| `--key k` | uno de `--text` / `--key` | — | `back`, `home`, `recents`, `notifications` o `enter`. | `--key enter` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js input com.example.app --view com.example.app:id/search --text hola --key enter
```

### Notas y límites
- Sin `--text` ni `--key`, error de uso (2).

---

## `inspector get` — Leer un valor

Para qué sirve: lee un campo estático, un campo de un objeto fijado o un valor de heap por su objetivo.

| | |
|---|---|
| **Sintaxis** | `inspector get <pkg> <objetivo>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_get`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<objetivo>` | sí | — | Se manda tal cual al Inspector; la gramática (campo estático, handle…) está en la [referencia de `inspector_get`](../mcp/heap-java.md). | `com.example.app.net.ApiClient.BASE_URL` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js get com.example.app com.example.app.net.ApiClient.BASE_URL
```

---

## `inspector methods` — Métodos de una clase

Para qué sirve: lista los métodos (con firma JNI) de una clase cargada.

| | |
|---|---|
| **Sintaxis** | `inspector methods <pkg> <Clase> [--inherited]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_methods`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase>` | sí | — | Nombre completo, p. ej. `com.example.app.net.ApiClient`. | `com.example.app.net.ApiClient` |
| `--inherited` | no | apagado | Incluye también los métodos heredados. | `--inherited` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js methods com.example.app com.example.app.net.ApiClient --inherited
```

---

## `inspector methods-live` — Métodos vistos en vivo

Para qué sirve: métodos que la traza ha visto ejecutarse en la sesión viva, paginados.

| | |
|---|---|
| **Sintaxis** | `inspector methods-live <pkg> [--after <cursor>] [--limit <n>]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_methods_live`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--after cursor` | no | desde el principio | Cursor de la respuesta anterior para seguir. Cadena opaca: el cursor `next` de la respuesta anterior. | `--after 250` |
| `--limit n` | no | lo decide el Inspector | Máximo de elementos. Entero positivo; el CLI no fija tope propio (lo decide el Inspector). | `--limit 100` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js methods-live com.example.app --limit 100
```

---

## `inspector call` — Llamar a un método

Para qué sirve: invoca un método de la app (estático, o sobre una instancia) con argumentos JSON y devuelve el resultado.

| | |
|---|---|
| **Sintaxis** | `inspector call <pkg> '<Clase.método>(<args JSON>)' [--on …\|--on-new] [--on-main] [--pin] [--observe] [--timeout s] [--sig <firma JNI>]` |
| **Permiso** | *Permitir llamar* |
| **Equivalente MCP** | [`inspector_call`](../mcp/llamar-e-intervenir.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `'Clase.método(args)'` | sí | — | Entre comillas. Los argumentos van como JSON dentro de los paréntesis, p. ej. `'com.example.app.Calc.sumar(2,3)'`. Se validan como un arreglo JSON; si no, error 2. | `'com.example.app.Calc.sumar(2,3)'` |
| `--on x` | no | — | Objeto receptor (un handle). Número de handle del objeto (el que dan `pin` o `find-value`). | `--on 12` |
| `--on-new` | no | apagado | Crea una instancia nueva como receptor. | `--on-new` |
| `--on-main` | no | apagado | Ejecuta en el hilo principal. | `--on-main` |
| `--pin` | no | apagado | Fija (pin) el resultado como handle. | `--pin` |
| `--observe` | no | apagado | Observa la llamada sin intervenirla (ver el MCP). | `--observe` |
| `--timeout s` | no | 5 | Segundos; debe ser positivo. El pedido espera `s + 10` s. | `--timeout 10` |
| `--sig firma` | no | — | Firma JNI para elegir una sobrecarga. Firma JNI completa, p. ej. `(II)I`. | `--sig "(II)I"` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js call com.example.app 'com.example.app.Calc.sumar(2,3)' --on-main
```

### Notas y límites
- Comillas simples en bash/PowerShell para que el shell no se coma los paréntesis ni las comillas del JSON.

---

## `inspector pin` — Fijar un handle

Para qué sirve: fija un objeto del heap para que el recolector no lo libere.

| | |
|---|---|
| **Sintaxis** | `inspector pin <pkg> <handle>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pin`](../mcp/heap-java.md) con `action: pin` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle>` | sí | — | Número del objeto (`12` o `#12`); un valor no numérico da error 2. | `12` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js pin com.example.app 12
```

---

## `inspector unpin` — Soltar un handle

Para qué sirve: suelta un handle fijado, o todos con `all`.

| | |
|---|---|
| **Sintaxis** | `inspector unpin <pkg> <handle\|all>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pin`](../mcp/heap-java.md) con `action: unpin` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle\|all>` | sí | — | Número del objeto, o `all` para soltar todos. | `all` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js unpin com.example.app all
```

---

## `inspector find-value` — Buscar un valor

Para qué sirve: busca un texto en el origen (traza), el heap, las capturas y el estado vigilado, en una sola llamada.

| | |
|---|---|
| **Sintaxis** | `inspector find-value <pkg> "<texto>" [--where all\|trace\|heap\|captures\|state] [--after <heap.scannedTo>] [--session <id\|live>]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_find_value`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `"<texto>"` | sí | — | Texto a buscar. Una vez codificado admite como máximo 300 caracteres (con acentos o símbolos usa uno más corto). Si empieza por `--`, ponlo tras `--`. | `"token"` |
| `--where d` | no | `all` | `all`, `trace` (origen), `heap`, `captures` o `state`. Otro valor, error 2. | `--where heap` |
| `--after n` | no | desde el principio | Solo para el heap: el `scannedTo` de una respuesta recortada, para seguir. Debe ser un entero. | `--after 4096` |
| `--session s` | no | `live` | Id de sesión o `live`. Id numérico de sesión o la palabra `live`. | `--session live` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js find-value com.example.app "token" --where heap
```

Con `all` la respuesta trae una parte por fuente (`origin`, `heap`, `captures`, `state`). Una parte que esta versión no soporta sale como `{unavailable: motivo}`; el heap recortado trae `hint` con el siguiente `--after`.

---

## `inspector read` — Leer el contenido de un handle

Para qué sirve: lee un trozo (String, `byte[]`, `char[]`, arreglo primitivo) de un objeto. Con `--out` baja **todo** el contenido a un archivo.

| | |
|---|---|
| **Sintaxis** | `inspector read <pkg> <handle> [--offset n] [--len n] [--enc text\|hex\|base64] [--out archivo]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_object`](../mcp/heap-java.md) con `action: read` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<handle>` | sí | — | Número del objeto; `Clase@hash` no vale (error 2). | `12` |
| `--offset n` | no | 0 | Desde qué posición leer. Entero >= 0. | `--offset 128` |
| `--len n` | no | lo decide el Inspector | Tamaño del trozo (1 a 16384). | `--len 256` |
| `--enc e` | no | — | `text`, `hex` o `base64`; otro valor, error 2. | `--enc hex` |
| `--out archivo` | no | — | Vuelca todo en bucle de trozos de 16384 bytes, siempre en base64 (bytes crudos). Ruta relativa; no pisa. Si falla a medias, no queda archivo parcial. Con `--out` se ignoran `--offset`, `--len` y `--enc`. | `--out cuerpo.bin` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js read com.example.app 12 --len 256 --enc hex
node tools/inspector-cli/bin/inspector.js read com.example.app 12 --out cuerpo.bin
```

Con `--out` sale `{path, handle, total, sha256}` (sin los bytes).

---

## `inspector dex-dump` — Volcar dex de la memoria

Para qué sirve: encuentra los dex cargados en la memoria de la app (útil con packers) y los baja al PC como `dex-<dirhex>.dex`, verificando su checksum.

| | |
|---|---|
| **Sintaxis** | `inspector dex-dump <pkg> (--out <directorio> \| --list) [--all] [--from 0xADDR] [--to 0xADDR]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_dex_dump`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--out directorio` | uno de `--out` / `--list` | — | Directorio relativo dentro del directorio actual (se crea). No pisa archivos (los que ya existen salen en `skipped` con `reason: exists`). | `--out dex` |
| `--list` | uno de `--out` / `--list` | apagado | Solo lista los dex (`address`, `size`, `version`, `checksumOk`, `region`) sin bajar nada. | `--list` |
| `--all` | no | apagado | Incluye todas las regiones, no solo las habituales. | `--all` |
| `--from 0xADDR` | no | inicio | Dirección donde empezar el escaneo. Hexadecimal con prefijo `0x`. | `--from 0x7f00000000` |
| `--to 0xADDR` | no | fin | Dirección donde terminar. Hexadecimal con prefijo `0x`. | `--to 0x7f40000000` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js dex-dump com.example.app --list
node tools/inspector-cli/bin/inspector.js dex-dump com.example.app --out dex
```

Sale `{files, skipped, truncated}`. Mira `checksumOk` de cada archivo y las razones de `skipped` (`cdex`, `exists`, `changed`, `unreadable`).

### Notas y límites
- Topes por llamada: 64 dex y 256 MiB; si se alcanzan, `truncated: true`.
- Los dex compactos (`cdex`, versión 0) se saltan.
- Sin `--out` ni `--list`, error 2.

---

## `inspector class-dump` — Volcar UNA clase viva

Para qué sirve: baja al PC **una** clase cargada por nombre (aunque sea ofuscada o venga de un dex en memoria). `format: dex` da la representación dex (para jadx) pero exige un runtime *debuggable*; `format: listing` da un `.txt` legible (estructura + bytecode dalvik por `GetBytecodes`) y **funciona en teléfono físico de producción**.

| | |
|---|---|
| **Sintaxis** | `inspector class-dump <pkg> <Clase> --out <directorio> [--format dex\|listing]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_class_dump`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase>` | sí | — | Nombre con puntos (ofuscado incluido); internos con `$`. La clase debe estar ya cargada. | `com.foo.Bar` |
| `--out directorio` | sí | — | Directorio relativo (se crea). Guarda `<Clase>.dex` o `<Clase>.txt`. No pisa archivos. | `--out dump` |
| `--format dex\|listing` | no | `dex` | `dex`: representación dex (jadx; exige runtime debuggable). `listing`: texto legible por `GetBytecodes` (funciona en físico). | `--format listing` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js class-dump com.example.app com.foo.Bar --out dump --format listing
```

Sale `{path, total, sha256}`. Con `listing`, los operandos (`const-string`, `invoke`, `field`) salen como índice crudo (sin constant pool).

### Notas y límites
- `format: dex` en un físico de producción responde error de capacidad (JVMTI `kArtTiVersion` no concede `RetransformClasses`): usá `listing`.
- La clase tiene que estar cargada; si no, error.
- No pisa archivos existentes.

---

## `inspector decompile` — Decompilar un .dex ya bajado

Para qué sirve: corre `baksmali` (por defecto) o `jadx` sobre un `.dex` ya bajado al PC (de `dex-dump` o `class-dump --format dex`) y escribe la salida en un directorio. No usa el dispositivo. Si no hay baksmali en env/PATH/caché, se auto-extrae el fat-jar bundleado del APK del inspector instalado (vía adb) la primera vez.

| | |
|---|---|
| **Sintaxis** | `inspector decompile <dexfile> --out <directorio> [--tool baksmali\|jadx]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_decompile`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<dexfile>` | sí | — | Ruta relativa (sin `..`) de un `.dex` existente. | `dump/dex-0x7f000000.dex` |
| `--out directorio` | sí | — | Directorio relativo de salida (se crea). | `--out dump/smali` |
| `--tool baksmali\|jadx` | no | `baksmali` | Decompilador. Se busca en `INSPECTOR_BAKSMALI` / `INSPECTOR_JADX` (`.jar` → `java -jar`) o en `PATH`. | `--tool jadx` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js decompile dump/dex-0x7f000000.dex --out dump/smali
```

Sale `{outDir, tool, ok, files}`.

### Notas y límites
- Si no encuentra la herramienta en env/PATH/caché ni puede auto-extraerla del APK: error con instrucciones para instalar baksmali/jadx.
- baksmali viene **bundleado** en el APK del inspector (construido de source) y se auto-extrae a `~/.inspector/tools/` la primera vez: por eso anda offline sin instalar nada. Reconstruir/actualizar: cloná `github.com/google/smali`, `./gradlew :baksmali:fatJar`, copiá el fat-jar a `app/src/main/assets/` y recompilá. jadx no viene bundleado.
- Timeout de 120 s.

---

## `inspector state` — Estado en vivo

Para qué sirve: vigila campos, contenedores (StateFlow/LiveData/Compose) y memoria nativa, y consulta valor actual, historial y origen. Antes de usarlo lee la receta `help estado-en-vivo 0`.

| | |
|---|---|
| **Sintaxis** | `inspector state <pkg> <current\|list\|watch\|watch-native\|unwatch\|frameworks\|owner\|history\|search\|from-view\|value> …` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_state`](../mcp/traza-y-estado.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<subcomando>` | sí | — | Uno de la tabla siguiente; otro da error 2 con la sintaxis. | `current` |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| `current` | Valores vigentes de lo vigilado | `inspector state <pkg> current [--session s]` |
| `list` | Qué está vigilado | `inspector state <pkg> list` |
| `watch` | Vigilar un campo, patrón o retorno de método | `inspector state <pkg> watch <Clase.campo\|patrón\|Clase.método@return> [--initial] [--full] [--sig <firma JNI>]` |
| `value` | Valor completo guardado de un evento | `inspector state <pkg> value <seq> [--session s] [--offset n] [--limit n]` |
| `watch-native` | Vigilar memoria nativa | `inspector state <pkg> watch-native <mód+0xOFF\|0xADDR> <len> [--hw\|--poll ms]` |
| `unwatch` | Dejar de vigilar | `inspector state <pkg> unwatch <id>` |
| `frameworks` | Activar o no el soporte de StateFlow/LiveData/Compose | `inspector state <pkg> frameworks on\|off` |
| `owner` | Quién referencia un objeto | `inspector state <pkg> owner <obj>` |
| `from-view` | Estado detrás de la vista en pantalla | `inspector state <pkg> from-view [--class c] [--watch]` |
| `history` | Anterior → nuevo de un id | `inspector state <pkg> history <id> [--session s] [--obj n] [--after n] [--limit n]` |
| `search` | Buscar un texto en lo vigilado | `inspector state <pkg> search "<texto>" [--session s] [--ci] [--after n] [--limit n]` |

### `state current`

Valores vigentes de lo vigilado. `--session s`: id de sesión o `live` (por defecto `live`).

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app current
```

### `state list`

Lista lo que hay vigilado. No lleva opciones.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app list
```

### `state watch`

Vigila `Clase.campo`, `Clase.*` o `Clase.método@return`. `--initial` emite también el valor inicial; `--full` guarda el valor completo (recupéralo con `state value`); `--sig` da la firma JNI para desambiguar sobrecargas de `@return`.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch com.example.app.net.ApiClient.token --initial
```

Para ver el arranque, vigila **antes** de `launch`.

### `state value`

Sirve por trozos el valor completo guardado del evento `<seq>` (número entero; si no, error 2). `--session` (por defecto `live`), `--offset`, `--limit` (1 a 16384). La respuesta trae el total.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app value 42 --limit 4096
```

### `state watch-native`

Vigila `<len>` bytes (entero positivo) en `módulo+0xOFFSET` o `0xADDR`. `--hw` usa un watchpoint de hardware (tamaños 1/2/4/8 alineados); `--poll ms` sondea cada `ms` (mínimo 20, por defecto 100 en el Inspector). `--hw` y `--poll` son excluyentes (error 2).

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch-native libexample.so+0x1a2b0 8 --hw
```

### `state unwatch`

Quita la vigilancia con el `<id>` que da `list`.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app unwatch com.example.app.net.ApiClient.token
```

### `state frameworks`

`on` u `off` (otro valor, error 2): activa o apaga el soporte de contenedores StateFlow, LiveData y Compose.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app frameworks on
```

### `state owner`

Quién referencia al objeto `<obj>` (número, con o sin `#`; no numérico, error 2). Con `mapping`, un escritor "(ambiguo)" es una lista de candidatos que incluye el real.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app owner 12
```

### `state from-view`

Encuentra el estado detrás de la vista en pantalla. `--class c` acota a una clase; `--watch` empieza a vigilar lo encontrado.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app from-view --watch
```

### `state history`

Historial anterior → nuevo del `<id>`. `--session` (por defecto `live`), `--obj n` (instancia), `--after n`, `--limit n` para paginar.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app history com.example.app.net.ApiClient.token --limit 20
```

### `state search`

Busca `"<texto>"` en los valores vigilados (dónde nació un valor). `--session`, `--ci` (sin distinguir mayúsculas), `--after n` (el `scannedTo` de una respuesta recortada), `--limit n` (máximo 500, o error 2). Sin coincidencias y sin recorte, la respuesta añade un `hint` para buscar en el heap con `find-value`.

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app search "abc123" --ci
```

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js state com.example.app watch com.example.app.net.ApiClient.token
node tools/inspector-cli/bin/inspector.js state com.example.app history com.example.app.net.ApiClient.token
```

### Notas y límites
- No necesita *Permitir intervenir*.
- Un subcomando sin su argumento obligatorio da error 2 con la sintaxis (`inspector state <pkg> <sub> …`).

---

## `inspector prefs` — SharedPreferences de la app

Para qué sirve: lista los archivos de `shared_prefs/` o lee uno, parseado. Solo lectura del data dir de una app habilitada (lo lee el daemon con root).

| | |
|---|---|
| **Sintaxis** | `inspector prefs <pkg> [<nombre>]` |
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **Equivalente MCP** | [`inspector_prefs`](../mcp/almacenamiento.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<nombre>` | no | lista | Nombre del archivo de prefs. Sin él, la lista; con él, sus valores. | `main_prefs` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js prefs com.example.app main_prefs
```

### Notas y límites
- Puede contener secretos: pide solo lo que necesites.

---

## `inspector read-file` — Leer un archivo del data dir

Para qué sirve: lee bytes de un archivo bajo `/data/data/<pkg>/`, por rango. Solo lectura.

| | |
|---|---|
| **Sintaxis** | `inspector read-file <pkg> <ruta> [--offset n] [--len n] [--enc text\|hex\|base64]` |
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **Equivalente MCP** | [`inspector_file`](../mcp/almacenamiento.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<ruta>` | sí | — | Relativa al data dir (`files/x.json`, `databases/a.db`). Se rechazan `..`, rutas absolutas ajenas y enlaces que salgan. | `files/config.json` |
| `--offset n` | no | 0 | Desde dónde leer. Entero >= 0. | `--offset 128` |
| `--len n` | no | 4096 | 1 a 65536. | `--len 1024` |
| `--enc e` | no | — | `text`, `hex` o `base64`. | `--enc hex` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js read-file com.example.app files/config.json --len 1024
```

La respuesta trae `total` (tamaño del archivo) para seguir con `--offset`.

---

## `inspector sqlite` — Consultar una BD SQLite

Para qué sirve: SQL de solo lectura sobre una base del data dir, ejecutado en el dispositivo (no baja la BD).

| | |
|---|---|
| **Sintaxis** | `inspector sqlite <pkg> <db> <query SQL> [--max n]` |
| **Permiso** | Ninguno (la app debe estar habilitada) |
| **Equivalente MCP** | [`inspector_sqlite`](../mcp/almacenamiento.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<db>` | sí | — | BD relativa al data dir (`databases/app.db`). | `databases/app.db` |
| `<query SQL>` | sí | — | Consulta, entre comillas (hasta 1000 caracteres); una escritura falla (`query_only`). | `"SELECT name FROM sqlite_master"` |
| `--max n` | no | 100 | Máximo de filas. Entero positivo; el CLI no fija tope propio. | `--max 50` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js sqlite com.example.app databases/app.db "SELECT name FROM sqlite_master WHERE type='table'"
```

Sale `{columns, rows, rowCount, truncated}`.

### Notas y límites
- Tiempo de espera del pedido: 20 s.
- El daemon consulta una copia de la BD y de su `-wal`, tope 256 MiB.

---

## `inspector net-pin` — Fijar una petición de red

Para qué sirve: retiene una petición por id para que no se pierda del anillo de captura.

| | |
|---|---|
| **Sintaxis** | `inspector net-pin <pkg> <sesión\|live> <id> [--off]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) con `action: pin` / `unpin` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<sesión\|live>` | sí | — | Id de sesión o `live`. | `live` |
| `<id>` | sí | — | Id de la petición (entero >= 1). | `12` |
| `--off` | no | apagado | Suelta la petición en vez de fijarla. | `--off` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js net-pin com.example.app live 12
```

---

## `inspector net-capture-rule` — Reglas de captura de red

Para qué sirve: define patrones de URL cuyas peticiones se guardan con el cuerpo completo.

| | |
|---|---|
| **Sintaxis** | `inspector net-capture-rule <pkg> <patrón\|list\|clear [patrón]>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_network`](../mcp/red.md) con `action: rule-add` / `rule-list` / `rule-clear` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<patrón>` | uno de los tres | — | Patrón de URL a añadir. | `/api/v1/` |
| `list` | uno de los tres | — | Lista las reglas. | `list` |
| `clear [patrón]` | uno de los tres | — | Sin patrón, borra **todas** las reglas; con patrón, solo esa. | `clear /api/v1/` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js net-capture-rule com.example.app /api/v1/
node tools/inspector-cli/bin/inspector.js net-capture-rule com.example.app list
```

### Notas y límites
- Un patrón que sea exactamente `list` o `clear` se codifica para que no se lea como subcomando.

---

## `inspector pcap` — Captura de red a .pcap

Para qué sirve: captura paquetes del dispositivo (root) filtrando por puerto y, opcionalmente, por host, y baja el `.pcap` al PC.

| | |
|---|---|
| **Sintaxis** | `inspector pcap <pkg> --port n [--host ip] [--iface i\|any] [--seconds s] [--max n] [--out archivo.pcap]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_pcap`](../mcp/red.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `--port n` | sí | — | Puerto, 1 a 65535. | `--port 443` |
| `--host ip` | no | todos | Dirección IPv4 (`a.b.c.d`). | `--host 192.0.2.10` |
| `--iface i` | no | `any` | Interfaz (`wlan0`, `any`…). | `--iface wlan0` |
| `--seconds s` | no | 20 | 1 a 120. | `--seconds 30` |
| `--max n` | no | 2000 | Máximo de paquetes, 1 a 4000. | `--max 1000` |
| `--out archivo.pcap` | no | — | Baja el archivo al PC (ruta relativa, no pisa). Sin él, el archivo queda en el dispositivo y se informa `devicePath`. | `--out trafico.pcap` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js pcap com.example.app --port 443 --seconds 30 --out trafico.pcap
```

Con `--out` sale `{pcFile, packets}`; sin él, `{devicePath, packets}`.

### Notas y límites
- El tráfico TLS queda cifrado en el `.pcap`.
- Sin `--port`, error 2. Rangos fuera de límite los rechaza el Inspector (error 4).

---

## `inspector pdump` — Volcar una región de memoria de un proceso

Para qué sirve: vuelca una región de memoria nativa de un proceso a un archivo y lo baja al PC (para análisis o emulación offline).

| | |
|---|---|
| **Sintaxis** | `inspector pdump <pkg> <0xADDR> <len> --pid N [--out archivo.bin]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_native_dump`](../mcp/memoria-nativa.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<0xADDR>` | sí | — | Dirección inicial en hexadecimal. | `0x7f00000000` |
| `<len>` | sí | — | Bytes a volcar: decimal o `0x…`, de 1 a 512 MiB. | `65536` |
| `--pid N` | sí | — | Proceso del que leer. | `--pid 12345` |
| `--out archivo.bin` | no | — | Baja el archivo al PC (ruta relativa, no pisa). Sin él, queda en el dispositivo (`devicePath`). | `--out region.bin` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js pdump com.example.app 0x7f00000000 65536 --pid 12345 --out region.bin
```

Con `--out` sale `{pcFile, bytes}`.

### Notas y límites
- El CLI convierte `<len>` con `Number`, así que usa decimal si dudas del formato `0x…`.

---

## `inspector tools` — Listar las herramientas del MCP

Para qué sirve: lista todas las herramientas del MCP (nombre, título y si siguen disponibles en `--read-only`) a partir de las mismas definiciones que usa el servidor MCP.

| | |
|---|---|
| **Sintaxis** | `inspector tools [--read-only] [--human]` |
| **Permiso** | Ninguno (no habla con el dispositivo) |
| **Equivalente MCP** | [Referencia del MCP](../mcp/index.md) (`tools/list`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `--read-only` | no | todas | Lista solo las herramientas que existen en modo solo lectura. | `--read-only` |
| `--human` | no | JSON | Una línea de texto por herramienta (`nombre  título  [read-only]`). | `--human` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js tools
node tools/inspector-cli/bin/inspector.js --human tools --read-only
```

Sale un arreglo `[{name, title, readOnly}]`; `readOnly: true` marca las herramientas que no cambian nada en el dispositivo.

### Notas y límites
- Con el nombre de la lista (con o sin el prefijo `inspector_`) se ejecuta con [`inspector tool`](#inspector-tool).

---

## `inspector tool` — Ejecutar cualquier herramienta del MCP

Para qué sirve: ejecuta la herramienta del MCP `<nombre>` con argumentos JSON, validados con su mismo esquema y con el mismo contexto que el servidor MCP. Así el CLI cubre el 100 % del MCP sin duplicar código.

| | |
|---|---|
| **Sintaxis** | `inspector tool <nombre> [<json> \| @archivo.json] [--read-only]` |
| **Permiso** | El de la herramienta elegida (*Permitir llamar* / *Permitir intervenir* se abren con `inspector permission`) |
| **Equivalente MCP** | La propia herramienta: [referencia del MCP](../mcp/index.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<nombre>` | sí | — | Nombre de la herramienta, con o sin el prefijo `inspector_` (`inspector tools` las lista). Desconocida: código 2. | `trace` |
| `<json>` | no | `{}` | Argumentos como un objeto JSON, validado con el esquema de la herramienta; si falla, código 2 con el parámetro afectado. En PowerShell, entre comillas simples. | `'{"pkg":"com.example.app","limit":50}'` |
| `@archivo.json` | no | — | En lugar de `<json>`: lee el objeto de un archivo (forma segura en PowerShell). | `@hook.json` |
| `--read-only` | no | apagado | Solo existen las herramientas de solo lectura y las acciones que cambian algo se niegan, como en `mcp.js --read-only`. | `--read-only` |

Opciones globales que respeta (antes del comando): `--serial`, `--no-verify-peer`, `--human`.

### Ejemplos

```bash
# lectura
node tools/inspector-cli/bin/inspector.js tool apps '{}'
node tools/inspector-cli/bin/inspector.js --serial 0123456789ABCDEF tool trace '{"pkg":"com.example.app","limit":50}'

# acción con permiso: primero se abre la puerta, luego se interviene
node tools/inspector-cli/bin/inspector.js permission com.example.app intervene on
node tools/inspector-cli/bin/inspector.js tool intervention '{"pkg":"com.example.app","action":"status"}'

# argumentos desde un archivo
node tools/inspector-cli/bin/inspector.js tool inspector_native_hook @hook.json
```

Imprime el mismo JSON que devolvería el MCP (recortado igual). Un parámetro mal escrito sale como `{"error": "inspector_reconnect: argumentos no válidos: pid: …"}` con código de salida `2`.

### Notas y límites
- Equivale 1:1 a la [referencia del MCP](../mcp/index.md): los parámetros de cada herramienta están documentados allí.
- Aquí no hay sesión MCP: el dispositivo se elige con `--serial` (o `ANDROID_SERIAL`/el único conectado) y `inspector_device use` solo vale dentro de ese proceso.
- Las recetas de descifrado se leen de `~/.inspector/decoders.json`, como en el MCP.

---

## `inspector raw` — Pedido directo al socket

Para qué sirve: manda una línea tal cual al socket del Inspector, para comandos que este CLI no envuelve (`sessions`, `trace`, `events`, `net`, `heap`, `bp`, `summary`…). Es el mismo vocabulario que `ctl`.

| | |
|---|---|
| **Sintaxis** | `inspector raw <pkg> <cmd> [args…]` |
| **Permiso** | Según el comando |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app (formato `a.b.c`). | `com.example.app` |
| `<cmd>` | sí | — | Nombre del comando: minúsculas, dígitos y guiones, empezando por letra. | `sessions` |
| `[args…]` | no | — | Argumentos sin interpretar. Aquí no se leen `--serial` ni `--human` después de `raw` (ponlos antes). | `live --limit 50` |

### Ejemplos

```bash
node tools/inspector-cli/bin/inspector.js --human raw com.example.app sessions
node tools/inspector-cli/bin/inspector.js raw com.example.app trace live --limit 50
```

### Notas y límites
- Un argumento no puede llevar saltos de línea y la línea completa debe ser menor de 4096 bytes.
- La sintaxis y rangos de cada comando están en [la referencia de `ctl`](index.md) y en el [MCP](../mcp/index.md).

---

## `inspector web` — Panel web

Para qué sirve: abre un panel en el navegador (página única que consulta `/api/*`; cada ruta se traduce a la misma línea del socket que usa el CLI). No es un subcomando de `inspector.js`: es otro programa, `tools/inspector-cli/bin/web.js`.

| | |
|---|---|
| **Sintaxis** | `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]` |
| **Permiso** | Ninguno para ver; las acciones del panel siguen las puertas de cada app |
| **Equivalente MCP** | [`inspector_panel`](../mcp/primeros-pasos.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `--serial s` | no | autodetección (como el CLI) | Dispositivo. | `--serial 0123456789ABCDEF` |
| `--port n` | no | 0 (puerto libre al azar) | Entero de 0 a 65535; otro valor, error. | `--port 8765` |
| `--read-only` | no | apagado (o `APP_INSPECTOR_READ_ONLY=1`) | Rechaza las acciones (reglas, puntos de parada, `undo-all`) con 403. | `--read-only` |
| `--no-verify-peer` | no | apagado | Omite la comprobación del socket. | `--no-verify-peer` |
| `--decoders ruta` | no | `~/.inspector/decoders.json` | Archivo de recetas para descifrar respuestas (ver [`mcp/index.md`](../mcp/index.md)). | `--decoders ./decoders.json` |

### Ejemplos

```bash
node tools/inspector-cli/bin/web.js --port 8765 --read-only
```

Escribe `Panel del Inspector: http://127.0.0.1:<puerto>  (serial …)` y se queda corriendo; Ctrl+C lo cierra.

### Notas y límites
- Solo escucha en `127.0.0.1`. Rechaza con 403 las peticiones cuyo `Host` no sea `127.0.0.1:<puerto>` o `localhost:<puerto>` (DNS rebinding) y los POST sin la cabecera `x-inspector: 1` (CSRF).
- Códigos de salida: 2 por opción desconocida o sin valor (con el uso en la salida de error), 1 si no arranca (sin dispositivo, decodificadores no válidos), 0 al cerrar con Ctrl+C o SIGTERM.
- También se abre dentro del proceso del MCP con `mcp.js --web [puerto]`.
