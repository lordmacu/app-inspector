# Manual: capturar la red cuando va **nativa** (BoringSSL en un `.so`, o Go)

Cómo se **levanta la app** y cómo **entra el agente** para leer el claro de un tráfico HTTPS que NO pasa por las clases Java de Conscrypt — porque el TLS ocurre en código nativo: un `.so` con **BoringSSL** (Cronet, cliente HTTP nativo) o un binario **Go/gomobile** (que trae su propio `crypto/tls`, no BoringSSL).

Es el mapa de decisión + el flujo de arranque. Los internos de cada mecanismo ya están en:
- [`captura-tls-nativa.md`](captura-tls-nativa.md) — BoringSSL por símbolo (`--native-tls`) y `--memcap`.
- [`manual-memcap.md`](manual-memcap.md) — capturar el claro por `memcpy` paso a paso.
- [`hooks-nativos.md`](hooks-nativos.md) · [`manual-captura-tls-udp-nativa.md`](manual-captura-tls-udp-nativa.md) — ganchos nativos y `--hw`, `reconstruct`.
- [`memoria-nativa.md`](memoria-nativa.md) — leer/buscar memoria, `--stack`.

> Requisitos comunes: la app **habilitada** en el Inspector + su accesibilidad activa; en **teléfono físico** SELinux permisivo (`setenforce 0`) para que el Inspector consuma la sesión (ver [`despliegue-redmi-runbook.md`](despliegue-redmi-runbook.md)). arm64-v8a y x86_64. Nada de esto re-firma el APK.

---

## 0. Lo primero: por qué no se ve con los ganchos normales

Los ganchos de red "normales" son JVMTI sobre las clases Java de Conscrypt (`SSLOutputStream.write` / `SSLInputStream.read`). Una app que cifra en un `.so` **no pasa por esas clases**, así que su HTTPS salía como "cifrado / no visible". Hay que bajar a lo nativo. **Qué camino** depende de dónde esté el cifrado — eso es el §2.

## 1. El flujo de arranque (cómo entra el agente y cómo se arma)

1. **Inyección.** El agente es un `.so` que corre **dentro** del proceso de la app (vía el daemon root). Se mete al lanzar con el Inspector. Dos formas de lanzar:
   - **Graba** (crea la sesión que consume el canal de red): `tools/ctl.ps1 app-launch <pkg> …` o MCP `inspector_launch({pkg, …})`.
   - **Solo inyecta** (logcat, sin sesión que grabe): `tools/ctl.ps1 launch <pkg> …`. Útil para depurar el enganche, **no** para leer `net`.
2. **Arranque tardío si hace falta** (`--late` / auto): apps con packer/anti-tamper de arranque se enganchan con la app **ya asentada** (en Login), sin force-stop.
3. **Armado de la captura nativa al cargar libs.** La captura nativa NO depende de la traza de métodos: se activa con `nativeTlsActive()` (`= --native-tls && proceso activo && hilo vivo`). El agente reintenta enganchar **en cada carga de librería y cada 30 s**, porque la app suele cargar su BoringSSL/Cronet más tarde (al dar Play, al navegar). Por eso no importa que la lib no esté al `onCreate`.
4. **Regla de oro:** usa `--native-tls` **SIN `--trace`**. Con traza pesada, el control de carga la apaga y de paso se llevaba la captura; y el diluvio de traza satura el ring de ganchos (256 KiB) y descarta fragmentos de la **respuesta** (queda media conexión → `status:0, cut`). Sin `--trace`, `descartados≈0`.

## 2. El árbol de decisión (¿qué mecanismo?)

Mira primero qué libs carga la app: `inspector_modules <pkg>` (o `ctl.ps1 modules`). Según lo que veas:

### A. BoringSSL del **sistema/apex** — `--native-tls` (lo normal)
**Señal:** la app usa `libcronet*.so`, el stack HTTP del NDK, u okhttp sobre la Conscrypt **nativa**; el TLS lo hace la `libssl.so`/`libcrypto.so` de `/apex/com.android.conscrypt/...` o `/system`. `inspector_modules` las lista con esa ruta.

**Cómo funciona:** el agente engancha **`SSL_read`** y **`SSL_write`** de esa `libssl` con *inline hook* (Dobby, estático). `SSL_write` trae el claro en el buffer **antes** de llamar al original (saliente); `SSL_read` lo trae **al retornar**, con `ret>0` bytes (entrante). La resolución es **por tabla ELF** (`dl_iterate_phdr` + parseo de `.dynsym`), no por `dlsym`, porque en Android 7+ la `libssl` del apex está en un namespace del linker que `dlsym(RTLD_DEFAULT)` no ve. El claro se emite como eventos `tls.native.write`/`tls.native.read` que entran al **mismo** pipeline que los ganchos Java → el PC reensambla HTTP/2, HPACK y gzip.

**Levantar:**
```
tools/ctl.ps1 app-launch <pkg> --native-tls      # SIN --trace
# MCP: inspector_launch({ pkg, nativeTls: true })
```
**Leer:** `ctl.ps1 net <pkg> live` (peticiones reensambladas) · `events <pkg> live --category net` (crudo `tls.native.*`).

**Validado:** contra apps reales que usan **Cronet** — peticiones HTTP/2 descifradas y reensambladas (p. ej. un endpoint tipo `/chats/stream`), pese al namespace del apex y al anti-tamper de la app (se engancha la `libssl` **compartida del sistema**, no las libs propias).

**Sigilo:** el inline hook modifica el `.text` de la `libssl` **del sistema** (parche por-proceso con CoW). Un anti-tamper que vigile **sus propias** libs no lo ve; uno que haga checksum de la `libssl` del sistema sí podría.

### B. BoringSSL **propio y stripped** dentro del `.so` de la app — `--memcap`
**Señal:** la app NO usa la `libssl` del sistema; cifra dentro de **su** `.so` con un BoringSSL estático **sin exportar** `SSL_read`/`SSL_write` (típico: Cronet embebido, SDKs propios tipo `libranger`). El gancho por símbolo de (A) no encuentra nada → tráfico invisible. Señal fuerte: `inspector_modules` muestra una `.so` grande propia y el `net` sale vacío aunque la app claramente habla por HTTPS.

**Cómo funciona:** esa lib igual **mueve el claro con `memcpy`/`memmove` de libc**. `--memcap <módulo>` reescribe por **GOT** (acotado a ESE módulo, no a todo el proceso) las entradas `memcpy`/`memmove`/`__memcpy_chk`, y emite los buffers que **parecen HTTP o JSON en claro** (heurística en 512 B: `GET/POST… HTTP/1.x`, `HTTP/1.x …`, apertura `{"`/`[{`) como eventos sueltos de categoría **`memcap`** (no van al pipeline `net`: son fragmentos sin identidad de conexión). No depende de símbolos ni offsets de la app, solo de que use `memcpy` de libc.

**Levantar (solo CLI por ahora; `inspector_launch` MCP aún no expone `--memcap`):**
```
tools/ctl.ps1 app-launch <pkg> --native-tls --memcap <lib.so>
```
**Leer:** `events <pkg> live --category memcap` (los buffers en claro) · `find-value <pkg> live <valor>` (dónde salió) · export a Postman: `inspector_export_postman({pkg, out, source:"memcap"})` empareja request↔response.

**Validado:** contra clientes con **Cronet embebido stripped** y con un SDK propio tipo `libranger` — peticiones, catálogo y cuerpos JSON en claro. Ver [`manual-memcap.md`](manual-memcap.md) para el paso a paso y los límites del ring.

**Sigilo:** la reescritura es **por GOT del propio módulo de la app**, no toca `.text` del sistema; un anti-tamper que valide el `.text` de su lib no lo ve (el GOT es escribible por diseño).

### C. Binario **Go / gomobile** — no es BoringSSL
**Señal:** `inspector_modules` muestra una `.so` grande (p. ej. `libgojni.so`, `lib*_go.so`) y, al enganchar cualquier dirección en ella, el "where" sale como un **nombre de función Go** (`crypto/tls.(*Conn).Read`, `main.*`, `crypto/sha256.block`). El inspector resuelve esos nombres por el **`.gopclntab`** del módulo aunque el `.symtab` ELF esté stripped (`agent/src/golang_symtab.cpp`, `goFuncAt`).

**Por qué es distinto:** Go **no usa BoringSSL** — trae su propio `crypto/tls` en Go puro. No hay `SSL_read`/`SSL_write` que enganchar, así que `--native-tls` (A) **no aplica**. Vías, de más fácil a más trabajosa:

1. **memcap igual sirve** si el runtime mueve el claro por `memcpy`/`memmove` de libc: `--memcap <lib_go.so>` (como en B). Es lo primero que probaría.
2. **Enganchar la función Go de I/O por su nombre.** Como el `.gopclntab` da los nombres, podés localizar la dirección de `crypto/tls.(*Conn).Read`/`Write` (o la de la app que arma el request) con `native-find` por string/patrón y engancharla con `native-hook`/`native-hwbp` volcando el buffer. Go pasa los args distinto (no la ABI de C): usá `--hw` y `--stack` para ubicar el buffer y el llamador.
3. **Firma/cripto por patrón de instrucciones.** Si lo que buscás es la **firma** (X-Sign) y no el stream: `native-hook insn:"sha256"` localiza `crypto/sha256.block` del binario Go por su patrón ARMv8 (`SHA256H`/`SHA256H2`/`SHA256SU0/1`) aunque no haya símbolo, y retrocede al prólogo. Volcá `x0,x1:8192,x2` (dig, ptr, len).

**Leer:** igual que B (`events --category memcap` o `--category nhook`), o `reconstruct` si usaste los `--hw` de SSL-like.

**Estado honesto:** el inspector **resuelve nombres Go y localiza su cripto por patrón**, pero NO tiene un "capturar TLS de Go" de un botón como (A). Para el stream de Go, el camino práctico es memcap (1) o enganchar la función de I/O por nombre (2).

## 3. Cómo leer / reconstruir (común a todos)

- **`net`** (reensamblado HTTP/2 completo): solo para lo que entra al pipeline — (A) `tls.native.*`. `ctl.ps1 net <pkg> live` / `inspector_network`.
- **`events --category memcap|nhook`**: fragmentos crudos de (B) y (C), y de los `--hw`.
- **`reconstruct`** (post-proceso en el PC, sin tocar el dispositivo): empareja por conexión los `--hw` de SSL-like → `algo:"tls"` (request/response por `SSL*`), `algo:"udp"` (datagramas por fd con su peer), `algo:"hmac-sha256"`. Ver [`hooks-nativos.md`](hooks-nativos.md).
- **Que no se pierdan cuerpos:** `net-pin` (fija una petición, sin recorte) y `net-capture-rule <patrón>` (guarda req+resp completos de las URLs que casen). No recuperan lo que el ring ya descartó → no mezcles `--trace`.
- **Export:** `inspector_export_postman({pkg, out, source:"memcap"|"crypto"})` arma una colección Postman emparejando request↔response.

## 4. Decidir rápido (resumen)

| Lo que ves en `modules` / al enganchar | Mecanismo | Flag |
|---|---|---|
| `libssl.so` de `/apex` o `/system`, `libcronet*` | A — inline hook `SSL_read/write` | `--native-tls` |
| `.so` propia grande, `net` vacío, no exporta `SSL_*` | B — memcap por `memcpy` | `--native-tls --memcap <lib>` |
| nombres de función **Go** al enganchar; `libgojni`/`*_go.so` | C — memcap, o hook de la func Go por nombre; `insn:sha256` para la firma | `--memcap <lib>` / `native-hook` |

Si dudás entre A y B: lanzá con `--native-tls`, mirá el logcat (`nativetls: SSL_read enganchado en …` = A funcionó; si no engancha nada y `net` sigue vacío → B, agregá `--memcap`).

## 5. Límites y diagnóstico

- **A:** solo la **primera** copia resuelta de cada símbolo; no engancha `SSL_read_ex`/`SSL_peek`/BIO; la Conscrypt de GMS o empaquetada trae BoringSSL estático (A no la ve → sale por `tls.*` Java). Logcat `nativetls: …`.
- **B:** `--memcap` solo por CLI (`app-launch`), no en el MCP ni la UI; procesos hijos (`:streaming`) necesitan que el hijo cargue la lib y sea enganchado. El ring descarta bajo diluvio (no mezclar `--trace`).
- **C:** sin captura de TLS de Go "de un botón"; la ABI de Go complica el volcado del buffer (usar `--hw`/`--stack`).
- **Diagnóstico** (logcat, tag `inspector`): `nativetls: claros emitidos=N descartados=M` (capturando; `descartados≈0` sin `--trace`); `nativetls: claro ignorado, nativetls inactivo` (la bandera no está activa o el proceso no es el objetivo); si `net` sale vacío pero `emitidos` sube → usaste `launch` en vez de `app-launch`, o falta SELinux permisivo.
