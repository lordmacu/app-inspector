# Captura de TLS nativo (BoringSSL / Cronet)

Capturar el tráfico HTTPS de apps cuyo TLS ocurre en **código nativo** (un `.so` que usa BoringSSL: Cronet, clientes HTTP nativos, etc.), que los ganchos Java de Conscrypt **no ven**. Opt-in, apagada por defecto.

## Por qué existe
Los ganchos de red normales son JVMTI sobre las clases Java de Conscrypt (`SSLOutputStream.write`/`SSLInputStream.read`). Una app que cifra en un `.so` (p. ej. **Cronet**, el stack HTTP nativo de Google) **no pasa por esas clases**, así que su tráfico salía como "cifrado / no visible" (era un límite conocido, spec §8f). Esta función lo captura enganchando BoringSSL en nativo.

## Cómo funciona
- El agente ya corre dentro del proceso (es nativo). Engancha **`SSL_read`** y **`SSL_write`** de BoringSSL con *inline hook* (**Dobby**, enlazado estáticamente → el agente sigue siendo un solo `.so`).
  - `SSL_write`: el texto en claro está en el buffer **antes** de llamar al original (saliente).
  - `SSL_read`: el claro está en el buffer **al retornar**, con `ret > 0` bytes (entrante).
- **Resolución por tabla ELF, no por `dlsym`.** En Android 7+ la `libssl` del sistema/apex está en un namespace del linker que `dlsym(RTLD_DEFAULT)` no ve. El agente recorre los módulos mapeados con `dl_iterate_phdr` (que sí ve `/apex/...`), parsea el `.dynsym` de `libssl`/`libcrypto` (GNU_HASH/HASH) y engancha **por dirección**. Así funciona pese al namespace (`agent/src/elfsym.cpp`).
- **Reintento al cargar librerías.** Se reintenta en el hilo de escaneo (al arrancar, en cada `lib.load` y cada 30 s), por si la app carga su BoringSSL más tarde.
- **Desacoplado de la traza de métodos.** La captura nativa se activa con `nativeTlsActive()` (`= nativetls on && proceso activo && hilo vivo`), **no** con la traza de métodos. Esto es clave: en apps con traza pesada el control de carga apaga la traza, y antes eso se llevaba por delante la captura de red. Por eso el modo bueno es `--native-tls` **sin** `--trace`.
- El claro se emite como eventos de red virtuales **`tls.native.write`** / **`tls.native.read`** (categoría `net`, id de conexión = puntero `SSL*`), reutilizando el **mismo pipeline** que los ganchos Java: el PC reensambla HTTP/2, HPACK y gzip y lo muestra como peticiones. No hubo que tocar el lado PC.
- **Sin duplicados con la Conscrypt de plataforma.** Si el `libssl` enganchado está en el mismo directorio que `libjavacrypto` (apex en Android 10+, `/system` antes), los ganchos Java `tls.*`/`engine.*` de `com.android.org.conscrypt` siguen disparando (callan TCP/engine de debajo) pero **no se emiten**: repetían lo mismo con otro id de conexión y, en teléfonos, su lectura salía ilegible (`tls.read=<?>`) dejando una petición fantasma `status:0, cut`. Con reglas de red activas sí se emiten (la respuesta servida se empareja con su `tls.write`). La Conscrypt de GMS o empaquetada en la app trae BoringSSL estático (nativetls no la ve): sigue saliendo por `tls.*`. En logcat: `nativetls: libssl … es el de la Conscrypt de plataforma`.

## Cómo usarla
Bandera opt-in, apagada por defecto:
- **CLI (sesión del Inspector):** `tools/ctl.ps1 app-launch <pkg> --native-tls`  ← modo liviano recomendado, SIN `--trace` (evita la avalancha de traza de métodos).
- **CLI (directo al daemon, solo inyecta + logcat, sin sesión):** `tools/ctl.ps1 launch <pkg> --native-tls`.
- **MCP:** `inspector_launch({ pkg, nativeTls: true })`.
- Requisitos: la app **habilitada** en el Inspector, su servicio de accesibilidad activo, y en **dispositivo físico** SELinux en permisivo (`setenforce 0`) para que el Inspector consuma la sesión (ver `despliegue-redmi-runbook.md`).

Luego navega la app y mira el tráfico:
```
tools/ctl.ps1 net <pkg> live        # peticiones reensambladas (método, URL, status…)
tools/ctl.ps1 events <pkg> live --category net   # eventos crudos (net.conn, tls.native.*)
```

## Retención: que no se pierdan cuerpos
Verificado en emulador (2026-12-04): con `--native-tls` **solo** (sin `--trace`) las respuestas chicas y grandes se reensamblan bien (status 200, cuerpo) — las `/hello` (20 B), `/echo` (h2) y `/big` (1 MiB) de la fixture salen enteras y `descartados=0`. El `status:0` que se vio en campo (p. ej. `POST /v3/client/content-version` de la app) **no** es un fallo del reensamblado de respuestas chicas: aparece cuando el **ring de ganchos (256 KiB)** se satura y descarta los fragmentos de la **respuesta** (el pedido, más chico, sobrevive → queda media conexión que al cerrar sale `status:0`). Pasó con `--trace` + `--native-tls` juntos (2,3 M eventos descartados); el modo bueno sigue siendo `--native-tls` **sin** `--trace`.

Para no perder lo importante aunque la app haga mucho tráfico después:
- `tools/ctl.ps1 net-pin <pkg> <sesión|live> <id>` — fija esa petición: no se evicta del reensamblado y `net-get` la da **sin recortar** el cuerpo.
- `tools/ctl.ps1 net-capture-rule <pkg> <patrón-URL>` — guarda req+resp completos de las URLs que casen (subcadena, o glob con `*`), eximidas de la evición.
Ambas se persisten por app en `files/netkeep/<pkg>.json`. En el MCP: `inspector_network({ action: 'pin'|'rule-add'|'rule-list'|..., id|pattern })`. No recuperan bytes que el ring ya descartó (para eso, no mezcles `--trace`).

## Validado
Redmi Note 9 Pro (Android 12, arm64), contra `com.example.app1` (usa **Cronet**). `ctl net` mostró, descifrado y reensamblado:
```
GET  https://api1.example.com/api/events/christmas-gift  200 h2
POST https://api1.example.com/api/sync                   200 h2
GET  https://image.tmdb.org/t/p/w342/....jpg                   200 h2
```
Funcionó pese al namespace del linker (libssl del apex) y pese al anti-tamper de la app (`libprotection.so`), porque se engancha la `libssl` **del sistema/compartida**, no las libs propias de la app.

## Cliente nativo que cifra en su propia lib (`--memcap`, experimental)

Algunas apps (p. ej. con Cronet propio) cifran dentro de **su** `.so` con un BoringSSL **stripped** (sin exportar `SSL_read`/`SSL_write`): el gancho por símbolo de `--native-tls` no lo encuentra, y ese tráfico sale invisible. Pero esa lib **mueve el claro con `memcpy`/`memmove` de libc**. `--memcap <módulo>` se cuelga de ahí:

- Reescribe por **GOT** (acotado a ese módulo, no a todo el proceso) las entradas de `memcpy`/`memmove`/`__memcpy_chk` de la lib (`agent/src/elfgot.*`, `agent/src/memcap.*`).
- Los buffers que **parecen HTTP o JSON en claro** (heurística genérica en una ventana de 512 B: línea `GET/POST… HTTP/1.x`, `HTTP/1.x …`, o apertura de JSON `{"`/`[{`; `agent/src/memcapfilter.*`) se emiten como **eventos sueltos de categoría `memcap`** (nombre `copy`), con los bytes como valor. **No** van a la tubería `net`: son fragmentos de `memcpy` sin identidad de conexión, así que el reensamblador HTTP de `net` los descartaría. Se ven con `events <pkg> live --category memcap` y se buscan con `find-value`.
- No depende de símbolos ni de offsets de la app; solo de que use `memcpy` de libc. Se reintenta en cada carga de librerías (la lib puede aparecer tarde, al dar Play).

Uso — **con `app-launch`** (crea la sesión que graba el canal; `ctl launch` directo inyecta pero **no** graba):
```
tools/ctl.ps1 app-launch com.x --native-tls --memcap libapp2_.so
tools/ctl.ps1 events com.x live --category memcap    # los buffers en claro
tools/ctl.ps1 find-value com.x live <algún-valor>    # dónde salió
```
Es **general** (cualquier cliente nativo con este patrón). **Validado** en Redmi (Android 12, arm64) contra `com.example.app2` (Cronet stripped): capturó enteras las peticiones firmadas `POST /v3/client/playback` y `POST /v3/client/movie-variants` con su cuerpo JSON (los cuerpos chicos caben en un solo `memcpy`; respuestas grandes salen fragmentadas en varios eventos).

Límite de alcance: el flag `--memcap` está cableado por CLI (`app-launch`); la tool MCP (`inspector_launch`) y la UI web **no** lo exponen todavía. Para capturar también un proceso hijo (`:streaming`) hace falta que el hijo cargue la lib y sea enganchado; `app-launch` no pasa `--procs` (se reintenta por carga de librerías).

## Límites
- **BoringSSL estático con símbolos ocultos**: si la app enlaza su propio BoringSSL stripped (sin exportar `SSL_read`/`SSL_write`), la resolución por símbolo no lo encuentra. Alternativa: `--memcap <módulo>` (arriba), que se cuelga de las copias `memcpy`/`memmove` de esa lib en vez de BoringSSL. Las apps que usan el BoringSSL del sistema/apex (Cronet, NDK) ya entran por símbolo.
- Solo se engancha la **primera copia** resuelta de cada símbolo.
- `SSL_read_ex`/`SSL_write_ex`/`SSL_peek`/BIO no se enganchan (BoringSSL usa `SSL_read`/`SSL_write`).
- El *inline hook* modifica el `.text` de la `libssl` del sistema (parche por-proceso con CoW). Un anti-tamper que vigile **sus propias** libs no lo detecta; uno que calcule checksum de la `libssl` del sistema sí podría.
- Arquitecturas: arm64-v8a y x86_64.

## Diagnóstico (logcat, tag `inspector`)
- `nativetls: SSL_read enganchado en /apex/.../libssl.so @0x...` → enganchó bien.
- `nativetls: claros emitidos=N descartados=M (hookId=..)` → capturando; `descartados` debería ser ~0 sin `--trace`.
- `nativetls: claro ignorado, nativetls inactivo` → la bandera no está activa (o el proceso no es el objetivo).
- Si `ctl net` sale vacío pero `emitidos` sube: asegúrate de usar `app-launch` (crea la sesión que consume el canal), no `ctl launch` directo; y en físico, SELinux permisivo. Mira `events <pkg> live --category net` para ver si llegan `tls.native.*`.
