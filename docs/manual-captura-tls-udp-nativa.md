# Manual: captura de TLS/UDP en claro con hooks nativos `--hw` (para probar)

Resumen de lo implementado (commits en `main`: `2cc12d36`, `0163692e`, `b00f50c8` + el fix BTI, y `49ee1c9f` del otro agente) y cómo probarlo. Todo valida sobre el **fixture** (`com.lordmacu.fixture`), que es app propia; no contra servicios de pago.

## Qué hace

Captura el **texto plano** que pasa por funciones nativas, enganchando con **breakpoint de hardware** (`--hw`, no toca `.text`, invisible al anti-tamper), y reconstruye los flujos sin tocar el dispositivo.

- **Token `ret` en `--dump`** (solo `--hw`) = **captura-EN-RETORNO**: los registros del `--dump` se leen a la ENTRADA y `ret` = valor devuelto (`w0`) al salir. Para funciones cuyo buffer de salida solo tiene el claro al retornar (`SSL_read`, `recvfrom`). Implementación: `nativehookspec.cpp` (`findReturns`/`isReturnInsn`), `nativehookhw.cpp` (`hwHookSetReturn`: bp en la entrada que guarda regs por hilo + bp en cada RET), ruteo en `nativehook.cpp`.
- **`reconstruct algo:"tls"`** → empareja por conexión (`x0`=SSL*) `SSL_write` (request) y `SSL_read` (response). `lib/tlsreconstruct.js`.
- **`reconstruct algo:"udp"`** → agrupa por `fd` (`x0`) los datagramas de `sendto`/`recvfrom` y decodifica el peer (`host:port`) del sockaddr (`x4:28`). `lib/udpreconstruct.js`.
- **Tope de tasa por ranura** en el path `--hw` (5/s, ráfaga 16): un gancho inundado tira el exceso antes del deref.

**Las 3 capas que validan `--dump`** (si tocas la gramática, cámbialas las 3): MCP zod (`tools/inspector-cli/lib/tools.js`), daemon Kotlin `QueryProtocol.DUMP_SPEC`, agente C++ `parseDumpSpec`.

## Estado del dispositivo (Redmi `SERIAL`, perfil Magisk)

- APK instalada + APK del módulo (`/data/adb/inspectord/inspector.apk`) + `.so` inyectado (`/data/adb/inspectord/libinspector.so`) = **último build con todo** (verificado por sha256; todos coinciden con `app/build/outputs/apk/debug/app-debug.apk`).
- MCP apuntando al Redmi (`inspector_device use SERIAL`). "Permitir intervenir" ya activo en el fixture.

### ⚠️ Dos bloqueos del Redmi (2026-12-07) — si el inspector no engancha, es casi seguro uno de estos

**1) `err no-running-pid` en TODO `app-launch` (la app ni arranca).** Causa: el flag de test `/data/local/tmp/insp_attach_running` (lo crea el otro agente para la ruta "attach a pid ya vivo" del anti-tamper; `InspectorDaemon.kt:282`). Mientras existe, el daemon NO lanza la app. Vive en `/data/local/tmp` → **sobrevive reinicios**. Fix: `rm -f /data/local/tmp/insp_attach_running`. (Reiniciar el teléfono NO ayuda con esto.)

**2) `connect: Permission denied` / "la sesión terminó" (la app SÍ arranca y el agente inyecta, pero no se puede consultar).** Causa: muro SELinux MCS de MIUI/HyperOS — la app Inspector (`untrusted_app`, categorías p.ej. `c250`) no puede `connectto` el socket `@inspector.<pid>` del objetivo (`untrusted_app`, `c246`). **`setenforce 0` NO sirve**: el dominio `untrusted_app` sale `permissive=0` igual. Esto lo resolvía un **módulo Magisk pequeño** (regla en `sepolicy.rule`, se aplica en cada arranque); un reinicio sin ese módulo deja el muro en pie. Para destrabar sin reinstalar el módulo:
```
# reglas en vivo (se pierden al reiniciar):
magiskpolicy --live 'allow untrusted_app untrusted_app unix_stream_socket *'
magiskpolicy --live 'allow untrusted_app untrusted_app perf_event { open read write cpu kernel tracepoint }'
# IMPRESCINDIBLE tras aplicarlas: reiniciar el proceso del Inspector para PURGAR la caché AVC del kernel
# (si no, el deny cacheado de los primeros intentos sigue dando EACCES aunque la política ya permita):
am force-stop com.lordmacu.inspector    # el servicio de accesibilidad se re-habilita solo (o: inspector_device prepare)
```
Para que sobreviva reinicios hay que dejar esas dos reglas en un `sepolicy.rule` de un módulo Magisk (el "módulo pequeño"). La `perf_event` ya existe en los módulos `zygisk_xuper`/`xuper2` (hoy deshabilitados); el `connectto` no está en ningún módulo habilitado.

### Redeploy tras recompilar (IMPRESCINDIBLE para que el daemon cargue código nuevo)

```
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
tools/start-daemon.ps1 -Serial SERIAL -Force     # mata el daemon; el módulo relanza desde la APK verificada
```
El daemon Kotlin se lanza desde la **APK del módulo** (que `service.sh` copia de `pm path` y verifica por firma), NO desde tu `install -r` directamente: por eso hay que reiniciarlo. El `.so` que inyecta en el target también se actualiza en ese ciclo.

⚠️ **Si tras reiniciar el daemon el launch falla** con `err no-running-pid` (la app ni arranca): el daemon quedó en mal estado (pasa si hubo corte de adb). Solución: `pkill -f InspectorDaemon` (vía root) y esperar ~10 s a que el módulo lo relance limpio; si persiste, **reinicia el Redmi**. Comprobado: un reinicio limpio del daemon restablece el cold-launch.

## Prueba A — TLS en claro (FUNCIONA, validado)

```
# intervene on (si hiciera falta): ctl.ps1 iv com.lordmacu.fixture allow on
tools/ctl.ps1 native-hook com.lordmacu.fixture set libssl.so SSL_write --dump 'x0,x1:4096,x2'   --hw
tools/ctl.ps1 native-hook com.lordmacu.fixture set libssl.so SSL_read  --dump 'x0,x1:4096,ret'  --hw
# lanza y dispara el escenario net (TLS a 127.0.0.1:9443):
#   inspector_launch(pkg) ; luego:  adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
# lee los eventos:
#   inspector_events(pkg, category="nhook")
```
Resultado esperado (ya visto): `SSL_read ... ret=0x77` con el buffer = `GET /hello HTTP/1.1...okhttp/4.12.0`, y `ret=0x14` con `{"msg":"hola-http1"}`. Los `SSL_read` que devuelven -1 salen `ret=0xffffffff` con buffer en ceros (no inventa).

## Prueba B — UDP recvfrom/reconstruct (el fix BTI lo habilita)

`recvfrom` de bionic es un stub de syscall (`BTI; mov x8; svc; ...; RET; BTI`). Antes `findReturns` no reconocía el `BTI` como frontera y recogía RET de los stubs vecinos → pedía 1+8 breakpoints → `no hay breakpoints de ejecución libres`. **Fix:** `BTI` cuenta como inicio de la función siguiente → `recvfrom` queda con 1 RET → 2 breakpoints → arma.

**VALIDADO en vivo (Redmi, sesión 65, 2026-12-07):** `recvfrom --dump 'x0,x1:1024,x4:28,ret' --hw` armó (gancho #0) y capturó: evento `nhook#0 ... recvfrom ... ret=0x40` con el buffer lleno (64 bytes recibidos). Antes del fix daba el error del banco.

```
tools/ctl.ps1 native-hook com.lordmacu.fixture set libc.so sendto   --dump 'x0,x1:1024,x2,x4:28'  --hw
tools/ctl.ps1 native-hook com.lordmacu.fixture set libc.so recvfrom --dump 'x0,x1:1024,x4:28,ret' --hw
# dispara tráfico UDP (escenario net hace UDP a 127.0.0.1:9999) y lee nhook; reconstruye:
#   reconstruct algo:"udp"  -> { flows:[{fd, messages:[{dir,peer,len,text}]}] }
```
Notas:
- **El fixture es flojo para el peer**: su `sendto` lo domina el socket de telemetría del propio Inspector (fd alto, payload = el evento nhook) y su UDP es **conectado** (`x4`=sockaddr NULL → sin peer). La feature del peer brilla en un P2P real con UDP no-conectado. Para probar el peer-decode limpio, usa un `sendto`/`recvfrom` con sockaddr no nulo.
- **Límite de hardware**: banco de ~6 breakpoints de ejecución por CPU, por hilo. `ret` gasta 1(entrada)+N(RETs). Si una función tiene muchos RETs reales (o es un veneer no delimitable), se rechaza con un mensaje accionable: engancha el RET real por `0xADDR`.

## `reconstruct` desde el tool MCP

`reconstruct` (hmac/tls/udp) vive SOLO en el tool MCP `inspector_native_hook` (`action:"reconstruct"`, `algo:"tls"|"udp"|"hmac-sha256"`), no en el CLI. ⚠️ Si el server MCP se arrancó antes de este cambio, su esquema está cacheado (`algo` solo `hmac-sha256` y `--dump` sin `ret`): **reinicia el server MCP** para exponer `tls`/`udp`/`ret`. Mientras tanto, arma los ganchos por `ctl` (pasa `ret` directo) y reconstruye con un script Node sobre `lib/*reconstruct.js`.

## Qué falta / límites conocidos

- `recvfrom` veneer'd en OTROS `libc` (no stub-BTI sino trampolín `adrp;add;br`): se rechaza limpio (no sigue el BR al cuerpo; sería multi-hop frágil). Alternativa: hookear el RET real por `0xADDR`, o un enfoque por LR (bp en `x30` leído en la entrada) — pendiente, racy en hw.
- `emitter_test.cpp:891` es un test host **flaky pre-existente** (ajeno a esto).
