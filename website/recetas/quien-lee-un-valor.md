# ¿Quién lee este valor? Watchpoints de hardware

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_native_trace_value`, `inspector_native_hwbp_poll`, `inspector_native_hwbp_stop`, `inspector_modules`, `inspector_native_read`</small>

Hoy vamos a cambiar la pregunta. Cuando miras memoria nativa lo natural es preguntar «¿qué vale esto?», pero en una librería sin símbolos esa respuesta casi nunca te dice qué hace el código. La pregunta que sí te lo dice es «¿quién lo toca?»: si pones un watchpoint de hardware sobre una constante, una clave o un flag, el procesador te entrega el `pc` exacto de la instrucción que lo lee o lo escribe, y con él, la función y el `.so` que buscabas.

## Qué vamos a usar
- [`inspector_modules`](../mcp/memoria-nativa.md) — para sacar el `pid` del proceso y la base de cada `.so` (y así traducir un `pc` a módulo + offset).
- [`inspector_native_trace_value`](../mcp/memoria-nativa.md) — localiza el valor (por dirección o por bytes) y arma un watchpoint de lectura/escritura que sigue a los hilos nuevos.
- `inspector_native_hwbp_poll` y `inspector_native_hwbp_stop` — consultan los accesos capturados y desarman el watchpoint.
- `inspector_native_read` — para leer el valor y confirmar lo que vimos.

## Preparación
- App de prueba instalada y habilitada en el Inspector. Todo lo de esta receta es solo lectura (`stop:true` sí exige «Permitir intervenir»; aquí no lo usamos, está en [congelar un proceso](congelar-proceso.md)).
- Dispositivo con root. Los watchpoints usan `perf_event_open` desde root: no hace falta agente, no se cambia `TracerPid` y la app no se entera. En un teléfono físico suele exigir SELinux en `permissive`; el emulador no.
- El escenario `estado-nativo` carga `libcronet_fx.so`, loguea la dirección de su variable `fx_estado` (`estado-nativo dir=0x…`) y le escribe 1..50 cada 100 ms. Relanzarlo repite las escrituras **en la misma dirección**: así armamos el watchpoint entre dos corridas.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

## Paso 1 — Primera corrida: sacar la dirección y el pid
Lanzamos el escenario una vez solo para que la librería se cargue y la app nos diga dónde vive la variable.

```bash
adb logcat -d | grep "estado-nativo dir="
```

Anota la dirección (`0x…`). Ahora el pid: `procs:true` lista los procesos de la app.

Le pedimos a Claude:
> «¿Cuál es el pid de la app de prueba?»

Por debajo, Claude llama:
```text
inspector_modules {"pkg":"com.lordmacu.fixture","procs":true}
```

Respuesta (recortada):
```json
{"processes": [{"pid": 31030, "ppid": 905, "name": "com.lordmacu.fixture", "main": true}]}
```
Quédate con el `pid` del proceso principal.

## Paso 2 — Ubicar la variable dentro de su módulo
Antes de vigilar, comprobemos que la dirección cae dentro de `libcronet_fx.so`. Es el hábito que luego te ahorra confusiones: toda dirección vigilada debe ser «módulo + offset».

```text
inspector_modules {"pkg":"com.lordmacu.fixture"}
```

```json
{
  "sessionId": null,
  "pid": 31030,
  "modules": [
    {"name": "boot.oat", "base": "0x71b24000", "size": 15945728, "path": "/data/misc/apexdata/com.android.art/dalvik-cache/arm64/boot.oat"},
    "… (recortado: 168 módulos)"
  ],
  "truncated": true
}
```
En este build `libcronet_fx.so` **no aparece por nombre**: va mapeada desde `base.apk` (la lista va recortada, y las lecturas salen con `module: null`). Si tu `.so` sí aparece, la dirección del log debe quedar entre su `base` y `base + size`; apunta la base para restar. Aquí no hay base que restar, y basta con comprobar que el `pc` cae cerca de la dirección de la librería.

## Paso 3 — Leer el valor ahora (solo para comparar)
Leemos 4 bytes en esa dirección. Después de la primera corrida vale 50 (`0x32`, en little-endian `32 00 00 00`).

Le pedimos a Claude:
> «Lee 4 bytes en la dirección de fx_estado del proceso de la app.»

```text
inspector_native_read {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a12345000","length":4}
```

```json
{"sessionId": null, "pid": 31030, "address": "0x7b4b8609c0", "length": 4, "module": null, "hex": "32 00 00 00", "ascii": "2..."}
```
(Sustituye `pid` y `address` por los tuyos.) Esto es el «qué vale». Lo interesante viene ahora.

## Paso 4 — Armar el watchpoint: «quién lo toca»
`inspector_native_trace_value` pone un watchpoint `rw` (lectura y escritura) de 4 bytes sobre la dirección, con `followThreads`: el escenario crea un hilo nuevo en cada corrida y el watchpoint se re-arma sobre él en cuanto aparece. Pedimos la pila (`stack`) para ver también quién llamó. La llamada **no bloquea**: devuelve un `token` y la captura sigue en el dispositivo.

Le pedimos a Claude:
> «Vigila quién toca fx_estado en el proceso de la app, 4 bytes, junta 6 accesos y dame la pila.»

```text
inspector_native_trace_value {"pkg":"com.lordmacu.fixture","pid":12345,"address":"0x7a12345000","len":4,"count":6,"stack":4,"timeoutMs":30000}
```

Respuesta (recortada):
```json
{
  "address": "0x7b4b8609c0",
  "token": "31984:hwbp-160207803604300.ndjson",
  "matches": null,
  "note": "consulta los samples con inspector_native_hwbp_poll; el pc de cada uno es quien tocó el valor"
}
```
Guarda el `token` (con la forma `<n>:hwbp-N.ndjson`; el número es el del ayudante root, no el pid de la app). Con `value` en vez de `address` la herramienta buscaría esos bytes por ti y vigilaría la **primera** coincidencia (`matches` dice cuántas hubo): aquí damos la dirección porque ya la tenemos.

## Paso 5 — Relanzar el escenario y consultar los accesos
Ahora sí: con el watchpoint armado, volvemos a disparar el escenario. Vuelve a escribir 1..50 en la misma dirección.

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

Le pedimos a Claude:
> «¿Qué accesos ha capturado el watchpoint?»

```text
inspector_native_hwbp_poll {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{
  "done": true,
  "samples": [
    {"tid": 32011, "pc": "0x7b4b85e774", "sp": "0x7b405c7ff0", "x": ["0xb400007bacae4940", "0x6a121068", "0x1", "… (recortado)"], "stack": ["0x7bc634b8e4", "0x7ba2916800"]},
    {"tid": 32011, "pc": "0x7b4b85e774", "sp": "0x7b405c7ff0", "x": ["0xb400007bacae4940", "0x6a121068", "0x2", "… (recortado)"], "stack": ["…"]},
    "… (6 muestras: mismo pc, x2 = 1..6)"
  ]
}
```
Cada elemento de `samples` trae `tid`, `pc`, `sp`, los registros `x` y, con `stack`, las direcciones de retorno. Cuando `done` es `true`, ya juntó los 6 accesos (o venció el tiempo). Aquí: 6 muestras, todas con el mismo `pc`, y `x2` valiendo 1, 2, 3… (el valor que se escribe). `stack` trae solo 2 direcciones de retorno (`0x7bc634b8e4`, `0x7ba2916800`).

## Paso 6 — Del `pc` al módulo y la función
Si tu `.so` aparece en `inspector_modules`, resta su base al `pc` de un sample: eso es el offset dentro del módulo. Con la app de prueba lo observado es:

- Todos los `pc` son el mismo (`0x7b4b85e774`), a ~0x5000 bytes de la variable (`0x7b4b8609c0`), es decir, dentro del mapeo de la misma librería: es la función nativa que guarda el valor, llamada desde el hilo del escenario. No sale resuelto a módulo porque la `.so` va dentro de `base.apk`.
- Los `stack` traen los llamadores como direcciones crudas (aquí 2), que caen en la zona de código de ART, no en la `.so`: el puente JNI desde Kotlin.

Un watchpoint de hardware salta **después** de ejecutar la instrucción, así que el `pc` apunta a la instrucción siguiente a la que tocó el valor. No cambia la conclusión: estás dentro de la función correcta.

## Paso 7 — Desarmar
```text
inspector_native_hwbp_stop {"pkg":"com.lordmacu.fixture","token":"12345:hwbp-1.ndjson"}
```

```json
{"stopped": true}
```
La respuesta es `{"stopped":true}`. Hay un banco limitado de watchpoints de hardware por hilo (unos pocos): no los dejes armados.

## Qué aprendimos
- «¿Quién lo toca?» localiza código; «¿qué vale?» solo localiza datos. El `pc` de un watchpoint es la dirección del consumidor.
- `inspector_native_trace_value` hace en un tiro lo que antes eran tres: buscar el valor, armar un watchpoint `rw` con `followThreads` y devolver un `token` para consultar.
- El watchpoint se arma **antes** de que el valor se acceda; por eso la receta usa dos corridas con la misma dirección.
- Sin agente, sin `ptrace` y sin tocar el APK: la app no ve el depurador.

## La técnica (en general)
**Problema que resuelve.** En una librería nativa release, sin símbolos y quizá ofuscada, no sabes qué función hace cada cosa. Pero sí puedes reconocer **datos**: una tabla de constantes de un algoritmo conocido (las de SHA-256, AES, CRC…), una clave que viste en memoria, un flag, un contador. El código que los usa es justo el que buscas, y no necesitas desensamblar nada para encontrarlo.

**Cuándo aplicarla.** Cuando tienes un valor identificable en memoria y quieres la rutina que lo consume:
- Una tabla de cripto (la localizas por sus constantes; ver [cripto en memoria](cripto-en-memoria.md)): el `pc` de los accesos cae dentro de la función de compresión, y su módulo te dice qué `.so` implementa el hash o el cifrado, y cuál de dos librerías candidatas es la que de verdad se usa.
- Una clave o un secreto que ya has encontrado con [buscar en memoria](buscar-en-memoria.md): quien la lee es quien firma o descifra.
- Un flag o contador del que sospechas que decide algo: quien lo escribe es quien lo decide.

**La palanca.** Es un *dataflow inverso por hardware*: en vez de seguir el dato hacia delante desde su origen (que exige leer código), vigilas el dato y dejas que el procesador te diga quién llega a él. Los watchpoints de la CPU no modifican el código ni la app; `followThreads` cubre hilos que nacen después de armarlos. Con `stack` obtienes además los llamadores, y con `stop:true` (que exige «Permitir intervenir») congelas el proceso en el primer acceso para leer registros y memoria estables ([congelar un proceso](congelar-proceso.md)). Para más control (un solo acceso, filtros por registro, encadenar watchpoints) el [hwbp persistente](../mcp/hwbp.md) es la herramienta de fondo.

**Límites a tener presentes.** Hay pocos watchpoints por hilo, y cada uno vigila como máximo 8 bytes (se pasa `len` 1, 2, 4 u 8): vigila el primer trozo de una tabla, no toda. Si el valor nace y se consume en microsegundos, el watchpoint puede llegar tarde: arma antes. Los accesos de lectura de una tabla de cripto pueden venir en ráfagas de miles; acota con `count`. El `pc` es el de la instrucción *siguiente* al acceso.

## Consejos
- Vigila la parte más «identificable» del dato: los primeros 8 bytes de una tabla suelen bastar para saber quién la usa.
- Usa `count` pequeño (4–8): con una tabla de cripto muchos accesos llegan juntos y no aportan más que los primeros.
- Cuando el valor no tiene dirección fija entre corridas, pasa `value` (bytes en hex) y `module` para acotar la búsqueda; mira `matches` para saber si la coincidencia era ambigua.
- Para traducir un `pc` o un elemento de `stack` usa siempre `inspector_modules` (base de cada `.so`): «módulo + offset» es lo que luego enganchas.
- Si necesitas leer registros estables en el acceso, repite con `stop:true` (con «Permitir intervenir») y recuerda reanudar con `inspector_native_hwbp_resume`.
- En un teléfono físico, si el watchpoint no captura nada, comprueba SELinux (`permissive`) antes de culpar a la dirección.

## Errores típicos
- `value no encontrado…` (`matches:0`) → el proceso no tiene esos bytes en memoria ahora → amplía el rango o revisa que ya se haya cargado; mejor pasa la `address`.
- `samples` vacío y `done:true` → el valor no se tocó mientras vigilabas, o el watchpoint se armó tarde → arma antes de provocar la acción y relánzala.
- `samples` vacío en un teléfono físico → SELinux en `enforcing` bloquea `perf_event_open` → ponlo en `permissive`.
- `isError` con `stop:true` → falta «Permitir intervenir» → `inspector_permission` con `intervene` y `on:true`.
- Direcciones distintas en cada corrida → ASLR y proceso nuevo → vuelve a leer la dirección o pasa `value`; en esta receta la dirección se mantiene porque no se mata el proceso entre corridas.

## Siguiente paso
- Localizar la tabla de cripto antes de vigilarla: [cripto en memoria](cripto-en-memoria.md).
- Congelar el proceso en el acceso y leer con calma: [congelar un proceso](congelar-proceso.md).
- Breakpoints de hardware con filtros y cadenas: [hwbp](../mcp/hwbp.md).
- Encontrar un valor en memoria: [buscar en memoria](buscar-en-memoria.md).

<!-- VERIFICAR:
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
(esperar "scenario-done estado-nativo"; DIR = 0x… de "estado-nativo dir=" en logcat)
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture","procs":true}'
(PID = pid del proceso principal)
inspector tool inspector_modules '{"pkg":"com.lordmacu.fixture"}'
inspector tool inspector_native_read '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","length":4}'
inspector tool inspector_native_trace_value '{"pkg":"com.lordmacu.fixture","pid":<PID>,"address":"<DIR>","len":4,"count":6,"stack":4,"timeoutMs":30000}'
(TOKEN = token de la respuesta)
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool inspector_native_hwbp_poll '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
inspector tool inspector_native_hwbp_stop '{"pkg":"com.lordmacu.fixture","token":"<TOKEN>"}'
-->
