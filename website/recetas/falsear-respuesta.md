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
inspector_launch {"pkg":"com.lordmacu.fixture","trace":true,"wait":true}
```

Respuesta (recortada):
```json
{
  "pkg": "com.lordmacu.fixture",
  "trace": true,
  "started": true,
  "state": "starting",
  "ready": true,
  "sessionId": 93,
  "pid": 14455
}
```
Importante (comprobado en el dispositivo): las reglas solo se aceptan si «Permitir intervenir» ya estaba encendido **al lanzar** la app; si lanzaste antes de encenderlo (paso 2), relanza. Y usa `wait:true`: sin él, una regla enviada en los primeros segundos responde `Esta app no admite intervenir: relánzala con la intervención activada`. Después de lanzar, dispara el escenario con el `am start` de arriba. En logcat (`adb logcat -s fixture:I`) verás `iv doble=42 texto=hola fx activa=false` y `iv-net modo=real`. Esos son nuestros valores de referencia.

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
{
  "allowed": true,
  "relaunch": false
}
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
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**No reproducido en este dispositivo.** En el Redmi físico la regla de retorno responde el error de arriba (el agente arrancó con `intervenir: potenciales devolver=0`, es decir, la JVMTI de este teléfono no ofrece forzar el retorno de un método) y `activa` se queda en `false`. En un dispositivo/emulador con esa capacidad la respuesta es `{"id":N}` y en logcat, en menos de un segundo, la línea pasa a `activa=true` mientras el resto (`doble=42 texto=hola fx`) sigue igual. Las reglas de **argumento** (paso 4) sí funcionan aquí.
<!-- no reproducido: forzar retorno (can_force_early_return=0 en el Redmi físico) -->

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
{
  "id": 2
}
```
El `id` de la regla es `2` (el `1` lo consumió el intento fallido del paso 3). En logcat la línea pasa a `doble=100`: verificado en el dispositivo. La condición sigue la gramática `<origen> (==|!=) <literal>`; si no se cumple, la regla simplemente no se aplica.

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
{
  "requests": [
    {"id": 3, "method": "GET", "url": "https://127.0.0.1:38667/config", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 15, "ms": 33.8, "modified": false, "cut": false},
    {"id": 4, "method": "GET", "url": "https://127.0.0.1:38667/config", "status": 200, "protocol": "HTTP/1.1", "reqBytes": 0, "respBytes": 15, "ms": 69.1, "modified": false, "cut": false},
    {"id": 7, "method": "GET", "url": "https://127.0.0.1:38667/config2", "status": 200, "protocol": "h2", "reqBytes": 0, "respBytes": 16, "ms": 42.7, "modified": false, "cut": false},
    {"id": 8, "method": "GET", "url": "https://127.0.0.1:38667/config2", "status": 200, "protocol": "h2", "reqBytes": 0, "respBytes": 16, "ms": 84.9, "modified": false, "cut": false},
    "… (recortado)"
  ],
  "next": 39
}
```
Esta lista solo salió con la app lanzada con `nativeTls:true` (en este Redmi físico los ganchos Java de TLS no entregan las lecturas; ver [capturar red](capturar-red.md)); sin él sale vacía. Salen GET a `https://127.0.0.1:38667/config` (el puerto cambia en cada ejecución) y `/config2` (h2), cada una duplicada: cliente y servidor local en el mismo proceso. Con eso armamos una respuesta falsa para `/config`: un 200 con un cuerpo distinto.

Le pedimos a Claude:
> «Responde a GET */config con un 200 y {"modo":"premium"}.»

Por debajo, Claude llama:
```text
inspector_rule {"pkg":"com.lordmacu.fixture","kind":"net","action":"add","httpMethod":"GET","pattern":"*/config","status":200,"headers":["Content-Type: application/json"],"body":"{\"modo\":\"premium\"}"}
```

Respuesta (recortada):
```json
{
  "error": "Esta app no admite intervenir: relánzala con la intervención activada"
}
```
**No reproducido en este dispositivo:** la regla de red respondió `Esta app no admite intervenir: relánzala con la intervención activada` (probado con lanzamiento normal y con `nativeTls:true`, ya con el permiso encendido antes de lanzar) y logcat siguió mostrando `iv-net modo=real`. Donde sí funciona, `iv-net modo=real` pasa a `iv-net modo=premium`: la app recibe nuestro cuerpo y el servidor local ni se entera.
<!-- no reproducido: regla de red (net-rule) rechazada en el Redmi físico --> Prueba también con `"status":500` y un `body` vacío para ver cómo maneja el error. La petición `/config2` va por HTTP/2; las reglas de red la fuerzan a HTTP/1.1 en conexiones nuevas, y la fixture abre una nueva en cada vuelta.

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
{
  "sessionId": 93,
  "log": [
    {"seq": 1, "ts": 1797102038382, "tid": 0, "kind": 100, "ruleId": 0, "objId": 0, "detail": "deshacer todo"},
    {"seq": 2, "ts": 1797102041861, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 3, "ts": 1797102042718, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 4, "ts": 1797102042852, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    {"seq": 5, "ts": 1797102043372, "tid": 14552, "kind": 1, "ruleId": 2, "objId": 0, "detail": "Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50"},
    "… (recortado)"
  ],
  "next": 21
}
```
En la prueba real el registro (`kind:1` = argumento reescrito) trae decenas de filas `Lcom/lordmacu/fixture/iv/Calculo;.doble(I)I arg0 → 50` (una por cada vuelta del escenario) y la fila `deshacer todo` del `undo_all` previo; las reglas rechazadas no dejan fila. Ahora deshacemos:

Le pedimos a Claude:
> «Deshaz todo lo que cambiaste en la app de prueba.»

Por debajo, Claude llama:
```text
inspector_undo_all {"pkg":"com.lordmacu.fixture"}
```

Respuesta (recortada):
```json
{
  "undone": true
}
```
En logcat vuelve `iv doble=42 texto=hola fx activa=false` e `iv-net modo=real`. Por último cerramos la puerta:

```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"intervene","on":false}
```

Respuesta (recortada):
```json
{
  "allowed": false,
  "relaunch": false
}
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
