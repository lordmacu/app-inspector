# Native network: where to start

This guide is the compass for when `inspector_network` comes back empty even though the app clearly talks to a server. The normal network hooks look at the Java classes of Conscrypt (`SSLOutputStream.write` / `SSLInputStream.read`); if TLS happens in native code, it does not go through there and the traffic stays as «cifrado / no visible» (encrypted / not visible). Here you decide which route to use depending on where the encryption lives.

## Starting point

1. Enable the app and launch it with a session (`inspector_launch`). Use the app for a while.
2. Call `inspector_network`. If it comes back empty or almost empty despite there being traffic, follow this guide.
3. Look at which native libraries it loads: `inspector_modules {pkg}`.

!!! warning "Golden rule: no trace"
    When capturing native TLS, launch **without `trace`**. Heavy tracing saturates the hook ring (256 KiB) and drops fragments of the response (half a connection is left, `status:0`). Without trace, drops are close to 0.

## The decision tree

```text
inspector_network vacío, hay tráfico
└─ inspector_modules
   ├─ libssl/libcrypto de /apex/com.android.conscrypt o /system, libcronet*  → A: nativeTls
   ├─ .so propia grande, no exporta SSL_read/SSL_write                      → B: --memcap
   └─ .so de Go (libgojni, lib*_go.so) / nombres de función Go al enganchar → C: Go
```

### A. System BoringSSL: `nativeTls`

**Signal:** the app uses `libcronet*.so`, the NDK HTTP client, or okhttp over native Conscrypt. TLS is done by the `libssl.so` of the apex or `/system`, and `inspector_modules` lists it with that path.

**How it works:** the agent hooks `SSL_read` and `SSL_write` of that `libssl` with an inline hook. The cleartext comes out as `tls.native.write` / `tls.native.read` events, which enter the same pipeline as the Java hooks: `inspector_network` reassembles HTTP/2, HPACK and gzip.

**How to turn it on:**

```json
{ "pkg": "com.example.app", "nativeTls": true }
```

(a call to `inspector_launch`; without `trace`). Then read with `inspector_network`.

- Step-by-step recipe: [Native TLS capture](../recetas/captura-tls-nativo.md).
- Tool reference: [Network](../mcp/red.md).

!!! note "The agent retries"
    Native capture does not depend on method tracing. The agent retries hooking on every library load and every 30 s, so it does not matter if the app loads its BoringSSL/Cronet late (on pressing Play, when navigating).

### B. The app's own stripped BoringSSL in its `.so`: `--memcap`

**Signal:** the app does not use the system `libssl`. It encrypts inside its own `.so` with a static BoringSSL that does not export `SSL_read` / `SSL_write` (embedded Cronet, proprietary SDKs). The symbol hook from A finds nothing. Strong signal: `inspector_modules` shows a large `.so` of its own and `inspector_network` is still empty even though the app uses HTTPS.

**How it works:** that library still moves the cleartext with libc's `memcpy` / `memmove`. `--memcap <module>` rewrites those entries via the GOT, scoped to that module, and emits buffers that look like cleartext HTTP or JSON as events of category `memcap`. They do not go to `inspector_network`: they are fragments with no connection identity.

**How to turn it on** (CLI only for now; the MCP's `inspector_launch` does not yet expose `--memcap`):

```bash
tools/ctl.ps1 app-launch com.example.app --native-tls --memcap libejemplo.so
```

**How to read:** `events <pkg> live --category memcap` for the cleartext buffers, `find-value` to see where a value came out, and `inspector_export_postman {source:"memcap"}` to pair request and response.

- Full manual: [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).
- Recipe: [Crypto in memory](../recetas/cripto-en-memoria.md).

### C. Go / gomobile

**Signal:** `inspector_modules` shows a large Go `.so` (`libgojni.so`, `lib*_go.so`) and, when hooking an address in it, the "where" comes out as a Go function name (`crypto/tls.(*Conn).Read`, `main.*`). The inspector resolves those names through the module's `.gopclntab` even if the `.symtab` is stripped.

**Why it is different:** Go ships its own `crypto/tls` in pure Go. There is no `SSL_read` / `SSL_write` to hook, so `nativeTls` (A) does not apply. From easiest to most laborious:

1. **memcap** on the Go `.so`, if the runtime moves the cleartext with libc's `memcpy` / `memmove`. This is the first thing worth trying.
2. **Hook the Go I/O function by name** (`crypto/tls.(*Conn).Read` / `Write`, or the app's own one that builds the request) with `native_find` and `native_hook` / `native_hwbp`. Go does not use the C ABI: use `--hw` and `--stack` to locate the buffer and the caller.
3. **Crypto by instruction pattern:** if you are after the signature and not the stream, a pattern hook (`insn:"sha256"`) locates `crypto/sha256.block` by its ARMv8 instructions even when there is no symbol.

!!! warning "Honest status"
    The inspector resolves Go names and locates its crypto by pattern, but it does not have a one-button "capture Go TLS" like A.

- Recipe: [When the network goes through Go](../recetas/red-por-go.md).

## Decision table: symptom → route

| What you see | Route | How |
|---|---|---|
| `libssl.so` from `/apex` or `/system`, `libcronet*` | A: inline hook of `SSL_read/write` | `inspector_launch {nativeTls:true}` |
| Large `.so` of its own, empty network, does not export `SSL_*` | B: memcap via `memcpy` | `--native-tls --memcap <lib.so>` (CLI) |
| Go function names when hooking; `libgojni` / `*_go.so` | C: memcap, or hook the Go function by name | `--memcap <lib.so>` / `native_hook` |
| You launched with `nativeTls` and nothing hooks, network still empty | Probably B | Add `--memcap` |

## How to diagnose which one it is

1. **`inspector_modules`**: is it the apex or system `libssl`/`libcrypto` (A)? A large `.so` of its own (B)? A Go `.so` (C)?
2. **A/B cross-check:** launch with `nativeTls`. If logcat (tag `inspector`) says `nativetls: SSL_read enganchado en …` (SSL_read hooked at …), A worked. If nothing hooks and the network is still empty, move on to B.
3. **Go cross-check:** hook any address of the suspect `.so`; if the "where" comes out as a Go function, it is C.
4. **Counters:** `nativetls: claros emitidos=N descartados=M` (cleartexts emitted=N dropped=M). With a high `descartados`, remove the trace.

## Limits

- **A:** only the first resolved copy of each symbol; it does not hook `SSL_read_ex`, `SSL_peek` or BIO. A Conscrypt packaged with static BoringSSL is not seen by A and comes out through Java `tls.*` events.
- **B:** `--memcap` is CLI only; child processes need the child to load the lib and be hooked. The ring drops under a flood.
- **C:** no one-button Go TLS capture; Go's ABI complicates dumping the buffer.
- **Stealth:** A patches the `.text` of the system `libssl` (per process); B only rewrites the GOT of the app's module.
- **Physical phone:** permissive SELinux so the Inspector can consume the session.

## Related

- [Network (MCP)](../mcp/red.md) · [Native hooks](../mcp/hooks-nativos.md)
- [Native TLS capture](../recetas/captura-tls-nativo.md) · [Crypto in memory](../recetas/cripto-en-memoria.md) · [When the network goes through Go](../recetas/red-por-go.md)
- [Native TLS capture (manual)](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md) · [Native network BoringSSL/Go (manual)](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md)
