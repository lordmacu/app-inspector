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

## Ejemplo validado (example, en el Redmi)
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

### `dex-dump` — bajar al PC los dex que un packer descifra en RAM
- **MCP:** `inspector_dex_dump({ pkg, outDir, list?, all?, from?, to? })` · **CLI:** `inspector dex-dump <pkg> --out <dir> [--list] [--all] [--from 0xA] [--to 0xB]` (el agente: `dex-scan <pkg> [--all] [--from] [--to] [--max n]`; `native-read ... --b64` devuelve `{address,length,b64}` sin hex ni ascii).
- El agente recorre las regiones legibles buscando el magic `dex\n035..041\0` (y `cdex`) y **valida la cabecera** (`header_size` 0x70, `endian_tag`, `file_size` 0x70..64 MiB, offsets dentro del archivo, rango en regiones contiguas). El adler32 se informa (`checksumOk`) pero no descarta (los packers lo rompen). Sin `all` se saltan los duplicados del disco (`/system`, `/apex`, `/vendor`, `/product`, `*.apk/.oat/.odex/.vdex/.art`).
- El PC baja cada dex con `native-read --b64` de 64 KiB a `<outDir>/dex-<dirección>.dex` (`wx`: no pisa; los existentes van a `skipped`; sin archivo parcial si falla; sha256). Si el archivo ya no empieza por magic o su `file_size` cambió, se borra y sale en `skipped` con `changed:true`. `cdex` se informa sin bajarse (`skipped`, `reason:cdex`). Topes por llamada: 64 dex y 256 MiB (`truncated:true`); el escaneo corta a 512 MiB / 15 s por página y se pagina solo con `nextFrom`.
- Respuesta: `{files:[{path, address, size, version, checksumOk, sha256, region}], skipped, truncated}`, sin bytes. **Aviso:** un dex puede contener secretos. Limitación: si el packer borra la cabecera tras cargar, no aparece (la ruta por la cookie de ART queda para una fase 2). Requiere agente con `CAP_DEX_SCAN`; con uno anterior: «reinicia la app con el Inspector actual».

## Qué NO hace (pasos aparte)
- **No engancha** funciones nativas para capturar valores en runtime — eso es el inline-hook (ver `captura-tls-nativa.md` para el precedente con AES/BoringSSL).
- **Dato ofuscado en reposo**: `native-read` devuelve lo que hay en memoria tal cual. Si una lib guarda un secreto ofuscado/cifrado (p. ej. la clave de example), verás los bytes ofuscados; para el valor *usable* hay que leer el buffer ya descifrado en runtime (ubicarlo con `native-find` cuando exista) o enganchar la primitiva que lo procesa.
