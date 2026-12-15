# Pulling the decrypted dex out of memory (packed apps)

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_dex_dump`, `inspector_classes`, `inspector_modules`, `inspector_native_dump`</small>

Today we'll attack the wall of packed apps: you open the APK in jadx and see an empty shell, because the real code is encrypted on disk and the packer only decrypts it when the app starts. The way out is to let the app do the dirty work and dump the **already decrypted** dex from its memory, ready to open with jadx.

The test app doesn't ship a commercial packer, but its `dexmem` scenario does the same thing as one: it stores a dex in a `ByteBuffer` and loads it with `InMemoryDexClassLoader`, so that code never exists as an installed `.dex` file. It's the reproducible example; the method works just the same with a real packer.

## What we'll use
- `inspector_dex_dump` — searches for dex files in the app's memory (anonymous ones and those from `InMemoryDexClassLoader` included), lists them or downloads them to the PC ([reference](../mcp/heap-java.md)).
- `inspector_classes` — lists loaded classes without downloading anything, to confirm what's alive ([reference](../mcp/heap-java.md)).
- `inspector_modules` and `inspector_native_dump` — for the twin case: dumping a `.so` decrypted in place ([reference](../mcp/memoria-nativa.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and **enabled** in App Inspector. `inspector_dex_dump` doesn't ask for "Allow call" or "Allow intervene".
- Trigger the scenario (it loads the payload into memory, calls its `hello()` method and keeps the loader alive with a strong reference, so the dex's memory stays there):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario dexmem
```

- In logcat (`adb logcat -s fixture:I`) you'll see `dexmem listo DEXDUMP_MARKER_7f3a91 size=N`: that's the signal that the payload is already loaded.

## Step 1 — Launch the app and trigger the scenario
First we leave the app running under the inspector and then launch the scenario.

We ask Claude:
> "Launch com.lordmacu.fixture with trace."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Response (trimmed):
```json
{"pkg": "com.lordmacu.fixture", "trace": true, "started": true, "state": "starting"}
```
With the session up, run the `am start` above and wait to see the marker in logcat.

## Step 2 — Confirm with the loaded classes
Before dumping anything, we check that the "hidden" code is alive. We look for the payload class by name.

We ask Claude:
> "Is there any loaded class with 'payload' in its name?"

Under the hood, Claude calls:
```text
inspector_classes {"pkg":"com.lordmacu.fixture","nameContains":"payload"}
```

Response (trimmed):
```json
{
  "sessionId": 101,
  "total": 1,
  "classes": [
    {"class": "Lcom/lordmacu/payload/Marker;", "super": "Ljava/lang/Object;", "interfaces": [], "methods": []}
  ]
}
```
We see `com.lordmacu.payload.Marker` (with `methods` empty: `inspector_classes` lists names, not bodies). That class **is not in the APK**: it comes from the in-memory dex. In a packed app, this contrast (live classes that don't appear in the APK) is proof that there's code decrypted at runtime.

## Step 3 — List the dex files in memory
Now we ask the inspector which dex files are in memory, without downloading anything yet.

We ask Claude:
> "List the dex files in com.lordmacu.fixture's memory, without downloading them."

Under the hood, Claude calls:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","list":true}
```

Response (trimmed):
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
Each entry carries the address, size, dex format version, memory region and whether the checksum matches (`checksumOk`). Look for the ones with the size logcat announced in `size=` (here 792): that's the payload. There are **5 identical copies** (the same `sha256`) because the `ByteBuffer` and the loader's structures each keep their own; one is enough. The dex files from `/system`, `/apex` or the APK itself don't show up unless you ask for `all`: they're duplicates of what's on disk.

## Step 4 — Dump it to the PC
With the candidate clear, we download the dex files to a folder on the PC (relative to the directory where the MCP runs, without `..`).

We ask Claude:
> "Download com.lordmacu.fixture's dex files to the dex-out folder."

Under the hood, Claude calls:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","outDir":"dex-out"}
```

Response (trimmed):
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
The response carries `files` (each with `path`, `address`, `size`, `version`, `checksumOk`, `sha256`, `region`), `skipped` and `truncated`, without the bytes. The files are named `dex-<address>.dex` (here five, with the same `sha256`). If you repeat the call it doesn't overwrite anything: existing ones go to `skipped`.

## Step 5 — Narrow by range and paginate
In a large process the scan takes a while and can be cut short (`truncated: true`). With `from`/`to` (end address exclusive) we split it into chunks. The limits are an example: use the `address` ranges you saw in the listing.

We ask Claude:
> "List only the dex files between 0x70000000 and 0x80000000."

Under the hood, Claude calls:
```text
inspector_dex_dump {"pkg":"com.lordmacu.fixture","list":true,"from":"0x70000000","to":"0x80000000"}
```

Response (trimmed):
```json
{
  "files": [
    {"address": "0x732197a0", "size": 792, "version": 38, "checksumOk": true, "region": "[anon:dalvik-non moving space]"}
  ],
  "skipped": [],
  "truncated": false
}
```
Here only one of the five copies falls in range (`0x732197a0`); if it came back empty, move the window according to the addresses from Step 3.

## Step 6 — Open it with jadx (and fix the checksum if needed)
Open the downloaded `.dex` with jadx, or run it through `inspector_decompile` (baksmali → resolved smali that never crashes; or jadx → Java), which ships baksmali bundled in the APK (nothing to install). In the fixture the payload is a clean dex and opens right away. In a real packer, sometimes it doesn't:

- **Inconsistent checksum.** The in-memory dex may have the header's `checksum` (adler32) or `sha1` signature not matching, because the packer touches them or leaves them half done. `checksumOk: false` in the response is the clue. jadx complains about the header; the fix is to recompute in this order: first the sha1 signature (bytes 12-31) over everything from byte 32 to the end, and then the adler32 (bytes 8-11) over everything from byte 12 to the end, which already includes the new sha1.
- **Multidex blob.** Sometimes the dump is a big chunk with several dex files glued together and a header that doesn't match the size (for example a tiny `class_defs_size` in 17 MB). You search for all occurrences of the `dex\n035` magic (or `038`/`039`) inside the file, pick the dex that contains the classes you care about and cut it from its offset to the `file_size` of its own header. Then recompute the checksum as above.

A short Python script with `zlib.adler32` and `hashlib.sha1` is enough for both.

## Step 7 — The twin case: the decrypted `.so`
Packers also encrypt native libraries, and the trick is the same: dump from memory. Here neither `dd` nor `/proc/<pid>/mem` work: on the anonymous `.text` that the packer decrypts in place they return **zeros**. The inspector's read path does reach those bytes.

We ask Claude:
> "Give me the pid and the modules of com.lordmacu.fixture."

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Response (trimmed):
```json
{"processes": [{"pid": 31030, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}]}
```
With the `pid` and the module's base and size (from `inspector_modules` with `pid`), the dump would be, with example values from a real app:

```text
inspector_native_dump {"pkg":"com.example.app","pid":12345,"address":"0x7b1864c000","length":22650000,"out":"libpacked-descifrada.bin"}
```

That `.bin` is what you open in Ghidra. The test app doesn't pack any `.so`, so we leave this call as a description, without running it.

## The technique (in general)
**The problem.** A packer (a dex/`.so` encryptor) leaves a shell on disk: the APK installs and jadx doesn't see the real code. But the CPU only executes clear code, so **at some point the packer decrypts it in memory**. Encrypted disk, decrypted memory: that's the window.

**How to recognize a packer.**
- jadx shows few classes, almost all from a stub (a strange `Application`, `attachBaseContext`, `native` methods).
- The APK's dex weighs very little compared to the APK's size, or there are big blobs in `assets`/`lib` with no recognizable format.
- `.so` files with the packer's names show up and the app loads `DexClassLoader`/`InMemoryDexClassLoader`.
- `inspector_classes` with `nameContains`/`all` and `inApp` shows live classes that are **not** in the APK.
- The process usually carries anti-tamper: launch carefully (see [anti-tamper-late](anti-tamper-late.md)).

**What to recover and with what.**
1. The decrypted dex: `inspector_dex_dump` (it reads the process memory, anonymous regions included) and jadx. Dump once the code has already run: the packer decrypts it at startup or on demand, and some re-encrypt it. If it doesn't show up, trigger the functionality and list again. With the app **launched with trace**, the inspector also captures a copy of the dex at the **moment it is loaded** by `InMemoryDexClassLoader` (the `dex.load` hook): that way you recover it even if the packer frees the `ByteBuffer` or wipes its header right after defining the classes, because the retained copy keeps the original bytes.
2. The decrypted `.so`: `inspector_modules` for base and size, `inspector_native_dump` to dump.
3. With the code in the clear, the rest of the method is the usual one: look for the crypto with [cripto-en-memoria](cripto-en-memoria.md) and [native memory](../mcp/memoria-nativa.md).

**Real traps.** Bad header checksum/signature (recompute them), multidex blobs with an inconsistent header (cut them), and regions where `dd` or `/proc/pid/mem` give zeros: don't try that way, use the inspector's path.

## What we learned
- A packed APK is read in the app's memory, not on disk.
- `inspector_dex_dump {list:true}` is cheap: use it first to see candidates by size and version.
- `checksumOk: false` or an inconsistent header doesn't mean the dump is wrong: it means you have to recompute before jadx.
- The regions the packer decrypts in place return zeros through `/proc/pid/mem`; the inspector's path reads them.

## Tips
- List first, download after: `list: true` writes nothing and lets you choose.
- Mind the timing: dumping too early (before decryption) gives only the shell.
- Narrow with `from`/`to` in large processes: the scan cuts at 512 MiB / 15 s per page.
- Per-call caps: 64 dex and 256 MiB. `truncated: true` asks you to split the range.
- Treat the dumped dex as sensitive: it may contain keys, URLs and tokens.
- If the class names come out obfuscated in jadx, continue with [clase-ofuscada](clase-ofuscada.md).

## Common errors
- `inspector_dex_dump necesita outDir (o list:true)` → you called without a destination → add `outDir` or `list: true`.
- A file comes out in `skipped` with `reason: exists` → you had already downloaded it → delete it or change `outDir`.
- `skipped` with `changed: true` → memory changed between the scan and the read (the file is deleted) → repeat the call.
- No new dex shows up → the packer hasn't decrypted yet, or the dex is `cdex` (reported but not downloaded) → trigger the functionality and list again.
- jadx fails on the header → inconsistent checksum/sha1 or `file_size` → recompute or cut (Step 6).

## Next step
- [Locate cryptography in native memory](cripto-en-memoria.md)
- [Obfuscated class](clase-ofuscada.md)
- Reference: [heap-java](../mcp/heap-java.md) · [memoria-nativa](../mcp/memoria-nativa.md)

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
