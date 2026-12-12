# Recover an HMAC key and rebuild a signature

<small>Level: Advanced · ⏱ ~25 min · Tools: `inspector_launch`, `inspector_capture`, `inspector_native_hook`, `inspector_events`, `inspector_permission`</small>

Today we solve a classic: an app signs its requests with an HMAC (an `X-Sign`, for example) and we want to reproduce that signature outside the app. Reading the obfuscated code that builds the signature is slow and brittle. It is faster to **look at the cryptographic primitive** at the moment it is used and let it hand us the key, the message and the result.

We'll do it in two ways on the test app: in Java (JCA, the easy path) and in native code (when the signature lives in a `.so` and doesn't go through Java).

## What we'll use
- [inspector_launch](../mcp/traza-y-estado.md) — relaunches the app with the `crypto` preset, which arms all JCA primitives in one go.
- [inspector_capture](../mcp/capturas.md) — `ops` action: groups each `init → update → doFinal` operation and recomputes the HMAC.
- [inspector_native_hook](../mcp/hooks-nativos.md) — hooks native SHA-256 and, with `reconstruct`, recovers message and key.
- [inspector_events](../mcp/traza-y-estado.md) — reads the raw hits (`category:"nhook"`).
- [inspector_permission](../mcp/primeros-pasos.md) — to turn on *Allow intervene* («Permitir intervenir» in the app).

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector.
- The `crypto-ops` scenario makes two HMAC-SHA256 signatures (messages `alfa-mensaje` and `beta-mensaje-largo`, on two threads at once) and one SHA-256 of `uno-dos-tres`. It is triggered with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

- For the native path (steps 4 to 6) you need **Allow intervene**: `inspector_native_hook` with `action:"set"` patches code or arms breakpoints, so without that permission it answers `isError`. `list`, `clear` and `reconstruct` don't require it. The Java path (steps 1 to 3) doesn't need it.

## Step 1 — Arm the Java crypto with the preset
Instead of guessing which class to hook, the `crypto` preset hooks `Cipher`, `Mac`, `MessageDigest` and `Signature` all at once (init, update, doFinal/digest/sign/verify) at `depth` 2. That depth is enough to reach the key inside the `SecretKeySpec` that `Mac.init` receives. We do it **before** triggering the signature, relaunching the app.

We ask Claude:
> "Relaunch the test app with the crypto preset armed."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","preset":"crypto"}
```

Response (trimmed):
```json
{
  "steps": [
    {"method": "javax.crypto.Cipher.init", "applied": "relaunch", "state": "instalada", "reason": null},
    {"method": "javax.crypto.Cipher.update", "applied": "relaunch", "state": "instalada", "reason": null},
    {"method": "javax.crypto.Cipher.doFinal", "applied": "relaunch", "state": "instalada", "reason": null},
    {"method": "javax.crypto.Mac.init", "applied": "relaunch", "state": "instalada", "reason": null},
    "… (recortado)"
  ],
  "launched": true,
  "launch": {"ready": true, "sessionId": 95, "pid": 18460}
}
```
Look at `steps`: there must be one entry for each armed method and `launched`/`launch.ready` true. With `captures` or `preset`, `wait` is `true` by default, so a live session already exists.

```bash
inspector tool launch '{"pkg":"com.lordmacu.fixture","preset":"crypto"}'
```

## Step 2 — Trigger the signature
We fire the scenario. The two threads sign at the same time: operations come out interleaved, and that is precisely why it pays to group them by instance in the next step.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

`logcat` shows `crypto-ops listo` when it finishes.

## Step 3 — Read the operations and the key
`ops` delivers one record per operation `{ id, class, algorithm, steps, input, output, key, recomputed }`. We request the operations with the bytes in base64. (Don't filter with `method`: in the real test, `method:"javax.crypto.Mac.doFinal"` left only that step, without `init` or `update`, so there is no key and no input and `recomputed` comes out `n/a`.)

We ask Claude:
> "Show me the captured HMAC operations, with the key and the bytes."

Under the hood, Claude calls:
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"ops","bytes":true,"limit":10}
```

Response (trimmed):
```json
{
  "sessionId": 95,
  "count": 3,
  "truncated": false,
  "next": 22,
  "scannedTo": 22,
  "ops": [
    {
      "id": 1,
      "endId": 8,
      "class": "javax.crypto.Mac",
      "hash": 3088559,
      "hashHex": "2f20af",
      "tid": 18631,
      "open": false,
      "algorithm": "HmacSHA256",
      "steps": [
        {"id": 1, "retId": 2, "method": "init", "sig": "(Ljava/security/Key;)V", "args": ["javax.crypto.spec.SecretKeySpec@d97c445"], "ret": null},
        {
          "id": 3,
          "retId": 4,
          "method": "update",
          "sig": "([BII)V",
          "args": [
            {"len": 12, "totalLen": 12, "truncated": false, "sha256": "0e613b1fae363b68", "head": "616c66612d6d656e73616a65", "bytes": "YWxmYS1tZW5zYWpl"},
            0,
            6
          ],
          "ret": null
        },
        {
          "id": 5,
          "retId": 6,
          "method": "update",
          "sig": "([BII)V",
          "args": [
            {"len": 12, "totalLen": 12, "truncated": false, "sha256": "0e613b1fae363b68", "head": "616c66612d6d656e73616a65", "bytes": "YWxmYS1tZW5zYWpl"},
            6,
            6
          ],
          "ret": null
        },
        {
          "id": 7,
          "retId": 8,
          "method": "doFinal",
          "sig": "()[B",
          "args": [],
          "ret": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "892719a1f81776f9", "head": "8d74cfa1e1efd1e38e5660237294a40dffc78911a3ff26c04bc67938a86dd4bf", "bytes": "jXTPoeHv0eOOVmAjcpSkDf/HiRGj/ybAS8Z5OKht1L8="}
        }
      ],
      "moreSteps": 0,
      "input": {"len": 12, "totalLen": 12, "truncated": false, "sha256": "0e613b1fae363b68", "head": "616c66612d6d656e73616a65", "bytes": "YWxmYS1tZW5zYWpl"},
      "output": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "892719a1f81776f9", "head": "8d74cfa1e1efd1e38e5660237294a40dffc78911a3ff26c04bc67938a86dd4bf", "bytes": "jXTPoeHv0eOOVmAjcpSkDf/HiRGj/ybAS8Z5OKht1L8="},
      "key": {"len": 18, "totalLen": 18, "truncated": false, "sha256": "d8b4d1a18abe2ff9", "head": "66782d636c6176652d686d61632d32303236", "bytes": "ZngtY2xhdmUtaG1hYy0yMDI2"},
      "recomputed": "match"
    },
    {
      "id": 9,
      "endId": 14,
      "class": "java.security.MessageDigest$Delegate",
      "hash": 172312057,
      "hashHex": "a4545f9",
      "tid": 18631,
      "open": false,
      "algorithm": "SHA-256",
      "steps": [
        {
          "id": 9,
          "retId": 14,
          "method": "digest",
          "sig": "([B)[B",
          "args": [
            {"len": 12, "totalLen": 12, "truncated": false, "sha256": "56bbeadc3f72a154", "head": "756e6f2d646f732d74726573", "bytes": "dW5vLWRvcy10cmVz"}
          ],
          "ret": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "7d3fe3bd4492747e", "head": "56bbeadc3f72a1545dd8ffa6a7c91c078bfa893af20c6f0b7ba352e6ae4fabaf", "bytes": "Vrvq3D9yoVRd2P+mp8kcB4v6iTryDG8Le6NS5q5Pq68="}
        },
        {
          "id": 10,
          "retId": 11,
          "method": "update",
          "sig": "([B)V",
          "nested": true,
          "args": [
            {"len": 12, "totalLen": 12, "truncated": false, "sha256": "56bbeadc3f72a154", "head": "756e6f2d646f732d74726573", "bytes": "dW5vLWRvcy10cmVz"}
          ],
          "ret": null
        },
        {
          "id": 12,
          "retId": 13,
          "method": "digest",
          "sig": "()[B",
          "nested": true,
          "args": [],
          "ret": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "7d3fe3bd4492747e", "head": "56bbeadc3f72a1545dd8ffa6a7c91c078bfa893af20c6f0b7ba352e6ae4fabaf", "bytes": "Vrvq3D9yoVRd2P+mp8kcB4v6iTryDG8Le6NS5q5Pq68="}
        }
      ],
      "moreSteps": 0,
      "input": {"len": 12, "totalLen": 12, "truncated": false, "sha256": "56bbeadc3f72a154", "head": "756e6f2d646f732d74726573", "bytes": "dW5vLWRvcy10cmVz"},
      "output": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "7d3fe3bd4492747e", "head": "56bbeadc3f72a1545dd8ffa6a7c91c078bfa893af20c6f0b7ba352e6ae4fabaf", "bytes": "Vrvq3D9yoVRd2P+mp8kcB4v6iTryDG8Le6NS5q5Pq68="},
      "recomputed": "match"
    },
    {
      "id": 15,
      "endId": 22,
      "class": "javax.crypto.Mac",
      "hash": 66348944,
      "hashHex": "3f46790",
      "tid": 18632,
      "open": false,
      "algorithm": "HmacSHA256",
      "steps": [
        {"id": 15, "retId": 16, "method": "init", "sig": "(Ljava/security/Key;)V", "args": ["javax.crypto.spec.SecretKeySpec@287308e"], "ret": null},
        {
          "id": 17,
          "retId": 18,
          "method": "update",
          "sig": "([BII)V",
          "args": [
            {"len": 18, "totalLen": 18, "truncated": false, "sha256": "dd0ff4076d3a1633", "head": "626574612d6d656e73616a652d6c6172676f", "bytes": "YmV0YS1tZW5zYWplLWxhcmdv"},
            0,
            9
          ],
          "ret": null
        },
        {
          "id": 19,
          "retId": 20,
          "method": "update",
          "sig": "([BII)V",
          "args": [
            {"len": 18, "totalLen": 18, "truncated": false, "sha256": "dd0ff4076d3a1633", "head": "626574612d6d656e73616a652d6c6172676f", "bytes": "YmV0YS1tZW5zYWplLWxhcmdv"},
            9,
            9
          ],
          "ret": null
        },
        {
          "id": 21,
          "retId": 22,
          "method": "doFinal",
          "sig": "()[B",
          "args": [],
          "ret": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "1a699e7a2b1acf18", "head": "bc1b0f3b7d1ca8c9cae389934f1c99932171c969301486568695d10142a6e387", "bytes": "vBsPO30cqMnK44mTTxyZkyFxyWkwFIZWhpXRAUKm44c="}
        }
      ],
      "moreSteps": 0,
      "input": {"len": 18, "totalLen": 18, "truncated": false, "sha256": "dd0ff4076d3a1633", "head": "626574612d6d656e73616a652d6c6172676f", "bytes": "YmV0YS1tZW5zYWplLWxhcmdv"},
      "output": {"len": 32, "totalLen": 32, "truncated": false, "sha256": "1a699e7a2b1acf18", "head": "bc1b0f3b7d1ca8c9cae389934f1c99932171c969301486568695d10142a6e387", "bytes": "vBsPO30cqMnK44mTTxyZkyFxyWkwFIZWhpXRAUKm44c="},
      "key": {"len": 18, "totalLen": 18, "truncated": false, "sha256": "d8b4d1a18abe2ff9", "head": "66782d636c6176652d686d61632d32303236", "bytes": "ZngtY2xhdmUtaG1hYy0yMDI2"},
      "recomputed": "match"
    }
  ],
  "orphans": []
}
```
What to look at:
- `algorithm` = `HmacSHA256`; there are **two** `Mac` operations (one per thread, `tid` 18631 and 18632) and one SHA-256 `MessageDigest` (`uno-dos-tres`).
- `key` carries the key (in base64; decoded it is the text `fx-clave-hmac-2026`), `input` the full message (the two halves of the two `update` calls already joined) and `output` the 32-byte signature.
- `recomputed: "match"` means the PC recomputed the HMAC-SHA256 with that key and that input and it matches the output: **the signature reconstruction is verified**. If you see `n/a`, the operation is open, truncated or the algorithm is non-standard.

With that you can already compute the signature outside the app (in any language: `HMAC-SHA256(key, message)`). The standalone SHA-256 shows up in the same list (`class: java.security.MessageDigest$Delegate`, also with `recomputed:"match"`).

```bash
inspector tool capture '{"pkg":"com.lordmacu.fixture","action":"ops","bytes":true,"limit":10}'
```

## Step 4 — When there is no Java: open the intervene door
Many apps sign in a `.so` (Go, C++) and never call `javax.crypto`. There the preset sees nothing and you have to go down to native. Permission first.

We ask Claude:
> "Turn on “Allow intervene” for the test app."

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Response (trimmed):
```json
{
  "allowed": true,
  "relaunch": true
}
```
The `intervene` door must end up on. It is noted in the intervention log. Careful: the real response carries `relaunch:true`: the permission only applies to the agent after a relaunch, so in the test we had to relaunch (`inspector_launch` with the preset again) before step 5; without that, `set` returns `no permitido: la app no tiene permiso de intervenir`.

## Step 5 — Hook SHA-256 by instruction pattern
Every HMAC-SHA256 ends up calling the SHA-256 block function. If the `.so` has no symbols, `insn:"sha256"` locates it by its ARMv8 instruction pattern (`SHA256H`/`H2`/`SU0`/`SU1`) and hooks its entry. The `dump` `x0,x1:8192,x2` dumps the state (`x0`, useful to group by context), the buffer to hash (`x1`) and its length (`x2`).

We ask Claude:
> "Hook the native SHA-256 block and dump state, buffer and length."

Under the hood, Claude calls:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcrypto.so","insn":"sha256","dump":"x0,x1:8192,x2"}
```

Response (trimmed):
```json
{
  "sessionId": 96,
  "id": 0,
  "address": "0x7ba994aac0",
  "where": "libcrypto.so+0x135ac0 sha256",
  "category": "nhook",
  "applied": "now",
  "outOfLimit": 0
}
```
A correct `set` returns `{sessionId, id, address, where, category:"nhook", applied:"now"}`. If the app wasn't alive yet it returns `applied:"relaunch"` and `id:null`: it is saved and armed on the next launch. `hw:true` (hardware breakpoint, so as not to patch `.text` in libs that watch their own integrity) is the prudent choice, but **in the real test on the Redmi with `hw:true` the hook armed (`hits:0`) and never fired** (the signing threads are born later and the breakpoint doesn't follow them); without `hw` (inline) it fired 9 times. That's why the call above goes without `hw`. In the real response, `where` is `libcrypto.so+0x135ac0 sha256` (Conscrypt's `libcrypto`, not the one in `/system`).

Now we trigger the signature again:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

And we look at the raw hits:

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook","limit":20}
```

```json
{
  "events": [
    {"seq": 114, "ts": 159309914188653, "tid": 20522, "category": "nhook", "name": "nhook#0 libcrypto.so+0x135ac0 sha256 [x0,x1:8192,x2]", "text": "\"x0=0xb400007bb50dbaf8 x1=0x7b388329d0=[504e1b555a5740531b5e5b57551b040604003636363636363636363636363636363636363636363636363636363636363636363636363636363636363636363600000000000000000000000000000000…"}
  ],
  "next": 114,
  "truncated": true
}
```
Each event carries the dumped registers and the buffer bytes (trimmed here; in the real one they are hundreds of bytes per event). One thing that is visible at a glance in the first block: it starts with `504e1b555a574053…`, which is the key `fx-clave-hmac-2026` XOR `0x36` (`f`=0x66 → 0x50, `x`=0x78 → 0x4e, `-`=0x2d → 0x1b): the HMAC `ipad`. These are loose blocks: readable, but awkward. That's what `reconstruct` is for.

## Step 6 — Rebuild message and key
`reconstruct` with `algo:"hmac-sha256"` works only on the events already recorded (it doesn't touch the device): it groups by `x0`, concatenates the blocks of each context, trims the padding while verifying the length and, with the first block (key XOR `ipad`), recovers the HMAC key.

We ask Claude:
> "Rebuild the hashed messages and the HMAC key from the hits."

Under the hood, Claude calls:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"reconstruct","algo":"hmac-sha256","session":"live"}
```

Response (trimmed):
```json
{
  "digests": [
    {"dig": "0xb400007bb50dbaf8", "messageHex": "", "messageHexTruncated": false, "messageLen": null, "rawLen": 0, "verifiedLen": false},
    {"dig": "0xb400007ba297c6f8", "messageHex": "", "messageHexTruncated": false, "messageLen": null, "rawLen": 0, "verifiedLen": false},
    {"dig": "0xb400007bb50dbbe0", "messageHex": "", "messageHexTruncated": false, "messageLen": null, "rawLen": 0, "verifiedLen": false},
    "… (recortado)"
  ]
}
```
**Not cleanly reproduced on this device.** The fixture uses Android's standard crypto (Conscrypt), whose block function is not the one `reconstruct` expects (it receives `x2` as a number of blocks and not as bytes): in the real response, each `digests[]` comes out with `messageHex:""`, `rawLen:0` and `verifiedLen:false`, and no `hmac` appears. It is `reconstruct`'s honest signal ("it never returns garbage"). In an app with its own BoringSSL/Go, with the block function called with `x1` = buffer and `x2` = length in bytes, you would see `messageHex` with the message and `hmac.keyHex` with the key below. In the meantime, the key is visible in the first dumped block (step 5) and, through Java, in step 3.
<!-- no reproducido: reconstruct hmac-sha256 sobre la Conscrypt del sistema -->
What to look at (when there is a clean result):
- `digests[]`: one `messageHex` per context, with `verifiedLen:true` if the length could be checked against the padding. `verifiedLen:false` means some stretch is missing: it **never** returns garbage, it warns you.
- `hmac.keyHex`: the key. `hmac.crosschecked` indicates whether ipad and opad agree with each other. Compare `keyHex` with the key you already saw through the Java path: they must be the same.

When finished, clear the hooks:

```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
```

```json
{
  "sessionId": 96,
  "cleared": 1
}
```

```bash
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"reconstruct","algo":"hmac-sha256","session":"live"}'
```

## The technique (in general)
**The problem.** A request comes signed (an `X-Sign`, a `signature=`, an HMAC in a header) and you want to reproduce it outside the app: in a script, in your own client. The algorithm that builds the signature is usually obfuscated, spread across several classes or hidden in a native library. Rebuilding it by reading code is the slowest route.

**The idea.** It doesn't matter how it is written: to sign, it *has* to call a primitive (HMAC, SHA-256, RSA…) with three things: a key, a message and a result. Those primitives are few and well known. Instead of reading the obfuscated algorithm, you **capture the primitive** and get the three things already resolved, plus the caller's stack (who used it).

**How to recognize when to apply it.**
- There is a fixed-length header or parameter (32 bytes in hex or base64 suggests SHA-256/HMAC-SHA256; 64 bytes, SHA-512) that changes with every request.
- If it changes with the body or the time, the message includes those things; if it is constant across requests, the HMAC is probably over a fixed value.
- You can confirm it without hooking anything: `inspector_capture` `diff` on the method that returns the signature tests hypotheses (md5/sha1/sha256/sha512 of an argument, HMAC with another argument as key). If nothing hits, the key doesn't travel in the arguments: time to capture the primitive.

**The lever, by layers.**
1. **Java (JCA).** `inspector_launch {preset:"crypto"}` + `inspector_capture` `ops`. It is the first thing to try: it doesn't require the intervene permission, brings the key inside the `init` and recomputes the result to validate it (`recomputed:"match"`). If no `Mac` or `MessageDigest` operation shows up even though the app signs, the signature doesn't go through Java.
2. **Native.** `inspector_native_hook`: with symbols (`HMAC_Init_ex` in a `libcrypto.so`) the key comes out directly in a register; without symbols (Go/gomobile, static crypto) you hook SHA-256 by `insn:"sha256"` and `reconstruct` deduces message and key from the blocks. Here *Allow intervene* is required, and `hw:true` is advisable if the lib watches its own code.

**Why it works.** The signature is a pure function of (key, message). Once you have the key and know how the message is built (you see it whole in `input`/`messageHex`), you reproduce it with three lines in any language and compare with `output` until it matches byte for byte. That is what "rebuilding the signature" means: you don't copy it, you **compute** it.

**What it doesn't do.** If the key is derived on the fly from something secret (hardware, server), the primitive hands it to you anyway at the moment of use, but that key may change per session: recapture it instead of saving it as a constant.

## What we learned
- A signature is recovered by capturing the primitive, not by reading the algorithm.
- The `crypto` preset + `ops` gives key, message and output, and validates with `recomputed`.
- If the crypto is native, `insn:"sha256"` + `reconstruct` `hmac-sha256` recovers the key from the blocks.
- Native `set` requires *Allow intervene*; `reconstruct`, `list` and `clear` don't.

## Tips
- Arm the preset **before** the action that signs; for the startup signature, `inspector_launch` already relaunches with the captures in place.
- Narrow `ops` with `method` and `limit`; if the response doesn't fit in ~24 KB, halve `limit` and continue with `after`.
- If there is a lot of noise (the app does other digests at startup), filter by output length (32 bytes = SHA-256) or by thread.
- In native, prefer an exported symbol (`HMAC_Init_ex`, `"dump":"x1:64,x2"`) if one exists: it gives you the key without reconstructing anything. `insn` is plan B.
- With `hw:true`, CPU breakpoints count (~6 for execution): don't arm more than needed and `clear` when done.
- Always validate: your hand-computed HMAC must match `output`/`recomputed:"match"` before you trust it.

## Common errors
- `isError` on native `set` → *Allow intervene* is missing → `inspector_permission {permission:"intervene", on:true}`.
- `ops` returns 0 operations → you armed the captures after the signature, or the signature isn't Java → relaunch with the preset and trigger again; if it is still empty, go down to native.
- `recomputed:"n/a"` → open operation (missing `doFinal`), truncated, or non-standard algorithm (GCM, asymmetric) → ask for `bytes:true` and verify by hand.
- `set` answers ambiguous → the pattern matches in more than `maxHits` places, or there are two modules with the same name → use a partial path in `module` (`conscrypt/lib64/libcrypto.so`) or `allModules:true`.
- `reconstruct` with `verifiedLen:false` → some stretch of blocks is missing (burst cut by `hw`, which emits at most 5 events/s) → repeat the signature or use inline if the app tolerates it.

## Next step
- Reference: [captures](../mcp/capturas.md) (preset, `ops`, `diff`) and [native hooks](../mcp/hooks-nativos.md) (`dump`, `insn`, `reconstruct`).
- Other recipes in the Recipes section: network capture and native TLS.

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","preset":"crypto"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
inspector tool capture '{"pkg":"com.lordmacu.fixture","action":"ops","bytes":true,"limit":10}'
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcrypto.so","insn":"sha256","dump":"x0,x1:8192,x2"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook","limit":20}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"reconstruct","algo":"hmac-sha256","session":"live"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
-->
