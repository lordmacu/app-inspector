---
name: analizar-apk
description: Analizar dinámicamente un APK con App Inspector de punta a punta. Úsala cuando el usuario diga "analiza este APK <ruta>", "analiza el apk en <ruta>", o pida instalar + inspeccionar un .apk a fondo. Instala el APK si falta, lo habilita, lo lanza con traza y corre una batería de análisis (pasiva o activa) apoyándose en el subagente inspector-experto.
---

# Analizar un APK de punta a punta

Objetivo: dado `analiza este APK <ruta>`, dejar la app corriendo bajo el inspector y producir un informe de qué hace (pantallas, red, clases/crypto interesantes, estado), sin que el usuario mueva un dedo salvo las 2 decisiones de abajo.

## 0. Preflight (antes de nada)
Comprueba las herramientas del PC:
- **adb**: `where adb` o `<ANDROID_HOME|%LOCALAPPDATA%\Android\Sdk>\platform-tools\adb.exe`. Si NO está, DILO y **ofrece instalarlo** (`winget install --id Google.PlatformTools` en Windows, confírmalo con el usuario; o guía la descarga de platform-tools). **Espera OK; no sigas sin adb.**
- **aapt2** (para sacar el pkg del APK): `<sdk>\build-tools\<más nueva>\aapt2.exe`. Si falta, ofrece instalar build-tools del SDK, o pide al usuario el nombre del paquete para seguir sin aapt.
- Verifica que la ruta del APK existe y termina en `.apk`.

## 1. Pregunta en qué dispositivo (siempre)
`inspector_device {action:"list"}` → muéstrale los dispositivos (serial, modelo, emulador/físico) y **pregúntale en cuál correr** (no asumas; en el Redmi físico hay límites de JVMTI, el emulador es más completo). Aplica con `inspector_device {action:"use", serial}`.

## 2. Pregunta pasivo o activo (siempre, antes de lanzar)
Pregunta al usuario si este primer análisis es:
- **Pasivo**: lanza + observa lo que la app hace sola (solo lectura + capturas crypto). No toca la UI ni enciende "intervenir". Seguro.
- **Activo**: además ejercita la app (enciende "intervenir", toca/escribe/scroll por las pantallas) para disparar más flujos. Más cobertura, muta el dispositivo.

## 2b. Si el objetivo es un `.apk`: ¿reinstalar o usar el instalado?
Pregúntale: si el paquete YA estuviera instalado en el dispositivo, ¿**reinstalar** (`adb install -r`, por si el APK es más nuevo) o **usar el que está**? Por defecto usa el que está. Pasa la respuesta como `reinstall`. (Si el objetivo es un pkg ya instalado, no aplica.)

## 2c. ¿Qué prender al arrancar? (multi-selección)
Pregúntale qué activar (default "lo necesario" = TLS nativo + crypto + estado):
- 🔒 **TLS nativo** (`nativeTls`): ver tráfico nativo/Cronet. **Casi obligatorio en apps de streaming/IPTV** (si no, `inspector_network` sale vacío aunque haya tráfico).
- 🧵 **Hilo main** (`main`): traza también el hilo UI (más completo, más ruidoso).
- 🌐 **Panel web**: abrir el panel y **darle la URL** al usuario (paso 4b).
- 🧮 **Capturas de crypto**: armar `Mac`/`MessageDigest` para `capture ops` (hazlo tras lanzar).

## 3. Arranca
`inspector_analyze {apkPath:"<ruta>", reinstall:<2b>, nativeTls:<2c>, main:<2c>}` → instala si falta (o reinstala si lo pediste), **habilita**, lanza con traza (+TLS nativo/+main si los elegiste) y **provisiona el subagente inspector-experto**.

## 4b. Panel web (si lo eligió)
`inspector_panel {action:"open"}` → **dale al usuario la URL** `http://127.0.0.1:<puerto>` para que entre desde el navegador. Guarda `{pkg, installed, enabled, sessionId, pid}`. Si devuelve `not-enabled` tras sus reintentos, díselo al usuario (puede faltar que el servicio del Inspector sincronice; reintenta o pídele habilitar en la burbuja).

## 4. Apóyate en el experto
Cuando dudes qué tool/flag usar para un paso, **pregúntale al subagente `inspector-experto`** (SendMessage), no adivines. Él no conoce el app, solo el inspector.

## 4d. Mentalidad: mapear la API y los flujos, cerrar cada hilo
Meta del análisis: entender la app lo bastante para **reconstruir su API y reproducirla sin ella**. No pares al recorrer la batería de abajo; para cuando no queden hilos abiertos.

**Prioridad #1 — el mapa de API.** Para cada endpoint (de `inspector_network`): método, URL (base/path/query), headers, body, status. Y sobre todo **cómo se saca cada parte** — rastrea su origen hasta el método/interceptor que la arma y el valor del que deriva:
- **token/sesión**: qué llamada lo emite (login/handshake) y quién lo consume.
- **firma/HMAC/digest**: algoritmo + clave + texto canónico, recomputado con `capture ops`.
- **headers**, incluidos los nativos (tipo `hydrateFlowHeaders` → `native_hook` hw; §5b).
- marca qué es **estático** vs. **derivado** de device/sesión/tiempo (nonce, timestamp, IP).
- **encadena**: qué request produce el insumo de la siguiente (auth → token → request firmada).

**Consigue el valor de cada parámetro, no solo su origen.** Para poder llamar la API necesitas el valor concreto de todo lo que exige. Si está en la red, cópialo; si no (clave embebida, device id, firma, token en memoria, valor que calcula un `.so`), **sácalo del runtime con el inspector** — invocación exacta vía `inspector-experto`: `inspector_call` (invoca el método que lo produce), `inspector_get`/`inspector_object`/`inspector_find_value` (léelo de un campo/objeto), `inspector_heap_find` (hállalo en el heap), `inspector_prefs` (si está persistido), `capture` → `ops` (args/ret del método que lo genera), `inspector_native_read` (memoria nativa). Clasifica cada parámetro como **derivable** (el `.py` de §5d lo calcula solo con entradas conocidas) o **extraído del device** (device/sesión-dependiente: el `.py` lo marca como capturado y, si hace falta en vivo, lo pide al inspector).

**Flujos.** En activo, recorre pantallas/acciones para disparar cada endpoint; sigue cada flujo UI → método → red → respuesta → siguiente paso, hasta el final.

**Backlog de hilos** (`TodoWrite`). Cada parte sin origen conocido es un hilo; cada hallazgo abre más. Un hilo se cierra de 3 formas: **reproducido** en el `.py` (§5d), **muro** documentado, o **descartado** con razón — nunca "ya hice la lista". Disparadores de "sigue cavando" (al ver uno, anota el hilo): `<?>`/ilegible, `status:0`, método "no disponible" (nativo → §5b), JSON raro/lenient, token/firma, clase ofuscada, strings de crypto, `CLEARKEY`/DRM, packer, `libnative_*`/`__ngen_`.

**Sortear, no solo describir.** Si un endpoint/flujo está tras una protección (atestación, verificación de token/licencia, anti-tamper, check de root/emulador, DRM), **intenta sortearla en vivo con el inspector** antes de llamarla muro. En **modo activo** es objetivo por defecto: intenta sortear/extraer **cada** protección que detectes (no solo la que bloquee el flujo que persigues en ese momento) — cada una es un hilo que se cierra sorteada o como muro. La invocación exacta la da `inspector-experto`: `inspector_call` (llamar el método que da el valor), `inspector_breakpoint` (forzar retorno/campo, p. ej. `isValid=true`), `inspector_rule` (cambiar la respuesta de red), `native_hook` hw (nativo, sin tocar `.text`). Un hilo es **muro** solo si ni interviniendo se pasa; si lo sorteaste, documenta **cómo** (tool + override). Ojo: sortear en runtime con el inspector (para entender el flujo) ≠ reproducir en PC puro en el `.py` (ahí la atestación/DRM sigue siendo muro).

**Cuándo parar.** Cuando cada endpoint y hilo esté en {reproducido, muro, descartado}; o tras ~3 rondas sin hallazgo nuevo → **reporta los hilos vivos y pregunta**, en vez de dar vueltas en seco. Respeta los límites del device (Redmi: nada de `pm clear`); no conviertas el `.py` en un cliente que sirva DRM a terceros.

## 5. Batería de análisis
Corre estos pasos; para los flags exactos, consulta inspector-experto o `inspector_help`. Pagina (`after=next`) y no vuelques respuestas enormes al chat. Cada paso alimenta el backlog de hilos (§4d): no basta con ejecutarlo, hay que cerrar lo que destape.

**Pasiva (siempre):**
- Pantalla: `inspector_screen`, `inspector_ui_tree`, `inspector_screenshot`.
- Ejecución: `inspector_trace` (unos segundos de arranque), `inspector_network` (endpoints).
- Clases interesantes (ofuscado incluido): `inspector_classes` con `implements okhttp3.Interceptor`, `annotated retrofit2.http.` (inApp), y `declares` de nombres sospechosos; `inspector_heap_find` de las clave.
- Crypto: arma `inspector_capture set` de `javax.crypto.Mac`(init/update/doFinal) y `java.security.MessageDigest.digest` (depth 2; NO exige intervenir), deja correr, y lee con `inspector_capture {action:"ops"}` (agrupa init→doFinal y recomputa HMAC/digest).
- `inspector_prefs` (SharedPreferences) y, si hay packer, `inspector_dex_dump {list:true}`.

**Activa (si lo eligió):** además
- `inspector_permission {permission:"intervene", on:true}` (y `call` si vas a llamar métodos).
- `inspector_state {action:"frameworks", on:true}` + `watch` de campos/returns clave para ver cómo cambian.
- Recorre pantallas: `inspector_ui_tree` → `inspector_tap`/`inspector_swipe`/`inspector_input` para disparar login/listas/detalle; re-observa (trace/network/capture) tras cada acción.
- Al terminar: `inspector_undo_all` para dejar la app limpia.

## 5b. Si un método no se captura: ¿es nativo? (ofuscador Java→nativo)
Si `inspector_capture set <Clase.método>` responde `state:"no disponible"`, o el dry-run `capture --declares <método>` trae `nativeSkipped>0` con `matched:0` (la respuesta ya incluye un `hint`), ese "método Java" en realidad está **compilado a nativo** en un `.so` (típico de *native-obfuscator*: la clase se vuelve C++ con símbolos `native_jvm::classes::__ngen_…`). El breakpoint JVMTI no puede engancharlo — es correcto, no un bug. Engánchalo con **`native_hook`**:
1. Halla el símbolo: `inspector_native_find {pattern:"__ngen_native_<método>", text:true}` acotado al rango del `.so` (`from`/`to`; mira `/proc/<pid>/maps` o `inspector_modules`). Devuelve el nombre mangled (`_ZN10native_jvm7classes…E…`); léelo entero con `inspector_native_read` si hace falta (termina en `\0`).
2. Engánchalo: `inspector_native_hook {action:"set", module:"<lib>.so", pattern:"<símbolo mangled>", hw:true, dump:"x0,x1,x2,x3"}`. **Siempre `hw:true`** (breakpoint por hardware: NO parchea `.text`, respeta el anti-tamper).
3. Dispara el flujo (toca la pantalla que lo llama) y lee con `inspector_events {category:"nhook"}`. ARM64: `x0`=`JNIEnv*`, `x1`=`this`/1er arg, resto = args.

## 5c. Cosas normales (no son fallos)
- Con **TLS nativo** (`nativeTls`) la red sale por `tls.native.*` (los `tls.*` de la Conscrypt de plataforma ya no se emiten: eran duplicados). **Sin** `nativeTls`, en teléfonos `tls.read` suele salir `<?>` y la red queda vacía o con peticiones sin respuesta (`status:0`): relanza con `nativeTls:true`.
- En `capture get`, el `this` de un método **estático** sale `<estático>` (no tiene `this`): es esperado.

## 5d. Ir armando el `.py` de reproducción (a medida que descubres)
Meta: que al terminar quede un script ejecutable y **ya probado** que reproduce los hallazgos sin el inspector. No lo escribas de golpe al final: constrúyelo mientras analizas y **córrelo en cada paso**. Patrón de referencia: `docs/example_firebase.py`.
- **Arranca temprano**: en cuanto tengas el primer hallazgo reproducible (un endpoint con su firma, una operación crypto, un token), crea `docs/<pkg>_repro.py`.
- **Estructura fija** (como el example): docstring con app+versión y la cadena verificada; constantes capturadas; helpers; una función `selftest()` **offline** que reproduce con los bytes capturados (p. ej. recomputar la firma/HMAC y comparar con lo que capturó `inspector_capture ops`/`diff`); y modos `--live`/`--full` contra el backend real. Solo stdlib (`urllib`, `hashlib`, `hmac`) salvo que haga falta `requests`. Corre siempre con `python -I docs/<pkg>_repro.py`.
- **Regla de oro (verificar, no transcribir)**: por cada hallazgo nuevo → añade su código + un `assert`/selftest → **córrelo antes de seguir**. Si no reproduce, el hallazgo no está bien entendido: vuelve al inspector (`capture get`/`ops`/`diff`, `trace`, `heap_find`) hasta que el `assert` pase. Un `.py` escrito pero sin correr no cuenta.
- **PC-puro vs device**: marca en el script qué pasos corren en PC puro y cuáles exigen el device (atestación Android Key, tokens con IP/exp). Lo device-dependiente se documenta como el muro (el `--live` lo intenta y, si topa el 403/límite, lo deja explicado) y el script anota qué dato sacar del inspector para ese paso.
- **Seguridad**: el `.py` puede llevar secretos/keys/tokens capturados — avísalo igual que con `dex_dump`. No lo mandes a terceros (p. ej. freellmapi).

## 6. Informe
Resume en markdown en el chat: pkg + versión, dispositivo, pantallas vistas (+rutas de screenshots), el **mapa de API** (cada endpoint con método/URL/headers/auth y **de dónde sale cada parte**: token, firma, headers), clases/anotaciones interesantes (interceptores, Retrofit, firmadores), operaciones crypto capturadas (algoritmo, si se recomputó clave/HMAC), hallazgos de heap/prefs, y el **estado de los hilos** (§4d): qué quedó **reproducido**, qué topó un **muro** (y cuál) y qué se **descartó**; si cerraste por rondas sin avance, lista los **hilos vivos** que quedan. Si armaste el `.py` de reproducción (§5d), nómbralo con su ruta y di qué reproduce (y qué quedó tras el muro del device). Si es muy largo, ofrece volcarlo a un doc.
