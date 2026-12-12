# Enganchar sin tocar el `.text`: hardware en vez de inline

<small>Nivel: Avanzado · ⏱ ~15 min · Herramientas: `inspector_permission`, `inspector_native_hook`, `inspector_launch`, `inspector_events`</small>

Hoy vamos a comparar dos formas de enganchar una función nativa y a quedarnos con la que no deja huella en el código. Un gancho inline es rápido y cómodo, pero reescribe los primeros bytes de la función en `.text`; si la app trae una librería anti-tamper que se vigila a sí misma (calcula un hash de su propio código), ese parche la delata y la app se degrada o se cierra. La alternativa es un breakpoint de hardware: no toca una sola instrucción.

## Qué vamos a usar
- `inspector_permission` — enciende «Permitir intervenir», que exige `inspector_native_hook` en `action:"set"` ([referencia](../mcp/primeros-pasos.md)).
- `inspector_native_hook` — engancha la función, en modo inline y en modo `hw:true` ([referencia](../mcp/hooks-nativos.md)).
- `inspector_launch` — arranca la sesión con los ganchos pre-armados ([referencia](../mcp/traza-y-estado.md)).
- `inspector_events` — lee los disparos (`category:"nhook"`) ([referencia](../mcp/traza-y-estado.md)).

## Preparación
- App de prueba (`com.lordmacu.fixture`) instalada y **habilitada** en App Inspector.
- El escenario `estado-nativo` carga `libcronet_fx.so` y llama a `EstadoNativo.escribir(n)` 50 veces (cada 100 ms, `n` de 1 a 50); esa llamada nativa exportada es `Java_com_lordmacu_fixture_estado_EstadoNativo_escribir` (argumentos JNI: `x0`=`JNIEnv*`, `x1`=`jclass`, `x2`=el entero `n`). Es nuestro blanco: una función real dentro de una `.so` del fixture, igual que enganchas una función de cifrado en una app real.
- El fixture **no trae ningún anti-tamper**: no hay nada en el repo que calcule el hash de su propio `.text` ni que vigile `ptrace`. Por eso en esta receta vas a *ver* el gancho inline funcionar sin problema (no hay nadie vigilando) y solo vamos a *explicar* la detección en la sección "La técnica (en general)": en una app real con esa vigilancia, el mismo gancho inline sería el que te delata.
- «Permitir intervenir» encendido (Paso 1): sin él, `action:"set"` responde `isError`.

## Paso 1 — Encender «Permitir intervenir»
Un `set` de `inspector_native_hook` parchea código o arma un breakpoint: es una intervención.

Le pedimos a Claude:
> «Activa "Permitir intervenir" para com.lordmacu.fixture.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Respuesta (recortada):
```json
{"allowed": true, "relaunch": false}
```
Queda registrado en el log de intervenciones.

## Paso 2 — Enganchar en modo inline (por defecto)
Sin sesión viva todavía, así que el gancho queda pre-armado y se instala en el próximo `inspector_launch`. `dump:"x2"` nos basta: es el entero que escribe cada llamada.

Le pedimos a Claude:
> «Engancha Java_com_lordmacu_fixture_estado_EstadoNativo_escribir en libcronet_fx.so y muéstrame el argumento x2.»

Por debajo, Claude llama:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2"}
```

Respuesta (recortada):
```json
{
  "sessionId": null,
  "id": null,
  "address": null,
  "where": null,
  "category": "nhook",
  "applied": "relaunch",
  "status": "guardado (se aplica al relanzar la app)",
  "outOfLimit": 0
}
```
Sin sesión responde `applied:"relaunch"` e `id:null`: se instalará en el próximo lanzamiento. Este modo es inline por defecto: Dobby va a reescribir el prólogo de la función (parchea `.text`). En el fixture, sin nadie vigilando ese `.text`, no pasa nada raro; en una app con anti-tamper, este sería el gesto que la detección encuentra.

## Paso 3 — Lanzar y disparar el escenario
El gancho pre-armado se instala al lanzar, antes de que la app llame a la función.

Le pedimos a Claude:
> «Lanza la app de prueba con traza.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Respuesta (recortada):
```json
{"pkg": "com.lordmacu.fixture", "trace": true, "started": true, "state": "starting"}
```
Ahora disparamos el escenario:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

Leemos los disparos:

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook"}
```

```json
{
  "events": [
    {"seq": 211, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x1\""},
    {"seq": 212, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x2\""},
    {"seq": 213, "tid": 2993, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x3\""},
    "… (recortado)"
  ]
}
```
Cada evento trae el nombre del gancho (`nhook#<id>` con módulo+offset, aquí `libcronet_fx.so+0x176c`) y el dump pedido: ves `x2` subir 1, 2, 3… (la lectura de la receta captó hasta ~33; con la función llamada cada 100 ms el escenario sigue hasta 50, vuelve a leer para ver el resto). El gancho inline funcionó porque nadie vigila el `.text` del fixture.

## Paso 4 — Quitar el gancho inline y poner el mismo en `hw:true`
Limpiamos el gancho inline (eso también borra el parche de `.text`) y armamos el mismo gancho con `hw:true`: ahora es un breakpoint de hardware, no un parche de código.

Le pedimos a Claude:
> «Quita ese gancho y vuelve a enganchar la misma función, pero con hardware.»

Por debajo, Claude llama:
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2","hw":true}
```

Respuesta (recortada):
```json
{
  "sessionId": 103,
  "id": 0,
  "address": "0x7b4c45376c",
  "where": "libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [hw]",
  "category": "nhook",
  "applied": "now",
  "outOfLimit": 0
}
```
Como ya hay sesión viva (la del Paso 3, aquí la 103 tras el `clear`), el gancho se arma al instante (`applied:"now"`, con su `address` real): no hace falta relanzar.

## Paso 5 — Disparar de nuevo y leer los eventos en orden
Relanzamos el escenario y volvemos a leer `nhook`, esta vez ordenado por `ts` (así se lee cualquier traza con varios ganchos `hw:true`: cada evento trae su timestamp y el orden de llegada a `inspector_events` ya respeta el de ejecución).

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
```

```text
inspector_events {"pkg":"com.lordmacu.fixture","category":"nhook"}
```

```json
{
  "events": [
    {"seq": 300, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x1\""},
    {"seq": 301, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x2\""},
    "… (x2 sigue 0x3 … 0x1f)",
    {"seq": 334, "tid": 0, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"dropped=1\""},
    {"seq": 335, "tid": 3705, "category": "nhook", "name": "nhook#0 libcronet_fx.so+0x176c Java_com_lordmacu_fixture_estado_EstadoNativo_escribir [x2]", "text": "\"x2=0x21\""},
    "… (recortado)"
  ]
}
```
Misma secuencia de `x2` (1, 2, 3… hasta `0x1f`), y desde ahí aparecen eventos `dropped=1` entre valores (`0x21`, `0x23`…): el lector de hardware pierde disparos cuando la función se llama muy seguido; es el costo de no parchear. Lo importante: ahora no se toca `.text`; el breakpoint vive en los registros de depuración de la CPU. Si esta función estuviera dentro de una librería anti-tamper, esta vez el chequeo de integridad del propio código no vería nada distinto.

## Paso 6 — Deshacer
```text
inspector_native_hook {"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}
```

```json
{"sessionId": 103, "cleared": 1}
```
Y apagamos el permiso si no lo necesitas más (`inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}`).

## La técnica (en general)
**Problema.** Para ver los argumentos de una función nativa, el gancho más simple es inline: se reescriben los primeros bytes de la función (típicamente un salto a un trampolín) para interceptar la llamada. Es el mecanismo que usa `inspector_native_hook` por defecto (con Dobby) cuando no pides `hw:true`. El problema aparece cuando la app tiene una rutina anti-tamper que, en algún momento, recorre su propio `.text` (o el de una librería concreta) y compara un hash contra el esperado: el parche cambia esos bytes y el hash no cuadra. La app entonces se degrada (deja de funcionar una parte) o aborta directamente.

**Cuándo el inline es suficiente.** Si la app no tiene esa vigilancia (la mayoría de apps "normales", y el fixture de este repo), el inline es la opción por defecto: más rápido de armar, deref dentro del propio gancho (lee memoria efímera de pila sin el retardo de un lector asíncrono) y hasta 8 ganchos simultáneos. Lo notas porque, si lo pruebas y la app sigue andando igual que antes, no hay integridad que proteja ese código.

**Cuándo te delata y qué hacer.** Si al poner un gancho inline la app se comporta distinto (una función deja de responder, un valor cambia a un "modo degradado", la app se cierra sola tras un rato) sospecha de un chequeo de integridad sobre `.text`: quita el gancho (`clear`) y repite el mismo `set` con `hw:true`. El mecanismo cambia por completo: en vez de parchear la función, se abre un `perf_event_open` desde root que pone un breakpoint de **hardware** sobre la dirección de la función, en los registros de depuración de la CPU. No se escribe ni un byte de código. Y por ir vía `perf_event_open` (no `ptrace`), tampoco cambia `TracerPid`: un anti-tamper que vigile si lo están depurando (mirando ese campo en `/proc/self/status`) tampoco lo nota.

**El costo.** Con `hw:true` capturas más registros (`x0`–`x30`, `sp`, `pc`) y puedes usar el token `ret` para ver el valor de retorno, pero el deref de la memoria apuntada lo hace un hilo lector después de que el hilo sigue: para buffers que se liberan o sobrescriben en microsegundos, el inline (que deref dentro del propio gancho) ve más. Las ranuras son compartidas: hasta 8 ganchos nativos en total, pero la CPU solo tiene unos 6 breakpoints de ejecución en arm64 (compartidos con `inspector_state --hw`), así que no puedes enganchar con hardware una función con decenas de puntos de entrada distintos a la vez.

**Trazar en orden sin tocar código.** Cuando necesitas ver la secuencia completa de varias funciones nativas (por ejemplo, el camino de una clave: derivación → cifrado → envío), arma un gancho `hw:true` en la entrada de cada una y lee `inspector_events {category:"nhook"}`: cada evento trae su `ts`, así que ordenándolos reconstruyes el flujo de ejecución entre llamadas, todo sin modificar una sola instrucción de la app.

**Cómo reconocerlo en una app real.** Localiza primero la función (símbolo exportado, patrón de bytes o `inspector_native_crypto_scan` para cripto sin símbolos, ver [cripto-en-memoria.md](cripto-en-memoria.md)). Prueba el gancho inline; si la app se degrada o cierra poco después, cambia a `hw:true` sin cambiar nada más del `set`. Si además sospechas que la app vigila `ptrace`/`TracerPid` directamente (y no solo el hash de su código), ni siquiera pruebes con `ptrace` manual: usa de entrada `hw:true` o las herramientas `hwbp` (ver [hwbp.md](../mcp/hwbp.md) y [congelar-proceso.md](congelar-proceso.md)), que trabajan igual desde fuera del proceso. Para el caso general de apps que detectan intervención tarde en el arranque (y no solo por `.text`), ver [anti-tamper-late.md](anti-tamper-late.md).

## Qué aprendimos
- El gancho inline (por defecto) reescribe el prólogo de la función en `.text`: rápido, pero detectable por un chequeo de integridad de código.
- `hw:true` pone un breakpoint de hardware (`perf_event_open`): no toca `.text` y tampoco cambia `TracerPid`.
- Con la misma función puedes pasar de inline a `hw:true` sin cambiar nada más que ese flag.
- Varios ganchos `hw:true` más `inspector_events {category:"nhook"}` ordenados por `ts` dan una traza nativa completa sin modificar código.

## Consejos
- Prueba primero inline si no sabes si hay anti-tamper: es más barato y, si la app sigue igual, ya tienes tu respuesta.
- Si el `set` inline deja la app en un estado raro, `clear` y relanza antes de pasar a `hw:true`: un parche a medio aplicar puede persistir hasta el próximo lanzamiento.
- Con `hw:true` agrega `ret` al `dump` solo si necesitas el valor de retorno: consume una ranura más estricta (una entrada de retorno por call-site).
- No enganches con `hw:true` una función con muchos puntos de entrada a la vez: se agota el banco de ~6 breakpoints de ejecución de la CPU.
- Para funciones internas sin símbolo, `+0xOFF` sobre la base del módulo funciona igual en inline y en `hw:true`.
- Si no sabes en qué `.so` está la función, empieza por `inspector_modules` y, si es cripto, `inspector_native_crypto_scan` (ver [cripto-en-memoria.md](cripto-en-memoria.md)).

## Errores típicos
- `isError` al hacer `set` → falta «Permitir intervenir» → `inspector_permission` con `intervene` y `on:true`.
- La app se degrada o se cierra tras un gancho inline → anti-tamper detectó el parche en `.text` → `clear` y repite el mismo `set` con `hw:true`.
- `applied:"relaunch"` con `id:null` → no había sesión viva: el gancho se instalará en el próximo `inspector_launch`, no antes.
- Pocos o ningún evento `nhook` con `hw:true` → faltó armar el gancho antes de disparar el escenario, o el hilo que llama a la función nació después (usa `allModules`/relanza; para hilos nuevos en otras herramientas hwbp existe `followThreads`).
- Gancho ambiguo (`maxHits`) → el patrón casa en varios sitios → usa el nombre exportado completo o acota con `module` (ruta parcial si hay dos `.so` con el mismo nombre).

## Siguiente paso
- [Ganchos nativos: referencia](../mcp/hooks-nativos.md)
- [HW breakpoints sin ptrace: referencia](../mcp/hwbp.md)
- [Congelar un proceso en el primer hit](congelar-proceso.md)
- [Detección tardía de anti-tamper](anti-tamper-late.md)
- [Localizar criptografía en memoria nativa](cripto-en-memoria.md)

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2"}'
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"set","module":"libcronet_fx.so","pattern":"Java_com_lordmacu_fixture_estado_EstadoNativo_escribir","dump":"x2","hw":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-nativo
inspector tool events '{"pkg":"com.lordmacu.fixture","category":"nhook"}'
inspector tool native_hook '{"pkg":"com.lordmacu.fixture","action":"clear","id":"all"}'
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
Nota: el escenario dura ~5 s (50 llamadas a 100 ms); si no alcanzas a leer events antes de que termine, relee con inspector tool events (lee lo ya emitido, no hace falta que siga corriendo). Si el pid/sesión se reinicia entre pasos, repite desde inspector tool launch.
-->
