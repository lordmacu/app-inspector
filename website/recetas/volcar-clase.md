# Volcar UNA clase viva (estructura y bytecode)

<small>Nivel: Avanzado · ⏱ ~5 min · Herramientas: `inspector_class_dump`, `inspector_classes`, `inspector_dex_dump`</small>

A veces no querés el dex entero: querés **una** clase concreta —a menudo ofuscada, o cargada desde un dex descifrado en runtime— para leer qué hace sin navegar todo. `inspector_class_dump` la baja al PC **por nombre**, aunque no exista como archivo en el APK. Tiene dos formatos, y cuál sirve depende de **dónde** corre la app.

## Qué vamos a usar
- `inspector_class_dump` — baja UNA clase cargada por nombre; `format:"dex"` (representación dex, para jadx) o `format:"listing"` (texto legible por `GetBytecodes`) ([referencia](../mcp/heap-java.md)).
- `inspector_classes` — lista clases cargadas sin bajar nada, para confirmar que la clase está viva y su nombre exacto ([referencia](../mcp/heap-java.md)).
- `inspector_dex_dump` — baja el dex entero (cuando querés nombres resueltos en un físico) ([referencia](../mcp/heap-java.md)).

## Los dos formatos (y dónde funciona cada uno)

| `format` | Qué baja | Cómo se abre | ¿Teléfono físico de producción? |
|---|---|---|---|
| `dex` (por defecto) | La **representación DEX** de la clase (vía JVMTI `RetransformClasses`) | jadx / baksmali | **No** — exige un runtime *debuggable*; en un ROM de producción el JVMTI del attach (`kArtTiVersion`) no concede `can_retransform_classes` y responde error de capacidad |
| `listing` | Un **`.txt` legible** (vía JVMTI `GetBytecodes`): estructura + bytecode dalvik desensamblado por método | Un editor de texto | **Sí** — sólo usa `GetBytecodes` + reflexión, que sí se conceden |

Regla rápida: **en emulador o ROM debuggable** usá `format:"dex"` y abrilo en jadx (lo más legible). **En un teléfono físico normal** usá `format:"listing"` (es lo único que sale).

## Preparación
- App instalada y **habilitada** en App Inspector. `inspector_class_dump` es sólo lectura: no pide «Permitir llamar» ni «Permitir intervenir».
- La clase tiene que estar **ya cargada**. Si viene de un dex en memoria o de una pantalla concreta, primero hacé que la app ejecute ese código (navegá a esa parte, o dispará el escenario que la carga).

## Paso 1 — Confirmar que la clase está viva
Antes de volcar, comprobá que está cargada (y de paso su nombre exacto si es ofuscada).

> «¿Hay una clase cargada que contenga "Marker" en el nombre?»

```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"Marker"}
```

## Paso 2a — `format:"dex"` (emulador / debuggable)
> «Volcá la clase com.foo.Bar a dex-out.»

```text
inspector_class_dump {"pkg":"com.foo","class":"com.foo.Bar","outDir":"dex-out"}
```
Devuelve `{path, total, sha256}` y guarda `dex-out/Bar.dex`. Abrilo en jadx. En un físico de producción esto responde `JVMTI no concede retransformar clases: reinicia la app…` — ahí usá `listing` (Paso 2b).

## Paso 2b — `format:"listing"` (funciona en el físico)
> «Volcá com.lordmacu.fixture.MainActivity como listing a classdump-out.»

```text
inspector_class_dump {"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.MainActivity","format":"listing","outDir":"classdump-out"}
```
Guarda `classdump-out/MainActivity.txt`. Se ve así:

```
; nota: sin constant pool; los indices (const-string, invoke, field...) no se resuelven
class com.lordmacu.fixture.MainActivity extends android.app.Activity  [public final]
  field android.widget.TextView d  [public]
  field int e  [public static volatile]
  method a()V  [public final]
    0000: invoke-virtual         6e10 4d16 0600
    0004: if-eqz                 3800 b301
    0006: const-string           1a01 172a
    0034: return-void            0e00
```

La **cabecera** te da super, interfaces y modificadores; los **campos** con tipo; cada **método** con su firma y el **bytecode dalvik** (`offset: mnemónico bytes-crudos`). Ves el flujo (invokes, saltos `if-*`/`goto`, `monitor-enter`, `sget`…), suficiente para entender un método y decidir dónde poner un breakpoint o a qué llamar. Límite: sin *constant pool* (no se concede en físico), los operandos de `const-string`/`invoke-*`/`iget` salen como **índice crudo**, no como el nombre.

## Si querés nombres resueltos o Java decompilado
El `listing` te da la forma, no los nombres. Para resolverlos:
- **Emulador / debuggable:** `format:"dex"` + jadx ya decompila a Java con todo resuelto.
- **Físico, clase de un dex en memoria:** bajá el **dex entero** con [`inspector_dex_dump`](dex-de-memoria.md) (que rescata incluso dex de `InMemoryDexClassLoader` liberados) y pasalo por `inspector_decompile` (baksmali → smali resuelto; jadx → Java) — ahí los índices se resuelven a nombres. `inspector_decompile` trae baksmali bundleado en el APK, así que no hay que instalar nada.

## La técnica (en general)
El motor sólo ejecuta código que ART ya cargó como `Class`. `inspector_class_dump` aprovecha eso: resuelve la clase viva por nombre (vía el classloader de la app, así ve dex hijos descifrados) y la serializa con JVMTI. En un runtime *debuggable* puede **retransformar** y entregar el dex de la clase (nombres resueltos al abrir en jadx). En un físico de producción ese permiso no existe, pero **sí** el de leer bytecode por método (`GetBytecodes`), con lo que se arma un listado legible de estructura + instrucciones. La diferencia es sólo cuánto se resuelve: la forma la tenés siempre; los nombres, sólo con dex (emulador) o bajando el dex entero y resolviéndolo en la PC.

## Qué aprendimos
- `inspector_class_dump` da **una** clase por nombre, sin bajar el dex entero.
- `format:"dex"` es lo más legible pero **sólo en runtime debuggable** (emulador); en físico de producción falla por el JVMTI restringido.
- `format:"listing"` **sí funciona en el físico** (usa `GetBytecodes`) y te da estructura + bytecode; los operandos quedan sin resolver.
- Para nombres resueltos en físico, el camino es el dex en memoria (`inspector_dex_dump`) + baksmali/jadx en la PC.

## Consejos
- Primero `inspector_classes` para confirmar que la clase está cargada y copiar su nombre exacto (ofuscado incluido).
- Elegí el formato por el entorno: emulador → `dex`; teléfono físico → `listing`.
- Tratá el volcado como sensible: una clase puede traer claves, URLs o tokens.
- Si necesitás varias clases, quizás te conviene el dex entero (`inspector_dex_dump`) y abrirlo una vez en jadx.

## Errores típicos
- `la clase no está cargada` → todavía no se ejecutó ese código → navegá/dispará la parte que la carga y reintentá.
- `firma de clase ambigua` → hay varias clases con ese nombre en distintos classloaders → afiná el nombre.
- `JVMTI no concede retransformar clases` (con `format:"dex"` en físico) → usá `format:"listing"`.
- `ya existe <archivo>` → no pisa archivos → cambiá `outDir` o borralo.

## Siguiente paso
- [Sacar el dex descifrado de memoria](dex-de-memoria.md)
- [Clase ofuscada](clase-ofuscada.md)
- Referencia: [heap-java](../mcp/heap-java.md)

<!-- VERIFICAR:
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","trace":false,"wait":true}'
inspector tool inspector_class_dump '{"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.MainActivity","format":"listing","outDir":"classdump-out"}'
(el .txt classdump-out/MainActivity.txt empieza con 'class com.lordmacu.fixture.MainActivity')
-->
