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

## Validado
Redmi Note 9 Pro (Android 12, arm64), contra `com.example.app1` (usa **Cronet**). `ctl net` mostró, descifrado y reensamblado:
```
GET  https://api1.example.com/api/events/christmas-gift  200 h2
POST https://api1.example.com/api/sync                   200 h2
GET  https://image.tmdb.org/t/p/w342/....jpg                   200 h2
```
Funcionó pese al namespace del linker (libssl del apex) y pese al anti-tamper de la app (`libprotection.so`), porque se engancha la `libssl` **del sistema/compartida**, no las libs propias de la app.

## Límites
- **BoringSSL estático con símbolos ocultos**: si la app enlaza su propio BoringSSL stripped (sin exportar `SSL_read`/`SSL_write`), la resolución por símbolo no lo encuentra. Pendiente (requiere resolver por patrón/offset). Las apps que usan el BoringSSL del sistema/apex (Cronet, NDK) sí entran.
- Solo se engancha la **primera copia** resuelta de cada símbolo.
- `SSL_read_ex`/`SSL_write_ex`/`SSL_peek`/BIO no se enganchan (BoringSSL usa `SSL_read`/`SSL_write`).
- El *inline hook* modifica el `.text` de la `libssl` del sistema (parche por-proceso con CoW). Un anti-tamper que vigile **sus propias** libs no lo detecta; uno que calcule checksum de la `libssl` del sistema sí podría.
- Arquitecturas: arm64-v8a y x86_64.

## Diagnóstico (logcat, tag `inspector`)
- `nativetls: SSL_read enganchado en /apex/.../libssl.so @0x...` → enganchó bien.
- `nativetls: claros emitidos=N descartados=M (hookId=..)` → capturando; `descartados` debería ser ~0 sin `--trace`.
- `nativetls: claro ignorado, nativetls inactivo` → la bandera no está activa (o el proceso no es el objetivo).
- Si `ctl net` sale vacío pero `emitidos` sube: asegúrate de usar `app-launch` (crea la sesión que consume el canal), no `ctl launch` directo; y en físico, SELinux permisivo. Mira `events <pkg> live --category net` para ver si llegan `tls.native.*`.
