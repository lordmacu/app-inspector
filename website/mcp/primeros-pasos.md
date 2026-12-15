# Primeros pasos: dispositivo, apps, sesión y permisos

Estas son las herramientas con las que empiezas y terminas cualquier análisis: ver qué ayuda hay, elegir el dispositivo, elegir la app, abrir las puertas de permiso, lanzar la app con traza, recuperar una sesión caída y deshacer lo que hayas tocado.

Flujo típico:

1. [`inspector_help`](#inspector_help-ayuda-de-app-inspector) sin argumentos: el índice y el flujo.
2. [`inspector_device`](#inspector_device-dispositivo-activo) `list` (y `use` si hay varios dispositivos).
3. [`inspector_apps`](#inspector_apps-apps-inspeccionables): elige un paquete habilitado.
4. [`inspector_permission`](#inspector_permission-permisos-de-la-app): abre las puertas que necesites.
5. [`inspector_launch`](#inspector_launch-relanzar-la-app) `{trace:true}`: la app queda grabando.
6. Observar con las herramientas de [traza y estado](traza-y-estado.md), [red](red.md), [pantalla](pantalla.md), [heap](heap-java.md)…
7. [`inspector_undo_all`](#inspector_undo_all-deshacer-todo) al terminar.

!!! note
    Esta sesión habla con un solo dispositivo a la vez. Si `inspectord` no responde o la accesibilidad del Inspector está apagada, el MCP lo arregla solo antes del primer pedido, de cada `launch`/`reconnect` y tras un fallo de conexión.

---

## `inspector_help` — Ayuda de App Inspector

Para qué sirve: es el primer gesto cuando no sabes por dónde empezar. Sin argumentos devuelve el índice completo: `primerPaso` (el flujo), `herramientas` (todas las tools con su título) e `index` (los temas).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `topic` | string | no | — (sin él, el índice) | Tema de la ayuda: uno de los temas de abajo (texto libre; uno desconocido da error con la lista). | `"topic": "permisos"` |
| `section` | string (1–100 car.) | no | — | Solo esa sección `## ` del tema: su número inicial (`"0"` casa `## 0. Receta…`) o el principio de su título. Un tema largo sin `section` trae `sections` (los títulos) y el comienzo. | `"section": "0"` |

Temas disponibles: `flujo`, `permisos`, `limites`, `herramientas`, `estado`, `red`, `memoria`, `api`, `intervenir`, `tls-nativo`, `hooks-nativos`, `memoria-nativa`, `estado-en-vivo`, `panel`, `memcap`. Un tema desconocido da error con la lista de temas.

### Ejemplos

**El índice completo:**

```json
{}
```

Obtienes `primerPaso`, `herramientas` e `index`.

**Un tema concreto:**

```json
{ "topic": "permisos" }
```

**Solo una sección de un tema largo:**

```json
{ "topic": "estado-en-vivo", "section": "0" }
```

### Notas y límites

- El tema `estado` no es el estado en vivo de la app: es la situación actual del Inspector (dispositivo, solo lectura, panel, apps y permisos). El estado en vivo de la app es el tema `estado-en-vivo` y la herramienta [inspector_state](traza-y-estado.md).
- Los temas largos llegan recortados con la lista `sections`: pide una con `section`.
- La mayoría de los temas se leen de los manuales del repo (`tools/inspector-cli/help/`); el tema `herramientas` se genera del código.

---

## `inspector_device` — Dispositivo activo

Para qué sirve: ver qué dispositivos adb hay conectados, cambiar de uno a otro sin reiniciar el MCP, o dejar el dispositivo activo listo para inspeccionar.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No (no toca ninguna app inspeccionada) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `action` | `list` \| `use` \| `prepare` | sí | — | Qué hacer (ver acciones). | `"action": "use"` |
| `serial` | string (`^[A-Za-z0-9._:-]{1,64}$`) | solo con `use` | — | Serial de adb, tal como sale de `list`. | `"serial": "emulator-5554"` |

### Acciones

| Acción | Para qué | Parámetros |
|---|---|---|
| `list` | Lista los dispositivos (serial, estado, modelo, emulador/físico) y marca cuál usa esta sesión. | — |
| `use` | Cambia de dispositivo en caliente. | `serial` |
| `prepare` | Deja listo el activo: arranca `inspectord` como root si no responde y enciende el servicio de accesibilidad del Inspector si falta. Devuelve `{daemon, accessibility}`: `"ya estaba"`, `"lanzado"`/`"relanzado"` o `"encendida"`. | — |

### Ejemplos

**Ver qué hay conectado:**

```json
{ "action": "list" }
```

**Cambiar al dispositivo elegido:**

```json
{ "action": "use", "serial": "emulator-5554" }
```

**Forzar la preparación del dispositivo activo:**

```json
{ "action": "prepare" }
```

### Notas y límites

- El MCP ya hace `prepare` solo antes del primer pedido, de cada `launch`/`reconnect` y tras un fallo de conexión; úsalo a mano solo si algo no responde.
- El panel web sigue al dispositivo activo: ver [inspector_panel](#inspector_panel-panel-web).
- Los límites de JVMTI son mayores en teléfonos físicos que en el emulador.

---

## `inspector_apps` — Apps inspeccionables

Para qué sirve: ver qué apps conoce el Inspector, para elegir un `pkg` habilitado y comprobar qué permisos tiene cada una.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

Sin parámetros.

### Ejemplos

**Listar las apps:**

```json
{}
```

Devuelve, por app, el paquete, si está activa/viva, el `pid`, la versión y los permisos de intervenir (`intervene`) y llamar (`allowCall`).

### Notas y límites

- Una app que no está habilitada no se puede inspeccionar. Cómo habilitarla: ver [inspector_analyze](#inspector_analyze-analizar-la-app-instalar-habilitar-lanzar-experto) (con `apkPath` la habilita sola) o la app Inspector en el teléfono.
- El `pid` sirve como parámetro de [inspector_reconnect](#inspector_reconnect-reconectar-a-la-app).
- Los permisos se cambian con [inspector_permission](#inspector_permission-permisos-de-la-app).

---

## `inspector_permission` — Permisos de la app

Para qué sirve: encender o apagar, desde el PC, las puertas de permiso de una app, sin confirmar en el teléfono. Sin permiso, las herramientas que lo exigen responden `isError`.

| | |
|---|---|
| **Permiso** | Ninguno (es la herramienta que los concede) |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí, si la respuesta trae `relaunch:true` |

Cada app tiene tres puertas, todas apagadas por defecto:

| Puerta | Qué habilita |
|---|---|
| **App habilitada** (`enabled`) | Que el Inspector la observe. `inspector_apps` muestra su estado. No se cambia con esta herramienta. |
| **Permitir llamar** (`permission: "call"`) | [inspector_call](llamar-e-intervenir.md). Tras activarla con la app abierta, esta se relanza (`relaunch:true`). |
| **Permitir intervenir** (`permission: "intervene"`) | [inspector_breakpoint](llamar-e-intervenir.md), [inspector_rule](llamar-e-intervenir.md), [inspector_native_hook](hooks-nativos.md) (`set`), y sobre la pantalla [inspector_tap](pantalla.md), `inspector_swipe` e [inspector_input](pantalla.md). |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `permission` | `call` \| `intervene` | sí | — | Puerta a cambiar: `call` = «Permitir llamar», `intervene` = «Permitir intervenir». | `"permission": "call"` |
| `on` | boolean | sí | — | `true` enciende, `false` apaga. | `"on": true` |

### Ejemplos

**Permitir llamar métodos:**

```json
{ "pkg": "com.example.app", "permission": "call", "on": true }
```

Si la app estaba abierta, la respuesta trae `relaunch:true`: relánzala con [inspector_launch](#inspector_launch-relanzar-la-app).

**Permitir intervenir (breakpoints, reglas, toques):**

```json
{ "pkg": "com.example.app", "permission": "intervene", "on": true }
```

**Cerrar la puerta al terminar:**

```json
{ "pkg": "com.example.app", "permission": "intervene", "on": false }
```

### Notas y límites

- El ajuste cambia al instante (sin confirmar en el teléfono) y queda en el log de intervenciones con origen PC. Pero si la app ya está viva y se lanzó **sin** ese permiso, la respuesta trae `relaunch: true`: hay que relanzarla con `inspector_launch` para que surta efecto (la llamada fallará pidiéndolo si no).
- La app debe estar habilitada antes de permitir llamar.
- [inspector_get](heap-java.md), [inspector_methods](heap-java.md), [inspector_state](traza-y-estado.md) e [inspector_capture](capturas.md) solo observan y no exigen estas puertas. [inspector_undo_all](#inspector_undo_all-deshacer-todo) funciona aunque «Permitir intervenir» esté apagado.
- Con `--read-only` la herramienta no existe.

---

## `inspector_launch` — Relanzar la app

Para qué sirve: cierra y vuelve a abrir la app para que arranque bajo el agente, normalmente con la traza activada. Es el paso que deja la app «grabando» y crea la sesión viva.

| | |
|---|---|
| **Permiso** | Ninguno (`captures` y `preset` exigen no estar en solo lectura) |
| **En `--read-only`** | Disponible (sin `captures` ni `preset`) |
| **Relanza o altera la app** | Sí: la cierra y la abre de nuevo (o, con `late`, se adjunta sin relanzar) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `trace` | boolean | no | — (omitido = sin traza) | Arranca con la traza de métodos activada. | `"trace": true` |
| `wait` | boolean | no | `false` (con `captures`/`preset`: `true`) | Espera a que la app quede grabando (sesión viva nueva) antes de responder. | `"wait": true` |
| `waitSeconds` | integer 1–120 | no | 30 (máx. 120) | Plazo de `wait` en segundos. Si no queda grabando a tiempo, da error. | `"waitSeconds": 60` |
| `main` | boolean | no | `false` | Incluye el hilo principal (UI) en la traza; por defecto no, para no saturar la app. | `"main": true` |
| `nativeTls` | boolean | no | `false` | Captura TLS nativo/BoringSSL (Cronet) de la app; por defecto no, usa inline-hook. | `"nativeTls": true` |
| `webviewDbg` | boolean | no | `false` | Activa la depuración del WebView (`setWebContentsDebuggingEnabled`) desde el arranque, sin "Permitir llamar"; luego [inspector_webview](llamar-e-intervenir.md) `targets`/`eval`/`network`. | `"webviewDbg": true` |
| `memcap` | string (nombre de `.so`, `[A-Za-z0-9_.+-]`, 1–128) | no | — | Captura el claro HTTP de un cliente nativo que cifra en su propia lib (BoringSSL estático sin símbolos, donde `nativeTls` no llega): engancha `memcpy`/`memmove` por GOT de ese módulo y emite eventos de categoría `memcap`. | `"memcap": "libranger-jni.so"` |
| `late` | boolean | no | `false` (automático si se detecta un packer) | Se adjunta a la app ya abierta y asentada, sin relanzarla. | `"late": true` |
| `procs` | string | no | — | Además del principal, adjunta la traza a estos procesos hijo de la app (nombre completo, separados por coma, hasta 8). El daemon les inyecta el agente cuando spawnean (incluso al dar Play, hasta 180 s) y cada hijo se graba como otra sesión de la app, con el proceso en su nombre. No lo atiende `late` ni una app con packer autodetectado (la sesión lo avisa). | `"procs": "com.example.app:catalog"` |
| `captures` | array de 1–16 objetos | no | — | Arma estas capturas antes de relanzar, para capturar el arranque. Cada objeto: `method` (string 3–200, obligatorio), `sig` (string 1–128), `depth` (entero 1–8), `this` (boolean), `args` (boolean), `ret` (boolean), `rate` (entero 1–1000). Mismos campos que `inspector_capture set`. | `"captures": [{"method": "com.example.app.net.ApiClient.sign", "depth": 2}]` |
| `preset` | `crypto` | no | — | Arma de un tiro toda la cripto Java (`Cipher`/`Mac`/`MessageDigest`/`Signature`: init + update + doFinal/digest/sign/verify, `depth` 2). | `"preset": "crypto"` |
| `resetCaptures` | boolean | no | `false` | Con `captures`: vacía antes todas las capturas guardadas (también las de predicado). Solo capturas armadas: nunca borra datos de la app. | `"resetCaptures": true` |

### Modos

- **`trace`**: sin él la app se relanza pero sin traza de métodos. Para casi todo análisis usa `trace:true`.
- **`main`**: añade el hilo principal (UI) a la traza. Da más cobertura de la interfaz pero más ruido.
- **`nativeTls`**: sin esto [inspector_network](red.md) no ve el tráfico TLS que va por una librería nativa (Cronet/BoringSSL). Actívalo en apps que usen su propio cliente nativo.
- **`memcap`**: cuando el cliente HTTP nativo trae BoringSSL estático en su propia `.so` (sin `SSL_read`/`SSL_write` exportados), `nativeTls` no ve nada. Pasa el nombre del módulo (`"libranger-jni.so"`) y el agente engancha su `memcpy`/`memmove` por GOT: los buffers que parecen HTTP salen como eventos `memcap` (léelos con [inspector_events](traza-y-estado.md) `category:"memcap"`, [inspector_find_value](traza-y-estado.md) o `inspector_export_postman`). Detalle: `inspector_help memcap`.
- **`webviewDbg`**: enciende la depuración del WebView desde el arranque, sin "Permitir llamar" (la alternativa en caliente es `inspector_webview action:"enable"`, que sí lo exige). Sirve para ver las páginas del primer arranque.
- **`late`**: para apps con anti-tamper o packer (tipo SecNeo/DexHelper) que se caen en el splash si el agente entra al arrancar. Abre la app, déjala quieta (por ejemplo en el login) y llama con `late:true`: se adjunta sin relanzar. Se activa solo si se detecta un packer. Con `captures` no graba el arranque.
- **`procs`**: por defecto la traza solo cubre el proceso principal. Muchas apps corren su motor de red/contenido en un **proceso hijo** aparte (uno con nombre `paquete:sufijo`, por ejemplo `com.example.app:catalog` o `:streaming`), y ahí no verías nada. Pásalos en `procs` (nombre completo, separados por coma, hasta 8) y el daemon los **vigila y les inyecta el agente en cuanto spawnean** —incluso si el hijo no arranca hasta que das Play, hasta 180 s—. Cada hijo se graba como **otra sesión de la misma app**, con el proceso en el nombre (`Sesión 1.0 · pid 8123 · com.example.app:catalog`): búscala con [inspector_sessions](traza-y-estado.md) y pasa su `id` como `session` a `inspector_trace`/`inspector_events`/`inspector_network`. `live` sigue siendo el proceso principal. Si un hijo no aparece a tiempo, la sesión principal lo avisa en su `notice`. El hijo graba traza y eventos del agente; capturas, vigilancias e intervención siguen siendo del principal. Para descubrir qué procesos tiene la app usa [inspector_modules](memoria-nativa.md) con `procs:true`. No lo atiende `late:true` (ese camino solo toca el principal).
- **`captures` / `preset` / `resetCaptures`**: arman capturas de métodos antes de relanzar, así atrapas las primeras llamadas del arranque. `preset:"crypto"` se puede combinar con `captures`. Se leen luego con [inspector_capture](capturas.md) (`list`, `get`, y `ops` para agrupar operaciones crypto y recalcular HMAC/digest; GCM y asimétrico salen con clave y claro pero `recomputed:"n/a"`). Se corta en el primer error sin relanzar. Respuesta: `{steps:[{method,applied,state,reason}], cleared, launched, launch:{ready,sessionId,pid}}`.
- **`wait` / `waitSeconds`**: el launch es asíncrono. Sin `wait`, responde `state:"starting"` y la app tarda unos 10 s en quedar grabando. Con `wait:true` la llamada espera una sesión viva nueva y devuelve además `{ready:true, sessionId, pid}`.

### Ejemplos

**Lanzamiento normal con traza, esperando la sesión:**

```json
{ "pkg": "com.example.app", "trace": true, "wait": true }
```

Obtienes `{pkg, trace, started, state}` más `{ready:true, sessionId, pid}`.

**TLS nativo y hilo principal, con más plazo:**

```json
{ "pkg": "com.example.app", "trace": true, "main": true, "nativeTls": true, "wait": true, "waitSeconds": 60 }
```

**Adjuntar a una app ya abierta (anti-tamper):**

```json
{ "pkg": "com.example.app", "trace": true, "late": true }
```

**Trazar también un proceso hijo (el motor corre en `:catalog`):**

```json
{ "pkg": "com.example.app", "trace": true, "procs": "com.example.app:catalog", "wait": true, "waitSeconds": 60 }
```

**Capturar la cripto del arranque:**

```json
{ "pkg": "com.example.app", "trace": true, "preset": "crypto" }
```

**Capturar un método concreto desde el arranque:**

```json
{
  "pkg": "com.example.app",
  "trace": true,
  "resetCaptures": true,
  "captures": [
    { "method": "com.example.app.net.ApiClient.sign", "depth": 2 }
  ]
}
```

### Notas y límites

- Si la app no queda grabando en `waitSeconds`, la llamada da error: sube el plazo (máx. 120) o revisa con [inspector_sessions](#inspector_sessions-sesiones-de-una-app).
- `captures` y `preset` no están disponibles en `--read-only`.
- Relanzar cierra la app y pierde su estado en memoria. Si solo se cayó la sesión y la app sigue viva, usa [inspector_reconnect](#inspector_reconnect-reconectar-a-la-app).
- Para vigilar el arranque con [inspector_state](traza-y-estado.md), vigila antes del launch.
- `procs` exige un Inspector cuya app **y** daemon soporten adjuntar procesos hijo (toda la cadena: la app que recibe el pedido del MCP y el daemon root que inyecta el agente). Una versión sin ese soporte rechaza la línea con «esta versión del Inspector no soporta/rechazó los argumentos»; si falla, actualiza el Inspector del teléfono. El nombre de cada proceso debe ser el completo (`paquete`, `paquete:sufijo` o `paquete.algo` de la misma app); otro nombre se rechaza. Si solo quieres leer memoria nativa de un hijo sin trazarlo, no hace falta `procs`: usa el `pid` en [inspector_modules](memoria-nativa.md)/`native_read`/`native_find`.
- Si falta el permiso para algo posterior, véase [inspector_permission](#inspector_permission-permisos-de-la-app).

---

## `inspector_analyze` — Analizar la app (instalar + habilitar + lanzar + experto)

Para qué sirve: arrancar un análisis de punta a punta. Relanza la app con traza (como `inspector_launch`) y provisiona el subagente `inspector-experto` (lo copia a `.claude/agents/` si falta), que guía qué herramienta del inspector usar. Con `apkPath`, antes de lanzar lee el paquete del APK (con `aapt2`), lo instala si falta (`adb install -r`) y lo habilita en el Inspector.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible, pero `apkPath` no |
| **Relanza o altera la app** | Sí: instala (con `apkPath`) y relanza |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | uno de `pkg` o `apkPath` | — | Paquete de la app. Si se da con `apkPath` debe coincidir con el del APK. | `"pkg": "com.example.app"` |
| `apkPath` | string (mín. 1) | uno de `pkg` o `apkPath` | — | Ruta local al APK. Si se pasa, instala si falta y habilita antes de lanzar (requiere root; reintenta el launch si la allowlist se pisa). | `"apkPath": "./app-release.apk"` |
| `reinstall` | boolean | no | `false` | Con `apkPath`: reinstala (`install -r`) aunque ya esté instalado; por defecto usa el que está. | `"reinstall": true` |
| `main` | boolean | no | `false` | Traza también el hilo principal (UI). | `"main": true` |
| `nativeTls` | boolean | no | `false` | Captura TLS nativo/BoringSSL (Cronet) desde el arranque. | `"nativeTls": true` |
| `trace` | boolean | no | `true` | Arranca con la traza activada. | `"trace": true` |
| `wait` | boolean | no | `true` | Espera a que la app quede grabando. | `"wait": true` |
| `waitSeconds` | integer 1–120 | no | 30 (máx. 120) | Plazo de `wait` en segundos. | `"waitSeconds": 60` |

### Ejemplos

**Una app ya instalada:**

```json
{ "pkg": "com.example.app" }
```

**Instalar un APK, habilitarlo y lanzarlo con TLS nativo:**

```json
{ "apkPath": "./app-release.apk", "nativeTls": true }
```

Devuelve `{pkg, justInstalled, enabled, started, ready, sessionId, pid, helper, directive}`. `justInstalled` es `true` solo si se instaló en esta llamada.

**Reinstalar una versión más nueva:**

```json
{ "apkPath": "./app-release.apk", "reinstall": true, "main": true }
```

### Notas y límites

- Debes dar `pkg` o `apkPath`; si no, error.
- No corre una batería de análisis: solo prepara y lanza. La batería completa la dirige el skill `analizar-apk` del repo, que pregunta antes qué dispositivo usar y si el análisis es pasivo o activo.
- La respuesta incluye `directive`: delega en el subagente `inspector-experto` para decidir qué herramienta usar.
- No expone `late` ni `captures`; para eso usa [inspector_launch](#inspector_launch-relanzar-la-app).
- Necesita `adb` y `aapt2` en el PC para el flujo con `apkPath`.

---

## `inspector_reconnect` — Reconectar a la app

Para qué sirve: recuperar una sesión que se cayó cuando la app sigue viva, sin relanzarla (y sin perder su estado).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No: se conecta a un agente ya inyectado |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `pid` | integer > 0 | sí | — | `pid` de la app ya inyectada (de `inspector_sessions` o `inspector_apps`). | `"pid": 12345` |

### Ejemplos

**Recuperar la sesión de un proceso vivo:**

```json
{ "pkg": "com.example.app", "pid": 12345 }
```

Devuelve `{pkg, pid, started}`.

### Notas y límites

- Solo funciona si el agente ya está inyectado en ese `pid`. Si la app murió, usa [inspector_launch](#inspector_launch-relanzar-la-app).
- Obtén el `pid` con [inspector_apps](#inspector_apps-apps-inspeccionables) o [inspector_sessions](#inspector_sessions-sesiones-de-una-app).

---

## `inspector_sessions` — Sesiones de una app

Para qué sirve: listar las sesiones de captura de una app (la viva y las guardadas) con su id. Es la fuente del parámetro `session` de otras herramientas.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |

### Ejemplos

**Listar las sesiones:**

```json
{ "pkg": "com.example.app" }
```

Obtienes la sesión viva y las guardadas, cada una con su id.

### Notas y límites

- Otras herramientas aceptan como `session` un id numérico o `"live"` (la viva, o la última guardada).
- Con el id puedes pedir el resumen: [inspector_summary](#inspector_summary-resumen-de-la-sesion).

---

## `inspector_summary` — Resumen de la sesión

Para qué sirve: tener de un vistazo qué pasó en una sesión: hilos, red y excepciones. Es un buen primer paso antes de profundizar con [traza](traza-y-estado.md) o [red](red.md).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `session` | `"live"` o id entero > 0 (número o cadena numérica) | no | `"live"` | Sesión a resumir: la viva o la última guardada si no se da. | `"session": 3` |

### Ejemplos

**Resumen de la sesión viva:**

```json
{ "pkg": "com.example.app" }
```

**Resumen de una sesión guardada:**

```json
{ "pkg": "com.example.app", "session": 3 }
```

### Notas y límites

- El id sale de [inspector_sessions](#inspector_sessions-sesiones-de-una-app).
- Como el resto de respuestas, se recorta a unos 24 KB (`truncated:true`).

---

## `inspector_panel` — Panel web

Para qué sirve: abrir (o consultar) el panel web de App Inspector, una página en el navegador para mirar y operar a mano lo mismo que hace el MCP (traza, eventos, red, excepciones, heap, objeto, estado…).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible; en ese modo el panel tampoco puede llamar ni intervenir |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `action` | `open` \| `status` | sí | — | `open` abre el panel (idempotente); `status` solo consulta. | `"action": "open"` |
| `port` | integer 0–65535 | no | un puerto libre | Puerto para `open`. | `"port": 8765` |

### Ejemplos

**Abrir el panel:**

```json
{ "action": "open" }
```

Devuelve `{open, url, readOnly, serial}`; la URL es `http://127.0.0.1:<puerto>`.

**Abrirlo en un puerto fijo:**

```json
{ "action": "open", "port": 8765 }
```

**Comprobar si está abierto:**

```json
{ "action": "status" }
```

### Notas y límites

- Escucha solo en `127.0.0.1` y rechaza peticiones con `Host` u origen ajenos, porque el panel puede llamar métodos e intervenir. Para verlo desde otra máquina, solo por túnel SSH.
- El panel sigue al dispositivo de [inspector_device](#inspector_device-dispositivo-activo) y se cierra al terminar el proceso del MCP.
- Detalle: `inspector_help` con `topic:"panel"`.

---

## `inspector_mapping` — Subir mapping.txt (desofuscar)

Para qué sirve: subir el `mapping.txt` de R8/ProGuard de una app al Inspector para que la traza, el heap y el estado muestren los nombres reales en vez de los ofuscados. El servidor guarda un mapping por versión de la app.

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible (no altera la app: solo guarda el mapping en el Inspector) |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `path` | string | sí | — | Ruta del `mapping.txt` en el PC. Debe ser un archivo de 1 byte a 200 MiB. | `"path": "mapping.txt"` |
| `version` | string | no | `versionName` instalada (la de `inspector_apps`) | `versionName` a la que pertenece el mapping, de 1 a 64 caracteres. Si no se da y no se puede leer la instalada, da error pidiéndola. | `"version": "2.3.1"` |

### Ejemplos

**Subir el mapping de la versión instalada:**

```json
{ "pkg": "com.example.app", "path": "C:\\proyecto\\app\\build\\outputs\\mapping\\release\\mapping.txt" }
```

**Indicar la versión a mano:**

```json
{ "pkg": "com.example.app", "path": "mapping.txt", "version": "2.3.1" }
```

Devuelve `{pkg, version, classes}`: cuántas clases quedaron cargadas.

### Notas y límites

- Sube el archivo entero (hasta 200 MiB, con un plazo de 120 s). Un corte a medias no pisa el mapping bueno.
- Úsalo con el mapping de **la misma build** que está instalada; si no, los nombres no casan.
- Si el servidor rechaza el archivo, el error lo dice («mapping rechazado: …»).

---

## `inspector_stop` — Detener la app

Para qué sirve: cerrar la app inspeccionada y dejar limpio lo que el Inspector preparó para ella. Es el equivalente MCP de `ctl stop`; para volver a abrirla usa [inspector_launch](#inspector_launch-relanzar-la-app).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible (igual que `inspector_launch`: cierra la app, no cambia sus datos) |
| **Relanza o altera la app** | Sí: la cierra; la sesión viva termina |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app a detener (nombre de paquete Android válido). | `"pkg": "com.example.app"` |

### Ejemplos

**Detener la app:**

```json
{ "pkg": "com.example.app" }
```

Devuelve `{pkg, stopped: true}`.

### Notas y límites

- No usa solo `am force-stop`: el MCP ejecuta `InspectorCtl stop` como root en el dispositivo y el daemon, además de cerrar la app, borra los `wrap.<pkg>` que dejó el lanzamiento y anula los vigilantes de procesos hijos pendientes.
- Necesita root y `inspectord` vivo; si el daemon no responde, el error lo dice: usa [inspector_device](#inspector_device-dispositivo-activo) con `action: "prepare"`.
- No borra datos de la app ni la desinstala. Para deshacer reglas e intervenciones antes de cerrar, usa [inspector_undo_all](#inspector_undo_all-deshacer-todo).
- Equivalente en la línea de comandos: [`ctl stop`](../cli/ctl-lanzar.md).

---

## `inspector_undo_all` — Deshacer todo

Para qué sirve: dejar la app limpia al terminar (o ante cualquier duda). Quita todas las reglas, puntos de parada y pausas activas y reanuda los hilos.

| | |
|---|---|
| **Permiso** | Ninguno (funciona aunque «Permitir intervenir» esté apagado) |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Reanuda hilos pausados; no la relanza |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |

### Ejemplos

**Limpiar todo al terminar:**

```json
{ "pkg": "com.example.app" }
```

Devuelve el estado tras deshacer.

### Notas y límites

- Cubre lo que pusieron [inspector_breakpoint](llamar-e-intervenir.md) e [inspector_rule](llamar-e-intervenir.md). No apaga las puertas de permiso: para eso usa [inspector_permission](#inspector_permission-permisos-de-la-app) con `on:false`.
- No borra capturas guardadas: para eso, `inspector_capture` con `action:"clear"`, o `resetCaptures` en [inspector_launch](#inspector_launch-relanzar-la-app).
