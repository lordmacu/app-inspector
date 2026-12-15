# Llamar métodos e intervenir: call, breakpoints y reglas

Este grupo de herramientas **actúa** sobre la app en lugar de solo mirarla: ejecuta métodos dentro de su proceso, detiene hilos para inspeccionar o cambiar variables, y fuerza valores de retorno, argumentos o respuestas de red.

| Herramienta | Permiso que exige |
|---|---|
| `inspector_call` | *Permitir llamar* |
| `inspector_breakpoint` | *Permitir intervenir* |
| `inspector_rule` | *Permitir intervenir* |

Las dos puertas vienen **apagadas** en cada app. Se encienden con `inspector_permission` (ver [primeros-pasos.md](primeros-pasos.md)); sin permiso, la herramienta responde `isError`. Todo lo que hagas aquí queda en el log de intervención de la app (`iv log`).

Las tres herramientas están marcadas como destructivas y **no existen** con `--read-only`. Al terminar, `inspector_undo_all` quita todas las reglas y puntos de parada y reanuda los hilos detenidos (también [primeros-pasos.md](primeros-pasos.md)).

Flujo típico:

1. `inspector_call` para probar un método y ver qué devuelve.
2. `inspector_breakpoint` `set` → `wait` → `frame` → `set-local` / `force-return` → `resume` para investigar o alterar una ejecución concreta.
3. `inspector_rule` para dejar un cambio permanente (valor o respuesta de red) mientras pruebas.
4. `inspector_undo_all` para limpiar.

Las **condiciones** (`condition`) de `inspector_breakpoint` e `inspector_rule` siguen la misma gramática; se explica en [Condiciones](#condiciones-condition) al final de la página.

---

## `inspector_call` — Llamar a un método

Para qué sirve: ejecuta un método de la app dentro de su proceso y devuelve su resultado. Úsalo como "oráculo": probar una función de hash, de firma o de configuración con tus propios argumentos, sin tocar el APK.

| | |
|---|---|
| **Permiso** | *Permitir llamar* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: **ejecuta** código de la app (puede tener efectos secundarios) |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app, p. ej. `com.example.app`. | `"pkg": "com.example.app"` |
| `method` | string (≥ 1 car.) | sí | — | `Clase.método`, con la clase completa. | `"method": "com.example.app.util.Hash.sha256Hex"` |
| `args` | arreglo JSON | no | `[]` | Argumentos. Máx. 3500 caracteres al serializarse. Objeto vivo: `{"ref":"#n"}` o `{"ref":"Clase@hash"}`. Arreglos literales: `{"bytes":"<base64>"}` o `{"hex":"…"}` → `byte[]`; `{"ints":[…]}` → `int[]`; `{"longs":[…]}` → `long[]`; `{"strings":[…]}` → `String[]`. | `"args": ["hola", {"hex": "68656c6c6f"}]` |
| `on` | string | no | — | Instancia sobre la que llamar un método **no estático**: `#n` (handle) o `Clase@hash`. | `"on": "#12"` |
| `onNew` | boolean | no | — | Crea una instancia temporal con el constructor sin argumentos y llama el método sobre ella. Alternativa a `on`; no se combina con él. | `"onNew": true` |
| `construct` | boolean | no | — | Instancia la clase llamando a su `<init>`: `method` = clase completa, `sig` = descriptor del constructor (p. ej. `()V`), `args` = args del constructor. Devuelve el handle de la instancia nueva (con `pin: true` queda fijada para reusarla). | `"construct": true` |
| `onMain` | boolean | no | — | Ejecuta la llamada en el hilo principal. | `"onMain": true` |
| `timeoutSeconds` | entero 1–60 | no | 5 (el del agente) | Tiempo máximo de la llamada. | `"timeoutSeconds": 10` |
| `sig` | string (≤ 600 car.) | no | — | Firma JNI para elegir una sobrecarga, p. ej. `([BII)[B`. Si hay varias sobrecargas y no la das, el error lista las candidatas. | `"sig": "([BII)[B"` |
| `observe` | boolean | no | — | Dispara las capturas armadas **dentro** de la llamada (nunca breakpoints ni reglas). La respuesta suma `captures` (≤ 50: `id`, `method`, `phase`, `summary`), `ops` (agrupadas como en `inspector_capture`), `filtered` (solo las del hilo de la llamada) y `capturesComplete`. Arma antes con `inspector_capture` `set` ([capturas.md](capturas.md)). | `"observe": true` |
| `pin` | boolean | no | — | Fija el objeto devuelto (su handle) para que el GC no lo recolecte entre llamadas. Se suelta con `inspector_pin` `unpin` ([heap-java.md](heap-java.md)). | `"pin": true` |

La respuesta es `{status, value, handle, exception, ms}`.

### Ejemplos

**Método estático con argumentos simples:**

```json
{ "pkg": "com.example.app", "method": "com.example.app.util.Hash.sha256Hex", "args": ["hola"], "timeoutSeconds": 10 }
```

Mira `value` (lo que devolvió) y `exception` (si el método lanzó algo).

**Método de instancia sobre un objeto vivo, eligiendo sobrecarga y pasando bytes:**

```json
{
  "pkg": "com.example.app",
  "method": "com.example.app.crypto.Cipher.encrypt",
  "on": "#12",
  "sig": "([BII)[B",
  "args": [{ "hex": "68656c6c6f" }, 0, 5]
}
```

`#12` sale de `inspector_heap_find` o `inspector_get` ([heap-java.md](heap-java.md)).

**Instancia nueva (`onNew`) y objeto devuelto fijado:**

```json
{ "pkg": "com.example.app", "method": "com.example.app.net.ApiClient.buildHeaders", "onNew": true, "pin": true }
```

La clase necesita un constructor sin argumentos accesible. Con `pin`, el `handle` devuelto sobrevive al GC para usarlo después como `on` o como `{"ref":"#n"}`.

### Notas y límites

- En `args`, el texto `"#12"` o `"Clase@hash"` es un **String**. Para pasar un objeto vivo usa `{"ref":"#12"}`.
- Los arreglos literales deben casar con la firma del parámetro; si no, el error lo dice.
- `onNew`: si la clase no tiene constructor sin argumentos (o falla), la llamada da error de semántica.
- Con `pin`, si no se puede fijar (tope de 256 pines) la llamada igual corre y la respuesta trae `note`.
- Si el método es estático no hace falta `on` ni `onNew`.
- Si la llamada excede `timeoutSeconds`, sube el valor (máx. 60) o usa `onMain` solo si el método lo requiere.
- Las respuestas se recortan a ~24 KB (`truncated:true`).
- Relacionadas: `inspector_methods` para ver firmas ([heap-java.md](heap-java.md)), `inspector_capture` ([capturas.md](capturas.md)) para usar con `observe`.

---

## `inspector_breakpoint` — Puntos de parada

Para qué sirve: detiene hilos de la app en un método (o línea) para inspeccionar sus variables, cambiar un local o argumento, forzar el valor de retorno o continuar paso a paso. También puede aplicar una acción automática sin pausar.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: **pausa hilos** y puede cambiar variables y retornos |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | enum | sí | — | `set`, `clear`, `list`, `wait`, `resume`, `hold`, `frame`, `set-local`, `force-return`. Ver [Acciones](#acciones). | `"action": "set"` |
| `method` | string | `set` | — | `Clase.método` donde poner el punto de parada. | `"method": "com.example.app.auth.Session.login"` |
| `sig` | string | no | — | Firma JNI para desambiguar sobrecargas (`set`). | `"sig": "(Ljava/lang/String;Ljava/lang/String;)V"` |
| `line` | entero ≥ 1 | no | entrada del método | Línea donde parar (`set`). Sin ella, para en la entrada del método. | `"line": 42` |
| `once` | boolean | no | — | `set`: el punto desaparece al dispararse la primera vez. | `"once": true` |
| `main` | boolean | no | — | `set`: solo se dispara en el hilo principal. | `"main": true` |
| `timeoutSeconds` | entero 1–60 | no | — | `set`: plazo (en segundos) tras el cual un hilo detenido se reanuda solo; cuenta desde que el hilo se detiene, no desde el `set`. `wait`: cuánto esperar a que algún hilo se detenga (por defecto 60). | `"timeoutSeconds": 30` |
| `condition` | string | no | — | `set`: una comparación `<origen> (==\|!=) <literal>`; solo para si se cumple. Ver [Condiciones](#condiciones-condition). | `"condition": "arg0 == \"user@example.com\""` |
| `bpAction` | string | no | — | `set`: acción automática al dispararse, **sin pausar**: `set-local:<slot>:<valor>` o `force-return:<valor>`. Valor = `99`, `true`, `false`, `null`, `"texto"` o `#handle`. | `"bpAction": "force-return:true"` |
| `all` | boolean | no | — | `clear`: con `true` quita todos los puntos (incluidos los pre-armados). | `"all": true` |
| `id` | entero 1–65535 | `clear` (si no hay `all`) | — | `clear`: id del punto a quitar. | `"id": 3` |
| `parkId` | entero > 0 o `"all"` | según acción | — | Id del hilo detenido (lo da `wait` o `list`). Usado por `resume`, `hold`, `frame`, `set-local`, `force-return`. `"all"` vale en `resume` y `hold`. | `"parkId": 1` |
| `step` | `over` \| `into` \| `out` | no | — | `resume`: continúa paso por encima, entrando o saliendo. Sin él, simplemente continúa. | `"step": "over"` |
| `depth` | entero 0–255 | `frame` | `0` en `set-local` | Marco de la pila: 0 = el más reciente. | `"depth": 0` |
| `slot` | entero 0–65535 | `set-local` | — | Ranura de la variable local o argumento a cambiar. | `"slot": 2` |
| `value` | string | `set-local`, `force-return` | — | Valor nuevo: `99`, `true`, `false`, `null`, `"texto"` o `#handle` (el mismo formato que `inspector_rule`). | `"value": "\"otra-clave\""` |

### Acciones

| Acción | Para qué | Parámetros |
|---|---|---|
| `set` | Crea un punto de parada. | `method` (obligatorio), `sig`, `line`, `once`, `main`, `timeoutSeconds`, `condition`, `bpAction` |
| `list` | Lista los puntos de parada y los hilos detenidos. | — |
| `clear` | Quita un punto o todos. | `id`, o `all:true` |
| `wait` | Espera a que un hilo se detenga. | `timeoutSeconds` (por defecto 60) |
| `resume` | Reanuda un hilo detenido (o todos). | `parkId` (obligatorio; o `"all"`), `step` |
| `hold` | Renueva el plazo de un hilo detenido sin reanudarlo. | `parkId` (obligatorio; o `"all"`) |
| `frame` | Lee las variables de un marco de la pila de un hilo detenido. | `parkId`, `depth` (ambos obligatorios) |
| `set-local` | Cambia un local o argumento del marco detenido. | `parkId`, `slot`, `value` (obligatorios); `depth` |
| `force-return` | Fuerza el retorno del marco 0 con `value` y reanuda el hilo. | `parkId`, `value` (obligatorios) |

Una acción a la que le falta un parámetro obligatorio responde con un error de uso que nombra el parámetro (p. ej. `bp set-local necesita slot`).

### Ejemplos

**Poner un punto de parada de un solo disparo en el hilo principal:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "once": true, "main": true, "timeoutSeconds": 30 }
```

Devuelve el `id` del punto. Sin sesión viva queda pre-armado (`applied:"relaunch"`, `id:null`) y se arma en el próximo `inspector_launch`.

**Con condición, para parar solo para un usuario concreto:**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "condition": "arg0 == \"user@example.com\"" }
```

**Acción automática sin pausar (forzar el retorno `true`):**

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.license.Checker.isValid", "bpAction": "force-return:true" }
```

**Sesión completa: parar, inspeccionar, cambiar y continuar.**

1. Armar el punto sobre un método con `login(String user, String pass)`:

```json
{ "pkg": "com.example.app", "action": "set", "method": "com.example.app.auth.Session.login", "once": true, "timeoutSeconds": 60 }
```

2. Disparar la acción en la app (por ejemplo con `inspector_tap`) y esperar la parada:

```json
{ "pkg": "com.example.app", "action": "wait", "timeoutSeconds": 30 }
```

La respuesta trae el `parkId` del hilo detenido.

3. Ver las variables del marco 0 (sustituye `1` por el `parkId` real):

```json
{ "pkg": "com.example.app", "action": "frame", "parkId": 1, "depth": 0 }
```

4. Cambiar el local de la ranura 2 por otro texto:

```json
{ "pkg": "com.example.app", "action": "set-local", "parkId": 1, "slot": 2, "value": "\"otra-clave\"" }
```

5. Continuar:

```json
{ "pkg": "com.example.app", "action": "resume", "parkId": 1 }
```

**Forzar el retorno de un método detenido:**

```json
{ "pkg": "com.example.app", "action": "force-return", "parkId": 1, "value": "true" }
```

### Notas y límites

- **Plazos:** si no haces nada, el hilo detenido se reanuda solo al agotarse el plazo. `wait`, `frame` y `hold` lo renuevan; el tope duro es 5 minutos desde la parada.
- `once` hace que el punto desaparezca al dispararse.
- **Pre-armado:** un `set` sin sesión viva queda guardado y se arma en cada `inspector_launch` hasta que lo borres (`clear` con `all:true`). El detalle del mecanismo está en la [referencia del CLI (`bp`)](../cli/index.md).
- Con `line`, `argN` en `condition` lee el registro tal como esté en esa línea; para condiciones fiables, para en la entrada.
- Pausar el hilo principal congela la UI de la app: usa plazos cortos y `once`.
- Ve variables sin pausar con [inspector_capture](capturas.md) o [inspector_state](traza-y-estado.md); `inspector_undo_all` reanuda todo ([primeros-pasos.md](primeros-pasos.md)).

---

## `inspector_rule` — Reglas de valores y de red

Para qué sirve: deja un cambio **persistente** hasta que lo quites: hacer que un método devuelva un valor fijo, cambiar uno de sus argumentos, o servir una respuesta HTTP falsa para las peticiones que casen con un patrón. Útil para simular una cuenta premium, un flag activo o un servidor que responde otra cosa.

| | |
|---|---|
| **Permiso** | *Permitir intervenir* |
| **En `--read-only`** | No disponible |
| **Relanza o altera la app** | Sí: cambia el comportamiento de la app hasta `inspector_undo_all` |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `kind` | `value` \| `net` | sí | — | Tipo de regla: de valores (método) o de red. | `"kind": "value"` |
| `action` | `add` \| `clear` \| `list` | sí | — | Crear, quitar por `id` o listar. | `"action": "add"` |
| `valueKind` | `return` \| `arg` | `kind=value`, `add` | — | `return`: el método devuelve `value` sin ejecutarse. `arg`: se sustituye el argumento `argIndex` por `value`. | `"valueKind": "return"` |
| `method` | string | `kind=value`, `add` | — | `Clase.método` afectado. | `"method": "com.example.app.license.Checker.isPremium"` |
| `argIndex` | entero 0–255 | `valueKind=arg` | — | Índice del argumento (desde 0, sin contar `this`). | `"argIndex": 0` |
| `value` | string | `kind=value`, `add` | — | `99`, `1.5`, `true`, `false`, `null`, `"texto"` o `#handle`. | `"value": "true"` |
| `sig` | string | no | — | Firma JNI para elegir una sobrecarga (`kind=value`). | `"sig": "()Z"` |
| `condition` | string | no | — | Una comparación `<origen> (==\|!=) <literal>`; la regla solo se aplica si se cumple. Ver [Condiciones](#condiciones-condition). | `"condition": "arg1 != null"` |
| `once` | boolean | no | — | La regla se aplica una sola vez. | `"once": true` |
| `id` | entero 1–65534 | `clear` | — | Id de la regla a quitar (lo da `list` o el `add`). | `"id": 3` |
| `httpMethod` | string | `kind=net`, `add` | — | Método HTTP en mayúsculas (`GET`, `POST`…) o `*` para cualquiera. | `"httpMethod": "GET"` |
| `pattern` | string | `kind=net`, `add` | — | Patrón de la URL a interceptar. | `"pattern": "example.com/config"` |
| `status` | entero 100–599 | no | 200 | Código HTTP de la respuesta falsa. | `"status": 200` |
| `headers` | arreglo de strings | no | — | Cabeceras de la respuesta, cada una `"Nombre: valor"`. | `"headers": ["Content-Type: application/json"]` |
| `body` | string | `kind=net`, `add` | — | Cuerpo de la respuesta. Cadena vacía = sin cuerpo. Los cuerpos largos viajan aparte; no hay que hacer nada. | `"body": "{\"premium\":true}"` |

### Acciones

| `kind` + `action` | Para qué | Parámetros que usa |
|---|---|---|
| `value` + `add` | Fuerza retorno o argumento. | `valueKind`, `method`, `value`, `argIndex` (si `arg`), `sig`, `condition`, `once` |
| `net` + `add` | Respuesta de red falsa. | `httpMethod`, `pattern`, `body`, `status`, `headers`, `once` |
| `value`/`net` + `list` | Lista las reglas de ese tipo. | — |
| `value`/`net` + `clear` | Quita una regla. | `id` |

### Ejemplos

**Hacer que un método devuelva siempre `true`:**

```json
{ "pkg": "com.example.app", "kind": "value", "action": "add", "valueKind": "return", "method": "com.example.app.license.Checker.isPremium", "value": "true" }
```

**Cambiar el argumento 0 solo cuando cumple una condición, una vez:**

```json
{
  "pkg": "com.example.app",
  "kind": "value",
  "action": "add",
  "valueKind": "arg",
  "method": "com.example.app.net.ApiClient.request",
  "argIndex": 0,
  "value": "\"https://example.com/staging\"",
  "condition": "arg1 != null",
  "once": true
}
```

**Respuesta de red falsa:**

```json
{
  "pkg": "com.example.app",
  "kind": "net",
  "action": "add",
  "httpMethod": "GET",
  "pattern": "example.com/config",
  "status": 200,
  "headers": ["Content-Type: application/json"],
  "body": "{\"premium\":true}"
}
```

**Listar y quitar:**

```json
{ "pkg": "com.example.app", "kind": "net", "action": "list" }
```

```json
{ "pkg": "com.example.app", "kind": "net", "action": "clear", "id": 3 }
```

### Notas y límites

- Las reglas `value` y `net` tienen listas separadas: `list` y `clear` actúan sobre el `kind` indicado.
- Reglas de red: HTTP/2 se modifica forzando HTTP/1.1 en conexiones **nuevas**; las conexiones NIO no se pueden modificar. Para ver qué peticiones pasan y elegir el `pattern`, usa `inspector_network` ([red.md](red.md)).
- Si falta un parámetro obligatorio, la respuesta es un error de uso que lo nombra (p. ej. `rule value add necesita method`).
- Una regla sigue activa hasta `clear` o `inspector_undo_all` ([primeros-pasos.md](primeros-pasos.md)); si quieres un cambio de un solo uso, pon `once:true`.
- Para cambiar un valor solo en una ejecución concreta, usa mejor `inspector_breakpoint` con `set-local` o `force-return`.

---

## `inspector_intervention` — Estado y registro de intervenciones

Para qué sirve: consultar qué intervenciones tiene una app (estado) y el registro de lo que se cambió, cuándo y desde dónde (PC o teléfono). Solo lee; para quitar lo activo usa `inspector_undo_all` y para los permisos `inspector_permission` ([primeros-pasos.md](primeros-pasos.md)).

| | |
|---|---|
| **Permiso** | Ninguno |
| **En `--read-only`** | Disponible |
| **Relanza o altera la app** | No |

### Parámetros

| Parámetro | Tipo | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|---|
| `pkg` | string | sí | — | Paquete de la app. | `"pkg": "com.example.app"` |
| `action` | `"status"` \| `"log"` | sí | — | `status`: estado actual de la intervención; `log`: registro de intervenciones. | `"action": "log"` |
| `session` | id numérico o `"live"` | no | la viva o la última guardada | Solo `log`: sesión de la que leer el registro. | `"session": "live"` |
| `after` | entero ≥ 0 | no | 0 | Solo `log`: devuelve las entradas con `seq` posterior (pagina con el `next` de la respuesta). | `"after": 120` |
| `limit` | entero 1..1000 | no | 200 | Solo `log`: entradas por página. | `"limit": 50` |

### Ejemplos

**Ver el estado:**

```json
{ "pkg": "com.example.app", "action": "status" }
```

**Leer el registro por páginas:**

```json
{ "pkg": "com.example.app", "action": "log", "limit": 50, "after": 120 }
```

### Notas y límites

- `session`, `after` y `limit` solo se usan con `action:"log"`.
- Las reglas, paradas y permisos que cambies con [inspector_rule](#inspector_rule-reglas-de-valores-y-de-red) e [inspector_breakpoint](#inspector_breakpoint-puntos-de-parada) quedan en este registro.

---

## Condiciones (`condition`)

`inspector_breakpoint` (`set`) e `inspector_rule` (`kind=value`) aceptan una condición: **una sola comparación**, evaluada en cada disparo antes de parar o aplicar la regla. Si no se cumple, el disparo se ignora. Va **sin codificar**; el MCP la codifica solo.

```
<origen> (==|!=) <literal>
```

- **Origen:** `argN` (parámetro N desde 0, sin contar `this`) · `argN.campo:Descriptor` · `this.campo:Descriptor` (1 a 3 saltos; `this` no vale en métodos estáticos). El descriptor JNI del campo es obligatorio: `:I`, `:J`, `:Z`, `:Ljava/lang/String;`…
- **Literal:** entero · `true` · `false` · `null` · `"texto"`.
- **Ilegible = no se cumple**, también con `!=` (salto sobre `null`, campo inexistente, tipos que no se comparan).
- No existen `&&`, `||`, `<`, `>`, decimales ni hexadecimal.
- En apps con R8 usa el nombre **ofuscado** del campo (el del dex).

Ejemplos: `arg0 == 21`, `arg1 != null`, `arg0 == "user@example.com"`, `this.token:Ljava/lang/String; != null`, `this.mState:I == 3`. La gramática completa está en la [referencia del CLI](../cli/index.md).
