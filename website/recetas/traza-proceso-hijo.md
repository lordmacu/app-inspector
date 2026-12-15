# Trazar el motor que corre en un proceso hijo (`:catalog`, `:streaming`…)

<small>Nivel: Avanzado · ⏱ ~10 min · Herramientas: `inspector_modules`, `inspector_launch`, `inspector_trace`, `inspector_network`</small>

Hoy vamos a resolver un caso que despista mucho: lanzas la app con traza, la navegas, das Play… y la traza casi no muestra nada de la red ni de la cripto que esperabas. No es que la app no haga nada: es que **su motor no corre en el proceso principal**. Muchas apps (reproductores, agregadores, clientes de streaming) arrancan el trabajo pesado —descarga del catálogo, firma de peticiones, DRM— en un **proceso hijo** aparte, con nombre `paquete:sufijo` (por ejemplo `com.example.app:catalog` o `:streaming`). La traza del proceso principal no ve ese proceso. La solución es decirle al `launch` que también se adjunte al hijo.

## Qué vamos a usar
- `inspector_modules` con `procs:true` — lista los procesos vivos de la app para descubrir el hijo ([referencia](../mcp/memoria-nativa.md)).
- `inspector_launch` con `procs` — además del principal, adjunta la traza a los procesos hijo que le indiques ([referencia](../mcp/primeros-pasos.md)).
- `inspector_trace` / `inspector_network` — para confirmar que ahora sí ves lo que pasa en el hijo ([referencia](../mcp/traza-y-estado.md), [red](../mcp/red.md)).

## Preparación
- La app instalada y **habilitada** en App Inspector.
- No hace falta ninguna puerta de permiso: trazar es observación.
- Necesitas un daemon del Inspector que soporte adjuntar procesos hijo. Si es viejo, el `launch` con `procs` se rechaza con «esta versión del Inspector no soporta/rechazó los argumentos»: actualiza el Inspector del teléfono.
- Los valores de abajo (`com.example.app`, `:catalog`, pids) son ilustrativos: sustitúyelos por los de tu app.

## Cómo reconocer que el motor está en otro proceso

Síntomas típicos:

- Lanzas con `trace:true`, navegas y la traza del paquete principal queda casi vacía justo cuando esperabas actividad de red.
- [inspector_network](../mcp/red.md) no muestra las peticiones de catálogo/stream que sabes que ocurren.
- En `adb shell ps -A | grep <paquete>` ves **dos o más** líneas: una con el nombre del paquete y otra con `paquete:algo`.

Ese `paquete:algo` es el proceso hijo donde vive el motor.

## Paso 1 — Descubrir los procesos de la app

Le pedimos a Claude:
> «¿Qué procesos tiene com.example.app corriendo?»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.example.app","procs":true}
```

Respuesta:
```json
{
  "processes": [
    {"pid": 1018, "ppid": 901, "name": "com.example.app", "main": true},
    {"pid": 1547, "ppid": 901, "name": "com.example.app:catalog", "main": false}
  ]
}
```

El que trae `main:false` y nombre `…:catalog` es el hijo que nos interesa. Si no aparece todavía, puede que no haya spawneado aún: ábre la pantalla que lo dispara (p. ej. entra al catálogo o da Play) y vuelve a pedir la lista.

## Paso 2 — Lanzar trazando el principal **y** el hijo

Ahora relanzamos pidiendo que el agente entre también en `:catalog`. El daemon lo **vigila y le inyecta el agente en cuanto spawnea** —aunque el hijo no arranque hasta que des Play—, y crea una sesión por proceso.

Le pedimos a Claude:
> «Relanza com.example.app con traza y adjúntate también al proceso :catalog.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.example.app","trace":true,"procs":"com.example.app:catalog","wait":true,"waitSeconds":60}
```

`procs` admite varios procesos separados por coma (hasta 8), con el **nombre completo** (`paquete`, `paquete:sufijo` o `paquete.algo` de la misma app). Un nombre de otra app, o un sufijo mal escrito, se rechaza.

El `wait` espera a que quede grabando el **proceso principal**; el hijo se engancha cuando aparezca, así que dale tiempo (sube `waitSeconds`) y, si el hijo arranca al dar Play, hazlo dentro de esa ventana.

## Paso 3 — Confirmar que ves el hijo

Dispara la acción que usa el motor (entra al catálogo, da Play) y mira la traza y la red. Cada proceso tiene su propia sesión; con [inspector_sessions](../mcp/primeros-pasos.md) ves los ids, y [inspector_trace](../mcp/traza-y-estado.md) / [inspector_network](../mcp/red.md) te muestran ahora la actividad que antes faltaba —la firma de peticiones, las llamadas HTTP del catálogo, el handshake del stream— porque ocurren en `:catalog`, no en el principal.

## La técnica (en general)

**Problema.** Android permite que una app corra componentes en procesos separados (`android:process=":catalog"` en el manifiesto). Es habitual para aislar un motor pesado o para ocultarlo: el código sensible (protocolo de red, cripto, DRM) vive en un `.jar`/clase que solo se carga en ese proceso hijo. Un agente que solo entra al proceso principal no ve nada de eso.

**Por qué no basta el principal.** La traza, la red y el heap son por proceso: el agente del principal y el del hijo son instancias distintas, con sesiones distintas. No hay forma de «ver el hijo desde el principal».

**La palanca.** `procs` en `inspector_launch` separa "qué app lanzo" de "en qué procesos entro". El daemon registra cada nombre pedido y, con un watcher por proceso, espera a que ese hijo aparezca (puede ser mucho después del arranque, al dar Play) y le inyecta el agente ahí mismo.

**Dos cosas que no hace:**

- **No se combina con `late`.** El camino `late` (adjuntarse a una app ya abierta sin relanzar) solo toca el proceso principal e ignora `procs`. Si tu app tiene *a la vez* anti-tamper (que exige `late`) y el motor en un hijo, hoy toca elegir: o entras tarde al principal, o relanzas para cazar el hijo. Ve [Entrar a una app con anti-tamper (late-attach)](anti-tamper-late.md).
- **No hace falta para solo leer memoria.** Si no quieres *trazar* el hijo sino nada más leer su memoria nativa (buscar una clave, volcar un `.so`, escanear cripto), no necesitas `procs`: pásale el `pid` del hijo a [inspector_modules](../mcp/memoria-nativa.md), `inspector_native_read`, `inspector_native_find` o `inspector_native_crypto_scan`. Esas leen por `pid` vía root, sin agente ni sesión.

## Qué aprendimos
- Si la traza del principal queda vacía donde esperabas actividad, sospecha de un proceso hijo (`paquete:sufijo`).
- `inspector_modules {procs:true}` lista los procesos vivos de la app y marca cuál es `main`.
- `inspector_launch {procs:"…"}` traza el principal y los hijos indicados; el daemon engancha cada hijo cuando spawnea, con una sesión por proceso.
- Traza/red/heap son por proceso: cada uno tiene su propia sesión.
- `procs` no se mezcla con `late`; y para solo leer memoria del hijo basta el `pid`.

## Consejos
- Descubre el nombre exacto del hijo con `inspector_modules {procs:true}` antes de escribirlo en `procs`: un sufijo mal escrito se rechaza.
- Si el hijo arranca al dar Play, sube `waitSeconds` y haz el Play dentro de esa ventana para no perderte su arranque.
- Varios hijos a la vez: sepáralos por coma (`"com.example.app:catalog,com.example.app:player"`), hasta 8.
- Para ver el arranque del hijo con [inspector_state](../mcp/traza-y-estado.md), vigila antes del launch.

## Errores típicos
- `launch` con `procs` se rechaza con «esta versión del Inspector no soporta/rechazó los argumentos» → el daemon del teléfono es viejo o el nombre del proceso es inválido → actualiza el Inspector y usa el nombre completo (`paquete:sufijo`).
- El hijo no aparece en `inspector_modules {procs:true}` → aún no spawneó → abre la pantalla que lo dispara (catálogo, Play) y vuelve a listar.
- Lanzaste con `procs` pero la traza del hijo sigue vacía → el hijo arrancó fuera de la ventana de `wait` → sube `waitSeconds` y dispara la acción dentro de ella.
- Querías solo leer una clave del hijo y te complicaste con `procs` → para memoria nativa basta el `pid` en `native_read`/`native_find`.

## Siguiente paso
- [Entrar a una app con anti-tamper (late-attach)](anti-tamper-late.md)
- [Buscar una clave o una palabra en memoria](buscar-en-memoria.md)
- [inspector_launch, procs: referencia](../mcp/primeros-pasos.md)

<!-- VERIFICAR:
Sustituye com.example.app y :catalog por una app real con proceso hijo.
inspector tool inspector_modules '{"pkg":"<pkg>","procs":true}'
inspector tool inspector_launch '{"pkg":"<pkg>","trace":true,"procs":"<pkg>:catalog","wait":true,"waitSeconds":60}'
inspector tool inspector_sessions '{"pkg":"<pkg>"}'
inspector tool inspector_trace '{"pkg":"<pkg>"}'
Nota: el fixture no tiene proceso hijo; esta receta no se reproduce con com.lordmacu.fixture.
-->
