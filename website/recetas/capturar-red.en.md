# Capture and read an app's network traffic

<small>Level: Basic · ⏱ ~10 min · Tools: `inspector_network`, `inspector_export_postman`, `inspector_pcap`</small>

Today we'll see what an app says over the network, with its URLs, headers and bodies in the clear, without installing any certificate or bypassing pinning. It's the first thing you want to know about someone else's app, and with the inspector it takes a couple of calls. We'll also look at the limit of this route (native TLS) and how to tell when you've hit it.

## What we'll use
- `inspector_launch` — launches the app with the agent in place ([getting started](../mcp/primeros-pasos.md)).
- `inspector_network` — lists the requests, gives the detail of one, and lets you pin it or save it in full with rules ([Network](../mcp/red.md)).
- `inspector_export_postman` — turns the capture into a Postman collection ([Network](../mcp/red.md)).
- `inspector_pcap` — downloads a `.pcap` of the raw transport, for contrast ([Network](../mcp/red.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector. `inspector_network`, `inspector_export_postman` and `inspector_pcap` need no extra permissions.
- The test app's `net` scenario starts a local self-signed HTTPS server at `127.0.0.1:9443` and talks to it with several clients: `GET /hello` (OkHttp, HTTP/1.1, replies `{"msg":"hola-http1"}`), `POST /echo` (OkHttp, HTTP/2, body `{"n":42}`, gzip response `{"echo":42}`), a WebSocket at `/ws` (`ping-ws` and reply `pong-ws`), `GET /big` (1 MiB), `POST /bigup` (1 MiB in a single `write`), `GET /legacy` (`HttpsURLConnection`, replies `legacy-ok`), `GET /nio` (Ktor CIO) and a UDP round trip (`udp-hola`).
- It's triggered with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
```

## Step 1 — Launch the app with the agent
We launch the app from the inspector so the agent is inside from the very beginning. With tracing off the noise drops and the network is just as visible.

We ask Claude:
> "Launch the test app with the inspector."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","nativeTls":true}
```

Response (trimmed):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": false,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 82,
  "pid": 31809
}
```
**Note from this device (physical Redmi, release build of the test app):** here the Java TLS hooks (`tls.read` returned `<?>`) did not deliver the read bytes and `inspector_network` came out empty; with `nativeTls:true` (capture in the system's BoringSSL, see [native hooks](../mcp/hooks-nativos.md)) the list comes out complete, so we launch with that option. Check that the app ends up started and with a session. From here on, everything it does over the network is recorded.

## Step 2 — Trigger the traffic
We trigger the `net` scenario with the `am start` above (the `0x20000000` flag makes the intent reach the already-open activity). Wait a few seconds: it downloads and uploads 1 MiB, so it isn't instant.

## Step 3 — List the requests
Without `id` or `action`, `inspector_network` lists what was captured: id, method, URL, status and milliseconds.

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
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 7.5, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:9443/hello", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 20, "ms": 70.8, "modified": false, "cut": false},
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.9, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 67.9, "modified": false, "cut": false},
    {"id": 9, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 4.6, "modified": false, "cut": false},
    {"id": 10, "method": "GET", "url": "https://127.0.0.1:9443/ws", "status": 101, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 0, "ms": 8.6, "modified": false, "cut": false},
    {"id": 13, "method": "GET", "url": "https://127.0.0.1:9443/big", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 1048576, "ms": 517, "modified": false, "cut": false},
    {"id": 14, "method": "GET", "url": "https://127.0.0.1:9443/big", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 1048576, "ms": 574.2, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 25
}
```
We expect to see `/hello`, `/echo`, `/big`, `/bigup` and `/legacy`, among others, all against `127.0.0.1:9443`. Each request appears twice (client and local server live in the same process; ids 3 and 4 for `/hello`, 7 and 8 for `/echo`). Note the `id` of `/echo` (here `7`), the most interesting one: it goes over HTTP/2, with a JSON body and a compressed response.

## Step 4 — Filter and see the detail of one request
If the list is long, filter by URL. Then ask for the detail with the `id`.

We ask Claude:
> "Only the /echo ones, and give me the detail of that request."

Under the hood, Claude calls:
```text
inspector_network {"pkg":"com.lordmacu.fixture","url":"/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","id":7}
```

Response (trimmed):
```json
{
  "requests": [
    {"id": 7, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 9.9, "modified": false, "cut": false},
    {"id": 8, "method": "POST", "url": "https://127.0.0.1:9443/echo", "status": 200, "protocol": "h2", "reqBytes": 8, "respBytes": 11, "ms": 67.9, "modified": false, "cut": false}
  ],
  "next": 8
}
{
  "id": 7,
  "method": "POST",
  "url": "https://127.0.0.1:9443/echo",
  "status": 200,
  "protocol": "h2",
  "ms": 9.9,
  "modified": false,
  "request": {
    "headers": [
      {"name": ":method", "value": "POST"},
      {"name": ":path", "value": "/echo"},
      {"name": ":authority", "value": "127.0.0.1:9443"},
      {"name": ":scheme", "value": "https"},
      {"name": "content-type", "value": "application/json; charset=utf-8"},
      {"name": "content-length", "value": "8"},
      {"name": "accept-encoding", "value": "gzip"},
      {"name": "user-agent", "value": "okhttp/4.12.0"}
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
We use the real `id` of `/echo` (`7`). In the detail you see the headers and the bodies of the request (`{"n":42}`) and of the already-decompressed response (`{"echo":42}`), even though it travels over TLS and with gzip. That cleartext is what's read from the Java stack, right before encryption.

```bash
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
```

## Step 5 — Pin what matters and save in full whatever comes next
An unpinned request can fall out of the device's buffer if there's a lot of traffic. `pin` protects it; `rule-add` saves in full, from now on, the ones matching a pattern.

We ask Claude:
> "Pin the /echo request and save in full everything that goes to /echo."

Under the hood, Claude calls:
```text
inspector_network {"pkg":"com.lordmacu.fixture","action":"pin","id":7}
inspector_network {"pkg":"com.lordmacu.fixture","action":"rule-add","pattern":"127.0.0.1:9443/echo"}
inspector_network {"pkg":"com.lordmacu.fixture","action":"rule-list"}
```

Response (trimmed):
```json
{
  "id": 7,
  "session": 82,
  "pinned": true
}
{
  "captureRules": ["127.0.0.1:9443/echo"]
}
{
  "captureRules": ["127.0.0.1:9443/echo"]
}
```
`rule-list` should show the rule you just created. Rules apply to requests that arrive afterwards, so trigger the scenario again to see the effect.

## Step 6 — Take it to Postman
To repeat the calls off the phone, we export the capture to a Postman v2.1 collection. It's post-processing on your PC and doesn't touch the device.

We ask Claude:
> "Export what was captured to a Postman collection."

Under the hood, Claude calls:
```text
inspector_export_postman {"pkg":"com.lordmacu.fixture","out":"fixture-net.postman_collection.json","scheme":"https"}
```

Response (trimmed):
```json
{
  "pcFile": "C:\\dev\\app-inspector\\fixture-net.postman_collection.json",
  "stats": {
    "requests": 0,
    "withResponse": 0,
    "skipped": {"body": 0, "analytics": 0, "unparsed": 0, "respNoReq": 0, "truncated": 0, "dup": 0}
  }
}
```
It returns the created file and a summary (`requests`, `withResponse`, `skipped`). Careful: by default this export starts from the memory capture (`memcap`), the native route. With this recipe's network it came out as `requests:0` (in the real test, even though step 3 listed the requests); in that case, the list from step 3 remains your source. Postman is most useful with native traffic captured with `memcap`.

## Step 7 — Contrast with the raw transport
`inspector_pcap` captures packets from the device and downloads them as a `.pcap`. It's useful to check what really happens on the wire, and to understand why it doesn't replace `inspector_network`: the TLS comes out encrypted.

We ask Claude:
> "Capture 10 seconds of port 9443 while I repeat the scenario."

Under the hood, Claude calls:
```text
inspector_pcap {"pkg":"com.lordmacu.fixture","port":9443,"host":"127.0.0.1","iface":"lo","seconds":10,"out":"fixture-net.pcap"}
```

Response (trimmed):
```json
{
  "pcFile": "C:\\ruta\\a\\fixture-net.pcap",
  "packets": 601
}
```
In the real test it captured `packets:601` on `lo`. The call blocks for the 10 seconds: trigger the `net` scenario while it runs. When you open the `.pcap` in Wireshark you'll see the TLS handshake and opaque bytes: no `{"echo":42}`. That difference, clear in `inspector_network` and encrypted on the wire, is the key to the whole recipe.

## The technique (in general)
An app talks over the network in layers. To read the traffic in the clear there are two edges to look at, before encryption:

- **The Java edge.** Almost all apps use OkHttp, `HttpURLConnection` or similar, which end up in Java's TLS (Conscrypt). The inspector hooks that point (the write of bytes to the SSL socket, the read on the way back) and sees the cleartext **before encryption** and **after decryption**. That's why there's no need to install a CA or defeat certificate pinning: pinning decides whether the connection is accepted, but the plaintext passes through there all the same. It applies to any release, obfuscated app, because it doesn't depend on the app's names but on the system's classes. The lever is `inspector_network`.
- **The native edge.** If the app ships its own TLS (Cronet, static BoringSSL, Go), encryption happens in a `.so` and only already-encrypted bytes flow through Java. There `inspector_network` sees nothing useful. You have to ask for a different capture: `nativeTls` in `inspector_launch` (hooks `SSL_read` and `SSL_write` of the system's BoringSSL, if the app uses that) or `memcap` (watches the memory copies of a custom library when it doesn't export symbols). The details are in [native hooks](../mcp/hooks-nativos.md) and in the [crypto in memory](cripto-en-memoria.md) recipe.

**How to recognize which one you need.** Launch with a normal `inspector_launch`, make the app use the network and call `inspector_network`. If it lists requests, you're at the Java edge and that's it. If it comes out **empty even though the app clearly has traffic** (it loads data, you see activity with `inspector_pcap` on port 443), the TLS is native: relaunch with `nativeTls`. If `nativeTls` gives nothing either, the app carries its own BoringSSL without symbols and you need `memcap` on its library. One last check, if in doubt, is logcat with the `inspector` tag: a line like "SSL_write enganchado" means the native hook armed, and "no importado por <module>" means that module doesn't move the cleartext.

A mixed case you'll see in the test app itself: Ktor CIO does its TLS in Kotlin over NIO, so `/nio` (`nio-ok`) does **not** appear in the clear in `inspector_network`. Uncommon clients can also fall outside the Java hook.

## What we learned
- Java networking (OkHttp, `HttpURLConnection`) is read in the clear with no CA and no pinning bypass, because it hooks inside Java's TLS layer.
- `inspector_network` lists, filters by URL and gives the detail of each request with headers and (decompressed) bodies.
- `pin` and `rule-add` prevent losing requests; `rule-list` shows which rules exist.
- `inspector_pcap` shows the raw, encrypted transport: it's a contrast, not a substitute.
- If `inspector_network` comes out empty with real traffic, the TLS is native and you need `nativeTls` or `memcap`.

## Tips
- Launch with the inspector from the start: what the app requests at startup is lost if the agent comes in late.
- Filter with `url` so you don't flood the response; each body is cut at 8 KB and the whole response at about 24 KB.
- Pin (`pin`) or create a `rule-add` **before** triggering the traffic you care about, especially in chatty apps.
- Use `inspector_launch` (or `app-launch` from the CLI) and not a direct `ctl launch`: only the former creates the session that records. If the list comes out empty and logcat says it's being emitted, this is usually why.
- With `inspector_pcap` always narrow with `port` and `host`: it doesn't filter by pid and it blocks for `seconds`.
- On the emulator almost everything goes through OkHttp and Conscrypt; on a physical phone the same app may use its own Cronet. If you change device, repeat the diagnosis.

## Common errors
- `inspector_network` comes out empty but the app has network → the TLS is native (Cronet, static BoringSSL) → relaunch with `nativeTls` or use `memcap`.
- Usage error when doing `pin` or `unpin` → `id` is missing → pass it; likewise `rule-add` without `pattern`.
- Error when using `pin` or `rule-add` in `--read-only` mode → only `rule-list` is available → start the MCP without that mode.
- `inspector_export_postman` returns few requests → it starts from `memcap` by default, not from the Java stack → use it with traffic captured through the native route (or `source:"crypto"` with `Cipher` captured).
- The `.pcap` isn't created → the `out` file already exists (they aren't overwritten) → change the name.

## Next step
- [Crypto in memory](cripto-en-memoria.md): when the traffic is native and encrypted.
- [Native hooks](../mcp/hooks-nativos.md) and [Network](../mcp/red.md) in the reference.

<!-- VERIFICAR:
(Ejecutar en orden. Sustituir el id de /echo y de la lista según salga. Durante el pcap, repetir el am start en otra terminal.)
inspector tool inspector_launch '{"pkg":"com.lordmacu.fixture"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","url":"/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","id":7}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"pin","id":7}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"rule-add","pattern":"127.0.0.1:9443/echo"}'
inspector tool inspector_network '{"pkg":"com.lordmacu.fixture","action":"rule-list"}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
inspector tool inspector_export_postman '{"pkg":"com.lordmacu.fixture","out":"fixture-net.postman_collection.json","scheme":"https"}'
inspector tool inspector_pcap '{"pkg":"com.lordmacu.fixture","port":9443,"host":"127.0.0.1","iface":"lo","seconds":10,"out":"fixture-net.pcap"}'
(en paralelo al pcap:) adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario net
-->
