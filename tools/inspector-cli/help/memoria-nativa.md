# Inspección de memoria nativa (`modules`, `native-read`)

Leer la memoria de cualquier `.so` del proceso objetivo, el análogo nativo de lo que el inspector ya hace con Java (heap/object). Solo lectura. Sirve para cualquier app (no es específico de ninguna): extraer datos embebidos en una lib, inspeccionar estructuras nativas, ubicar constantes/strings, etc.

## Las dos consultas

### `modules` — listar los `.so` cargados
- **CLI:** `tools/ctl.ps1 modules <pkg>`
- **MCP:** `inspector_modules({ pkg })`
- Devuelve `{sessionId, modules:[{name, base:"0x..", size, path}]}` — un registro por módulo cargado (vía `dl_iterate_phdr`, ve `/apex`, `/system`, `/data/app/...!/lib/...`). `base` = dirección de carga; `size` = extensión de los PT_LOAD.
- Úsalo primero para obtener la base de la lib que te interesa.

### `native-read` — leer bytes de memoria
- **CLI:** `tools/ctl.ps1 native-read <pkg> <módulo+0xOFF | 0xADDR> <len>`  (`len` 1..65536)
- **MCP:** `inspector_native_read({ pkg, address | module+offset, length })`
- Devuelve `{address, length, module:"lib+0xoff"|null, hex, ascii}`.
- `módulo+0xOFF`: la PC pide `modules`, busca la lib por nombre de archivo y lee `base+OFF`. `0xADDR`: dirección absoluta tal cual. En ambos casos indica en qué `módulo+offset` cayó la lectura.
- `OFF` suele ser el **vaddr** del dato (p. ej. el offset en el archivo para `.rodata`, que en un `.so` PIE coincide con el vaddr). Para datos de `.text`/`.rodata` el offset del ELF en disco sirve directo.

## Ejemplo validado (en el Redmi)
```
ctl modules com.example.app1
  → ... libprotection.so 0x721c78c000 411784 ...
ctl native-read com.example.app1 libprotection.so+0xC795 64
  → ascii: "catalog-staging-2026-09\0\xa5\x80\xdc\xa6\x8f\x4b..."
```
(El keyId del catálogo + el blob que lo sigue. Confirma que lee la memoria correcta del módulo.)

## Requisitos
- La app **habilitada** en el Inspector y una **sesión viva** (`ctl app-launch <pkg>` o el MCP `inspector_launch`). No hace falta `--trace`.
- La lib objetivo debe estar **cargada** en el proceso (muchas `.so` cargan on-demand; lánzala/usa la app hasta que aparezca en `modules`).
- En dispositivo físico, SELinux permisivo para que la sesión del Inspector consuma el canal (ver `despliegue-redmi-runbook.md`).

## Seguridad y límites
- **Solo lectura**, en proceso (el agente hace `memcpy` de su propio espacio). `native-read` valida con `rangeReadable` que **todo** `[addr, addr+len)` cae dentro de UNA región legible (`r`) de `/proc/self/maps` antes de leer; si no, responde error sin leer (nunca toca páginas no mapeadas → sin SIGSEGV). Cap de 64 KiB por lectura.
- Pasa por el **hilo de memoria** (capacidad HEAP): da "ocupado" si hay otra consulta de memoria en curso a la vez.
- Ventana mínima de carrera si un módulo se descarga justo entre la validación y el `memcpy` (aceptable para lectura).
- Si dos módulos comparten nombre, `módulo+offset` usa el de **menor base** (usa `0xADDR` para desambiguar).

### `native-find` — buscar bytes/texto
- **CLI:** `tools/ctl.ps1 native-find <pkg> <patrón> [--text] [--module <lib.so>] [--max n] [--from 0xADDR] [--to 0xADDR] [--after 0xADDR]`. Patrón = hex (`0xdeadbeef` / `aabbcc`) o, con `--text`, texto (codificado %XX). 1..256 bytes. `--max` 1..200 (def. 100).
- **Rango y cursor:** `--from`/`--to` acotan el escaneo a `[from,to)`; los topes por llamada (512 MiB, 15 s) siguen. La respuesta trae `scannedTo` (dirección donde reanudar; = el final si se recorrió todo): si `truncated`, repite con `--after <scannedTo>` para seguir y alcanzar memoria anónima alta (dex en RAM, rodata de Go). Si el mapa cambia entre llamadas es best-effort. Un agente viejo ignora la cola y no devuelve `scannedTo` (null).
- **MCP:** `inspector_native_find({ pkg, pattern, text?, module?, max?, from?, to?, after? })` (solo lectura; from/to/after = hex `0x...`).
- Recorre las regiones legibles de `/proc/self/maps`, en trozos de 1 MiB sin cruzar el final de la región (lee con `process_vm_readv`: si la región desaparece, se abandona solo ella). Con `--module` solo las regiones dentro de los PT_LOAD de ese módulo (mucho más rápido). Topes: 512 MiB escaneados, 15 s, `--max` hits; si se alcanza uno, `truncated: true`.
- Salida: `{truncated, scannedBytes, hits:[{module, address, patternOffset, hex, ascii}]}`, con hasta 16 B de contexto a cada lado. La propia copia del patrón del agente se descarta, pero otras copias transitorias del patrón en el proceso (buffers de recepción) pueden aparecer como hits.

### `crypto-scan` — localizar cripto por sus constantes
`inspector_native_crypto_scan({ pkg, module?, pid?, max? })` (solo lectura) busca las **constantes tell-tale** de las primitivas cripto para **ubicarlas sin símbolos**: tabla K y estado inicial de SHA-256/SHA-1/SHA-512, tabla T de MD5, S-box y Rcon de AES (palabras de 32 bits en LE y BE; S-box/Rcon como byte-array). Sirve donde los detectores por instrucción no llegan: cripto **software** (sin `sha256h`/`aese`) y en `.so` stripped u ofuscado. Devuelve `{found:[{algo, module, address, patternOffset}]}`; la función que usa la tabla está cerca → engánchala con `native-hook`/`native-hwbp`. Compone `native-find` por cada constante (acota con `module`: mucho más rápido). **Verificado en vivo:** en una app con cripto software ofuscada, la K de SHA-256 (LE) está en `libprotection.so+0xcd2c` con el Rcon de AES justo antes — exactamente la cripto software ofuscada que firma el catálogo. Si da vacío: ¿cripto por hardware, no estándar, o fuera del rango? Prueba `module`/`pid` o busca el buffer con `native-find`.

**Tap en un paso (`watch:true`, necesita `pid`):** tras localizar, arma un watchpoint `rw`+follow sobre la 1ª tabla. Como la tabla es dato de solo-lectura, el watch `rw` dispara en la **lectura** de la constante **dentro de la función de compresión** → el `pc` de cada sample es la función cripto y los registros traen el contexto. Devuelve `armed:{algo, address, token}`; **ejercita la app** (login/sync/abrir un detalle: la cripto debe ejecutarse en la ventana) y consulta con `native-hwbp-poll {token}`. **Verificado end-to-end en vivo** (al abrir un detalle): 12 samples con `pc=0x78c73d90c4` (la compresión SHA-256 en libprotection) y los 8 valores iniciales de SHA-256 en los registros (`x13=6a09e667`, `x15=bb67ae85`, …, `x1=5be0cd19`) + el puntero a la tabla en `x8` → es el hash que firma `firmaCatalogoV30`. El tap localiza la función firmante exacta y expone su estado en vivo. Luego engánchala con `native-hook` (dump de args) y reconstruye.

### `dex-dump` — bajar al PC los dex que un packer descifra en RAM
- **MCP:** `inspector_dex_dump({ pkg, outDir, list?, all?, from?, to? })` · **CLI:** `inspector dex-dump <pkg> --out <dir> [--list] [--all] [--from 0xA] [--to 0xB]` (el agente: `dex-scan <pkg> [--all] [--from] [--to] [--max n]`; `native-read ... --b64` devuelve `{address,length,b64}` sin hex ni ascii).
- El agente recorre las regiones legibles buscando el magic `dex\n035..041\0` (y `cdex`) y **valida la cabecera** (`header_size` 0x70, `endian_tag`, `file_size` 0x70..64 MiB, offsets dentro del archivo, rango en regiones contiguas). El adler32 se informa (`checksumOk`) pero no descarta (los packers lo rompen). Sin `all` se saltan los duplicados del disco (`/system`, `/apex`, `/vendor`, `/product`, `*.apk/.oat/.odex/.vdex/.art`).
- **Captura en la carga (`InMemoryDexClassLoader`):** con la app lanzada con traza, el hook `dex.load` retiene una copia de los bytes del `ByteBuffer` al entrar el constructor. Así el escaneo los halla aunque el loader libere/GC el buffer (o el packer le borre la cabecera) tras definir las clases: la copia conserva los bytes originales. Acotado a 32 dex / 256 MiB (libera la más vieja). No cubre dex cargados desde archivo (`DexClassLoader`: ya están en disco).
- El PC baja cada dex con `native-read --b64` de 64 KiB a `<outDir>/dex-<dirección>.dex` (`wx`: no pisa; los existentes van a `skipped`; sin archivo parcial si falla; sha256). Si el archivo ya no empieza por magic o su `file_size` cambió, se borra y sale en `skipped` con `changed:true`. `cdex` se informa sin bajarse (`skipped`, `reason:cdex`). Topes por llamada: 64 dex y 256 MiB (`truncated:true`); el escaneo corta a 512 MiB / 15 s por página y se pagina solo con `nextFrom`.
- Respuesta: `{files:[{path, address, size, version, checksumOk, sha256, region}], skipped, truncated}`, sin bytes. **Aviso:** un dex puede contener secretos. Limitación: si el packer carga el dex **desde un archivo mapeado** y le borra la cabecera tras cargar, no aparece (la ruta por la cookie de ART queda para una fase 2); los cargados por `InMemoryDexClassLoader` sí se rescatan por la captura en la carga (arriba). Requiere agente con `CAP_DEX_SCAN`; con uno anterior: «reinicia la app con el Inspector actual».

## Otro proceso de la app (`--pid`)
`modules`, `native-read` y `native-find` aceptan `--pid N` (MCP: `pid`) para leer la memoria de **otro proceso de la app**, no el del agente. Caso típico: apps que hacen `fork()` (el hijo de una app que hace `fork()`, `com.example.app3`), donde el hijo no tiene agente vivo. Lo lee `inspectord` (root) vía `/proc/<pid>/maps` y `/proc/<pid>/mem`.

- **Obtener el pid**: `modules <pkg> --procs` (MCP: `inspector_modules {procs:true}`) → `{processes:[{pid, ppid, name, main}]}`; `--procs` y `--pid` son excluyentes.
- **No requiere sesión**: basta que la app esté habilitada. La respuesta trae `sessionId: null` y `"pid": N`.
- **Seguridad**: solo procesos con el uid de una app habilitada (`err pid-not-app` si no); chequeo anti reutilización de pid (starttime y uid antes y después de abrir `mem`; `err pid-changed`); pid inexistente → `err no-pid`. Los límites son los mismos del agente (lectura 1..65536 B en una región `r` entera; `native-find` con patrón 1..256 B, 512 MiB, 15 s, max 1..200, `after`/`scannedTo`). Las direcciones se reportan sin la etiqueta del byte alto (TBI/MTE).
- **Qué no hace**: no hookea ni escribe (solo lectura). Los módulos se derivan de `maps` y solo cuentan los que empiezan por cabecera ELF (`ELF`), igual que `dl_iterate_phdr` (excluye dex/apk/fuentes).

```
modules <pkg> --procs
native-find <pkg> <patrón> --pid 26141 --module libc.so
native-read <pkg> libc.so+0x1000 64 --pid 26141
```

### Listar regiones
`modules <pkg> --pid N --regions [--from 0x] [--to 0x] [--all]` (MCP: `inspector_modules {pid, regions:true, all?, from?, to?}`) lista las **regiones de memoria** del proceso (no solo los `.so`), p. ej. el heap anónimo alto (`0x79xx…`/`0x7axx…`) donde viven los datos del engine, para apuntar `native-find`/`native-read` con `--from/--to` exactos. Por defecto solo las escribibles (`w`); `--all` incluye todas. `--regions` exige `--pid` y excluye `--procs`; `--from/--to` solo valen con `--regions`.

Respuesta: `{"pid":N,"regions":[{"address":"0x..","size":n,"perms":"rw-p","label":"[anon:scudo:primary]"}],"truncated":bool,"nextFrom":"0x.."|null}`. Tope 200 regiones por llamada: si `truncated`, repite con `--from <nextFrom>`. El `label` es el de `maps` (ruta o `[anon:…]`); vacío = anónima sin nombre.

```
modules <pkg> --pid 26141 --regions
modules <pkg> --pid 26141 --regions --all --from 0x7a00000000 --to 0x7b00000000
```

## HW breakpoint por pid (`native-hwbp`)
Pone un breakpoint por hardware (ejecución `x`, o dato `w`/`rw`) en una dirección absoluta de otro proceso de la app, vía root y **sin agente ni sesión**. Un helper nativo abre un `perf_event` sobre todos los hilos del pid y devuelve los registros (`x0..x30`, `sp`, `pc`) de cada hit. **No dispara el anti-tamper tipo ranger**: no hace ptrace ni toca `TracerPid`.

```
native-hwbp <pkg> <0xADDR> --pid N [--type x|w|rw] [--count n] [--timeout ms] [--len n]
```
Salida: `{pid, address, opened, of, errno, samples:[{tid, pc, sp, x:[31]}], hits, timedout, alive}`. `opened:0` no es error: la vía falló y `errno` dice por qué (p. ej. `perf_event_paranoid`); `hwbp-failed` lo reporta el daemon si el helper no arranca.

- **Sacar una clave**: pon el bp en la función KDF/cifrado (base del módulo de `modules --pid` + offset), toma `x0..x7` del hit y lee los punteros de los argumentos con `native-read <pkg> 0xPTR <n> --pid N`.
- **Límites**: `count` 1..64 hits (de cualquier hilo), `timeout` 1..30000 ms (por defecto 5000; la llamada bloquea hasta entonces), `len` 1/2/4/8 (por defecto 4), `type` x/w/rw (por defecto x). El pid debe ser de la app habilitada (uid de app).
- **Solo lectura de registros**: no escribe en el proceso; al salir el helper desactiva todos los bps.

### hwbp v2: `--deref` y `--ret`
`--deref reg:off:len[,…]` (reg `x0..x30`/`sp`/`pc`, off hex con signo, len 1..256) lee `len` bytes en `reg+off` de cada hit y añade al sample `deref:[{at, hex}]` (hex vacío si ilegible). `--ret` añade un sample `ret:true` cuando la función retorna: el `x[]` del sample trae los registros de **retorno** (x0 = valor devuelto), pero el `--deref` usa los registros de la **ENTRADA** guardados, así vuelca el **buffer de salida ya relleno** (p. ej. `SSL_read`/una AES-decrypt: `--deref x1:0:N` = el claro al retornar, largo = x0). Best-effort: perf no detiene el hilo, la memoria puede haber cambiado al leerla. **Límite del banco HW:** `--ret` arma un breakpoint de hardware **por cada dirección de retorno distinta** (call-site) de la función; una función llamada desde muchos sitios llena el banco de breakpoints HW (≈ 6-16 según la CPU) y los call-sites que no entraron **no dan sample**. La vía síncrona `native-hwbp` lo avisa con `"retBankFull":true` en la línea `done` (verificado: una función con 24 call-sites → `retBankFull:true` + los samples de los que sí cupieron). Si lo ves, reduce el alcance o engancha un punto con menos call-sites. (No es que `ret` esté roto: en funciones con pocos sitios da los samples bien.)

**Chase (doble-deref):** `reg:off:8@off2:len2` — en `reg+off` hay un **puntero** (8 B); se lee `len2` bytes desde `*ptr+off2`. Resuelve en un tiro lo que antes exigía leer el puntero y luego un `native-read` aparte. Caso típico: una `std::string` larga de libc++ (cabecera `[cap:8][size:8][ptr:8]`) cuyo `x0` apunta a la cabecera → `x0:0x10:8@0:64` vuelca los 64 bytes de datos. El `at` del sample es la dirección final leída (`*ptr+off2`), o `0x0` si el puntero no se pudo leer.

### hwbp v3: `--stack` (pila nativa, best-effort)
`--stack N` (1..64) desenrolla la **pila nativa** por frame-pointer (arm64 `x29`=fp, `x30`=lr) en cada hit y añade al sample `stack:["0x..",…]` con las **direcciones de retorno** (los llamadores, del más cercano al más lejano). Resuélvelas a módulo+offset con `inspector_modules` (base del `.so` + offset). Es best-effort: perf no detiene el hilo (los registros pueden haber cambiado; se deduplican direcciones iguales) y **exige frame pointers** — con un `.so` compilado sin ellos (stripped/optimizado) la pila puede quedar corta. Lo mejor es un `bp_x` en la **ENTRADA** de una función: ahí `x30` es el llamador directo y la cadena de `fp` da los de arriba. Ejemplo (quién llama a una función): `native-hwbp <pkg> <0xFUNC> --pid N --type x --stack 8` → cada hit trae `stack` con los ~8 retornos; pásalos por `inspector_modules` para leer `libfoo.so+0xNNN ← libbar.so+0xMMM ← …`. Verificado en el Redmi con un `test_chain` (leaf→mid→top→main): la pila reconstruyó `mid ← top ← main ← __libc_init ← _start` exactos. Disponible en `native-hwbp`, `native-hwbp-watch` y `native-trace-value` (en este último muestra los llamadores del sitio que lee/escribe el valor).

### hwbp persistente (`native-hwbp-watch` / `-poll` / `-stop` / `-resume`)
```
native-hwbp-watch <pkg> <0xADDR> --pid N [mismos flags; --timeout hasta 600000] [--follow-threads] [--stop]   # -> {token}
native-hwbp-poll   <pkg> --token t                                                 # -> {done, samples:[…]} (acumulado)
native-hwbp-stop   <pkg> --token t                                                 # -> {stopped:true}
native-hwbp-resume <pkg> --pid N                                                    # -> {resumed:true}
```
El helper corre desatendido en el daemon y escribe NDJSON; `poll` lo lee, `stop` lo mata y borra el archivo.

**Freeze-on-hit (`--stop`):** en el primer hit contado el helper hace `SIGSTOP` al proceso entero (`"stopped":true` en la línea `done`) y lo deja congelado para inspeccionar heap/estado estable con `native-read`/`modules`; `native-hwbp-resume --pid N` manda `SIGCONT`. `SIGSTOP` **no es ptrace**: no toca `TracerPid`, así que un anti-tamper tipo *ranger* no lo detecta. Best-effort: perf no detiene el hilo en el instante del hit, el `SIGSTOP` cae µs-ms después — fiable para estado persistente (heap, structs vivos), no para un buffer efímero de stack que se sobrescribe en esos µs.

### Captura de red (`pcap`)
```
pcap <pkg> --port n [--host a.b.c.d] [--iface i|any] [--seconds 1..120=20] [--max 1..4000=2000]   # -> {devicePath, packets}
```
No filtra por pid (filtra con puerto/host). El MCP `inspector_pcap {…, out}` baja el .pcap al PC (`adb exec-out cat`) y devuelve `{pcFile, packets}`; por CLI crudo (`raw`) el archivo queda en `devicePath`.

## Qué NO hace (pasos aparte)
- **No engancha** funciones nativas para capturar valores en runtime — eso es el inline-hook (ver `captura-tls-nativa.md` para el precedente con AES/BoringSSL).
- **Dato ofuscado en reposo**: `native-read` devuelve lo que hay en memoria tal cual. Si una lib guarda un secreto ofuscado/cifrado (p. ej. la clave de la app), verás los bytes ofuscados; para el valor *usable* hay que leer el buffer ya descifrado en runtime (ubicarlo con `native-find` cuando exista) o enganchar la primitiva que lo procesa.
