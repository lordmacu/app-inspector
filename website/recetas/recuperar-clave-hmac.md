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
<!-- SALIDA-REAL: inspector_launch -->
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
`ops` entrega un registro por operación `{ id, class, algorithm, steps, input, output, key, recomputed }`. Pedimos solo `Mac.doFinal`, con los bytes en base64.

Le pedimos a Claude:
> «Muéstrame las operaciones HMAC capturadas, con la clave y los bytes.»

Por debajo, Claude llama:
```text
inspector_capture {"pkg":"com.lordmacu.fixture","action":"ops","method":"javax.crypto.Mac.doFinal","bytes":true,"limit":10}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_capture ops -->
```
Qué mirar:
- `algorithm` = `HmacSHA256`; hay **dos** operaciones `Mac` (una por hilo, `tid` distinto).
- `key` trae la clave (en base64; decodificada es el texto `fx-clave-hmac-2026`), `input` el mensaje completo (las dos mitades de los dos `update` ya unidas) y `output` la firma de 32 bytes.
- `recomputed: "match"` significa que el PC recalculó el HMAC-SHA256 con esa clave y esa entrada y coincide con la salida: **la reconstrucción de la firma está verificada**. Si ves `n/a`, la operación está abierta, recortada o el algoritmo no es estándar.

Con eso ya puedes calcular la firma fuera de la app (en cualquier lenguaje: `HMAC-SHA256(clave, mensaje)`). Para ver también el SHA-256 suelto, repite con `"method":"java.security.MessageDigest.digest"`.

```bash
inspector tool capture '{"pkg":"com.lordmacu.fixture","action":"ops","method":"javax.crypto.Mac.doFinal","bytes":true,"limit":10}'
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
<!-- SALIDA-REAL: inspector_permission -->
```
Debe quedar encendida la puerta `intervene`. Queda anotado en el log de intervenciones.

## Paso 5 — Enganchar SHA-256 por patrón de instrucciones
Todo HMAC-SHA256 acaba llamando a la función de bloque de SHA-256. Si el `.so` no tiene símbolos, `insn:"sha256"` la localiza por su patrón de instrucciones ARMv8 (`SHA256H`/`H2`/`SU0`/`SU1`) y engancha su entrada. El `dump` `x0,x1:8192,x2` vuelca el estado (`x0`, sirve para agrupar por contexto), el buffer a hashear (`x1`) y su largo (`x2`).

Le pedimos a Claude:
> «Engancha el bloque SHA-256 nativo y vuelca estado, buffer y largo.»

Por debajo, Claude llama:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcrypto.so","insn":"sha256","dump":"x0,x1:8192,x2","hw":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_native_hook set -->
```
Un `set` correcto devuelve `{sessionId, id, address, where, category:"nhook", applied:"now"}`. Si la app aún no estaba viva devuelve `applied:"relaunch"` e `id:null`: queda guardado y se arma en el próximo lanzamiento. Usamos `hw:true` (breakpoint de hardware) para no parchear `.text`, lo prudente con libs que vigilan su integridad.

Ahora provocamos de nuevo la firma:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
```

Y miramos los disparos crudos:

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook","limit":20}
```

```json
<!-- SALIDA-REAL: inspector_events nhook -->
```
Cada evento trae los registros volcados y los bytes del buffer. Son bloques sueltos de 64 bytes: legibles, pero incómodos. Para eso existe `reconstruct`.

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
<!-- SALIDA-REAL: inspector_native_hook reconstruct -->
```
Qué mirar:
- `digests[]`: un `messageHex` por contexto, con `verifiedLen:true` si se pudo comprobar el largo contra el padding. `verifiedLen:false` significa que falta algún tramo: **nunca** devuelve basura, te avisa.
- `hmac.keyHex`: la clave. `hmac.crosschecked` indica si ipad y opad coinciden entre sí. Compara `keyHex` con la clave que ya viste por el camino Java: deben ser la misma.

Al terminar, limpia los ganchos:

```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
```

```json
<!-- SALIDA-REAL: inspector_native_hook clear -->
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
inspector tool capture '{"pkg":"com.lordmacu.fixture","action":"ops","method":"javax.crypto.Mac.doFinal","bytes":true,"limit":10}'
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcrypto.so","insn":"sha256","dump":"x0,x1:8192,x2","hw":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario crypto-ops
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook","limit":20}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"reconstruct","algo":"hmac-sha256","session":"live"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
-->
