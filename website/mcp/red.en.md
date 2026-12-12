# Network: HTTP, WebSocket, pcap, Postman and WebView

These tools show what the app says over the network. `inspector_network` lists and details the requests the app makes through the Java stack (OkHttp and similar), as the Inspector sees them. `inspector_export_postman` turns what was captured into a Postman collection. `inspector_pcap` pulls a `.pcap` from the device. `inspector_webview` works on the app's WebView (pages, JS and the page's network).

!!! warning "What the Java network layer sees and what it doesn't"
    `inspector_network` only sees traffic that goes through the app's Java stack. If the app uses native TLS (Cronet, statically linked BoringSSL, Go), those requests do not show up here. For that you need to launch with `nativeTls` or with memory capture (`memcap`). See [hooks-nativos.md](hooks-nativos.md) and the manuals in the repo: [native TLS capture](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md), [native BoringSSL/Go network](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md) and [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).

Typical flow:

1. `inspector_launch {trace:true}` (see [primeros-pasos.md](primeros-pasos.md)).
2. `inspector_network` without `id` to list; with `id` for the detail.
3. `inspector_network` with `action:"pin"` or `rule-add` if you need the full body.
4. `inspector_export_postman` to take the capture to Postman.

## `inspector_network` — Network

What it is for: listing the session's network requests, viewing the detail (headers and bodies) of one, and pinning them or saving them in full with retention rules. Use it when you want to know which URL the app calls and with what data.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available, but only `rule-list`: `pin`, `unpin`, `rule-add` and `rule-clear` return a usage error |
| **Restarts or alters the app** | No (`pin` and the rules only change what is retained on the device) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `session` | `"live"` or numeric id | no | the live session or the last saved one | Session to read from. | `"session": "live"` |
| `url` | string | no | — | URL pattern to filter the list. | `"url": "api.example.com"` |
| `id` | integer > 0 | no | — | Id of a request from the list: returns its detail. `pin` and `unpin` also use it. | `"id": 12` |
| `action` | enum | no | — | Retention: `pin`, `unpin`, `rule-add`, `rule-clear`, `rule-list`. | `"action": "pin"` |
| `pattern` | string | no | — | URL pattern for `rule-add` and `rule-clear`. | `"pattern": "api.example.com/v2/"` |

### Actions

| How to call it | What for | Parameters it uses |
|---|---|---|
| Without `id` or `action` | Lists the requests: id, method, URL, status, ms, `modified`. gRPC streams still open appear with `cut:true`. | `session`, `url` |
| With `id` | Detail with headers and bodies. | `session`, `id` |
| `pin` / `unpin` | Prevents (or again allows) that request from being evicted; the device returns it without its truncation. | `id` (required), `session` |
| `rule-add` | Saves on the device the full request and response of the URLs that match. | `pattern` (required) |
| `rule-clear` | Removes a capture rule. | `pattern` |
| `rule-list` | Lists the capture rules. | — |

### Response decoders

If recipes are loaded (`--decoders <path>` or `~/.inspector/decoders.json`) and the request URL contains a recipe's `url` pattern (substring, case-insensitive), the detail (with `id`) adds `decoded`, `decoder` and, if a step fails, `error`. Decoding happens on your PC over what was already captured: nothing goes out to the network. The available steps are `base64`, `hex`, `gunzip`, `inflate`, `slice`, `aes-ctr`, `aes-gcm`, `sha256`, `utf8` and `json`. With a recipe, the MCP requests the body up to 64 KB so it can decompress or decrypt, and `decoded` is cut to 8 KB with `decodedTotal` holding the total. The full schema is in the [MCP manual](https://github.com/lordmacu/app-inspector/blob/main/docs/mcp-app-inspector.md).

Example `~/.inspector/decoders.json`:

```json
{
  "recipes": [
    { "name": "app-session", "url": "api/client/session",
      "steps": [
        { "op": "slice", "off": 16 },
        { "op": "aes-ctr", "key": { "hex": "00112233...eeff" }, "nonce": { "body": { "off": 0, "len": 16 } } },
        { "op": "gunzip" },
        { "op": "json" }
      ] }
  ]
}
```

### Examples

**List the requests to an API:**

```json
{ "pkg": "com.example.app", "url": "api.example.com" }
```

You get the list with id, method, URL, status and ms. Take the `id` of the one you are interested in.

**View a request's detail:**

```json
{ "pkg": "com.example.app", "id": 12 }
```

You get the request and response headers and bodies (and `decoded` if a recipe matches the URL).

**Pin a request so it is not lost:**

```json
{ "pkg": "com.example.app", "action": "pin", "id": 12 }
```

**Save in full everything that matches a URL:**

```json
{ "pkg": "com.example.app", "action": "rule-add", "pattern": "api.example.com/v2/" }
```

Subsequent requests that match are saved with full req and resp.

### Notes and limits

- Each body is cut to 8 KB in this MCP, even for pinned requests or ones with a rule; the whole response is trimmed to ~24 KB (`truncated:true`).
- An unpinned request can be evicted from the device buffer; use `pin` or `rule-add` before that happens.
- `pin`/`unpin` without `id` and `rule-add` without `pattern` return a usage error.
- If the app does not appear here, it probably uses native TLS: relaunch with `nativeTls` or use `memcap` (see above).
- Related: `inspector_export_postman`, `inspector_pcap`, [traza-y-estado.md](traza-y-estado.md) (`inspector_find_value` to search for a value in the traffic).

## `inspector_export_postman` — Export to Postman

What it is for: building a Postman v2.1 collection from what was captured, pairing each response with its request, so you can replay the calls off the device. It is pure post-processing: it does not touch the device.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No (it writes a file on your PC) |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `session` | `"live"` or numeric id | no | the live session or the last saved one | Session to export from. | `"session": 3` |
| `out` | string | yes | — | `.postman_collection.json` file on the PC, relative to the current directory. It does not overwrite existing files. | `"out": "captura.postman_collection.json"` |
| `name` | string (1–120) | no | the `pkg` | Collection name. | `"name": "Mi API"` |
| `source` | `memcap` \| `crypto` | no | `memcap` | `memcap`: plaintext from memcpy. `crypto`: `capture` operations decrypted by the `Cipher` itself, whole (without memcap's truncation); requires having captured `javax.crypto.Cipher`. | `"source": "crypto"` |
| `scheme` | `http` \| `https` | no | `https` | URL scheme (the captured plaintext does not say). | `"scheme": "http"` |

### Examples

**Export the memcap capture:**

```json
{ "pkg": "com.example.app", "out": "captura.postman_collection.json" }
```

Returns `{pcFile, stats:{requests, withResponse, skipped}}`.

**Export from cryptographic operations, with a name and scheme:**

```json
{ "pkg": "com.example.app", "source": "crypto", "name": "Mi API", "scheme": "http", "out": "api.postman_collection.json" }
```

### Notes and limits

- It recognizes HTTP/1 and the portal's JSON envelopes (request with `portalCode`/`apkVersion`; response with `status`+`headers`+`body` inside the JSON). It filters out analytics.
- It discards copies of the same memcpy (`stats.skipped.dup`).
- With `source:"crypto"`, see [capturas.md](capturas.md) to capture `Cipher`.
- For native traffic see the [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md) manual.

## `inspector_pcap` — Network capture to .pcap

What it is for: capturing packets on the device (root), filtering by port and, optionally, by host, and pulling the `.pcap` to your PC to open it in Wireshark. Use it when the Java stack does not see the traffic and you need to see the raw transport.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |
| **Restarts or alters the app** | No |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `port` | integer 1–65535 | yes | — | Port to filter on. | `"port": 443` |
| `host` | IPv4 string `a.b.c.d` | no | — | Additionally filters by host. | `"host": "192.0.2.10"` |
| `iface` | string (1–16 characters: letters, digits, `_`, `.`, `-`) | no | `any` | Network interface. | `"iface": "wlan0"` |
| `seconds` | integer 1–120 | no | 20 | Capture duration. | `"seconds": 30` |
| `maxPkts` | integer 1–4000 | no | 2000 | Stops when this number of packets is reached. | `"maxPkts": 200` |
| `out` | string | yes | — | `.pcap` file on the PC, relative to the current directory. It is not overwritten. | `"out": "trafico.pcap"` |

### Examples

**Capture 30 s of port 443:**

```json
{ "pkg": "com.example.app", "port": 443, "seconds": 30, "out": "trafico.pcap" }
```

Returns `{pcFile, packets}`.

**A single server, few packets:**

```json
{ "pkg": "com.example.app", "port": 8080, "host": "192.0.2.10", "iface": "wlan0", "maxPkts": 200, "out": "api.pcap" }
```

### Notes and limits

- It does not filter by pid: use `port` and `host` to narrow it down.
- It blocks until `seconds` have passed (or `maxPkts` is reached). Trigger the action in the app while it captures.
- TLS traffic comes out encrypted in the `.pcap`; to see the plaintext use `inspector_network` or native capture (see above).

## `inspector_webview` — WebView: debugging, network and JS

What it is for: working on any app's WebView (by `pkg`, or by `pid` if the WebView runs in another process) through the Chrome debugging protocol. It lets you list pages, run JS, see their network and read the scripts. It requires WebView debugging to be enabled (`enable` turns it on).

| | |
|---|---|
| **Permission** | *Allow call* only for `enable`; none for the rest (in the app: «Permitir llamar») |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | It can alter it: `eval` runs code, `navigate` and `reload` change the page |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `action` | enum | yes | — | `enable`, `targets`, `eval`, `network`, `source`, `navigate`, `reload`, `close`. | `"action": "eval"` |
| `pid` | integer > 0 | no | live pid of `pkg` | Pid of the WebView process, if it runs in another process. | `"pid": 12345` |
| `target` | string | no | the most recent page | Id or (partial) URL of the page. | `"target": "example.com"` |
| `expression` | string | no | — | `eval`: JS to evaluate in the page. | `"expression": "document.title"` |
| `seconds` | number 1–50 | no | 3 | `network`: capture seconds. | `"seconds": 10` |
| `url` | string | no | — | `navigate`: URL to open. | `"url": "https://example.com/"` |
| `script` | string | no | — | `source`: scriptId or URL substring of the script to dump; without it, lists the scripts. | `"script": "player.min.js"` |
| `out` | string | no | — | `source`: `.js` file on the PC (relative, not overwritten) where to write the whole source. | `"out": "player.js"` |

### Actions

| Action | What for | Parameters it uses |
|---|---|---|
| `enable` | Turns on `WebView.setWebContentsDebuggingEnabled(true)` via `call`. Requires *Allow call*. | `pkg` |
| `targets` | Lists the WebView's pages. | `pkg`, `pid` |
| `eval` | Evaluates JS in the page and returns the value. **Runs code.** | `expression`, `target`, `pid` |
| `network` | Captures the page's exchanges `{requestId, url, method, type, timestamp, status, mimeType, finished, encodedDataLength}`. | `seconds`, `target`, `pid` |
| `source` | Lists the scripts `{scriptId, url, length}`; with `script` dumps its source. | `script`, `out`, `target`, `pid` |
| `navigate` | Navigates the page to a URL. | `url`, `target`, `pid` |
| `reload` | Reloads the page. | `target`, `pid` |
| `close` | Closes the cached debugging sessions of that `pkg` (and of that `pid` if given). | `pid` |

### Examples

**Enable debugging (once):**

```json
{ "pkg": "com.example.app", "action": "enable" }
```

**List the open pages:**

```json
{ "pkg": "com.example.app", "action": "targets" }
```

**Read the page title:**

```json
{ "pkg": "com.example.app", "action": "eval", "expression": "document.title" }
```

**Capture 10 s of the page's network:**

```json
{ "pkg": "com.example.app", "action": "network", "seconds": 10 }
```

**List scripts and dump one to a file:**

```json
{ "pkg": "com.example.app", "action": "source", "script": "player.min.js", "out": "player.js" }
```

**Navigate and reload:**

```json
{ "pkg": "com.example.app", "action": "navigate", "url": "https://example.com/" }
```

```json
{ "pkg": "com.example.app", "action": "reload" }
```

**Close the cached sessions:**

```json
{ "pkg": "com.example.app", "action": "close" }
```

### Notes and limits

- The debugging session is reused between calls and reconnects on its own if it drops.
- `network` is capped at 50 s because the MCP client usually cuts off at ~60 s.
- An `eval` that times out (~30 s) evicts the shared session and can truncate a concurrent `network` capture on the same page (partial data).
- Without `target` the most recent page is used.
- The tool is marked as destructive (because of `eval`, `navigate` and `enable`) and does not exist with `--read-only`.
