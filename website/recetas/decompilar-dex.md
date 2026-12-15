# De un .dex a smali/Java legible (inspector_decompile)

<small>Nivel: Intermedio · ⏱ ~3 min · Herramientas: `inspector_dex_dump`, `inspector_class_dump`, `inspector_decompile`</small>

Ya bajaste un `.dex` de la memoria de la app (con `inspector_dex_dump` o `inspector_class_dump format:dex`), pero querés **leerlo con nombres resueltos**, no bytecode con índices. `inspector_decompile` corre un decompilador sobre ese `.dex` **en la PC** y te deja el código legible: `baksmali` (smali, resuelve todo, no crashea) o `jadx` (Java, best-effort). Y no hay que instalar nada: baksmali viaja dentro del APK del inspector y el CLI lo saca solo la primera vez.

## Qué vamos a usar
- `inspector_dex_dump` — baja el dex descifrado de memoria al PC ([referencia](../mcp/heap-java.md)).
- `inspector_class_dump` — baja una sola clase (`format:dex` en emulador) ([referencia](../mcp/heap-java.md)).
- `inspector_decompile` — corre `baksmali`/`jadx` sobre el `.dex` y escribe smali/Java resuelto ([referencia](../mcp/heap-java.md)).

## Preparación
- App **habilitada** y un `.dex` ya bajado al PC (si no tenés uno, mirá [sacar el dex de memoria](dex-de-memoria.md)).
- **No instalás nada para baksmali:** el fat-jar viaja bundleado en el APK del inspector y se auto-extrae a `~/.inspector/tools/` la primera vez (vía adb). jadx sí hay que instalarlo aparte si lo querés.

## Paso 1 — Tener el `.dex`
Si todavía no lo tenés, bajalo de memoria:

```text
inspector_dex_dump {"pkg":"com.example.app","outDir":"dumps"}
```

Queda en `dumps/dex-<dirección>.dex`.

## Paso 2 — baksmali → smali resuelto
Le pedimos a Claude:
> «Decompilá dumps/dex-22804e4.dex a smali.»

```text
inspector_decompile {"dex":"dumps/dex-22804e4.dex","outDir":"dumps/smali"}
```

Devuelve `{outDir, tool:"baksmali", ok, files}`. En `dumps/smali/...` abrís los `.smali` con **nombres, strings e invokes resueltos** (p. ej. `const-string v0, "..."`), a diferencia del bytecode con índices crudos del `listing` de `class_dump`.

## Paso 3 — jadx → Java (opcional, best-effort)
```text
inspector_decompile {"dex":"dumps/dex-22804e4.dex","outDir":"dumps/java","tool":"jadx"}
```

jadx reconstruye Java (más legible) pero puede fallar o colgarse con ofuscación fuerte; por eso **baksmali/smali es el primario**. jadx no viene bundleado: instalalo y ponelo en PATH (o `INSPECTOR_JADX`).

## La técnica (en general)
El `.dex` trae su *constant pool* (strings, type/method/field ids). `baksmali` lo usa para resolver cada operando a su nombre → smali completo, y **nunca crashea** (es un desensamblador, no un decompilador). `jadx` va más allá (reconstruye Java) a costa de robustez. Como el fat-jar de baksmali viaja dentro del APK del inspector (construido de source) y el CLI lo extrae del app instalado, el decompile es **self-contained**: funciona offline apenas instalás el inspector, sin descargar ni compilar nada en runtime.

## Qué aprendimos
- `inspector_decompile` convierte un `.dex` bajado en smali/Java **resuelto**, todo en la PC.
- `baksmali` (smali, bundleado, no crashea) es el primario; `jadx` (Java, best-effort, aparte) el opcional.
- Es el "escalón 2" de `dex_dump`/`class_dump`: de bytes a código que se lee.

## Consejos
- Empezá por baksmali: el smali resuelto siempre sale.
- Para UNA clase ofuscada en físico: `class_dump format:listing` da la forma al instante; para nombres resueltos, `dex_dump` del dex + `decompile`.
- El `.dex` y el smali pueden traer secretos (claves, URLs): tratá la salida como sensible.

## Errores típicos
- «no encontré baksmali» → no hay dispositivo para auto-extraer ni jar en env/PATH → conectá el device (para que lo saque del APK) o apuntá `INSPECTOR_BAKSMALI` a un fat-jar.
- jadx falla o se cuelga → ofuscación fuerte → usá baksmali (smali).
- `... no es un .dex existente` → revisá la ruta relativa del `.dex` (sin `..`).

## Siguiente paso
- [Sacar el dex descifrado de memoria](dex-de-memoria.md)
- [Volcar una clase viva](volcar-clase.md)
- Referencia: [heap-java](../mcp/heap-java.md)

<!-- VERIFICAR:
inspector tool inspector_decompile '{"dex":"fixture/src/main/assets/payload.dex","outDir":"smali-check"}'
(smali-check/com/lordmacu/payload/Marker.smali contiene 'DEXDUMP_MARKER_7f3a91')
-->
