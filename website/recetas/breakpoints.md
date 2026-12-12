# Pausar en un método: breakpoints y variables locales

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_permission`, `inspector_breakpoint`, `inspector_undo_all`</small>

Hoy vamos a hacer lo que hace un depurador, pero sobre una app que ya está corriendo y sin recompilar nada: detener la ejecución justo al entrar a un método, mirar sus variables locales, cambiar una y dejar que el programa siga. También veremos las dos variantes que ahorran tiempo: forzar el retorno del método y dejar una acción automática que no pausa.

Como esto **pausa hilos y altera valores**, exige el permiso «Permitir intervenir», todo queda en el registro de la app y al final hay que deshacerlo.

## Qué vamos a usar
- `inspector_permission` — enciende la puerta «Permitir intervenir» ([referencia](../mcp/primeros-pasos.md)).
- `inspector_breakpoint` — `set`, `wait`, `frame`, `set-local`, `force-return`, `resume`, `clear` ([referencia](../mcp/llamar-e-intervenir.md)).
- `inspector_undo_all` — quita puntos, reglas y permisos de intervención al terminar ([referencia](../mcp/primeros-pasos.md)).

## Preparación
- App de prueba `com.lordmacu.fixture` instalada y habilitada en el Inspector, lanzada con `inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"wait":true}` **después** de encender «Permitir intervenir» (paso 1): el agente solo arma la intervención si el permiso ya estaba encendido al lanzar.
- Escenario `intervene`: cada 500 ms registra en logcat `iv doble=42 texto=hola fx activa=false`. El `42` sale de `Calculo.doble(21)`, un método estático `(I)I` que devuelve `x * 2`. Es nuestro blanco.
- Lo dispara:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
```

> **Esto exige «Permitir intervenir».** Viene apagado en cada app; sin él, `inspector_breakpoint` responde `isError`. Un hilo detenido no se queda así para siempre: el `timeoutSeconds` del punto lo reanuda solo.

## Paso 1 — Encender «Permitir intervenir»
Le pedimos a Claude:
> «Activa el permiso de intervenir para la app de prueba.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Respuesta (recortada):
```json
{
  "allowed": true,
  "relaunch": false
}
```
Comprueba que `intervene` aparezca encendido.

## Paso 2 — Poner el punto de parada
Elegimos `Calculo.doble`. Con `once` el punto se borra tras dispararse la primera vez (así no nos paramos cada 500 ms) y con `timeoutSeconds` el hilo se reanuda solo si nos distraemos.

Le pedimos a Claude:
> «Pon un punto de parada de un solo disparo en Calculo.doble de la app de prueba, con 60 segundos de plazo.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}
```

Respuesta (recortada):
```json
{
  "id": 1,
  "applied": "now",
  "outOfLimit": 0
}
```
Devuelve el `id` del punto. Si no hay sesión viva, queda pre-armado (`applied:"relaunch"`) y se arma en el próximo `inspector_launch`.

## Paso 3 — Esperar la parada
El escenario llama a `doble` dos veces por segundo, así que la parada llega enseguida.

Le pedimos a Claude:
> «Espera a que algún hilo se detenga.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}
```

Respuesta (recortada):
```json
{
  "parked": {
    "parkId": 1,
    "bpId": 1,
    "thread": "fx-iv",
    "tid": 16064,
    "method": "com.lordmacu.fixture.iv.Calculo.doble",
    "line": -1,
    "reason": 0,
    "remainingMs": 56962,
    "locals": [
      {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
    ]
  }
}
```
Anota el `parkId` del hilo detenido: lo piden todas las acciones siguientes. En la ejecución real salió `parkId:1` (los ejemplos de abajo lo usan; sustitúyelo por el tuyo). Mientras el hilo está parado, las líneas `iv doble=…` dejan de salir en logcat.

## Paso 4 — Inspeccionar el marco
`frame` lee las variables del marco `depth` (0 = el más reciente, el método donde paramos).

Le pedimos a Claude:
> «Muéstrame las variables locales del marco 0 del hilo detenido.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"frame","parkId":1,"depth":0}
```

Respuesta (recortada):
```json
{
  "parkId": 1,
  "depth": 0,
  "locals": [
    {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
  ]
}
```
Busca la lista `locals`: ahí aparece el argumento con valor `21` y su número de ranura (`slot`). En esta build release no hay nombres de variables locales: sale como `v0`, `type:"I"`, `slot:0`. Esa ranura (`0`) es la que usamos en el siguiente paso; lee la tuya de la respuesta.

## Paso 5 — Cambiar una local y continuar
Cambiamos `x` de 21 a 5 y reanudamos. El método calculará `5 * 2`.

Le pedimos a Claude:
> «Cambia esa variable a 5 y continúa la ejecución.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set-local","parkId":1,"slot":0,"value":"5"}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"resume","parkId":1}
```

Respuesta (recortada):
```json
{
  "set": true
}
{
  "resumed": 1
}
```
En logcat (`adb logcat -s fixture:I`) vimos `iv doble=10` (dos veces seguidas) y después de nuevo `doble=42`: verificado. Como el punto era `once`, las siguientes vuelven a `doble=42`: solo alteramos **esa** ejecución.

## Paso 6 — Forzar el retorno en lugar de cambiar un argumento
Otra salida es no dejar que el método calcule nada y devolver directamente un valor. Armamos otro punto, esperamos y usamos `force-return`, que fija el retorno del marco 0 y reanuda el hilo en un solo paso.

Le pedimos a Claude:
> «Para en Calculo.doble otra vez y haz que devuelva 99 sin ejecutar el cuerpo.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"force-return","parkId":1,"value":"99"}
```

Respuesta (recortada):
```json
{
  "id": 2,
  "applied": "now",
  "outOfLimit": 0
}
{
  "parked": {
    "parkId": 2,
    "bpId": 2,
    "thread": "fx-iv",
    "tid": 16064,
    "method": "com.lordmacu.fixture.iv.Calculo.doble",
    "line": -1,
    "reason": 0,
    "remainingMs": 57158,
    "locals": [
      {"name": "v0", "type": "I", "slot": 0, "value": 21, "handle": 0}
    ]
  }
}
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**No reproducido en este dispositivo:** `force-return` respondió `Esta app no admite intervenir: relánzala con la intervención activada` (el agente arrancó con `intervenir: potenciales devolver=0`: la JVMTI del Redmi físico no puede forzar el retorno de un método), el hilo ya no estaba en pausa al intentar `resume` y el log siguió en `doble=42`. Donde la capacidad existe, el log muestra `iv doble=99` y `force-return` no necesita `resume`. El camino alternativo, que sí funciona aquí, es `set-local` (paso 5) o `bpAction` (paso 7).
<!-- no reproducido: force-return (can_force_early_return=0 en el Redmi físico) -->

## Paso 7 — Acción automática, sin pausar
Cuando no necesitas mirar nada y solo quieres aplicar el cambio cada vez, `bpAction` lo hace sin detener el hilo. Aquí fijamos la ranura 0 en 7 en cada llamada.

Le pedimos a Claude:
> «Haz que cada llamada a Calculo.doble use 7 como argumento, sin pausar.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","bpAction":"set-local:0:7"}
```

Respuesta (recortada):
```json
{
  "id": 3,
  "applied": "now",
  "outOfLimit": 0
}
```
El `id` del punto es `3` y el log pasa a `iv doble=14` de forma continua (verificado). Para quitarlo, `clear` con su `id` (o `all:true`).

## Paso 8 — Deshacer
Siempre cerramos limpiando.

Le pedimos a Claude:
> «Deshaz todo lo que cambiaste en la app de prueba.»

Por debajo, Claude llama:
```text
inspector_breakpoint {"pkg":"com.lordmacu.fixture","action":"list"}
inspector_undo_all {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
{
  "breakpoints": [
    {"id": 3, "class": "com.lordmacu.fixture.iv.Calculo", "method": "doble", "sig": "(I)I", "line": -1, "once": false, "main": false, "timeoutMs": 0, "cond": ""}
  ],
  "parked": []
}
{
  "undone": true
}
{
  "breakpoints": [],
  "parked": []
}
```
Antes del deshacer `list` mostraba el punto `3`; tras él, `breakpoints:[]` y `parked:[]`, y el log vuelve a `iv doble=42` (verificado). `inspector_undo_all` funciona aunque el permiso esté apagado.

## La técnica (en general)
Un **breakpoint** te deja mirar y alterar el estado *justo en un punto concreto del código*, en una ejecución concreta, sin recompilar ni re-firmar. Se aplica cuando necesitas ver qué valores llegan a un método (argumentos, locales intermedias) o probar «¿y si aquí valiera otra cosa?» en una app release u ofuscada: te basta el nombre (aunque sea `a.b.c.d`) y su firma.

Elige breakpoint frente a una regla de valor (`inspector_rule`) así:
- **Regla**: el cambio es fijo y permanente («este método siempre devuelve `true`»). No pausa, es más barato y no depende de tu reacción.
- **Breakpoint con pausa**: quieres *ver antes de decidir*: leer el marco, comparar locales, decidir el valor a mano o cambiar solo una ejecución concreta. Con `condition` (p. ej. `arg0 == 21`) paras solo en el caso que te interesa.
- **Breakpoint con `bpAction`**: comportamiento de regla pero en una línea concreta o con una local en vez de un argumento.

Reglas prácticas: pon siempre `timeoutSeconds` (un hilo detenido en el hilo principal congela la interfaz) y `once` si el método es caliente; evita parar en el hilo principal más de unos segundos.

## Qué aprendimos
- El ciclo completo es `set` → `wait` → `frame` → `set-local` / `force-return` → `resume`.
- `frame` muestra las locales con su ranura; esa ranura es la que pide `set-local`.
- `force-return` fija el retorno y reanuda en un solo paso; `bpAction` hace lo mismo sin pausar.
- Todo exige «Permitir intervenir» y se deshace con `inspector_undo_all`.

## Consejos
- Usa `sig` para desambiguar sobrecargas (`(I)I`, `(Ljava/lang/String;)V`…).
- `once` + `timeoutSeconds` evitan quedarte parado en un método caliente.
- `main:true` para dispararse solo en el hilo principal; `condition` para filtrar por valor (`arg0 == 21`).
- Si necesitas más tiempo con el hilo parado, `hold` renueva el plazo sin reanudar.
- `list` te dice qué puntos hay y qué hilos están detenidos; `clear` con `id` quita uno.
- Para varios cambios, reanuda con `resume` y `step` (`over`, `into`, `out`) para avanzar poco a poco.

## Errores típicos
- `isError` con «intervención apagada» → falta «Permitir intervenir» → `inspector_permission {permission:"intervene", on:true}`.
- `bp set-local necesita slot` (o `parkId`) → falta un parámetro obligatorio → añádelo; el `parkId` lo da `wait`.
- `wait` agota el tiempo sin parada → el método no se ejecutó o el punto era `once` y ya se disparó → vuelve a armarlo y provoca la acción.
- El hilo se reanuda solo → venció `timeoutSeconds` → sube el plazo o usa `hold`.
- «Sobrecargas» al poner el punto → el método tiene varias firmas → añade `sig`.

## Siguiente paso
- Referencia: [Llamar métodos e intervenir](../mcp/llamar-e-intervenir.md).
- Receta relacionada: [Cambiar un retorno y falsear una respuesta de red](falsear-respuesta.md).

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
adb logcat -d -s fixture:I   (esperar "iv doble=42 texto=hola fx activa=false")
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}'   (anotar parkId; usar en los siguientes en lugar de 1)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"frame","parkId":1,"depth":0}'   (leer el slot de x; ajustar slot abajo si no es 0)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set-local","parkId":1,"slot":0,"value":"5"}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"resume","parkId":1}'
adb logcat -d -s fixture:I   (esperar "iv doble=10")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","once":true,"timeoutSeconds":60}'
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"wait","timeoutSeconds":30}'   (anotar parkId)
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"force-return","parkId":1,"value":"99"}'
adb logcat -d -s fixture:I   (esperar "iv doble=99")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"set","method":"com.lordmacu.fixture.iv.Calculo.doble","sig":"(I)I","bpAction":"set-local:0:7"}'
adb logcat -d -s fixture:I   (esperar "iv doble=14")
inspector tool breakpoint '{"pkg":"com.lordmacu.fixture","action":"list"}'
inspector tool undo_all '{"pkg":"com.lordmacu.fixture"}'
adb logcat -d -s fixture:I   (esperar de nuevo doble=42)
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
-->
