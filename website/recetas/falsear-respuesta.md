# Cambiar un retorno y falsear una respuesta de red

<small>Nivel: Intermedio · ⏱ ~15 min · Herramientas: `inspector_permission`, `inspector_rule`, `inspector_network`, `inspector_intervention`, `inspector_undo_all`</small>

Hoy vamos a hacer que una app crea cosas que su servidor nunca dijo: que un método devuelva otro valor y que una petición HTTP reciba una respuesta inventada por nosotros. Es la forma más rápida de ver cómo reacciona una app ante un usuario premium, una licencia caducada o un error 500 sin tocar el servidor ni el APK.

Como esto **cambia el comportamiento de la app**, tiene reglas del juego: exige un permiso explícito, todo queda en un registro y al terminar hay que deshacerlo. Las tres cosas son parte de la receta.

## Qué vamos a usar
- `inspector_permission` — enciende la puerta «Permitir intervenir» ([referencia](../mcp/primeros-pasos.md)).
- `inspector_rule` — crea reglas de valor (forzar retorno o argumento) y de red (respuesta falsa) ([referencia](../mcp/llamar-e-intervenir.md)).
- `inspector_network` — para ver qué peticiones hace la app y elegir el patrón ([referencia](../mcp/red.md)).
- `inspector_intervention` — el registro de lo que se cambió ([referencia](../mcp/llamar-e-intervenir.md)).
- `inspector_undo_all` — quita todo al terminar ([referencia](../mcp/primeros-pasos.md)).

## Preparación
- App de prueba `com.lordmacu.fixture` instalada y habilitada en el Inspector.
- El escenario `intervene` de la app: cada 500 ms registra en logcat `iv doble=42 texto=hola fx activa=false` (resultado de `Calculo.doble(21)`, `Saludo.texto("fx")` y `Bandera.activa()`), y cada 2 s pide por HTTPS local `/config` (HTTP/1.1) y `/config2` (HTTP/2), que responden `{"modo":"real"}` y `{"modo":"real2"}`.
- Lo dispara:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
```

> **Esto exige «Permitir intervenir».** Viene apagado en cada app. Sin él, `inspector_rule` responde `isError`. Cada regla, cada cambio de permiso y cada deshacer quedan en el registro de la app (`inspector_intervention`). Úsalo solo sobre apps tuyas o con autorización.

## Paso 1 — Lanzar la app y mirar el estado normal
Primero lanzamos con traza y disparamos el escenario. Antes de cambiar nada hay que saber cómo se ve lo «normal».

Le pedimos a Claude:
> «Lanza la app de prueba con traza y dime qué métodos del escenario intervene se están ejecutando.»

Por debajo, Claude llama:
```text
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_launch -->
```
Después de lanzar, dispara el escenario con el `am start` de arriba. En logcat (`adb logcat -s fixture:I`) verás `iv doble=42 texto=hola fx activa=false` y `iv-net modo=real`. Esos son nuestros valores de referencia.

## Paso 2 — Encender «Permitir intervenir»
Ahora abrimos la puerta. Es instantáneo, sin confirmar en el teléfono, y queda registrado.

Le pedimos a Claude:
> «Activa el permiso de intervenir para la app de prueba.»

Por debajo, Claude llama:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_permission -->
```
Mira que el permiso `intervene` aparezca encendido. Si la app no está habilitada, este paso falla: habilítala primero.

## Paso 3 — Forzar el retorno de un método
`Bandera.activa()` devuelve siempre `false`: es nuestro «¿es premium?» de juguete. Con una regla de valor le decimos que devuelva `true` sin ejecutar el método.

Le pedimos a Claude:
> «Haz que Bandera.activa devuelva siempre true.»

Por debajo, Claude llama:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"return","method":"com.lordmacu.fixture.iv.Bandera.activa","value":"true"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_rule -->
```
Guarda el `id` de la regla. En logcat, en menos de un segundo la línea pasa a `activa=true` y el resto (`doble=42 texto=hola fx`) sigue igual: solo cambió lo que tocamos.

## Paso 4 — Cambiar un argumento, solo si se cumple una condición
También podemos cambiar lo que **entra** a un método. `Calculo.doble(21)` recibe un 21; lo cambiamos por 50, pero solo cuando el argumento sea 21 y solo con la condición como filtro.

Le pedimos a Claude:
> «Cuando Calculo.doble reciba 21, que reciba 50 en su lugar.»

Por debajo, Claude llama:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"arg","method":"com.lordmacu.fixture.iv.Calculo.doble","argIndex":0,"value":"50","condition":"arg0 == 21"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_rule -->
```
La línea del logcat pasa a `doble=100`. La condición sigue la gramática `<origen> (==|!=) <literal>`; si no se cumple, la regla simplemente no se aplica.

## Paso 5 — Falsear una respuesta de red
Ahora el servidor. Antes de elegir el patrón miramos qué peticiones hace la app.

Le pedimos a Claude:
> «Muéstrame las peticiones de red de la app de prueba.»

Por debajo, Claude llama:
```text
inspector_network {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_network -->
```
Deberías ver GET a `https://127.0.0.1:<puerto>/config` y `/config2`. Con eso armamos una respuesta falsa para `/config`: un 200 con un cuerpo distinto.

Le pedimos a Claude:
> «Responde a GET */config con un 200 y {"modo":"premium"}.»

Por debajo, Claude llama:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"*/config","status":200,"headers":["Content-Type: application/json"],"body":"{\"modo\":\"premium\"}"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_rule -->
```
En logcat, `iv-net modo=real` pasa a `iv-net modo=premium`: la app recibió nuestro cuerpo y el servidor local ni se enteró. Prueba también con `"status":500` y un `body` vacío para ver cómo maneja el error. La petición `/config2` va por HTTP/2; las reglas de red la fuerzan a HTTP/1.1 en conexiones nuevas, y la fixture abre una nueva en cada vuelta.

Equivalente CLI:
```bash
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"list"}'
```

## Paso 6 — Revisar el registro y deshacer
Todo lo que hicimos está anotado. Lo leemos y después dejamos la app limpia.

Le pedimos a Claude:
> «Enséñame el registro de intervenciones de la app de prueba.»

Por debajo, Claude llama:
```text
inspector_intervention {"pkg":"com.lordmacu.fixture","action":"log"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_intervention -->
```
Aquí aparecen el permiso que encendimos y las reglas que añadimos, con su orden. Ahora deshacemos:

Le pedimos a Claude:
> «Deshaz todo lo que cambiaste en la app de prueba.»

Por debajo, Claude llama:
```text
inspector_undo_all {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_undo_all -->
```
En logcat vuelve `iv doble=42 texto=hola fx activa=false` e `iv-net modo=real`. Por último cerramos la puerta:

```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}
```

Respuesta (recortada):
```json
<!-- SALIDA-REAL: inspector_permission -->
```

## La técnica (en general)
Muchas veces necesitas saber **cómo se comporta una app ante algo que el servidor no te va a dar a demanda**: una cuenta premium, una licencia caducada, un flag experimental, un error 500, un JSON con un campo nuevo. En vez de montar un servidor proxy, parchear el APK (y romper la firma) o pedir una cuenta de prueba, interceptas en el punto exacto donde la app toma la decisión.

Cómo reconocer cuándo aplicarlo, en cualquier app release u ofuscada:
- **La decisión es un método pequeño** que devuelve un booleano, un número o un texto (`isPremium`, `hasLicense`, `getTier`): una regla de valor `return` lo fuerza sin ejecutar el método. Localízalo antes con la traza o con `inspector_find_value`. En apps con R8 usa el nombre ofuscado.
- **La decisión viene del servidor**: una regla de red devuelve el estado, las cabeceras y el cuerpo que tú elijas para el patrón de URL. Mira antes el tráfico real con `inspector_network` y copia su forma para que tu respuesta falsa sea creíble.
- **Solo en ciertos casos**: `condition` limita la regla a una llamada concreta, y `once:true` la limita a un uso.
- **Un solo disparo concreto**: si prefieres cambiar un valor una vez, un punto de parada con `set-local`/`force-return` es más fino que una regla persistente.

La palanca es `inspector_rule` porque actúa **dentro del proceso** de la app, justo donde decide, sin red intermedia ni APK modificado. La contrapartida es la disciplina: una regla sigue viva hasta quitarla, así que sal siempre con `inspector_undo_all`, y recuerda que el permiso y el registro están ahí para que sepas (y puedas demostrar) qué cambiaste.

## Qué aprendimos
- Intervenir exige «Permitir intervenir»; sin él, `inspector_rule` da `isError`.
- `inspector_rule` tiene dos sabores: `kind:"value"` (retorno o argumento) y `kind:"net"` (estado, cabeceras y cuerpo falsos).
- `condition` y `once` acotan el cambio a lo que te interesa.
- Todo queda en `inspector_intervention` y se quita con `inspector_undo_all`.

## Consejos
- Pon el permiso justo antes de intervenir y quítalo al acabar; no lo dejes encendido «por si acaso».
- Cambia **una cosa a la vez** y comprueba el efecto antes de añadir otra regla; así sabes qué causó qué.
- Usa `inspector_rule` con `action:"list"` (por `kind`) para ver qué reglas siguen activas; `value` y `net` tienen listas separadas.
- Copia la forma del cuerpo real de `inspector_network` y modifica solo el campo que te interesa; una respuesta de forma distinta puede romper el parseo y confundirte.
- Para respuestas de error, prueba varios `status` (401, 403, 500) y un cuerpo vacío: son los caminos menos probados de una app.
- Si solo quieres un cambio de un uso, añade `"once":true` en vez de acordarte de quitarlo.

## Errores típicos
- La herramienta responde `isError` → falta «Permitir intervenir» (o la app no está habilitada) → `inspector_permission` con `permission:"intervene"` y `on:true`.
- «rule value add necesita method» (u otro parámetro) → falta un campo obligatorio de ese `kind`/`valueKind` → revisa la tabla de parámetros de [inspector_rule](../mcp/llamar-e-intervenir.md).
- La regla de red no hace efecto → el patrón no casa con la URL, o la petición no pasa por la pila Java (TLS nativo, conexión NIO) → mira la URL exacta en `inspector_network`; las conexiones NIO no se pueden modificar.
- Una condición nunca se cumple → origen ilegible, tipos distintos o `argN` mal contado (empieza en 0, sin `this`) → una condición ilegible cuenta como falsa, incluso con `!=`.
- La app sigue «rara» después de probar → quedaron reglas activas → `inspector_undo_all`.

## Siguiente paso
- Referencia completa: [Llamar métodos e intervenir](../mcp/llamar-e-intervenir.md).
- Para ver la red que vas a falsear: [Red](../mcp/red.md).
- Para pararte en una ejecución concreta y cambiarla a mano: `inspector_breakpoint` en la misma referencia.

<!-- VERIFICAR:
adb shell am force-stop com.lordmacu.fixture
inspector tool launch '{"pkg":"com.lordmacu.fixture","trace":true}'
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario intervene --ei seconds 180
adb logcat -d -s fixture:I   (esperar "iv doble=42 texto=hola fx activa=false" y "iv-net modo=real")
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":true}'
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"return","method":"com.lordmacu.fixture.iv.Bandera.activa","value":"true"}'
adb logcat -d -s fixture:I   (esperar activa=true)
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"value","action":"add","valueKind":"arg","method":"com.lordmacu.fixture.iv.Calculo.doble","argIndex":0,"value":"50","condition":"arg0 == 21"}'
adb logcat -d -s fixture:I   (esperar doble=100)
inspector tool network '{"pkg":"com.lordmacu.fixture"}'
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"*/config","status":200,"headers":["Content-Type: application/json"],"body":"{\"modo\":\"premium\"}"}'
adb logcat -d -s fixture:I   (esperar "iv-net modo=premium")
inspector tool rule '{"pkg":"com.lordmacu.fixture","kind":"net","action":"list"}'
inspector tool intervention '{"pkg":"com.lordmacu.fixture","action":"log"}'
inspector tool undo_all '{"pkg":"com.lordmacu.fixture"}'
adb logcat -d -s fixture:I   (esperar de nuevo doble=42 activa=false y modo=real)
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}'
-->
