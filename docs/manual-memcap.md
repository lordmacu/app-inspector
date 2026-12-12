# Manual: capturar el claro de un cliente nativo con `--memcap`

Runbook para que otro agente (u otra persona) ponga en marcha y use la captura `--memcap`:
ver en claro el HTTP/JSON de una app que cifra dentro de **su propia** `.so` con BoringSSL
stripped (Cronet propio), donde `--native-tls` **no** llega porque no hay símbolos `SSL_read`/`SSL_write`.

Validado en **Redmi (Android 12, arm64, serie `<serial>`)** contra **`com.example.app2`** (lib `libapp2_.so`):
capturó enteras `POST /v3/client/playback` y `POST /v3/client/movie-variants` con su cuerpo JSON firmado
(`deviceId`, `grantId`, `token`, cabecera `X-App-Hybrid-Session`).

---

## 1. Qué hace y por qué

- El agente (`libinspector.so`, JVMTI) ya corre dentro del proceso objetivo.
- `--memcap <módulo>` reescribe por **GOT** (acotado a ese módulo, no a todo el proceso) las entradas
  `memcpy` / `memmove` / `__memcpy_chk` que la lib importa de libc.
- Cada buffer que **parece HTTP o JSON en claro** (línea `GET/POST… HTTP/1.x`, `HTTP/1.x …`, o apertura
  `{"` / `[{`) se emite como **evento suelto de categoría `memcap`** (nombre `copy`), con los bytes como texto.
- **No** pasa por la tubería `net`: son fragmentos de `memcpy` sin identidad de conexión, el reensamblador HTTP
  los descartaría. Por eso se leen con `events --category memcap` y se buscan con `find-value`.
- Es **general**: no depende de símbolos, offsets ni marcadores de la app; solo de que mueva el claro con `memcpy` de libc.

## 2. Dónde está el código

Agente (C++, en `agent/src/`):
- `elfgot.h` / `elfgot.cpp` — primitivo GOT hook ELF: `int elfGotHook(module, sym, fake, oldOut=nullptr)`.
- `memcap.h` / `memcap.cpp` — `bool memCapTry(const char* module)`: engancha los 3 símbolos, filtra y emite
  el evento `memcap` (id de cable propio `0x5000`, registra su `HOOK_DEF` con categoría `"memcap"`).
- `memcapfilter.h` / `memcapfilter.cpp` — filtro puro `looksLikeHttp` / `httpOutgoing` (con test en
  `agent/test/memcapfilter_test.cpp`).
- Enganche en `agent/src/agent.cpp` (llama a `memCapTry(gOpt.memCapModule.c_str())` en el hilo de escaneo, se
  reintenta por carga de librerías) y `agent/src/options.*` (parsea `memcap=<mod>`).

App (Kotlin): el flag `--memcap` viaja por **dos rutas**:
- `launch` directo (daemon, **no graba**): `InspectorCtl` → `InspectorDaemon` → `DaemonClient` → `AgentOptions`.
- `app-launch` (**graba**, la buena): `InspectorCtl app-launch` → `QueryProtocol.Launch(memCap)` → `QueryServer`
  → `QueryHandlers.launch` → `InspectorConnection.launch` (`service/ForegroundApp.kt`) → `InspectorService.launch`
  → `SessionController` → `DaemonClient.launch(memCap)`.

Docs: `docs/captura-tls-nativa.md` (sección `--memcap`), `docs/cli-referencia.md`.

## 3. Requisitos del dispositivo

- Root (Magisk) y la app Inspector **instalada y habilitada** para el paquete objetivo.
- Su **servicio de accesibilidad activo** (es lo que corre `app-launch`/QueryServer).
- En físico, **SELinux permisivo** (`setenforce 0`) para que el Inspector consuma la sesión.
- `$env:ANDROID_SERIAL` apuntando al equipo (aquí `<serial>`).

## 4. Compilar y desplegar

```bash
# APK (incluye el agente arm64/x86_64)
cd /c/dev/app-inspector && ./gradlew :app:assembleDebug
export MSYS_NO_PATHCONV=1   # evita que Git Bash mangle las rutas de adb
adb -s <serial> install -r -d app/build/outputs/apk/debug/app-debug.apk
```

Tests del filtro (opcional, corren en el propio dispositivo arm64):
```bash
cmake --build build/memcap-arm64 --target agent_tests
adb -s <serial> push build/memcap-arm64/agent_tests /data/local/tmp/mctest/agent_tests
adb -s <serial> shell 'cd /data/local/tmp/mctest; chmod 755 agent_tests; ./agent_tests -tc="*HTTP*,*httpOutgoing*,*memcap*"'
```

## 5. Lanzar con captura (la ruta que GRABA)

```powershell
$env:ANDROID_SERIAL = "<serial>"
adb -s <serial> shell "su -c 'am force-stop com.example.app2'"
powershell -File tools/start-daemon.ps1 -Serial <serial> -Force
adb -s <serial> shell "su -c 'settings put secure enabled_accessibility_services com.lordmacu.inspector/com.lordmacu.inspector.service.ForegroundWatcher'"
adb -s <serial> shell "su -c 'settings put secure accessibility_enabled 1'"
adb -s <serial> shell "su -c 'setenforce 0'"
# app-launch = crea sesión grabadora (ctl launch directo NO graba)
powershell -File tools/ctl.ps1 app-launch com.example.app2 --native-tls --memcap libapp2_.so
```

Respuesta esperada: `{"pkg":"com.example.app2","trace":false,"started":true,"state":"starting"}`.

**Comprobar que enganchó** (logcat, tag `inspector`):
```bash
adb -s <serial> logcat -d -s inspector | grep -iE "memcap"
# memcap: HOOK_DEF registrado=1
# memcap: memcpy enganchado por GOT en libapp2_.so (1 slot/s)
# memcap: memmove enganchado por GOT en libapp2_.so (1 slot/s)
# memcap: __memcpy_chk enganchado por GOT en libapp2_.so (1 slot/s)
```
Si sale `memcpy no importado por ... (o no mapeado aun)`: la lib todavía no está cargada en ese proceso; se
reintenta al cargar librerías / cada 30 s. Haz la acción que carga la lib (p. ej. **dar Play a una peli nueva**).

## 6. Leer lo capturado

Helper para correr `InspectorCtl` como root en el dispositivo:
```bash
CTL() { adb -s <serial> shell "su -c 'CLASSPATH=\$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl $*'"; }
```

```bash
# Los buffers en claro (petición HTTP/2 + cuerpos JSON firmados):
CTL events com.example.app2 live --category memcap --limit 50

# Dónde salió un valor concreto:
CTL find-value com.example.app2 live grantId

# Confirmar la sesión viva (endedAt: null = grabando):
CTL sessions com.example.app2
```

Desde PowerShell equivale a `tools/ctl.ps1 events com.example.app2 live --category memcap`, etc.

Para volcar esas vistas a una **colección Postman** (empareja request↔response por hilo, reconoce los envelopes del portal y descarta copias y analítica): `inspector_export_postman {pkg, out, source:"memcap"}` (por MCP; post-proceso puro en el PC). `source:"crypto"` usa en su lugar las ops de `capture-ops` descifradas por el propio `Cipher` (enteras, sin el truncado de 16 KiB del memcap). Ver [`mcp-app-inspector.md`](mcp-app-inspector.md).

## 7. Límites conocidos

- `--memcap` solo está cableado por **CLI `app-launch`**. La tool **MCP** (`inspector_launch`) y la **UI web** no lo
  exponen todavía (cablearlo = espejar `nativeTls` en `tools/inspector-cli/*` y `QueryProtocol` ya hecho el lado Kotlin).
- `app-launch` no pasa `--procs`: si el claro va por un **proceso hijo** (`:streaming`), ese hijo solo se engancha
  cuando carga la lib y el reintento lo alcanza. En la app de ejemplo el claro útil salió por el proceso principal.
- Cuerpos chicos (peticiones firmadas ~100–150 B) caben en **un** `memcpy` → se ven enteros. **Respuestas grandes**
  (variantes, decenas de KB) salen **fragmentadas** en varios eventos `memcap`; hay que reensamblar a mano por `find-value`.
- `elfgot` deja la página del slot GOT en R|W (no restaura RELRO). Ver el `shortcut:` en `agent/src/elfgot.cpp`.
