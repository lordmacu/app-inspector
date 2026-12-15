# From a .dex to readable smali/Java (inspector_decompile)

<small>Level: Intermediate · ⏱ ~3 min · Tools: `inspector_dex_dump`, `inspector_class_dump`, `inspector_decompile`</small>

You already pulled a `.dex` from the app's memory (with `inspector_dex_dump` or `inspector_class_dump format:dex`), but you want to **read it with resolved names**, not bytecode with raw indices. `inspector_decompile` runs a decompiler over that `.dex` **on the PC** and gives you readable code: `baksmali` (smali, resolves everything, never crashes) or `jadx` (Java, best-effort). And nothing to install: baksmali ships inside the inspector APK and the CLI extracts it on first use.

## What we'll use
- `inspector_dex_dump` — downloads the decrypted dex from memory to the PC ([reference](../mcp/heap-java.md)).
- `inspector_class_dump` — downloads a single class (`format:dex` on emulator) ([reference](../mcp/heap-java.md)).
- `inspector_decompile` — runs `baksmali`/`jadx` over the `.dex` and writes resolved smali/Java ([reference](../mcp/heap-java.md)).

## Preparation
- App **enabled** and a `.dex` already downloaded to the PC (if you don't have one, see [pull the dex from memory](dex-de-memoria.md)).
- **Nothing to install for baksmali:** the fat-jar ships bundled in the inspector APK and is auto-extracted to `~/.inspector/tools/` on first use (via adb). jadx you install separately if you want it.

## Step 1 — Have the `.dex`
If you don't have it yet, pull it from memory:

```text
inspector_dex_dump {"pkg":"com.example.app","outDir":"dumps"}
```

It lands in `dumps/dex-<address>.dex`.

## Step 2 — baksmali → resolved smali
Ask Claude:
> "Decompile dumps/dex-22804e4.dex to smali."

```text
inspector_decompile {"dex":"dumps/dex-22804e4.dex","outDir":"dumps/smali"}
```

Returns `{outDir, tool:"baksmali", ok, files}`. Under `dumps/smali/...` you open the `.smali` with **resolved names, strings and invokes** (e.g. `const-string v0, "..."`), unlike the raw-index bytecode of `class_dump`'s `listing`.

## Step 3 — jadx → Java (optional, best-effort)
```text
inspector_decompile {"dex":"dumps/dex-22804e4.dex","outDir":"dumps/java","tool":"jadx"}
```

jadx reconstructs Java (more readable) but can fail or hang on heavy obfuscation; that's why **baksmali/smali is the primary**. jadx is not bundled: install it and put it on PATH (or `INSPECTOR_JADX`).

## The technique (in general)
The `.dex` carries its *constant pool* (strings, type/method/field ids). `baksmali` uses it to resolve every operand to its name → full smali, and **never crashes** (it's a disassembler, not a decompiler). `jadx` goes further (reconstructs Java) at the cost of robustness. Since baksmali's fat-jar ships inside the inspector APK (built from source) and the CLI extracts it from the installed app, decompiling is **self-contained**: it works offline as soon as you install the inspector, with nothing to download or build at runtime.

## What we learned
- `inspector_decompile` turns a downloaded `.dex` into **resolved** smali/Java, all on the PC.
- `baksmali` (smali, bundled, never crashes) is the primary; `jadx` (Java, best-effort, separate) the optional.
- It's the "step 2" of `dex_dump`/`class_dump`: from bytes to readable code.

## Tips
- Start with baksmali: resolved smali always comes out.
- For ONE obfuscated class on physical: `class_dump format:listing` gives the shape instantly; for resolved names, `dex_dump` of the dex + `decompile`.
- The `.dex` and the smali can carry secrets (keys, URLs): treat the output as sensitive.

## Common errors
- "no encontré baksmali" → no device to auto-extract from and no jar in env/PATH → connect the device (so it's pulled from the APK) or point `INSPECTOR_BAKSMALI` at a fat-jar.
- jadx fails or hangs → heavy obfuscation → use baksmali (smali).
- `... is not an existing .dex` → check the relative path of the `.dex` (no `..`).

## Next step
- [Pull the decrypted dex from memory](dex-de-memoria.md)
- [Dump one live class](volcar-clase.md)
- Reference: [heap-java](../mcp/heap-java.md)
