# Sacar el dex descifrado de memoria (apps empacadas)

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_dex_dump`, `inspector_classes`, `inspector_modules`, `inspector_native_dump`</small>

Hoy vamos a atacar el muro de las apps empacadas: abres el APK en jadx y ves un cascarón vacío, porque el código real está cifrado en disco y el packer lo descifra solo cuando la app arranca. La salida es dejar que la app haga el trabajo sucio y volcar el dex **ya descifrado** desde su memoria, listo para abrirlo con jadx.

La app de prueba no trae un packer comercial, pero su escenario `dexmem` hace lo mismo que uno: guarda un dex en un `ByteBuffer` y lo carga con `InMemoryDexClassLoader`, así que ese código nunca existe como archivo `.dex` instalado. Es el ejemplo reproducible; el método sirve igual con un packer de verdad.

## Qué vamos a usar
- `inspector_dex_dump` — busca archivos dex en la memoria de la app (anónimos y de `InMemoryDexClassLoader` incluidos), los lista o los baja al PC ([referencia](../mcp/heap-java.md)).
- `inspector_classes` — lista clases cargadas sin bajar nada, para confirmar qué hay vivo ([referencia](../mcp/heap-java.md)).
- `inspector_modules` y `inspector_native_dump` — para el caso gemelo: volcar una `.so` descifrada en sitio ([referencia](../mcp/memoria-nativa.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector. `inspector_dex_dump` no pide "Permitir llamar" ni "Permitir intervenir".
- Dispara el escenario (carga el payload en memoria, llama a su método `hello()` y deja el loader vivo con una referencia fuerte, para que la memoria del dex siga ahí):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario dexmem
```

- En logcat (`adb logcat -s fixture:I`) verás `dexmem listo DEXDUMP_MARKER_7f3a91 size=N`: es la señal de que el payload ya está cargado.

## Paso 1 — Lanzar la app y disparar el escenario
Primero dejamos la app corriendo bajo el inspector y después lanzamos el escenario.

Le pedimos a Claude:
> «Lanza com.lordmacu.fixture con traza.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Respuesta (recortada):
```json
{"pkg": "com.lordmacu.fixture", "trace": true, "started": true, "state": "starting"}
```
Con la sesión arriba, ejecuta el `am start` de arriba y espera a ver el marcador en logcat.

## Paso 2 — Confirmar con las clases cargadas
Antes de volcar nada, comprobamos que el código "escondido" está vivo. Buscamos la clase del payload por nombre.

Le pedimos a Claude:
> «¿Hay alguna clase cargada con "payload" en el nombre?»

Por debajo, Claude llama:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"payload"}
```

Respuesta (recortada):
```json
{
  "sessionId": 101,
  "total": 1,
  "classes": [
    {"class": "Lcom/lordmacu/payload/Marker;", "super": "Ljava/lang/Object;", "interfaces": [], "methods": []}
  ]
}
```
Vemos `com.lordmacu.payload.Marker` (con `methods` vacío: `inspector_classes` lista nombres, no cuerpos). Esa clase **no está en el APK**: viene del dex en memoria. En una app empacada, este contraste (clases vivas que no salen en el APK) es la prueba de que hay código descifrado en runtime.

## Paso 3 — Listar los dex en memoria
Ahora preguntamos al inspector qué dex hay en memoria, sin bajar nada todavía.

Le pedimos a Claude:
> «Lista los dex que hay en la memoria de com.lordmacu.fixture, sin descargarlos.»

Por debajo, Claude llama:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","list":true}
```

Respuesta (recortada):
```json
{
  "files": [
    {"address": "0x22804e4", "size": 792, "version": 38, "checksumOk": true, "region": "[anon:dalvik-main space (region space)]"},
    {"address": "0x22824f4", "size": 792, "version": 38, "checksumOk": true, "region": "[anon:dalvik-main space (region space)]"},
    {"address": "0x732197a0", "size": 792, "version": 38, "checksumOk": true, "region": "[anon:dalvik-non moving space]"},
    "… (recortado: 5 copias en total)"
  ],
  "skipped": [],
  "truncated": false
}
```
Cada entrada trae dirección, tamaño, versión del formato dex, región de memoria y si el checksum cuadra (`checksumOk`). Busca los del tamaño que logcat anunció en `size=` (aquí 792): es el payload. Salen **5 copias** idénticas (el mismo `sha256`) porque el `ByteBuffer` y las estructuras del loader guardan cada uno la suya; con una basta. Los dex de `/system`, `/apex` o del propio APK no salen salvo que pidas `all`: son duplicados del disco.

## Paso 4 — Volcarlo al PC
Con el candidato claro, bajamos los dex a una carpeta del PC (relativa al directorio donde corre el MCP, sin `..`).

Le pedimos a Claude:
> «Baja los dex de com.lordmacu.fixture a la carpeta dex-out.»

Por debajo, Claude llama:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","outDir":"dex-out"}
```

Respuesta (recortada):
```json
{
  "files": [
    {"path": "C:\\dev\\app-inspector\\dex-out\\dex-22804e4.dex", "address": "0x22804e4", "size": 792, "version": 38, "checksumOk": true,
     "sha256": "2ada099d3eee301ad4fc512d3e0a1d5b025ec5ce024f70343deba9f6dabdbf8b", "region": "[anon:dalvik-main space (region space)]"},
    "… (recortado: 5 archivos, todos con el mismo sha256)"
  ],
  "skipped": [],
  "truncated": false
}
```
La respuesta trae `files` (cada uno con `path`, `address`, `size`, `version`, `checksumOk`, `sha256`, `region`), `skipped` y `truncated`, sin los bytes. Los archivos se llaman `dex-<dirección>.dex` (aquí cinco, con el mismo `sha256`). Si repites la llamada no pisa nada: los existentes van a `skipped`.

## Paso 5 — Acotar por rango y paginar
En un proceso grande el escaneo tarda y puede cortarse (`truncated: true`). Con `from`/`to` (dirección final exclusiva) lo partimos en tramos. Los límites son ejemplo: usa los rangos de `address` que viste en el listado.

Le pedimos a Claude:
> «Lista solo los dex entre 0x70000000 y 0x80000000.»

Por debajo, Claude llama:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","list":true,"from":"0x70000000","to":"0x80000000"}
```

Respuesta (recortada):
```json
{
  "files": [
    {"address": "0x732197a0", "size": 792, "version": 38, "checksumOk": true, "region": "[anon:dalvik-non moving space]"}
  ],
  "skipped": [],
  "truncated": false
}
```
Aquí solo cae una de las cinco copias (`0x732197a0`); si viniera vacía, mueve la ventana según las direcciones del Paso 3.

## Paso 6 — Abrirlo con jadx (y arreglar el checksum si hace falta)
Abre el `.dex` bajado con jadx, o pasalo por `inspector_decompile` (baksmali → smali resuelto que nunca crashea; o jadx → Java), que trae baksmali bundleado en el APK (nada que instalar). En el fixture el payload es un dex limpio y abre directo. En un packer real, a veces no:

- **Checksum inconsistente.** El dex en memoria puede traer el `checksum` (adler32) o la firma `sha1` del header sin cuadrar, porque el packer los toca o los deja a medias. `checksumOk: false` en la respuesta es la pista. jadx se queja del header; la solución es recalcular en este orden: primero la firma sha1 (bytes 12-31) sobre todo lo que va desde el byte 32 hasta el final, y después el adler32 (bytes 8-11) sobre todo lo que va desde el byte 12 hasta el final, que ya incluye la sha1 nueva.
- **Blob multidex.** A veces el volcado es un trozo grande con varios dex pegados y un header que no concuerda con el tamaño (por ejemplo `class_defs_size` minúsculo en 17 MB). Se buscan todas las apariciones de la magia `dex\n035` (o `038`/`039`) dentro del archivo, se elige el dex que contiene las clases que te interesan y se recorta desde su offset hasta `file_size` de su propio header. Después se recalcula el checksum como arriba.

Un script corto de Python con `zlib.adler32` y `hashlib.sha1` basta para ambas cosas.

## Paso 7 — El caso gemelo: la `.so` descifrada
Los packers también cifran las librerías nativas, y el truco es el mismo: volcar de memoria. Aquí ni `dd` ni `/proc/<pid>/mem` sirven: en el `.text` anónimo que el packer descifra en sitio devuelven **ceros**. La ruta de lectura del inspector sí llega a esos bytes.

Le pedimos a Claude:
> «Dame el pid y los módulos de com.lordmacu.fixture.»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Respuesta (recortada):
```json
{"processes": [{"pid": 31030, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}]}
```
Con el `pid` y la base y tamaño del módulo (de `inspector_modules` con `pid`), el volcado sería, con valores de ejemplo de una app real:

```text
inspector_native_dump {"pkg":"com.example.app","pid":12345,"address":"0x7b1864c000","length":22650000,"out":"libpacked-descifrada.bin"}
```

Ese `.bin` es lo que se abre en Ghidra. La app de prueba no empaqueta ninguna `.so`, así que esta llamada la dejamos como descripción, sin ejecutarla.

## La técnica (en general)
**El problema.** Un packer (cifrador de dex/`.so`) deja en disco un cascarón: el APK se instala y jadx no ve el código real. Pero la CPU solo ejecuta código en claro, así que **en algún momento el packer lo descifra en memoria**. Disco cifrado, memoria descifrada: ahí está la ventana.

**Cómo reconocer un packer.**
- jadx muestra pocas clases, casi todas de un stub (`Application` raro, `attachBaseContext`, métodos `native`).
- El dex del APK pesa muy poco frente al tamaño del APK, o hay blobs grandes en `assets`/`lib` sin formato reconocible.
- Aparecen `.so` con nombres del packer y la app carga `DexClassLoader`/`InMemoryDexClassLoader`.
- `inspector_classes` con `nameContains`/`all` y `inApp` muestra clases vivas que **no** están en el APK.
- El proceso suele traer anti-tamper: lanzar con cuidado (mira [anti-tamper-late](anti-tamper-late.md)).

**Qué recuperar y con qué.**
1. El dex descifrado: `inspector_dex_dump` (lee la memoria del proceso, incluidas regiones anónimas) y jadx. Vuelca cuando el código ya se ejecutó: el packer lo descifra al arrancar o bajo demanda, y algunos lo vuelven a cifrar. Si no aparece, provoca la funcionalidad y vuelve a listar. Con la app **lanzada con traza**, el inspector además captura una copia del dex en el **instante en que se carga** por `InMemoryDexClassLoader` (hook `dex.load`): así lo rescatas aunque el packer libere el `ByteBuffer` o le borre la cabecera justo después de definir las clases, porque la copia retenida conserva los bytes originales.
2. La `.so` descifrada: `inspector_modules` para base y tamaño, `inspector_native_dump` para volcar.
3. Con el código en claro, el resto del método es el habitual: buscar la cripto con [cripto-en-memoria](cripto-en-memoria.md) y [memoria nativa](../mcp/memoria-nativa.md).

**Trampas reales.** Checksum/firma del header malos (se recalculan), blobs multidex con header incoherente (se recortan), y regiones donde `dd` o `/proc/pid/mem` dan ceros: no lo intentes por ahí, usa la ruta del inspector.

## Qué aprendimos
- Un APK empacado se lee en la memoria de la app, no en disco.
- `inspector_dex_dump {list:true}` es barato: úsalo primero para ver candidatos por tamaño y versión.
- `checksumOk: false` o un header incoherente no significan que el volcado esté mal: significan que hay que recalcular antes de jadx.
- Las regiones que el packer descifra en sitio devuelven ceros por `/proc/pid/mem`; la ruta del inspector las lee.

## Consejos
- Lista primero, baja después: `list: true` no escribe nada y te deja elegir.
- Ajusta el momento: volcar demasiado pronto (antes del descifrado) da solo el cascarón.
- Acota con `from`/`to` en procesos grandes: el escaneo corta a 512 MiB / 15 s por página.
- Topes por llamada: 64 dex y 256 MiB. `truncated: true` pide partir el rango.
- Trata el dex volcado como sensible: puede contener claves, URLs y tokens.
- Si el nombre de las clases sale ofuscado en jadx, sigue con [clase-ofuscada](clase-ofuscada.md).

## Errores típicos
- `inspector_dex_dump necesita outDir (o list:true)` → llamaste sin destino → añade `outDir` o `list: true`.
- Un archivo sale en `skipped` con `reason: exists` → ya lo habías bajado → bórralo o cambia `outDir`.
- `skipped` con `changed: true` → la memoria cambió entre el escaneo y la lectura (el archivo se borra) → repite la llamada.
- No aparece ningún dex nuevo → el packer aún no descifró, o el dex es `cdex` (se informa pero no se baja) → provoca la funcionalidad y vuelve a listar.
- jadx falla con el header → checksum/sha1 o `file_size` incoherentes → recalcula o recorta (Paso 6).

## Siguiente paso
- [Localizar criptografía en memoria nativa](cripto-en-memoria.md)
- [Clase ofuscada](clase-ofuscada.md)
- Referencia: [heap-java](../mcp/heap-java.md) · [memoria-nativa](../mcp/memoria-nativa.md)

<!-- VERIFICAR:
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario dexmem
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario dexmem
(esperar 'dexmem listo DEXDUMP_MARKER_7f3a91' en: adb logcat -d -s fixture:I)
inspector tool inspector_classes '{"pkg":"com.lordmacu.fixture","nameContains":"payload"}'
inspector tool inspector_dex_dump '{"pkg":"com.lordmacu.fixture","list":true}'
inspector tool inspector_dex_dump '{"pkg":"com.lordmacu.fixture","outDir":"dex-out"}'
inspector tool inspector_dex_dump '{"pkg":"com.lordmacu.fixture","list":true,"from":"0x70000000","to":"0x80000000"}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
-->
