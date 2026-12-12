# Cuando la red va por Go (gomobile)

<!-- CONCEPTUAL -->

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_modules`, `inspector_heap_find`, `inspector_methods`, `inspector_call`, `inspector_native_find`</small>

Hoy vamos a ver qué hacer cuando abrimos una app, miramos `inspector_network` y no aparece nada, aunque la app claramente habla con un servidor. Una causa frecuente: la capa de red está escrita en Go y empaquetada con gomobile. Ese código no pasa por OkHttp ni por Conscrypt, así que los ganchos Java no lo ven.

Esta receta es **conceptual**: la app de prueba del repo no usa Go, así que los pasos van sobre una app imaginaria, `com.example.app`, y no hay salidas reales. Lo que importa es la técnica.

## Qué vamos a usar
- `inspector_modules` — para ver las `.so` cargadas y reconocer la de Go ([memoria nativa](../mcp/memoria-nativa.md)).
- `inspector_heap_find` — para encontrar el objeto Java que envuelve al código Go ([heap Java](../mcp/heap-java.md)).
- `inspector_methods` — para listar los métodos de ese wrapper ([heap Java](../mcp/heap-java.md)).
- `inspector_call` — para usar el wrapper como oráculo de firma ([llamar e intervenir](../mcp/llamar-e-intervenir.md)).
- `inspector_native_find` — para buscar el claro en memoria nativa ([memoria nativa](../mcp/memoria-nativa.md)).

## Preparación
- Una app habilitada en el Inspector, con el paquete de ejemplo `com.example.app`.
- Para el paso del oráculo, la puerta «Permitir llamar»: `inspector_permission {"pkg":"com.example.app","permission":"call","on":true}`.
- Lanza la app con traza para tener sesión viva.

## Paso 1 — Notar que la red no se ve
Lanzamos la app y la usamos un rato. Si `inspector_network` sale vacío (o casi) pese a que la app carga datos, sospechamos de red nativa.

Le pedimos a Claude:
> «Lanza com.example.app con traza y dime si ves peticiones de red.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.example.app","trace":true}
inspector_network {"pkg":"com.example.app"}
```

Sin peticiones, la red no está en OkHttp/HttpURLConnection. Puede ser BoringSSL nativo, o Go.

## Paso 2 — Reconocer a Go en los módulos
Pedimos la lista de módulos cargados y buscamos `libgojni.so` (o `libgojni*`, o una `.so` grande tipo `lib*_go.so`).

Le pedimos a Claude:
> «Lista los módulos de com.example.app y dime si hay algo de Go.»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.example.app"}
```

Si aparece `libgojni.so`, hay un runtime de Go dentro de la app. Además, el MCP te ayuda: cuando una respuesta de `inspector_modules`, `inspector_classes`, `inspector_methods` o `inspector_heap_find` menciona `libgojni`, `libmg*.so`, `go.Seq`, `incGoObjectRef` o `refnum`, añade un campo `hint` avisando de que la app carga Go (gomobile) y resumiendo esta misma receta.

## Paso 3 — Encontrar el wrapper Java
gomobile genera clases Java que sirven de puente hacia Go: la base se llama `go.Seq` y los paquetes de la app suelen salir con el nombre del módulo/paquete Go (por ejemplo `demo.GoBridge`). Buscamos instancias vivas de la clase wrapper.

Le pedimos a Claude:
> «Busca en el heap instancias de la clase wrapper de Go, la que cuelga de go.Seq.»

Por debajo, Claude llama:
```text
inspector_heap_find {"pkg":"com.example.app","class":"demo.GoBridge","max":5}
```

El nombre `demo.GoBridge` es un ejemplo inventado: usa el que veas en el `hint` o en la lista de clases. Cada instancia viene con un handle `#n`.

## Paso 4 — Elegir el método que firma
Listamos los métodos del wrapper y buscamos uno que reciba lo que la app firma (URL, cuerpo, parámetros) y devuelva `String` o `byte[]`.

Le pedimos a Claude:
> «Lista los métodos de esa clase y dime cuáles devuelven String o byte[].»

Por debajo, Claude llama:
```text
inspector_methods {"pkg":"com.example.app","class":"demo.GoBridge"}
```

## Paso 5 — Usar el wrapper como oráculo
Con el permiso «Permitir llamar» encendido, llamamos al método sobre el handle del paso 3 con los mismos argumentos que vimos usar a la app. Si devuelve la firma correcta, tenemos un oráculo: podemos pedirle firmas para entradas nuevas sin entender el código Go.

Le pedimos a Claude:
> «Llama a ese método sobre el handle #12 con estos argumentos y muéstrame el resultado.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.example.app","permission":"call","on":true}
inspector_call {"pkg":"com.example.app","method":"demo.GoBridge.sign","on":"#12","args":["/api/items?page=1"]}
```

Cuidado: llamar a Go desde fuera puede tocar contadores internos o el `refnum` de los objetos de `go.Seq`. Haz pocas llamadas y comprueba que la app sigue estable.

## Paso 6 — La otra vía: memoria nativa
Si no hay wrapper útil (o quieres ver el tráfico, no solo la firma), vamos a la memoria nativa. Ubicamos la `.so` de Go con `inspector_modules` y buscamos en ella un texto que sepamos que viaja en claro, como un dominio o un nombre de parámetro.

Le pedimos a Claude:
> «Busca el texto "/api/items" en la memoria de libgojni.so.»

Por debajo, Claude llama:
```text
inspector_native_find {"pkg":"com.example.app","pattern":"/api/items","text":true,"module":"libgojni.so"}
```

Las direcciones que devuelva son candidatas: de ahí se engancha con hooks nativos o `memcap` (ver la receta de memoria y el manual de red nativa).

```bash
inspector tool native_find '{"pkg":"com.example.app","pattern":"/api/items","text":true,"module":"libgojni.so"}'
```

## La técnica (en general)
**Problema.** Los ganchos Java (OkHttp, `HttpURLConnection`, Conscrypt) y el TLS nativo de la libssl del sistema solo ven tráfico que pasa por ellos. Un binario Go trae su propio `crypto/tls` en Go puro, no usa BoringSSL ni `SSL_read`/`SSL_write`, y habla con el kernel por sus propios syscalls. Desde Java solo se ve un puente fino: gomobile empaqueta todo en `libgojni.so` y expone unas pocas clases `go.Seq` y los wrappers de cada módulo Go.

**Cómo reconocerlo en cualquier app.** (1) La red «no existe» para `inspector_network` aunque la app funcione; (2) `inspector_modules` muestra `libgojni.so` u otra `.so` grande de Go; (3) al enganchar una dirección en ella, el nombre sale como función Go (`crypto/tls.(*Conn).Read`, `main.*`), porque el inspector los lee del `.gopclntab` aunque el binario esté stripped; (4) el MCP añade el `hint` de gomobile.

**Dos vías.**
1. **Wrapper Java como oráculo** (la más barata): si lo que buscas es una firma o un valor calculado, no hace falta descifrar Go. Encuentra el wrapper con `inspector_heap_find`, el método con `inspector_methods` y llámalo con `inspector_call` (requiere «Permitir llamar»). Es una caja negra que responde a tus entradas.
2. **Memoria nativa**: para el tráfico en claro, `inspector_native_find` ubica constantes o textos en la `.so`, y `memcap` captura el claro si el runtime lo mueve con `memcpy`/`memmove`. Engancha por nombre de función Go solo si lo anterior no basta; Go no usa la ABI de C, así que conviene `--hw` y `--stack` para encontrar el buffer.

Honestamente: no hay un «capturar TLS de Go» de un botón como el de BoringSSL. Por eso se empieza por el oráculo si basta, y por memcap si necesitas el stream.

## Qué aprendimos
- Red vacía en `inspector_network` con la app funcionando = red fuera de Java.
- `libgojni.so`, `go.Seq`, los wrappers de módulo Go y el `hint` del MCP delatan a gomobile.
- Un wrapper Java es una puerta: con `inspector_call` se convierte en oráculo de firma.
- Para el claro del tráfico, memoria nativa (`inspector_native_find`, `memcap`).

## Consejos
- Mira el `hint` de las respuestas de módulos, clases y métodos: ya resume la receta.
- Prueba primero el oráculo; es lo más barato y no requiere entender Go.
- Usa los mismos argumentos que viste usar a la app; si no los conoces, captúralos antes con hooks Java sobre el wrapper.
- Acota `inspector_native_find` con `module` para que sea rápido.
- Pocas llamadas a Go: pueden tocar contadores o `refnum`.
- Si el handle desaparece, repite `inspector_heap_find`: el GC pudo recolectarlo (`pin` en `inspector_call` fija el objeto devuelto).

## Errores típicos
- `inspector_call` responde error de permiso → «Permitir llamar» está apagado → `inspector_permission {"pkg":"com.example.app","permission":"call","on":true}`.
- El `hint` dice que no se puede llamar al wrapper → sesión de solo lectura → usa la vía de memoria nativa.
- `inspector_heap_find` no encuentra instancias → el wrapper aún no se creó → usa la app hasta que dispare la red y repite.
- `inspector_native_find` no halla el texto → viaja cifrado o fragmentado → busca otra constante o usa `memcap`.

## Siguiente paso
- [Capturar la red](capturar-red.md) para el caso en que sí pasa por Java o BoringSSL.
- [Cripto en memoria](cripto-en-memoria.md) para localizar la firma por patrones.
- Referencia: [memoria nativa](../mcp/memoria-nativa.md) y [llamar e intervenir](../mcp/llamar-e-intervenir.md).
