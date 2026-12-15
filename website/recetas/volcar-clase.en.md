# Dump ONE live class (structure and bytecode)

<small>Level: Advanced · ⏱ ~5 min · Tools: `inspector_class_dump`, `inspector_classes`, `inspector_dex_dump`</small>

Sometimes you don't want the whole dex: you want **one** specific class —often obfuscated, or loaded from a dex decrypted at runtime— to read what it does without wading through everything. `inspector_class_dump` downloads it to the PC **by name**, even when it doesn't exist as a file in the APK. It has two formats, and which one works depends on **where** the app runs.

## What we'll use
- `inspector_class_dump` — downloads ONE loaded class by name; `format:"dex"` (dex representation, for jadx) or `format:"listing"` (readable text via `GetBytecodes`) ([reference](../mcp/heap-java.md)).
- `inspector_classes` — lists loaded classes without downloading anything, to confirm the class is live and its exact name ([reference](../mcp/heap-java.md)).
- `inspector_dex_dump` — downloads the whole dex (when you want resolved names on a physical phone) ([reference](../mcp/heap-java.md)).

## The two formats (and where each works)

| `format` | What it downloads | How to open it | Physical production phone? |
|---|---|---|---|
| `dex` (default) | The **DEX representation** of the class (via JVMTI `RetransformClasses`) | jadx / baksmali | **No** — needs a *debuggable* runtime; on a production ROM the attach JVMTI (`kArtTiVersion`) does not grant `can_retransform_classes` and returns a capability error |
| `listing` | A **readable `.txt`** (via JVMTI `GetBytecodes`): structure + per-method disassembled dalvik bytecode | A text editor | **Yes** — it only uses `GetBytecodes` + reflection, which are granted |

Quick rule: **on an emulator or debuggable ROM** use `format:"dex"` and open it in jadx (most readable). **On a normal physical phone** use `format:"listing"` (it's the only thing that comes out).

## Preparation
- App installed and **enabled** in App Inspector. `inspector_class_dump` is read-only: it needs neither "Allow calling" nor "Allow intervening".
- The class must be **already loaded**. If it comes from an in-memory dex or a specific screen, first make the app run that code (navigate there, or trigger the scenario that loads it).

## Step 1 — Confirm the class is live
Before dumping, check it's loaded (and get its exact name if obfuscated).

> "Is there a loaded class containing 'Marker' in its name?"

```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"Marker"}
```

## Step 2a — `format:"dex"` (emulator / debuggable)
> "Dump the class com.foo.Bar to dex-out."

```text
inspector_class_dump {"pkg":"com.foo","class":"com.foo.Bar","outDir":"dex-out"}
```
Returns `{path, total, sha256}` and saves `dex-out/Bar.dex`. Open it in jadx. On a production physical phone this responds `JVMTI does not grant retransforming classes: restart the app…` — there, use `listing` (Step 2b).

## Step 2b — `format:"listing"` (works on the physical phone)
> "Dump com.lordmacu.fixture.MainActivity as a listing to classdump-out."

```text
inspector_class_dump {"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.MainActivity","format":"listing","outDir":"classdump-out"}
```
Saves `classdump-out/MainActivity.txt`. It looks like this:

```
; note: no constant pool; indices (const-string, invoke, field...) are not resolved
class com.lordmacu.fixture.MainActivity extends android.app.Activity  [public final]
  field android.widget.TextView d  [public]
  field int e  [public static volatile]
  method a()V  [public final]
    0000: invoke-virtual         6e10 4d16 0600
    0004: if-eqz                 3800 b301
    0006: const-string           1a01 172a
    0034: return-void            0e00
```

The **header** gives you super, interfaces and modifiers; the **fields** with type; each **method** with its signature and the **dalvik bytecode** (`offset: mnemonic raw-bytes`). You see the flow (invokes, `if-*`/`goto` jumps, `monitor-enter`, `sget`…), enough to understand a method and decide where to set a breakpoint or what to call. Limit: without the *constant pool* (not granted on physical), the operands of `const-string`/`invoke-*`/`iget` come out as a **raw index**, not as the name.

## If you want resolved names or decompiled Java
The `listing` gives you the shape, not the names. To resolve them:
- **Emulator / debuggable:** `format:"dex"` + jadx already decompiles to Java with everything resolved.
- **Physical, class from an in-memory dex:** download the **whole dex** with [`inspector_dex_dump`](dex-de-memoria.md) (which rescues even freed `InMemoryDexClassLoader` dexes) and run it through `inspector_decompile` (baksmali → resolved smali; jadx → Java) — there the indices resolve to names. `inspector_decompile` ships baksmali bundled in the APK, so nothing needs installing.

## The technique (in general)
The engine only runs code ART has already loaded as a `Class`. `inspector_class_dump` leans on that: it resolves the live class by name (via the app's classloader, so it sees decrypted child dexes) and serializes it with JVMTI. On a *debuggable* runtime it can **retransform** and deliver the class's dex (names resolved when opened in jadx). On a production physical phone that permission doesn't exist, but reading per-method bytecode (`GetBytecodes`) does, which yields a readable listing of structure + instructions. The only difference is how much gets resolved: you always have the shape; the names, only with dex (emulator) or by downloading the whole dex and resolving it on the PC.

## What we learned
- `inspector_class_dump` gives **one** class by name, without downloading the whole dex.
- `format:"dex"` is the most readable but **only on a debuggable runtime** (emulator); on a production physical phone it fails due to the restricted JVMTI.
- `format:"listing"` **does work on the physical phone** (it uses `GetBytecodes`) and gives you structure + bytecode; the operands stay unresolved.
- For resolved names on physical, the path is the in-memory dex (`inspector_dex_dump`) + baksmali/jadx on the PC.

## Tips
- First `inspector_classes` to confirm the class is loaded and copy its exact name (obfuscated included).
- Pick the format by environment: emulator → `dex`; physical phone → `listing`.
- Treat the dump as sensitive: a class can carry keys, URLs or tokens.
- If you need several classes, you may be better off with the whole dex (`inspector_dex_dump`) and opening it once in jadx.

## Common errors
- `the class is not loaded` → that code hasn't run yet → navigate/trigger the part that loads it and retry.
- `ambiguous class signature` → there are several classes with that name in different classloaders → refine the name.
- `JVMTI does not grant retransforming classes` (with `format:"dex"` on physical) → use `format:"listing"`.
- `<file> already exists` → it does not overwrite files → change `outDir` or delete it.

## Next step
- [Pull the decrypted dex out of memory](dex-de-memoria.md)
- [Obfuscated class](clase-ofuscada.md)
- Reference: [heap-java](../mcp/heap-java.md)
