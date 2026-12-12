# Recuperar una clave HMAC y reconstruir una firma

<small>Nivel: Avanzado · ⏱ ~25 min · Herramientas: `inspector_launch`, `inspector_capture`, `inspector_native_hook`, `inspector_events`, `inspector_permission`</small>

Hoy vamos a resolver un clásico: una app firma sus requests con un HMAC (un `X-Sign`, por ejemplo) y queremos reproducir esa firma fuera de la app. Leer el código ofuscado que arma la firma es lento y frágil. Es más rápido **mirar la primitiva criptográfica** en el momento en que se usa y que ella nos entregue la clave, el mensaje y el resultado.

Lo haremos de dos maneras sobre la app de prueba: en Java (JCA, el camino fácil) y en nativo (cuando la firma vive en un `.so` y no pasa por Java).

## Qué vamos a usar
- [inspector_launch](../mcp/traza-y-estado.md) — relanza la app con el preset `crypto`, que arma todas las primitivas JCA de un tiro.
- [inspector_capture](../mcp/capturas.md) — acción `ops`: agrupa cada operación `init → update → doFinal` y recalcula el HMAC.
- [inspector_native_hook](../mcp/hooks-nativos.md) — engancha SHA-256 nativo y, con `reconstruct`, recupera mensaje y clave.
- [inspector_events](../mcp/traza-y-estado.md) — lee los disparos crudos (`category:"nhook"`).
- [inspector_permission](../mcp/primeros-pasos.md) — para encender «Permitir intervenir».

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector.
- El escenario `crypto-ops` hace dos firmas HMAC-SHA256 (mensajes `alfa-mensaje` y `beta-mensaje-largo`, en dos hilos a la vez) y un SHA-256 de `uno-dos-tres`. Se dispara con:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

- Para el camino nativo (pasos 4 a 6) hace falta **«Permitir intervenir»**: `inspector_native_hook` con `action:"set"` parchea código o arma breakpoints, así que sin ese permiso responde `isError`. `list`, `clear` y `reconstruct` no lo exigen. El camino Java (pasos 1 a 3) no lo necesita.

## Paso 1 — Armar la cripto Java con el preset
En vez de adivinar qué clase hookear, el preset `crypto` engancha de golpe `Cipher`, `Mac`, `MessageDigest` y `Signature` (init, update, doFinal/digest/sign/verify) a `depth` 2. Con esa profundidad alcanza la clave dentro del `SecretKeySpec` que recibe `Mac.init`. Lo hacemos **antes** de provocar la firma, relanzando la app.

Le pedimos a Claude:
> «Relanza la app de prueba con el preset de cripto armado.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","preset":"crypto"}
```

Respuesta (recortada):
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
Mira `steps`: debe haber una entrada por cada método armado y `launched`/`launch.ready` en verdadero. Con `captures` o `preset`, `wait` es `true` por defecto, así que ya hay sesión viva.

```bash
inspector tool launch '{"pkg":"com.lordmacu.fixture","preset":"crypto"}'
```

## Paso 2 — Provocar la firma
Disparamos el escenario. Los dos hilos firman a la vez: las operaciones salen intercaladas, y justo por eso conviene agruparlas por instancia en el paso siguiente.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

En `logcat` aparece `crypto-ops listo` cuando termina.

## Paso 3 — Leer las operaciones y la clave
`ops` entrega un registro por operación `{ id, class, algorithm, steps, input, output, key, recomputed }`. Pedimos las operaciones con los bytes en base64. (No filtres con `method`: en la prueba real, `method:"javax.crypto.Mac.doFinal"` dejó solo ese paso, sin `init` ni `update`, así que no hay clave ni entrada y `recomputed` sale `n/a`.)

Le pedimos a Claude:
> «Muéstrame las operaciones HMAC capturadas, con la clave y los bytes.»

Por debajo, Claude llama:
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"ops","bytes":true,"limit":10}
```

Respuesta (recortada):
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
Qué mirar:
- `algorithm` = `HmacSHA256`; hay **dos** operaciones `Mac` (una por hilo, `tid` 18631 y 18632) y una `MessageDigest` SHA-256 (`uno-dos-tres`).
- `key` trae la clave (en base64; decodificada es el texto `fx-clave-hmac-2026`), `input` el mensaje completo (las dos mitades de los dos `update` ya unidas) y `output` la firma de 32 bytes.
- `recomputed: "match"` significa que el PC recalculó el HMAC-SHA256 con esa clave y esa entrada y coincide con la salida: **la reconstrucción de la firma está verificada**. Si ves `n/a`, la operación está abierta, recortada o el algoritmo no es estándar.

Con eso ya puedes calcular la firma fuera de la app (en cualquier lenguaje: `HMAC-SHA256(clave, mensaje)`). El SHA-256 suelto sale en la misma lista (`class: java.security.MessageDigest$Delegate`, también con `recomputed:"match"`).

```bash
inspector tool capture '{"pkg":"com.lordmacu.fixture","action":"ops","bytes":true,"limit":10}'
```

## Paso 4 — Cuando no hay Java: abrir la puerta de intervenir
Muchas apps firman en un `.so` (Go, C++) y nunca llaman a `javax.crypto`. Ahí el preset no ve nada y hay que bajar a nativo. Primero el permiso.

Le pedimos a Claude:
> «Enciende “Permitir intervenir” para la app de prueba.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Respuesta (recortada):
```json
{
  "allowed": true,
  "relaunch": true
}
```
Debe quedar encendida la puerta `intervene`. Queda anotado en el log de intervenciones. Ojo: la respuesta real trae `relaunch:true`: el permiso solo vale para el agente tras relanzar, así que en la prueba hubo que relanzar (`inspector_launch` con el preset de nuevo) antes del paso 5; sin eso el `set` devuelve `no permitido: la app no tiene permiso de intervenir`.

## Paso 5 — Enganchar SHA-256 por patrón de instrucciones
Todo HMAC-SHA256 acaba llamando a la función de bloque de SHA-256. Si el `.so` no tiene símbolos, `insn:"sha256"` la localiza por su patrón de instrucciones ARMv8 (`SHA256H`/`H2`/`SU0`/`SU1`) y engancha su entrada. El `dump` `x0,x1:8192,x2` vuelca el estado (`x0`, sirve para agrupar por contexto), el buffer a hashear (`x1`) y su largo (`x2`).

Le pedimos a Claude:
> «Engancha el bloque SHA-256 nativo y vuelca estado, buffer y largo.»

Por debajo, Claude llama:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcrypto.so","insn":"sha256","dump":"x0,x1:8192,x2"}
```

Respuesta (recortada):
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
Un `set` correcto devuelve `{sessionId, id, address, where, category:"nhook", applied:"now"}`. Si la app aún no estaba viva devuelve `applied:"relaunch"` e `id:null`: queda guardado y se arma en el próximo lanzamiento. `hw:true` (breakpoint de hardware, para no parchear `.text` en libs que vigilan su integridad) es lo prudente, pero **en la prueba real en el Redmi con `hw:true` el gancho se armó (`hits:0`) y nunca disparó** (los hilos que firman nacen después y el breakpoint no los sigue); sin `hw` (inline) disparó 9 veces. Por eso la llamada de arriba va sin `hw`. En la respuesta real, `where` es `libcrypto.so+0x135ac0 sha256` (la `libcrypto` de la Conscrypt, no la de `/system`).

Ahora provocamos de nuevo la firma:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

Y miramos los disparos crudos:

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
Cada evento trae los registros volcados y los bytes del buffer (aquí recortado; en el real son cientos de bytes por evento). Un dato que se ve a simple vista en el primer bloque: empieza por `504e1b555a574053…`, que es la clave `fx-clave-hmac-2026` XOR `0x36` (`f`=0x66 → 0x50, `x`=0x78 → 0x4e, `-`=0x2d → 0x1b): el `ipad` del HMAC. Son bloques sueltos: legibles, pero incómodos. Para eso existe `reconstruct`.

## Paso 6 — Reconstruir mensaje y clave
`reconstruct` con `algo:"hmac-sha256"` trabaja solo sobre los eventos ya grabados (no toca el dispositivo): agrupa por `x0`, concatena los bloques de cada contexto, recorta el padding verificando la longitud y, con el primer bloque (clave XOR `ipad`), recupera la clave HMAC.

Le pedimos a Claude:
> «Reconstruye los mensajes hasheados y la clave HMAC a partir de los disparos.»

Por debajo, Claude llama:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"reconstruct","algo":"hmac-sha256","session":"live"}
```

Respuesta (recortada):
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
**No reproducido limpio en este dispositivo.** La fixture usa la cripto estándar de Android (Conscrypt), cuya función de bloque no es la que `reconstruct` espera (recibe `x2` como número de bloques y no como bytes): en la respuesta real, cada `digests[]` sale con `messageHex:""`, `rawLen:0` y `verifiedLen:false`, y no aparece `hmac`. Es la señal honesta de `reconstruct` («nunca devuelve basura»). En una app con BoringSSL/Go propio, con la función de bloque llamada con `x1` = buffer y `x2` = largo en bytes, verías abajo `messageHex` con el mensaje y `hmac.keyHex` con la clave. Mientras tanto, la clave sí se ve en el primer bloque volcado (paso 5) y, por Java, en el paso 3.
<!-- no reproducido: reconstruct hmac-sha256 sobre la Conscrypt del sistema -->
Qué mirar (cuando hay resultado limpio):
- `digests[]`: un `messageHex` por contexto, con `verifiedLen:true` si se pudo comprobar el largo contra el padding. `verifiedLen:false` significa que falta algún tramo: **nunca** devuelve basura, te avisa.
- `hmac.keyHex`: la clave. `hmac.crosschecked` indica si ipad y opad coinciden entre sí. Compara `keyHex` con la clave que ya viste por el camino Java: deben ser la misma.

Al terminar, limpia los ganchos:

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

## La técnica (en general)
**El problema.** Una request viene firmada (un `X-Sign`, un `signature=`, un HMAC en un header) y quieres reproducirla fuera de la app: en un script, en tu propio cliente. El algoritmo que arma la firma suele estar ofuscado, repartido en varias clases o escondido en una librería nativa. Reconstruirlo leyendo código es la ruta más lenta.

**La idea.** Da igual cómo esté escrito: para firmar *tiene* que llamar a una primitiva (HMAC, SHA-256, RSA…) con tres cosas: una clave, un mensaje y un resultado. Esas primitivas son pocas y conocidas. En vez de leer el algoritmo ofuscado, **capturas la primitiva** y obtienes las tres cosas ya resueltas, más la pila del llamador (quién la usó).

**Cómo reconocer cuándo aplicarla.**
- Hay un header o parámetro de longitud fija (32 bytes en hex o base64 sugiere SHA-256/HMAC-SHA256; 64 bytes, SHA-512) que cambia con cada request.
- Si cambia con el cuerpo o la hora, el mensaje incluye esas cosas; si es constante entre requests, probablemente el HMAC va sobre un dato fijo.
- Puedes confirmarlo sin enganchar nada: `inspector_capture` `diff` sobre el método que devuelve la firma prueba hipótesis (md5/sha1/sha256/sha512 de un argumento, HMAC con otro argumento como clave). Si nada acierta, la clave no viaja en los argumentos: toca capturar la primitiva.

**La palanca, por capas.**
1. **Java (JCA).** `inspector_launch {preset:"crypto"}` + `inspector_capture` `ops`. Es lo primero que se prueba: no requiere permiso de intervenir, trae la clave dentro del `init` y recalcula el resultado para validarlo (`recomputed:"match"`). Si no aparece ninguna operación `Mac` ni `MessageDigest` pese a que la app firma, la firma no pasa por Java.
2. **Nativo.** `inspector_native_hook`: con símbolos (`HMAC_Init_ex` en una `libcrypto.so`) la clave sale directa en un registro; sin símbolos (Go/gomobile, cripto estática) se engancha SHA-256 por `insn:"sha256"` y `reconstruct` deduce mensaje y clave de los bloques. Aquí sí hace falta «Permitir intervenir», y conviene `hw:true` si la lib vigila su propio código.

**Por qué funciona.** La firma es una función pura de (clave, mensaje). Una vez tienes la clave y sabes cómo se arma el mensaje (lo ves completo en `input`/`messageHex`), la reproduces con tres líneas en cualquier lenguaje y comparas con `output` hasta que coincide byte a byte. Eso es lo que significa «reconstruir la firma»: no la copias, la **calculas**.

**Qué no hace.** Si la clave se deriva al vuelo de algo secreto (hardware, servidor) la primitiva te la entrega igual en el momento de usarla, pero esa clave puede cambiar por sesión: recaptúrala en lugar de guardarla como constante.

## Qué aprendimos
- Una firma se recupera capturando la primitiva, no leyendo el algoritmo.
- El preset `crypto` + `ops` da clave, mensaje y salida, y valida con `recomputed`.
- Si la cripto es nativa, `insn:"sha256"` + `reconstruct` `hmac-sha256` recupera la clave desde los bloques.
- `set` nativo exige «Permitir intervenir»; `reconstruct`, `list` y `clear`, no.

## Consejos
- Arma el preset **antes** de la acción que firma; para la firma del arranque, `inspector_launch` ya relanza con las capturas puestas.
- Acota `ops` con `method` y `limit`; si la respuesta no cabe en ~24 KB, baja `limit` a la mitad y sigue con `after`.
- Si hay mucho ruido (la app hace otros digests al arrancar), filtra por longitud de salida (32 bytes = SHA-256) o por el hilo.
- En nativo, prefiere un símbolo exportado (`HMAC_Init_ex`, `"dump":"x1:64,x2"`) si existe: da la clave sin reconstruir nada. `insn` es el plan B.
- Con `hw:true` cuentan los breakpoints de CPU (~6 de ejecución): no armes más de los necesarios y `clear` al terminar.
- Valida siempre: tu HMAC calculado a mano debe coincidir con `output`/`recomputed:"match"` antes de darlo por bueno.

## Errores típicos
- `isError` al hacer `set` nativo → falta «Permitir intervenir» → `inspector_permission {permission:"intervene", on:true}`.
- `ops` devuelve 0 operaciones → armaste las capturas después de la firma, o la firma no es Java → relanza con el preset y vuelve a disparar; si sigue vacío, baja a nativo.
- `recomputed:"n/a"` → operación abierta (falta el `doFinal`), recortada o algoritmo no estándar (GCM, asimétrico) → pide `bytes:true` y verifica a mano.
- `set` responde ambiguo → el patrón casa en más de `maxHits` sitios, o hay dos módulos con el mismo nombre → usa una ruta parcial en `module` (`conscrypt/lib64/libcrypto.so`) o `allModules:true`.
- `reconstruct` con `verifiedLen:false` → falta algún tramo de bloques (ráfaga recortada por `hw`, que emite como mucho 5 eventos/s) → repite la firma o usa inline si la app lo tolera.

## Siguiente paso
- Referencia: [capturas](../mcp/capturas.md) (preset, `ops`, `diff`) y [ganchos nativos](../mcp/hooks-nativos.md) (`dump`, `insn`, `reconstruct`).
- Otras recetas de la sección Recetas: captura de red y TLS nativo.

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
