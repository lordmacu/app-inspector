# Congelar un proceso en el primer hit (freeze-on-hit)

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_permission`, `inspector_modules`, `inspector_native_hwbp_watch`, `inspector_native_hwbp_poll`, `inspector_native_read`, `inspector_native_hwbp_resume`, `inspector_native_hwbp_stop`</small>

Hoy vamos a detener un proceso en el instante exacto en que escribe un dato nativo, mirarlo con calma mientras está quieto y luego dejarlo seguir. Lo hacemos sin inyectar agente y sin `ptrace`, así que un anti-tamper que vigile `TracerPid` no se entera. Importa porque muchos valores cambian cientos de veces por segundo: muestrear "a ojo" casi siempre llega tarde.

## Qué vamos a usar
- `inspector_permission` — para encender «Permitir intervenir», que exigen `stop:true` y `resume` ([referencia](../mcp/primeros-pasos.md)).
- `inspector_modules` — saca el pid y la base de la `.so` ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_watch` con `stop:true` — breakpoint/watchpoint de hardware que congela el proceso en el primer hit ([referencia](../mcp/hwbp.md)).
- `inspector_native_hwbp_poll` — lee el hit capturado ([referencia](../mcp/hwbp.md)).
- `inspector_native_read` — lee la memoria con el proceso parado ([referencia](../mcp/memoria-nativa.md)).
- `inspector_native_hwbp_resume` y `inspector_native_hwbp_stop` — reanudan el proceso y limpian ([referencia](../mcp/hwbp.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector.
- «Permitir intervenir» encendido (lo hacemos en el Paso 1): sin él, `stop:true` y `resume` responden `isError`.
- Dispara el escenario `estado-nativo`: carga `libcronet_fx.so`, loguea la dirección de la variable nativa `fx_estado` y le escribe 1..50 cada 100 ms desde un hilo propio (dura ~5 s):

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

- Lo relanzamos más adelante: el watch se arma **antes** de la escritura que queremos atrapar.

## Paso 1 — Dar permiso para intervenir
Congelar un proceso es una intervención (le mandamos `SIGSTOP`), así que la puerta debe estar abierta.

Le pedimos a Claude:
> «Activa "Permitir intervenir" para com.lordmacu.fixture.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Respuesta (recortada):
```json
{"allowed":true,"relaunch":true}
```
Queda registrado en el log de intervenciones. Al terminar la receta puedes apagarlo con `"on":false`.

## Paso 2 — Sacar el pid y la dirección a vigilar
Necesitamos el pid del proceso y una dirección dentro de la `.so` del fixture. La dirección de `fx_estado` el escenario la escribe en el log.

Le pedimos a Claude:
> «Lista los procesos de com.lordmacu.fixture y los módulos del principal.»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Respuesta (recortada):
```json
{"processes":[{"pid":22128,"ppid":905,"name":"com.lordmacu.fixture","main":true}]}
```
Busca el proceso con `main:true` y anota su `pid` (en la receta usamos `12345`; sustitúyelo). Ahora los módulos:

```text
inspector_modules {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
{
  "sessionId": null,
  "pid": 22128,
  "modules": [
    {"name": "boot.oat", "base": "0x71b24000", "size": 15945728, "path": "/data/misc/apexdata/com.android.art/dalvik-cache/arm64/boot.oat"},
    {"name": "app_process64", "base": "0x60cac57000", "size": 20480, "path": "/system/bin/app_process64"},
    "… (recortado: 167 módulos)"
  ],
  "truncated": true
}
```
La lista va recortada y `libcronet_fx.so` no aparece por nombre: va mapeada desde `base.apk` (por eso las lecturas de esta receta salen con `module: null`). No importa: la dirección que vigilaremos sale del log. Y la dirección exacta sale del log:

```bash
adb logcat -d | grep "estado-nativo dir="
```

Verás algo como `estado-nativo dir=0x7a1b2c3d40`. Con ASLR cambia en cada arranque: léela siempre tras lanzar.

## Paso 3 — Armar el watch con `stop:true`
Vigilamos **escrituras** (`type:"w"`) de 4 bytes sobre `fx_estado` y le pedimos que congele el proceso en el primer hit. `followThreads` re-engancha hilos nuevos: el que escribe nace al arrancar el escenario.

Le pedimos a Claude:
> «Vigila las escrituras en esa dirección y congela el proceso en la primera.»

Por debajo, Claude llama:
```text
inspector_native_hwbp_watch {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","type":"w","len":4,"count":1,"stop":true,"followThreads":true,"timeoutMs":60000}
```

Respuesta (recortada):
```json
{"token": "24765:hwbp-159719767540944.ndjson"}
```
Devuelve un `token` y vuelve enseguida: el watch corre en segundo plano en el daemon (hasta 10 minutos). Aquí el hwbp vive en **otro proceso** (el daemon root) y observa el de la app por su `pid`: nada se inyecta en el fixture.

## Paso 4 — Disparar el hit y confirmar que quedó congelado
Relanza el escenario (el comando de Preparación): su hilo nuevo escribe `fx_estado`, el watch lo engancha en el siguiente rescaneo (≤ ~250 ms) y, en la primera escritura, el proceso se congela. Consulta:

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{
  "done": true,
  "samples": [
    {"tid": 24790, "pc": "0x7b3d864774", "sp": "0x7b39a34ff0", "x": ["0xb400007bacae4940", "0x6a120e28", "0x1", "… (recortado)"]}
  ]
}
```
Qué mirar: `done:true`, un `sample` con `tid`, `pc` (la instrucción de `libcronet_fx.so` que escribió; cae en el mapeo de `base.apk`) y los registros. El `token` real es el que devolvió el Paso 3. Mientras el proceso esté congelado, el log del escenario deja de avanzar y la app no responde: es lo esperado.

## Paso 5 — Inspeccionar con calma
Con el proceso parado el estado no cambia. Leemos `fx_estado` dos veces, separadas por unos segundos: debe dar lo mismo.

Le pedimos a Claude:
> «Lee 4 bytes en esa dirección.»

Por debajo, Claude llama:
```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":4}
```

Respuesta (recortada):
```json
{"sessionId": null, "pid": 22128, "address": "0x7b3d8669c0", "length": 4, "module": null, "hex": "01 00 00 00", "ascii": "...."}
```
Los bytes (little-endian) son el valor recién escrito, aquí `01 00 00 00` = 1 (la primera escritura). Léelo otra vez y comprueba que no se movió: sin congelar, cambiaría cada 100 ms. Esta es la ventaja: puedes leer estructuras enteras, punteros y buffers sin que muten bajo tus pies.

## Paso 6 — Reanudar y limpiar
Primero reanudamos (`SIGCONT`, se identifica por `pid`) y luego limpiamos el archivo del watch.

Le pedimos a Claude:
> «Reanuda el proceso y borra el watch.»

Por debajo, Claude llama:
```text
inspector_native_hwbp_resume {"pkg":"com.lordmacu.fixture","pid":12345}
```

```json
{"resumed": true}
```
Devuelve `{resumed:true}`. Ahora el escenario sigue escribiendo; una lectura nueva da un valor mayor (aquí `2c` = 44):

```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a1b2c3d40","length":4}
```

```json
{"sessionId": null, "pid": 22128, "address": "0x7b3d8669c0", "length": 4, "module": null, "hex": "2c 00 00 00", "ascii": ",..."}
```

```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{"stopped": true}
```
Devuelve `{stopped:true}`.

## La técnica (en general)
**Problema.** Quieres examinar un proceso justo cuando ejecuta cierta función o toca cierto dato, pero (a) la app tiene anti-tamper que detecta `ptrace`/`TracerPid` o un agente inyectado y se cierra, y (b) el estado cambia demasiado rápido para leerlo "en caliente".

**Cuándo aplicarla.** En cualquier app release donde ya sabes **dónde** mirar (una función de cifrado, un buffer, una variable de estado) y necesitas una instantánea coherente: claves y buffers en memoria en el momento exacto, o la pila de llamadores de quien escribe. Si basta con ver *que* ocurre, muestrea (un watch normal con `count`); congela cuando necesitas leer **varias** cosas coherentes entre sí tras el hit.

**La palanca.** `inspector_native_hwbp_watch` usa `perf_event_open` desde root: el kernel arma el breakpoint de hardware sobre los hilos del proceso objetivo, sin `ptrace` y sin tocar `TracerPid`, y todo sucede **entre procesos** (el ayudante root observa a la app por su pid; no hay nada dentro de ella). Con `stop:true`, en el primer hit contado el ayudante manda `SIGSTOP` al proceso. Otro `SIGCONT` (`inspector_native_hwbp_resume`) lo reanuda. Para sacar la dirección: `inspector_modules` (base + offset) o `inspector_native_crypto_scan` si buscas cripto.

**Límites.** El `SIGSTOP` cae microsegundos a milisegundos **después** del hit: sirve para estado persistente (heap, estructuras vivas), no para un buffer efímero de pila. Un proceso congelado mucho tiempo acaba en ANR o en un cierre por el sistema.

## Qué aprendimos
- Un breakpoint de hardware por `perf` observa otro proceso sin `ptrace`, sin agente y sin cambiar `TracerPid`.
- `stop:true` congela el proceso entero en el primer hit; `resume` lo reanuda por `pid`.
- Congelar y reanudar exigen «Permitir intervenir»; observar (poll, read) no.
- Congelado, las lecturas son estables: dos lecturas seguidas dan el mismo valor.

## Consejos
- Arma el watch **antes** de provocar la acción; luego dispara el escenario.
- Lee todo lo que necesites antes de `inspector_native_hwbp_stop`: también reanuda el proceso si quedó congelado.
- Deja el `timeoutMs` justo: si vence sin hit, no se congela nada.
- Si la función se llama mucho, acota con `filter` (p. ej. `x2:eq:20`) para congelar solo en la llamada que importa.
- Añade `deref` (p. ej. `x0:0:32`) para volcar el argumento en el mismo hit, y `stack` para ver los llamadores.
- No dejes el proceso parado mientras piensas: lee y reanuda, o la app se cuelga.

## Errores típicos
- `isError` al usar `stop:true` o `resume` → falta «Permitir intervenir» → `inspector_permission` con `intervene` y `on:true`.
- `opened:0` / sin samples → el bp no se pudo poner o la escritura ya pasó → mira `errno`, y relanza el escenario con el watch armado.
- Nunca se congela → la dirección no es la correcta (ASLR cambió) o el hilo escritor no se enganchó → relee la dirección del log y usa `followThreads:true`.
- La app se queda colgada tras la receta → olvidaste reanudar → `inspector_native_hwbp_resume` con el `pid`.
- `token` inválido → debe tener forma `<n>:hwbp-<n>.ndjson`: usa el que devolvió el watch.

## Siguiente paso
- [Localizar criptografía en memoria nativa](cripto-en-memoria.md)
- [HW breakpoints sin ptrace: referencia](../mcp/hwbp.md)
- [Memoria nativa: referencia](../mcp/memoria-nativa.md)

<!-- VERIFICAR:
Sustituye <PID> por el pid main, <DIR> por la dirección del log (estado-nativo dir=0x...) y <TOKEN> por el token devuelto por el watch.
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
adb logcat -d | grep "estado-nativo dir="
inspector tool inspector_native_hwbp_watch '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","type":"w","len":4,"count":1,"stop":true,"followThreads":true,"timeoutMs":60000}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_hwbp_resume '{"pkg":"com.lordmacu.fixture","pid":<PID>}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
Nota: el escenario termina a los ~5 s; si el proceso queda congelado, ANR posible: reanudar rápido. Si la 1ª lectura tras el relanzamiento ya no ve el hit (escenario terminó antes), repite con el watch armado antes del am start. Los tokens/pids de los bloques text son de ejemplo; el test solo valida el esquema.
-->
