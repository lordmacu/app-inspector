# Usar la app como oráculo de firma (heap + call)

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_heap_find`, `inspector_call`, `inspector_pin`, `inspector_permission`</small>

Hoy vamos a resolver un problema incómodo: una app firma sus requests (un `X-Sign`, por ejemplo) con un algoritmo ofuscado, o metido en un `.so` o en código Go, y reproducirlo fuera de la app costaría días de ingeniería inversa. La alternativa vaga y efectiva es **no reversarlo**: encontramos el objeto que firma, ya vivo en memoria, y le pedimos a la propia app que firme lo que nosotros queramos.

Sobre la app de prueba usaremos la clase `Firmada`, cuyo método `firmar(dato)` devuelve `dato + campo`. El algoritmo es trivial a propósito; lo importante es el flujo, idéntico para uno real.

## Qué vamos a usar
- `inspector_heap_find` — encuentra instancias vivas de una clase y devuelve sus handles ([referencia](../mcp/heap-java.md)).
- `inspector_call` — ejecuta un método de la app sobre ese handle y devuelve el resultado ([referencia](../mcp/llamar-e-intervenir.md)).
- `inspector_pin` — fija el handle para que el GC no lo recolecte entre llamadas.
- `inspector_permission` — para encender «Permitir llamar» ([referencia](../mcp/primeros-pasos.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y habilitada en el Inspector.
- `inspector_call` **ejecuta código de la app**, así que exige «Permitir llamar». `inspector_heap_find` es solo lectura y no lo pide.
- El escenario `estado-retorno` carga `Firmada` y la usa una vez (`fm.campo = "c"`, `firmar("d")`). Se dispara con:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
```

Ojo: ese escenario no retiene la instancia, así que puede que el GC ya la haya recogido. Por eso el paso 5 enseña la alternativa `onNew`.

## Paso 1 — Encender «Permitir llamar»
Sin el permiso, `inspector_call` responde `isError`. Lo encendemos desde el PC, sin confirmar en el teléfono.

Le pedimos a Claude:
> «Permite llamar métodos en la app de prueba.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":true}
```

Respuesta (recortada):
```json
{"relaunch": true}
```
Si trae `relaunch:true`, la app necesita relanzarse para tener el permiso (una app abierta antes responde "Relanza la app"); si ya la abriste con él, puedes seguir.

## Paso 2 — Lanzar el escenario
Disparamos `estado-retorno` con el `am start` de arriba. Esto carga la clase `Firmada` en la app; hasta entonces, `heap_find` no tiene nada que encontrar.

## Paso 3 — Buscar la instancia viva
Le pedimos a Claude:
> «Busca instancias vivas de `com.lordmacu.fixture.api.Firmada`.»

Por debajo, Claude llama:
```text
inspector_heap_find {"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.api.Firmada"}
```

Respuesta (recortada):
```json
{
  "sessionId": 100,
  "class": "com.lordmacu.fixture.api.Firmada",
  "total": 1,
  "truncated": false,
  "objects": [
    {"handle": 1, "class": "com.lordmacu.fixture.api.Firmada", "hash": 66529380, "hashHex": "3f72864", "size": 12,
     "fields": [{"name": "campo", "type": "java.lang.String", "value": "c"}]}
  ]
}
```
Cada instancia trae un handle (`#n`). Anota el número: lo usamos como `on` en la llamada. Si la lista viene vacía, ve al paso 5.

## Paso 4 — Pedirle a la app que firme
Llamamos `firmar` sobre ese handle con un argumento nuestro. Aquí sustituimos `#1` por el handle real del paso anterior.

Le pedimos a Claude:
> «Llama `firmar("hola")` sobre la instancia #1.»

Por debajo, Claude llama:
```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}
```

Respuesta (recortada):
```json
{"status": "ok", "value": "holac", "handle": null, "exception": null, "ms": 114.9}
```
Mira `status` y `value`. Para una instancia con `campo = "c"` esperamos `holac`; con `campo` vacío, `hola`. Esa cadena la calculó **el código real de la app**, no una reimplementación nuestra.

```bash
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}'
```

## Paso 5 — Sin instancia viva: `onNew`
Si `heap_find` no devolvió nada (GC o la app aún no la creó), pedimos que el inspector cree una instancia temporal con el constructor sin argumentos. Sirve para firmadores sin estado; si el firmador necesita configuración (una clave inyectada, un contexto), la instancia nueva no la tendrá y conviene usar la viva.

```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"onNew":true}
```

Respuesta (recortada):
```json
{"status": "ok", "value": "hola", "handle": null, "exception": null, "ms": 88.7}
```
Aquí `campo` está vacío, así que `value` es `hola`.

## Paso 6 — Fijar el handle para llamar muchas veces
Si vas a firmar varias entradas, el handle puede morir con un GC («ya no existe (GC)»). Lo fijamos.

```text
inspector_pin {"pkg":"com.lordmacu.fixture","action":"pin","ref":"#1"}
```

Respuesta (recortada):
```json
{"sessionId": 100, "pinned": true, "handle": 1, "count": 1}
```
Ahora repite el paso 4 con otros argumentos. Al terminar, `inspector_pin {"pkg":"com.lordmacu.fixture","action":"unpin","ref":"all"}` suelta todo.

## Qué aprendimos
- Una instancia viva de la clase firmadora vale más que entender su algoritmo: `heap_find` la localiza y `call` la ejecuta.
- El resultado es **byte-exacto** con lo que la app enviaría, porque lo calcula la propia app.
- `onNew` es el plan B para firmadores sin estado; `pin` mantiene el handle vivo entre llamadas.
- Todo exige «Permitir llamar»; sin él, `isError`.

## La técnica (en general)
**Problema.** Quieres producir firmas válidas (un header, un token, un hash con sal secreta) pero el algoritmo está ofuscado, vive en nativo o en Go, o depende de un secreto que no sabes dónde está.

**Cuándo aplicarlo.** Sospecha de este camino cuando:
- el valor firmado no aparece en la cripto Java (el preset `crypto` no muestra HMAC/SHA del mensaje), o
- la traza muestra que el valor sale de un método que delega en JNI o en un objeto Go, o
- no necesitas firmar *fuera* del dispositivo, solo poder firmar entradas arbitrarias mientras tengas el teléfono a mano.

**Cómo.** Localiza primero la clase que firma (con la traza, `inspector_capture` con `ret:true`/`stack`, o `inspector_classes` por forma; ver [Clase ofuscada](clase-ofuscada.md)). Después `inspector_heap_find` te da la instancia viva y `inspector_call` la usa como **oráculo**: entrada tuya, salida de la app. Compáralo una vez con una petición real conocida; si coincide, el oráculo está validado.

**Cuándo basta y cuándo no.** El oráculo en vivo basta si puedes tener el dispositivo conectado y la app viva (automatización, pruebas, un servicio que firma bajo demanda). No sirve si necesitas firmar **sin dispositivo**: ahí hay que reproducir la cripto fuera, y el oráculo se convierte en tu verificador (compara tu implementación contra él). Para recuperar la clave y el algoritmo, mira [Recuperar una clave HMAC](recuperar-clave-hmac.md). Limitaciones prácticas: el método corre en el hilo de la app (`onMain` si lo exige), y con la app en segundo plano o congelada puede colgarse.

## El oráculo como servicio: endpoint HTTP y verificador
Si vas a firmar desde un script (un PoC en Python que reproduce el protocolo, por ejemplo), no hace falta reimplementar la cripto: pídele las firmas al oráculo por HTTP. `inspector_panel` levanta un servidor en `127.0.0.1` que expone cada herramienta del MCP en `POST /api/tool/<herramienta>`; `inspector_call` es, así, un firmador bajo demanda.

Le pedimos a Claude:
> «Abre el panel.»

Devuelve la URL (`http://127.0.0.1:<puerto>`). Desde tu script, POST a `inspector_call` con dos cabeceras obligatorias —`Host` y `x-inspector: 1`, el guardia del panel rechaza lo demás— y el mismo cuerpo que la tool:

```python
import requests
PORT = 8731  # el que dio inspector_panel
r = requests.post(f"http://127.0.0.1:{PORT}/api/tool/inspector_call",
    headers={"Host": f"127.0.0.1:{PORT}", "x-inspector": "1"},
    json={"pkg": "com.ejemplo", "method": "com.ejemplo.Firmador.firmar",
          "args": ["lo-que-quiero-firmar"], "on": "#1"})
print(r.json()["value"])   # la firma, calculada por la app
```
El panel debe estar abierto y «Permitir llamar» encendido; el endpoint solo escucha en `127.0.0.1`.

**Como verificador.** Cuando ya reprodujiste la cripto fuera del dispositivo, el oráculo pasa a ser tu test de regresión: para cada entrada, compara byte a byte lo que devuelve tu implementación con lo que responde el endpoint. Si todas casan, tu repro es correcto; el primer `mismatch` te dice exactamente qué entrada rompe. (Para firmas con HMAC/digest estándar, `inspector_capture ops` ya recomputa y marca `recomputed: match|mismatch` sin que pongas tu fórmula.)

## Encontrar al firmador y sus entradas
Antes de llamar al oráculo hay que saber **qué** método firma y **con qué**. Dos pasos, ambos solo-lectura:

- **Quién firma.** Captura una petición real (red), copia los bytes de la firma (el `X-Sign`) y pásalos a `inspector_find_value {text:"<firma>", where:"all"}`: te dice en qué método, captura o traza apareció ese valor, es decir, quién lo produjo. `inspector_capture diff`/`ops` además prueban hipótesis de hash/HMAC sobre los argumentos de ese método.
- **Con qué firma.** `inspector_capture {method, stack:true}` muestra los llamadores, y `inspector_state watch` sobre los campos que lee el método revela sus entradas (clave, reloj, nonce). Eso te dice si `onNew` servirá (firmador sin estado) o si necesitas la instancia viva, y qué datos tendría que aportar un repro sin dispositivo.

## Consejos
- Valida el oráculo contra una firma real capturada antes de fiarte de él.
- Si hay varias instancias, prueba con cada handle; compara `fields` con `inspector_object` para elegir la configurada.
- Si el método tiene sobrecargas, el error lista las candidatas: pasa `sig` (firma JNI) para elegir.
- Argumentos binarios: `{"hex":"…"}` o `{"bytes":"<base64>"}` en `args`.
- Ajusta `timeoutSeconds` si el firmador es lento.
- Termina con `inspector_undo_all` y desactiva «Permitir llamar» si ya no lo necesitas.

## Errores típicos
- `isError` en `inspector_call` → falta «Permitir llamar» → paso 1.
- `heap_find` vacío → la clase no está cargada o la instancia ya no existe → lanza el escenario o usa `onNew`.
- «ya no existe (GC)» → handle sin fijar → `inspector_pin`.
- Valor distinto del real con `onNew` → la instancia nueva no tiene el estado (clave/campo) de la viva → usa `heap_find`.
- Cuelga con la app en segundo plano → el hilo está pausado → ponla en primer plano.

## Siguiente paso
- [Recuperar una clave HMAC y reconstruir una firma](recuperar-clave-hmac.md) para reproducir la firma sin dispositivo.
- Referencias: [heap Java](../mcp/heap-java.md) y [llamar métodos e intervenir](../mcp/llamar-e-intervenir.md).

<!-- VERIFICAR:
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":true}'
inspector tool heap_find '{"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.api.Firmada"}'
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}'
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"onNew":true}'
inspector tool pin '{"pkg":"com.lordmacu.fixture","action":"pin","ref":"#1"}'
inspector tool pin '{"pkg":"com.lordmacu.fixture","action":"unpin","ref":"all"}'
-->
