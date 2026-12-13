# Response decoders

Many apps encrypt, compress or obfuscate the body of their HTTP responses. The Inspector's network capture hands it to you exactly as it travels: base64, encrypted bytes, gzip. A **decoder** is a declarative recipe that, **on your PC**, turns that body into plain text so you can read it in `inspector_network` or in the web panel. This guide is for anyone who already captures traffic and knows (or has reverse-engineered) how the app transforms its bodies.

## What they are and what they guarantee

- A recipe = a **URL pattern** + an ordered list of **steps** from a fixed set (only `node:crypto` and `node:zlib`).
- They are applied to traffic **already captured**: nothing goes out to the network and the key never leaves your machine. No code from the body or the configuration is executed.
- They do not touch the device or the app: the original response stays intact; the result is added separately.

## Where they live

| Source | Detail |
|---|---|
| Default | `~/.inspector/decoders.json`. If it does not exist, nothing is decoded and nothing changes. |
| `--decoders <ruta>` | Flag of `bin/mcp.js` and `bin/web.js`. With an explicit path, if the file cannot be read it is an error. |
| CLI `inspector tools ...` | Loads the default file (`~/.inspector/decoders.json`). |

If the file is not valid JSON or does not meet the schema, the MCP (and `web.js`) **do not start** and show the error with the path and the field. Example of registering the MCP with the flag, as in [Installing the MCP](../instalar-mcp.md):

```bash
node tools/inspector-cli/bin/mcp.js --decoders /ruta/a/decoders.json
node tools/inspector-cli/bin/web.js --decoders /ruta/a/decoders.json
```

## JSON format

The schema is **strict**: an unknown key or `op` is rejected on load.

```text
{ "recipes": [ Receta, ... ] }          // al menos una receta
Receta = { "name": texto, "url": texto, "steps": [ Paso, ... ] }   // al menos un paso
```

(In the schema above, `Receta` is a recipe, `Paso` a step, `texto` a string; at least one recipe and at least one step are required.)

### How the recipe is chosen

The **first** recipe (in file order) whose `url` appears as a **case-insensitive substring** of the request URL. It is not a regex or a glob. With no match, the response does not change.

### Supported steps

Steps are applied in order; the output of one is the input of the next (the first receives the raw body). A step without parameters can be written as a string: `"base64"` is equivalent to `{ "op": "base64" }`.

| Step | Parameters | What it does |
|---|---|---|
| `base64` | — | Base64 text → bytes. |
| `hex` | — | Hexadecimal text → bytes. |
| `gunzip` | — | Decompresses gzip. |
| `inflate` | — | Decompresses zlib/deflate. |
| `sha256` | — | SHA-256 digest of the input. |
| `utf8` | — | Bytes → text. |
| `json` | — | Text → JSON object. |
| `slice` | `off` (default 0), `len` (optional) | Cuts a byte range. |
| `aes-ctr` | `key`, `nonce` | Decrypts AES-CTR. The nonce is left-aligned in a 16-byte block. |
| `aes-gcm` | `key`, `nonce`, `tag` (optional) | Decrypts AES-GCM. Without `tag`, the last 16 bytes of the input are the tag. |

`gunzip` and `inflate` have an expansion cap of 16 MiB (protection against decompression bombs).

### Keys, nonce and tag

`key`, `nonce` and `tag` are declared with **exactly one** source:

| Source | Meaning |
|---|---|
| `{ "hex": "..." }` | Fixed value in hexadecimal. |
| `{ "base64": "..." }` | Fixed value in base64. |
| `{ "utf8": "..." }` | Fixed value as text. |
| `{ "header": "Nombre", "enc": "hex"\|"base64"\|"utf8" }` | Value of a header (from the response or the request; case-insensitive). `enc` says how to read it; default `utf8`. |
| `{ "body": { "off": 0, "len": 16 } }` | Range of the **original** body (before any step). |

The key must be 16, 24 or 32 bytes long (AES-128/192/256).

### Valid example

```json
{
  "recipes": [
    {
      "name": "app-session",
      "url": "api/client/session",
      "steps": [
        { "op": "slice", "off": 16 },
        { "op": "aes-ctr",
          "key": { "hex": "00112233445566778899aabbccddeeff" },
          "nonce": { "body": { "off": 0, "len": 16 } } },
        "gunzip",
        "json"
      ]
    },
    {
      "name": "app-config-b64gzip",
      "url": "/v2/config",
      "steps": ["base64", "gunzip", "utf8", "json"]
    }
  ]
}
```

The first recipe assumes that the first 16 bytes of the body are the nonce and the rest is the AES-CTR encryption of a gzip-compressed JSON. It is an example: your steps and keys depend on how the app transforms its traffic.

## What you see when decoding

With a matching recipe, the request detail (`inspector_network` with `id`, and the web panel) adds:

| Field | Content |
|---|---|
| `decoder` | `name` of the applied recipe. |
| `decoded` | Final result as text (if binary, in base64; if an object, its JSON). Truncated to 8 KB. |
| `decodedTotal` | Total bytes before truncation. |
| `error` | If a step fails: `paso N (op): motivo` (that is, `step N (op): reason`); e.g. invalid key length or missing header. Also if the response has no body. |
| `decodeNote` | Warning if the captured body arrived truncated: the decryption may be incomplete. |

With recipes loaded, the MCP requests the body up to 64 KB (instead of the usual truncation) so it can decompress or decrypt properly. In the web panel, the result appears in the **Decrypted** tab (**Descifrado**).

## Relationship with capture and export

- **Capture**: the decoder works on what `inspector_network` already has of the traffic (see [Network](../mcp/red.md)). If the app uses native TLS and you do not see the request, you must first capture it (`--native-tls`, memcap); the decoder captures nothing by itself. Set a rule (`rule-add`) to store the full request and response for the URLs you care about.
- **`inspector_export_postman`**: in the current code the export builds the collection from the captured events and **does not invoke the decoders**; do not expect the collection to carry already-decrypted bodies.

## Tips

!!! tip "Test the recipe piece by piece"
    Start with a single step (`base64`) and look at `decoded`; add steps one at a time. The `paso N (op)` message tells you where it fails.

!!! warning "Keys end up in a plain-text file"
    `decoders.json` can contain AES keys. Keep it with user-only permissions and do not push it to repositories.

## Related

- [Network: `inspector_network`](../mcp/red.md)
- [Installing the MCP](../instalar-mcp.md)
