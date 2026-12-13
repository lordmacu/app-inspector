# Decodificadores de respuesta

Muchas apps cifran, comprimen u ofuscan el cuerpo de sus respuestas HTTP. La captura de red del Inspector te lo entrega tal cual viaja: base64, bytes cifrados, gzip. Un **decodificador** es una receta declarativa que, **en tu PC**, convierte ese cuerpo a claro para que lo leas en `inspector_network` o en el panel web. Esta guía es para quien ya captura tráfico y conoce (o ha obtenido por ingeniería inversa) cómo la app transforma sus cuerpos.

## Qué son y qué garantizan

- Una receta = un **patrón de URL** + una lista ordenada de **pasos** de un conjunto fijo (solo `node:crypto` y `node:zlib`).
- Se aplican sobre el tráfico **ya capturado**: nada sale a la red y la clave nunca abandona tu máquina. No se ejecuta código del cuerpo ni de la configuración.
- No tocan el dispositivo ni la app: la respuesta original queda intacta; el resultado se añade aparte.

## Dónde viven

| Origen | Detalle |
|---|---|
| Por defecto | `~/.inspector/decoders.json`. Si no existe, no se decodifica nada y nada cambia. |
| `--decoders <ruta>` | Flag de `bin/mcp.js` y de `bin/web.js`. Con ruta explícita, si el archivo no se puede leer es un error. |
| CLI `inspector tools ...` | Carga el archivo por defecto (`~/.inspector/decoders.json`). |

Si el archivo no es JSON válido o no cumple el esquema, el MCP (y `web.js`) **no arrancan** y muestran el error con la ruta y el campo. Ejemplo de registro del MCP con la flag, como en [Instalar el MCP](../instalar-mcp.md):

```bash
node tools/inspector-cli/bin/mcp.js --decoders /ruta/a/decoders.json
node tools/inspector-cli/bin/web.js --decoders /ruta/a/decoders.json
```

## Formato del JSON

El esquema es **estricto**: una llave o un `op` desconocido se rechaza al cargar.

```text
{ "recipes": [ Receta, ... ] }          // al menos una receta
Receta = { "name": texto, "url": texto, "steps": [ Paso, ... ] }   // al menos un paso
```

### Cómo se elige la receta

La **primera** receta (en el orden del archivo) cuyo `url` aparezca como **subcadena, sin distinguir mayúsculas**, en la URL de la petición. No es regex ni glob. Sin coincidencia, la respuesta no cambia.

### Pasos admitidos

Los pasos se aplican en orden; la salida de uno es la entrada del siguiente (el primero recibe el cuerpo crudo). Un paso sin parámetros puede escribirse como string: `"base64"` equivale a `{ "op": "base64" }`.

| Paso | Parámetros | Qué hace |
|---|---|---|
| `base64` | — | Texto base64 → bytes. |
| `hex` | — | Texto hexadecimal → bytes. |
| `gunzip` | — | Descomprime gzip. |
| `inflate` | — | Descomprime zlib/deflate. |
| `sha256` | — | Digesto SHA-256 de la entrada. |
| `utf8` | — | Bytes → texto. |
| `json` | — | Texto → objeto JSON. |
| `slice` | `off` (por defecto 0), `len` (opcional) | Recorta un rango de bytes. |
| `aes-ctr` | `key`, `nonce` | Descifra AES-CTR. El nonce se alinea a la izquierda en un bloque de 16 B. |
| `aes-gcm` | `key`, `nonce`, `tag` (opcional) | Descifra AES-GCM. Sin `tag`, los últimos 16 B de la entrada son el tag. |

`gunzip` e `inflate` tienen un tope de expansión de 16 MiB (protección contra bombas de descompresión).

### Claves, nonce y tag

`key`, `nonce` y `tag` se declaran con **exactamente una** fuente:

| Fuente | Significado |
|---|---|
| `{ "hex": "..." }` | Valor fijo en hexadecimal. |
| `{ "base64": "..." }` | Valor fijo en base64. |
| `{ "utf8": "..." }` | Valor fijo en texto. |
| `{ "header": "Nombre", "enc": "hex"\|"base64"\|"utf8" }` | Valor de una cabecera (de la respuesta o de la petición; sin distinguir mayúsculas). `enc` indica cómo leerlo; por defecto `utf8`. |
| `{ "body": { "off": 0, "len": 16 } }` | Rango del cuerpo **original** (antes de cualquier paso). |

La clave debe medir 16, 24 o 32 bytes (AES-128/192/256).

### Ejemplo válido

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

La primera receta asume que los 16 primeros bytes del cuerpo son el nonce y el resto, el cifrado AES-CTR de un JSON comprimido con gzip. Es un ejemplo: tus pasos y claves dependen de cómo transforme la app su tráfico.

## Qué ves al decodificar

Con una receta que case, el detalle de la petición (`inspector_network` con `id`, y el panel web) añade:

| Campo | Contenido |
|---|---|
| `decoder` | `name` de la receta aplicada. |
| `decoded` | Resultado final como texto (si es binario, en base64; si es un objeto, su JSON). Recortado a 8 KB. |
| `decodedTotal` | Bytes totales antes de recortar. |
| `error` | Si un paso falla: `paso N (op): motivo`; p. ej. clave de longitud inválida o cabecera ausente. También si la respuesta no tiene cuerpo. |
| `decodeNote` | Aviso si el cuerpo capturado venía recortado: el descifrado puede estar incompleto. |

Con recetas cargadas, el MCP pide el cuerpo hasta 64 KB (en vez del recorte habitual) para poder descomprimir o descifrar bien. En el panel web, el resultado aparece en la pestaña **Descifrado**.

## Relación con la captura y la exportación

- **Captura**: el decoder trabaja sobre lo que `inspector_network` ya tiene del tráfico (ver [Red](../mcp/red.md)). Si la app usa TLS nativo y no ves la petición, primero hay que capturarla (`--native-tls`, memcap); el decoder no captura nada por sí mismo. Fija una regla (`rule-add`) para guardar request y response completos de las URLs que te interesen.
- **`inspector_export_postman`**: en el código actual la exportación construye la colección desde los eventos capturados y **no invoca los decodificadores**; no esperes que la colección lleve los cuerpos ya descifrados.

## Consejos

!!! tip "Prueba la receta por partes"
    Empieza con un solo paso (`base64`) y mira `decoded`; añade pasos uno a uno. El mensaje `paso N (op)` te dice dónde falla.

!!! warning "Las claves quedan en un archivo en claro"
    `decoders.json` puede contener claves AES. Guárdalo con permisos de usuario y no lo subas a repositorios.

## Relacionado

- [Red: `inspector_network`](../mcp/red.md)
- [Instalar el MCP](../instalar-mcp.md)
