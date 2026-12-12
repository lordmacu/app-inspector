# Capturing native TLS (Cronet/BoringSSL from the system)

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_launch`, `inspector_network`, `inspector_events`</small>

Today we'll tackle a classic case: the app is clearly talking to the network, but `inspector_network` comes back empty. It almost always means the TLS is done in native code (Cronet, an NDK client) and only already-encrypted bytes pass through Java. We'll see how to ask the agent to hook `SSL_write` and `SSL_read` in the system `libssl` to recover the plaintext, and how to tell this case apart from an app with its own hidden BoringSSL (`memcap`).

## What we'll use
- `inspector_launch` — launches the app with the agent; the `nativeTls` parameter turns on the native hook ([getting started](../mcp/primeros-pasos.md)).
- `inspector_network` — lists the reassembled requests ([Network](../mcp/red.md)).
- `inspector_events` — raw events by category; with `category:"net"` we see the `tls.native.*` ones ([Trace and state](../mcp/traza-y-estado.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector. None of these tools need extra permissions.
- On a physical device, SELinux in permissive mode so the Inspector can consume the session.
- An honest caveat: the test app does not use Cronet. Its `net` scenario starts a local HTTPS server on `127.0.0.1:9443` and talks to it with OkHttp and other clients (`GET /hello` answers `{"msg":"hola-http1"}`, `POST /echo` over HTTP/2 with body `{"n":42}` and response `{"echo":42}`, a 1 MiB `GET /big`, etc.). But that TLS is done by the platform's Conscrypt, which uses the **system `libssl`**: exactly the spot where `nativeTls` hooks in. So here we don't reproduce the "empty" case; we reproduce the route that fixes it in a Cronet app, and check that the plaintext comes out through the native hook.
- It is triggered with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
```

## Step 1 — Launch with `nativeTls`, without trace
Native capture is opt-in. And it is best to launch **without** `trace`: method tracing generates so much volume that the hook buffer saturates and responses get lost (you end up with requests showing `status:0`). The lightweight mode, `nativeTls` only, is the right one.

We ask Claude:
> "Launch the test app with the inspector and capture native TLS, no trace."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","nativeTls":true,"wait":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": false,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 83,
  "pid": 2224
}
```
Check that the app is running and has a live session. `wait:true` waits until recording starts before answering.

## Step 2 — Trigger the traffic
We fire the `net` scenario with the `am start` above and wait a few seconds: it uploads and downloads 1 MiB, so it isn't instant.

## Step 3 — See the reassembled requests
The plaintext captured natively comes in through the same network channel as the Java one: the PC reassembles HTTP/2, HPACK and gzip and shows it as normal requests.

We ask Claude:
> "Show me the test app's network requests."

Under the hood, Claude calls:
```text
inspector_network {"pkg":"com.lordmacu.fixture"}
```

Response (trimmed):
```json
{
  "requests": [
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 8.3, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 72.4, "modified": false, "cut": false},
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.4, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 63.9, "modified": false, "cut": false},
    {"id": 10, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 4.9, "modified": false, "cut": false},
    {"id": 11, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 9, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 25
}
```
We expect `/hello`, `/echo` and `/big` against `127.0.0.1:9443`, with their status and timing. Each request shows up twice (client and local server, same process). Note the `id` of `/echo` (here `7`).

## Step 4 — Detail of one request
We ask for the detail by `id` to see the already-decrypted headers and bodies.

We ask Claude:
> "Give me the detail of the /echo request."

Under the hood, Claude calls:
```text
inspector_network {"pkg":"com.lordmacu.fixture","url":"/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","id":7}
```

Response (trimmed):
```json
{
  "requests": [
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.4, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 63.9, "modified": false, "cut": false}
  ],
  "next": 8
}
{
  "id": 7,
  "method": "POST",
  "url": "https://127.0.0.1:9443/echo",
  "status": 200,
  "protocol": "h2",
  "ms": 9.4,
  "modified": false,
  "request": {
    "headers": [
      {"name": ":method", "value": "POST"},
      {"name": ":path", "value": "/echo"},
      {"name": ":authority", "value": "127.0.0.1:9443"},
      {"name": ":scheme", "value": "https"},
      {"name": "content-type", "value": "application/json; charset=utf-8"},
      {"name": "content-length", "value": "8"},
      "… (recortado)"
    ],
    "body": "{\"n\":42}",
    "encoding": "utf8",
    "bodyBytes": 8,
    "truncated": false
  },
  "response": {
    "headers": [
      {"name": ":status", "value": "200"},
      {"name": "content-encoding", "value": "gzip"},
      {"name": "content-length", "value": "31"}
    ],
    "body": "{\"echo\":42}",
    "encoding": "utf8",
    "bodyBytes": 11,
    "truncated": false
  },
  "truncated": false
}
```
Here the real `id` of `/echo` is `7` (`8` is the same request seen from the local server, which lives in the same process). You should see the request body `{"n":42}` and `{"echo":42}` in the response, even though everything is encrypted on the wire.

## Step 5 — Confirm it came from the native hook
To be sure **where** the plaintext came from, we look at the raw events of the `net` category. The native hook's are named `tls.native.write` and `tls.native.read`, and their connection id is the `SSL*` pointer.

We ask Claude:
> "Show me the raw network events."

Under the hood, Claude calls:
```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"net","limit":20}
```

Response (trimmed):
```json
{
  "events": [
    {"seq": 8732, "ts": 158106972675726, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 false"},
    {"seq": 8733, "ts": 158106972686299, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[248] 16030100f3010000ef0303c3bdac9d58037e8b3ce53ed767335dea21a7d9b9ea…"},
    {"seq": 8735, "ts": 158106982311403, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 false"},
    {"seq": 8736, "ts": 158106982556716, "tid": 2505, "category": "net", "name": "tcp.read", "text": "bytes[248] 16030100f3010000ef0303c3bdac9d58037e8b3ce53ed767335dea21a7d9b9ea…"},
    {"seq": 8737, "ts": 158106983970414, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 true"},
    {"seq": 8738, "ts": 158106991326039, "tid": 2503, "category": "net", "name": "tcp.read", "text": "bytes[620] 160303007a02000076030381b91f8373ceb2ac4a7420dd0393730585bd580b1f…"},
    {"seq": 8739, "ts": 158106991641872, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 true"},
    {"seq": 8740, "ts": 158106990686768, "tid": 2505, "category": "net", "name": "tcp.write", "text": "bytes[620] 160303007a02000076030381b91f8373ceb2ac4a7420dd0393730585bd580b1f…"},
    {"seq": 8789, "ts": 158107012041664, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[64] 14030300010117030300355972b7876cba37c73996cb93018471c5a3ed2a1bd5…"},
    {"seq": 8790, "ts": 158107017845987, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 true"},
    {"seq": 8791, "ts": 158107018010153, "tid": 2503, "category": "net", "name": "tls.native.write", "text": "bytes[119] 474554202f68656c6c6f20485454502f312e310d0a486f73743a203132372e30…"},
    {"seq": 8792, "ts": 158107012957653, "tid": 2505, "category": "net", "name": "tcp.read", "text": "bytes[64] 14030300010117030300355972b7876cba37c73996cb93018471c5a3ed2a1bd5…"},
    {"seq": 8793, "ts": 158107014870310, "tid": 2505, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 42064 true"},
    {"seq": 8794, "ts": 158107058481143, "tid": 2503, "category": "net", "name": "tls.native.read", "text": "bytes[39] 485454502f312e3120323030204f4b0d0a436f6e74656e742d4c656e6774683a…"},
    {"seq": 8795, "ts": 158107050457445, "tid": 2505, "category": "net", "name": "tls.native.read", "text": "bytes[119] 474554202f68656c6c6f20485454502f312e310d0a486f73743a203132372e30…"},
    {"seq": 8798, "ts": 158107056794112, "tid": 2505, "category": "net", "name": "tls.native.write", "text": "bytes[39] 485454502f312e3120323030204f4b0d0a436f6e74656e742d4c656e6774683a…"},
    {"seq": 8799, "ts": 158107058740518, "tid": 2505, "category": "net", "name": "tls.native.write", "text": "bytes[20] 7b226d7367223a22686f6c612d6874747031227d"},
    {"seq": 8800, "ts": 158107090414685, "tid": 2503, "category": "net", "name": "tls.native.read", "text": "bytes[20] 7b226d7367223a22686f6c612d6874747031227d"},
    {"seq": 8803, "ts": 158107099447445, "tid": 2503, "category": "net", "name": "net.conn", "text": "\"127.0.0.1\" 9443 false"},
    {"seq": 8804, "ts": 158107099452289, "tid": 2503, "category": "net", "name": "tcp.write", "text": "bytes[251] 16030100f6010000f2030367563cd5e9b2b05669eda02da3ee9198b7f308ebb6…"}
  ],
  "next": 8804
}
```
Look for the names `tls.native.write` / `tls.native.read`. If you instead see Java `tls.*` events, the plaintext came from the Java hook and not the native one. In this real run, on a physical Redmi with the test app in release, the events carrying the plaintext are all `tls.native.*` (no Java `tls.write` at all; `tcp.*` is the encrypted wire and `net.conn` marks connections): the plaintext came out of the native hook.

```bash
inspector tool inspector_events '{"pkg":"com.lordmacu.fixture","category":"net","limit":20}'
```

## The technique (in general)
When a release app uses the network, there are three places where you can read the plaintext, and you try them **in order**, from cheapest to most expensive:

1. **Java network (plain `inspector_network`).** OkHttp, `HttpURLConnection` and similar end up in Java's Conscrypt. The inspector hooks there and sees the text before encryption and after decryption ([network recipe](capturar-red.md)). If `inspector_network` lists requests, you're done.
2. **System TLS (`nativeTls`).** If the app uses Cronet, or an NDK client that links the system/apex BoringSSL, encryption happens in native code but calls the public `SSL_write` and `SSL_read` functions of the shared `libssl`. The agent hooks them with an inline hook, resolving them through the ELF table of the mapped modules (because since Android 7 the apex `libssl` lives in a linker namespace that `dlsym` can't see). `SSL_write` hands over the plaintext **before** encrypting and `SSL_read` **on return**. The lever is `inspector_launch {nativeTls:true}`, and the result shows up again in `inspector_network`.
3. **Own library (`memcap`).** If the app ships its own BoringSSL inside its own `.so`, statically linked with no exported symbols, there is no `SSL_write` to hook. In that case you observe the memory copies that library makes with the plaintext. It is a different technique: see [crypto in memory](cripto-en-memoria.md) and [native hooks](../mcp/hooks-nativos.md). Important: `memcap` does not feed `inspector_network` (it produces loose fragments with no connection identity); you read it with events and value search.

**How to tell which one you need, in any app.** Launch normally, make the app use the network and call `inspector_network`. If it comes back **empty despite there being traffic** (the app loads data, or `inspector_pcap` sees connections to port 443), the TLS isn't Java's. Relaunch with `nativeTls:true`, without trace. If requests now appear, you were in case 2. If it's still empty, look at logcat with the `inspector` tag: a line "SSL_read enganchado en .../libssl.so" (SSL_read hooked in .../libssl.so) says the hook armed and the problem is that the app does **not** go through that libssl, i.e. case 3. Two more useful signals: `claros emitidos=N` (plaintexts emitted) going up with `net` empty suggests you used a `launch` without a session, and a high `descartados` (dropped) usually means active trace saturating the buffer.

**Limits worth knowing.** Only the first resolved copy of each symbol is hooked; `SSL_read_ex`, `SSL_peek` and BIO are not covered; the inline hook patches the `.text` of the system `libssl` in that process, so an anti-tamper that checksums that library could notice it; and it works on arm64 and x86_64. In practice, the emulator usually works with `nativeTls`, while on a physical phone the same app sometimes ships its own Cronet and you need `memcap`.

## What we learned
- An empty `inspector_network` with real traffic means TLS outside Java.
- `inspector_launch {nativeTls:true}` hooks `SSL_write`/`SSL_read` of the system `libssl` and returns the plaintext to the same network channel.
- The hook's events are named `tls.native.write` and `tls.native.read` and can be seen with `inspector_events`.
- The diagnostic order is: Java network, then `nativeTls`, then `memcap`.

## Tips
- Use `nativeTls` **without** `trace`: with heavy tracing the hook buffer saturates and responses get lost (requests with `status:0`).
- Always launch with `inspector_launch` (or `app-launch` in the CLI), not with a direct `ctl launch`: only the former creates the session that records.
- Create a `rule-add` or a `pin` in `inspector_network` **before** triggering the traffic you care about, so it doesn't fall out of the buffer ([network recipe](capturar-red.md)).
- If the app loads its network library late, the agent retries when libraries load; give it time and look again.
- To see the app's startup, launch with `nativeTls` from the very beginning: anything before the hook can't be recovered.
- If you're unsure which route gave you the plaintext, look at the names in `inspector_events`: `tls.native.*` is this recipe.

## Common errors
- `inspector_network` is still empty with `nativeTls` and logcat says plaintexts are being emitted → you launched without a session (direct `ctl launch`) or on a physical device without permissive SELinux → use `inspector_launch`.
- Requests with `status:0` or missing responses → the hook buffer saturated, almost always from using `trace` at the same time → relaunch without `trace`.
- Still empty and no "SSL_read enganchado" in logcat → the app ships its own stripped BoringSSL → move to `memcap` ([crypto in memory](cripto-en-memoria.md)).
- You see Java `tls.*` events instead of `tls.native.*` → that traffic is captured by the Java hook (for example a Conscrypt bundled in the app) → you don't need `nativeTls` for that.

## Next step
- [Capture and read network traffic](capturar-red.md): the Java route, the starting point.
- [Crypto in memory](cripto-en-memoria.md): when encryption lives in an own library (`memcap`).
- [Native hooks](../mcp/hooks-nativos.md) and [Network](../mcp/red.md) in the reference.

<!-- VERIFICAR:
(Ejecutar en orden. Sustituir el id de /echo según salga en el listado.)
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture","nativeTls":true,"wait":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","id":7}'
inspector tool inspector_events '{"pkg":"com.lordmacu.fixture","category":"net","limit":20}'
-->
