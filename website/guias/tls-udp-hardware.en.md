# Capture TLS and UDP with hardware breakpoints

This guide explains the technique for getting the **plaintext** of `SSL_write`/`SSL_read` (TLS) and `sendto`/`recvfrom` (UDP) with `inspector_native_hook` and `hw:true`, without patching `.text` (invisible to an anti-tamper that checksums it), and rebuilding the flows with `reconstruct`. It complements, without repeating them:

- [Capture native TLS](../recetas/captura-tls-nativo.md): the `nativeTls` route step by step.
- [Native hooks](../mcp/hooks-nativos.md): full reference for `inspector_native_hook`.
- [Hardware breakpoints](../mcp/hwbp.md): the mechanism and its limits.
- [Native network](red-nativa.md): when you need this route instead of the Java network.

## What it does

A `hw:true` hook arms a hardware breakpoint on the function and dumps registers and buffers on entry. With that:

- **`SSL_write`** delivers the plaintext **on entry** (the buffer is already filled).
- **`SSL_read`** and **`recvfrom`** only have the plaintext **on return**: for them the `ret` token exists in `dump`.
- **`reconstruct`** post-processes the `nhook` events already recorded (it does not touch the device) and builds readable messages.

It requires *Allow intervene* for the `set` ([Permissions](permisos.md)). `reconstruct` does not.

## `dump` format

A comma-separated list, evaluated with the registers **at function entry** (arm64):

| Element | What it dumps |
|---|---|
| `x0` | The register value (for TLS, the `SSL*`; for UDP, the `fd`). |
| `x1:4096` | Up to 4096 bytes of the memory `x1` points to (size `:N` from 1 to 8192). |
| `x2` | One more register (typically the requested length). |
| `ret` | The returned value (`w0`) **on exit**, only with `hw:true`. Turns the hook into a capture-on-return. |

With `ret`, the hook uses 1 entry breakpoint (it saves the registers per thread) plus 1 for each `RET` instruction of the function. The agent locates the `RET`s heuristically; if the function has too many or cannot be delimited, the `set` is rejected with a message suggesting you hook it by `0xADDR` at its real `RET`.

Events come out with `category:"nhook"`; in an `SSL_read` you will see `ret=0x77` with the 119-byte buffer, and `ret=0xffffffff` with a zeroed buffer when the read failed (no bytes are made up).

## Recipe A: plaintext TLS

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_write", "dump": "x0,x1:4096,x2", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_read", "dump": "x0,x1:4096,ret", "hw": true }
```

1. Arm both hooks (ideally before launching; if there is no live session they are stored and applied on the next launch).
2. Launch the app and trigger the traffic.
3. Read the hits:

```json
{ "pkg": "com.example.app", "category": "nhook" }
```

4. Reconstruct:

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "tls" }
```

`reconstruct` pairs, per connection (`x0` = `SSL*`), the `SSL_write` calls (request) with the `SSL_read` calls (response) and returns `{conns:[{ssl, request, response}]}`.

If the app ships a static BoringSSL without symbols, there is no `SSL_write` to name: locate the function with `inspector_native_find` and hook by `0xADDR` (see [Native hooks](../mcp/hooks-nativos.md)).

## Recipe B: UDP with each datagram's peer

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "sendto", "dump": "x0,x1:1024,x2,x4:28", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "recvfrom", "dump": "x0,x1:1024,x4:28,ret", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "udp" }
```

- `x4:28` dumps the `sockaddr` (covers `sockaddr_in` and `sockaddr_in6`); `reconstruct` decodes it to `host:port`.
- It groups by `fd` (`x0`) and returns `{flows:[{fd, messages:[{dir, peer, len, text}]}]}`.
- bionic's `recvfrom` is a syscall stub: the `RET` heuristic treats a `BTI` instruction as the start of the next function, so `recvfrom` ends up with a single `RET` and uses only 2 breakpoints.

Notes:

- A **connected** UDP socket sends with a null `sockaddr` (`x4` = 0): there will be no `peer`. Peer decoding shines on a real P2P app with unconnected UDP.
- The tool's own telemetry also uses `sendto`; if you see many datagrams with a high `fd` whose payload is an `nhook` event, that is it, not the app.
- The P2P payload is usually encrypted: you get who, when and how much, plus the raw buffer.

## Limits and pitfalls

- **Hardware bank**: about 6 execution breakpoints per CPU and per thread. If the `set` answers that none are free, remove hooks (`action:"clear"`) or reduce the `ret`s.
- **Rate cap**: each `hw` slot allows about 5 hits per second with a burst of 16; the excess is dropped before reading memory. An `SSL_read` in a hot loop will lose events: this is expected.
- **Veneers**: if `recvfrom` in another `libc` is a trampoline (`adrp; add; br`) instead of a stub, it is cleanly rejected; hook the real `RET` by `0xADDR`.
- **Large buffers**: a call with a buffer > 8192 B saturates the dump; `reconstruct` marks it `complete:false` and never fills in gaps.
- **`ret` without `hw:true`** is rejected.
- **Cached schema**: if the MCP server was started before `algo:"tls"`/`"udp"` or the `ret` token existed, restart it so its schema exposes them.
- **When done**: `{ "pkg": "com.example.app", "action": "clear", "id": "all" }`. Hooks stay armed even if the PC disconnects.

## If the hook does not attach

- The session connection fails (`connect: Permission denied`): on some phones with a restrictive ROM, SELinux stops the Inspector app from talking to the target's socket. See [Troubleshooting](solucion-de-problemas.md) and [Physical phone](telefono-fisico.md).
- The app does not even start from the Inspector (`no-running-pid`): see [Troubleshooting](solucion-de-problemas.md).
- After rebuilding the Inspector, reinstall the APK **and restart the daemon**: it launches from the module's verified copy, not from your direct `install -r`.
