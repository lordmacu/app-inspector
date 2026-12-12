# ctl: leer, llamar e intervenir

Esta página documenta los comandos de `ctl` que **leen valores concretos**, **ejecutan métodos** de la app y **cambian su comportamiento**: `get`, `methods`, `call`, `bp`, `rule`, `iv`, `net-rule` e `ivs`. Se invocan con `tools\ctl.ps1 <comando> <pkg> …` (ver la portada de la referencia del CLI) y hablan con la app Inspector del teléfono, salvo `ivs`, que habla directo con el agente de un proceso.

Conceptos de fondo (permisos, handles, condiciones) en la referencia del MCP: [llamar e intervenir](../mcp/llamar-e-intervenir.md) y [primeros pasos](../mcp/primeros-pasos.md).

**Permisos.** `get` y `methods` no piden permiso. `call` exige *Permitir llamar* (`ctl allow-call <pkg> on`). `bp`, `rule`, `net-rule` y `ivs` exigen *Permitir intervenir* (`ctl iv <pkg> allow on`). Las dos puertas vienen apagadas en cada app. Todo lo que cambies queda en el log de intervención (`iv log`).

**Codificación `%XX`.** `tools/ctl.ps1` solo rechaza los argumentos fuera de `^[A-Za-z0-9_.:/=,@%+$\[\]-]+$` (responde `argumento no permitido: …` y sale con 2). Para `get` y `call` el script codifica solo el texto (ver cada comando). En `bp`, `rule` y `net-rule` **lo codificas tú**: espacio `%20`, comilla `%22`, `#` `%23`, `*` `%2A`, `;` `%3B`, `(` `%28`. Los archivos de `--body-file` y `ivs --steps` son rutas **en el dispositivo**, no en la PC.

**Tiempos de espera del cliente.** `get` y `methods` 120 s, `call` 180 s, `bp`/`rule`/`iv` 75 s, `net-rule` 40 s (dentro de la app, cada intervención espera hasta 40 s la respuesta del agente: si no llega, `tiempo agotado: la app no respondió a la intervención`).

**Valores** (`<valor>` de `rule`, `bp set-local`, `bp force-return`, `--action`): `99`, `-3`, `1.5`, `true`, `false`, `null`, `"texto"` o `#handle` (objeto vivo). Siempre en `%XX` si lleva comillas o `#`: `%22hola%22`, `%2312`. Dentro de las comillas valen los escapes `\n`, `\t`, `\r`, `\"`, `\\` y `\/`. Un valor inválido responde `Valor inválido «…»: usa 99, 1.5, true, null, "texto" o #handle`.

---

## `ctl get` — Leer un valor

Para qué sirve: lee un valor concreto (un campo estático, un objeto vivo por handle) y devuelve su tipo, valor y un handle si es un objeto. No ejecuta código de la app.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 get <pkg> <objetivo>` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_get`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<objetivo>` | sí | — | `Clase.campo`, `#n` (handle) o `Clase@hash`. Alfabeto `#A-Za-z0-9_.$@`, de 1 a 500 caracteres. Exactamente tres argumentos en total: cualquier otro número imprime el `usage` y sale con 2. | `com.example.app.Config.BASE_URL` |

`tools/ctl.ps1` codifica el objetivo en `%XX` (`#`, `$` y `@` no pasan crudos por el `sh` del dispositivo); `InspectorCtl` lo decodifica (`apiLine`), lo cita para el socket y **rechaza** los caracteres de control (`err el argumento 2 lleva caracteres de control`). Tú escribes el objetivo tal cual.

### Ejemplos

```powershell
tools\ctl.ps1 get com.example.app com.example.app.Config.BASE_URL
tools\ctl.ps1 get com.example.app '#12'
```

Devuelve JSON con tipo, valor y handle del objeto. Con `'#12'` entre comillas simples para que PowerShell no lo tome por comentario.

### Notas y límites
- Solo lectura: no invoca getters. Para ver todos los campos de un objeto, `object`; para ejecutar métodos, `call`.
- Un handle puede desaparecer tras un GC (`El objeto ya no existe (GC)`): fíjalo con `pin` o con `call --pin`.

---

## `ctl methods` — Métodos de una clase

Para qué sirve: lista los métodos de una clase para saber qué nombre y firma usar antes de `call`, `bp` o `rule`.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 methods <pkg> <Clase> [--inherited]` |
| **Permiso** | Ninguno |
| **Equivalente MCP** | [`inspector_methods`](../mcp/heap-java.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase>` | sí | — | Nombre completo de la clase. Se acepta una clase de arreglo (`[I`, `[Ljava/lang/String;`) codificada en `%XX`; con este comando `ctl.ps1` **no** la codifica por ti. | `com.example.app.net.ApiClient` |
| `--inherited` | no | desactivado | Incluye también los métodos heredados. | `--inherited` |

### Ejemplos

```powershell
tools\ctl.ps1 methods com.example.app com.example.app.net.ApiClient
tools\ctl.ps1 methods com.example.app com.example.app.net.ApiClient --inherited
```

### Notas y límites
- Si la clase no está cargada en la app, el error lo dice: escríbela completa, con su paquete.
- Con apps ofuscadas la clase se escribe como está en el dex (o resuelta con el mapping, si lo subiste con `mapping`).

---

## `ctl call` — Llamar a un método de la app

Para qué sirve: ejecuta un método **dentro del proceso** de la app y devuelve su resultado. Úsalo de oráculo (probar un hash, una firma, una configuración) con tus propios argumentos.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 call <pkg> <Clase.método> [<args-JSON>] [--on #n\|Clase@hash \| --on-new] [--on-main] [--pin] [--observe] [--timeout s] [--sig firma]` |
| **Permiso** | *Permitir llamar* |
| **Equivalente MCP** | [`inspector_call`](../mcp/llamar-e-intervenir.md) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pkg>` | sí | — | Paquete de la app. | `com.example.app` |
| `<Clase.método>` | sí | — | Clase completa + `.` + método (alfabeto `A-Za-z0-9_.$`, hasta 200; debe contener un punto). | `com.example.app.util.Hash.sha256Hex` |
| `<args-JSON>` | no | `[]` | Arreglo JSON de argumentos: debe empezar por `[` y medir ≤ 3500 caracteres. Es el cuarto argumento y no puede empezar por `--` (si empieza, se toma como una opción y los argumentos quedan en `[]`). | `'["hola"]'` |
| `--on #n\|Clase@hash` | no | — | Receptor: instancia viva sobre la que llamar un método no estático. Sin flag de receptor, el método se toma como **estático**. | `--on '#12'` |
| `--on-new` | no | desactivado | El agente crea una instancia temporal con el constructor sin argumentos (`<init>()V`) y llama el método sobre ella. No se combina con `--on`. Si la clase no tiene ese constructor o falla, status 6 (`la clase no tiene constructor sin argumentos` / `el constructor falló al crear la instancia`). | `--on-new` |
| `--on-main` | no | desactivado | Ejecuta en el hilo principal. | `--on-main` |
| `--pin` | no | desactivado | Fija el objeto devuelto (su handle sobrevive a los GC hasta `unpin` o hasta cerrar la sesión). Si no se puede fijar (tope de 256), la llamada corre igual y la respuesta trae `note`. | `--pin` |
| `--observe` | no | desactivado | Dispara las capturas armadas **dentro** de la llamada (nunca breakpoints ni reglas); la respuesta suma lo observado. Arma antes con `capture`. *(El manual en `docs/` no lo lista; está en el parser.)* | `--observe` |
| `--timeout s` | no | 5 | Tiempo máximo de la llamada: entero de 1 a 60. | `--timeout 10` |
| `--sig firma` | no | — | Firma JNI para elegir una sobrecarga, p. ej. `([BII)[B` (hasta 600 caracteres). Sin ella y con varias sobrecargas, el error lista las candidatas. | `--sig '([B)Ljava/lang/String;'` |

Argumentos JSON:
- Un texto `"#12"` o `"Clase@hash"` es **texto** para un parámetro String/Object. Para pasar un objeto vivo usa `{"ref":"#12"}` o `{"ref":"Clase@hash"}`.
- Arreglos literales (el agente los crea con JNI; el tipo debe casar con la firma): `{"bytes":"<base64>"}` o `{"hex":"0102ff"}` → `byte[]`; `{"ints":[1,2]}` → `int[]`; `{"longs":[1,2]}` → `long[]`; `{"strings":["a","b"]}` → `String[]` (sin `null` dentro). En la práctica manda el tope de 3500 caracteres de `<args-JSON>`.

Codificación: `tools/ctl.ps1` pasa a `%XX` el `<args-JSON>` (si no empieza por `--`) y el valor de `--on` y de `--sig`; `InspectorCtl` los decodifica y los cita (`apiLine`). Escribe el JSON entre comillas simples de PowerShell.

### Ejemplos

```powershell
# estático, con argumentos simples
tools\ctl.ps1 call com.example.app com.example.app.util.Hash.sha256Hex '["hola"]' --timeout 10

# instancia temporal, en el hilo principal
tools\ctl.ps1 call com.example.app com.example.app.Config.valor '[1,"a",{"ref":"#12"}]' --on-main --timeout 10
tools\ctl.ps1 call com.example.app com.example.app.Config.valor '[]' --on-new

# byte[] literal y sobrecarga elegida por firma
tools\ctl.ps1 call com.example.app com.example.app.util.Hash.sha '[{"hex":"68656c6c6f"}]' --sig '([B)Ljava/lang/String;'
```

Devuelve `{status, value, handle, exception, ms}`; si el método lanza, `exception` lo trae.

### Notas y límites
- Ejecuta código real de la app: puede tener efectos secundarios.
- Un `--timeout` fuera de 1–60, una `--sig` de más de 600 caracteres, un `--on` que no sea `#n` o `Clase@hash`, o un `<args-JSON>` que no empiece por `[`, hacen que el comando se rechace como uso inválido.
- Con un hilo bloqueado en un breakpoint, la llamada puede no volver: usa `bp resume` o `iv undo-all`.

---

## `ctl bp` — Puntos de parada

Para qué sirve: detiene un hilo al entrar en un método (o en una línea), te deja ver y cambiar sus variables locales o forzar su retorno, y lo reanuda. También admite una **acción automática** que se aplica sola al disparar.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 bp <pkg> <subcomando> …` (ver tabla) |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_breakpoint`](../mcp/llamar-e-intervenir.md) |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| `set` | Crea un punto de parada | `bp <pkg> set <Clase.método> [--sig s] [--line n] [--once] [--main] [--timeout s] [--if c] [--action a]` |
| `list` | Lista puntos y hilos detenidos | `bp <pkg> list` |
| `clear` | Quita un punto (o todos) | `bp <pkg> clear <id\|all>` |
| `wait` | Espera a que un hilo se detenga | `bp <pkg> wait [--timeout s]` |
| `frame` | Variables locales de un marco de un hilo detenido | `bp <pkg> frame <parkId> <n>` |
| `set-local` | Cambia una variable local | `bp <pkg> set-local <parkId> <n> <slot> <valor>` |
| `force-return` | Hace que el método termine ya con un valor | `bp <pkg> force-return <parkId> <valor>` |
| `resume` | Continúa un hilo detenido | `bp <pkg> resume <parkId\|all> [over\|into\|out]` |
| `hold` | Renueva el plazo de un hilo detenido | `bp <pkg> hold <parkId\|all>` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<Clase.método>` | sí (`set`) | — | Clase + `.` + método (`A-Za-z0-9_.$`, ≤ 200, con punto). | `com.example.app.Auth.login` |
| `--sig s` | no | — | Firma JNI para desambiguar sobrecargas; en `%XX`. Sin ella y con varias sobrecargas, el método no se resuelve. | `--sig %28Ljava%2Flang%2FString%3B%29Z` |
| `--line n` | no | entrada del método | Parar en la línea `n` (entero ≥ 1). | `--line 42` |
| `--once` | no | desactivado | Se dispara una sola vez. | `--once` |
| `--main` | no | desactivado | Solo en el hilo principal. | `--main` |
| `--timeout s` | no | 0 | Segundos antes de soltar el hilo solo: 0 a 600; `0` = el plazo por defecto del agente. En `wait`: 1 a 60 s, por defecto 60. | `--timeout 30` |
| `--if c` | no | — | Condición (ver más abajo); en `%XX`. | `--if arg0%20%3D%3D%2021` |
| `--action a` | no | — | Acción automática al disparar (ver más abajo); en `%XX` el valor. | `--action force-return:true` |
| `<id>` | sí (`clear`) | — | Id del punto: 1 a 65535, o `all`. Los ids 65472 a 65535 son los pre-armados. | `all` |
| `<parkId>` | sí | — | Id del hilo detenido (lo da `wait` o `list`). `resume` y `hold` aceptan también `all`; `frame`, `set-local` y `force-return` exigen un parkId concreto (> 0). | `1` |
| `<n>` | sí (`frame`, `set-local`) | — | Marco (profundidad), 0 a 255. | `0` |
| `<slot>` | sí (`set-local`) | — | Número de la variable local: 0 a 65535 (fuera de rango: `El slot debe estar entre 0 y 65535`). | `2` |
| `<valor>` | sí (`set-local`, `force-return`) | — | Ver "Valores" al inicio de la página. | `99` |
| `over\|into\|out` | no | continuar | Modo de paso de `resume`: por encima, entrar o salir. Sin modo, continúa normal. | `over` |

### Acción automática (`--action`)
Una acción que el agente aplica **sola** cada vez que el punto se dispara, sin que tengas que correr `wait`/`frame`/`set-local`:
- `--action set-local:<slot>:<valor>` — cambia la local `slot` (0 a 65535) del marco 0.
- `--action force-return:<valor>` — fuerza el retorno del método con ese valor.

`<valor>` en `%XX`. La acción solo viaja al punto **vivo**: sin sesión grabando, `bp set --action` se rechaza (`la acción del breakpoint requiere una sesión viva…`), porque lo guardado/pre-armado no la lleva.

### Condiciones (`--if`) de `bp` y `rule`
Una sola comparación, evaluada en cada disparo **antes** de parar o aplicar la regla; si no se cumple, el disparo se ignora.

```
<origen> (==|!=) <literal>
origen  = argN                                    parámetro N del método, desde 0 (sin contar this)
        | argN.<campo>:<tipo>[.<campo>:<tipo>…]    campo de un parámetro objeto (1 a 3 saltos)
        | this.<campo>:<tipo>[.<campo>:<tipo>…]    campo de la instancia (1 a 3 saltos; no vale en métodos static)
literal = entero (int/long) | true | false | null | "texto"
```

- Los campos llevan el **descriptor JNI** (`:I`, `:J`, `:Z`, `:Ljava/lang/String;`, `:[I`…). Se buscan por nombre y descriptor en la clase real del objeto y sus superclases (solo campos de instancia). En apps con R8 usa el nombre ofuscado del dex.
- Cómo compara: entero contra `int/long/short/byte/char` o `float/double` (por valor); `true`/`false` solo contra `boolean`; `"texto"` contra `java.lang.String` por contenido; `null` contra cualquier objeto.
- **Ilegible = no se cumple, también con `!=`** (salto sobre `null`, campo inexistente, `this` en un método static, tipos que no se comparan).
- No existen `&&`, `||`, `<`, `>`, decimales ni hexadecimal. `argN` fuera de rango se rechaza al dar de alta (`condición: el método no tiene el argumento N`).
- Con `--line n`, `argN` lee el registro tal como está en esa línea (puede haber sido reasignado): para condiciones fiables usa la entrada del método.
- En el CLI la condición va en `%XX`: espacio `%20`, `"` `%22`, `;` `%3B`, `(` `%28`, `[` `%5B`. Cada disparo busca los campos con JVMTI sin caché: en métodos muy calientes cuesta más una condición de campos que una de `argN`.

Ejemplos (sin codificar): `arg0 == 21` · `arg1 != null` · `arg0 == "user@x.com"` · `this.mState:I == 3` · `this.token:Ljava/lang/String; != null`.

### Ejemplos

```powershell
# parar una vez, solo en el hilo principal, y esperar
tools\ctl.ps1 bp com.example.app set com.example.app.Auth.login --once --main
tools\ctl.ps1 bp com.example.app wait --timeout 30

# mirar el marco 0 del hilo detenido, cambiar la local 2 y soltarlo
tools\ctl.ps1 bp com.example.app frame 1 0
tools\ctl.ps1 bp com.example.app set-local 1 0 2 99
tools\ctl.ps1 bp com.example.app resume 1

# forzar el retorno de un método detenido
tools\ctl.ps1 bp com.example.app force-return 1 true

# solo cuando arg0 == 21 (condición "arg0 == 21" en %XX)
tools\ctl.ps1 bp com.example.app set com.example.app.Auth.check --if arg0%20%3D%3D%2021

# acción automática: forzar retorno true cada vez que se dispare
tools\ctl.ps1 bp com.example.app set com.example.app.license.Checker.isPremium --action force-return:true

# listar y limpiar
tools\ctl.ps1 bp com.example.app list
tools\ctl.ps1 bp com.example.app clear all
```

`list` devuelve `breakpoints` y `parked`; `wait` devuelve `{parked: …}` o `{parked:null, timedOut:true}`; `set` devuelve `{id, applied, …}`. (`%3D` es `=`; está permitido escribirlo literal en el argumento, pero conviene codificar toda la condición.)

### Notas y límites
- **Pre-armado**: `set` y `clear all` funcionan **sin sesión viva**. Cada `set` queda guardado por app (máx. 64; mismo método+firma+línea reemplaza) y viaja en el archivo de arranque de cada `app-launch`, traducido a nombres del dex con el mapping. Sin sesión, `set` devuelve `{id:null, applied:"relaunch"}`; con sesión, `applied:"now"` (y también se guarda). Con el tope alcanzado: `Ya hay 64 puntos de parada guardados (el tope): quita uno con clear`. Un punto que no se puede resolver (varias sobrecargas sin `--sig`, o sin mapping) no viaja y la sesión avisa «Punto de parada X sin pre-armar».
- `clear <id>` quita solo el punto vivo; `clear all` borra también los guardados.
- Un hilo detenido se suelta solo al vencer su plazo; el tope duro es de 5 min. `hold` renueva el plazo; `wait` y `frame` también lo renuevan.
- Si el hilo se detiene antes de que conecte la PC, el aviso se repite al conectar: `list`/`wait` lo ven y `resume` lo suelta.
- `wait` sin permiso responde enseguida con el error de permiso (no espera los 60 s).
- Relacionados: `iv undo-all` reanuda todo; `ivs` hace lo mismo hablando directo con el agente.

---

## `ctl rule` — Reglas de valores

Para qué sirve: deja un cambio **persistente** sobre un método: que devuelva siempre un valor sin ejecutarse, o que reciba otro valor en uno de sus argumentos.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 rule <pkg> return <Clase.método> <valor> [--sig s] [--if c] [--once]` · `rule <pkg> arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once]` · `rule <pkg> list` · `rule <pkg> clear <id>` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_rule`](../mcp/llamar-e-intervenir.md) (`kind=value`) |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| `return` | El método devuelve `<valor>` sin ejecutarse | `rule <pkg> return <Clase.método> <valor> [--sig s] [--if c] [--once]` |
| `arg` | Cambia el argumento `n` por `<valor>` | `rule <pkg> arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once]` |
| `list` | Lista las reglas de valores | `rule <pkg> list` |
| `clear` | Quita una regla | `rule <pkg> clear <id>` |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<Clase.método>` | sí | — | Método afectado (`A-Za-z0-9_.$`, ≤ 200, con punto). | `com.example.app.Auth.login` |
| `<n>` | sí (`arg`) | — | Índice del argumento desde 0, sin contar `this`: 0 a 254. | `0` |
| `<valor>` | sí | — | Ver "Valores" al inicio; siempre en `%XX` si lleva comillas o `#`. | `%22hola%22` |
| `--sig s` | no | — | Firma JNI para elegir una sobrecarga; en `%XX`. | `--sig %28I%29Z` |
| `--if c` | no | — | Condición (misma gramática que en `bp`; sección "Condiciones" más arriba); en `%XX`. La regla solo se aplica si se cumple. | `--if arg1%20%21%3D%20null` |
| `--once` | no | desactivado | La regla se aplica una sola vez. | `--once` |
| `<id>` | sí (`clear`) | — | Id de la regla: 1 a 65535 (lo da `list` o el `return`/`arg`, que responden `{id}`). | `3` |

### Ejemplos

```powershell
# el método devuelve siempre true
tools\ctl.ps1 rule com.example.app return com.example.app.license.Checker.isPremium true

# cambiar el argumento 0, solo una vez y si arg1 != null ("arg1 != null" en %XX)
tools\ctl.ps1 rule com.example.app arg com.example.app.net.ApiClient.request 0 %22https%3A%2F%2Fexample.com%2Fstaging%22 --if arg1%20%21%3D%20null --once

tools\ctl.ps1 rule com.example.app list
tools\ctl.ps1 rule com.example.app clear 3
```

### Notas y límites
- Con la app grabando, la regla se aplica al instante; el método se resuelve contra los métodos que la sesión ya vio (con mapping, por nombre real). Sin sesión viva, el comando falla pidiendo una sesión.
- Para cambiar un valor solo en **una** ejecución concreta, mejor `bp` con `set-local` o `force-return`.
- `iv undo-all` o `iv status` ven y quitan todo; las reglas de red tienen su propia lista (`net-rule`).

---

## `ctl iv` — Estado y permiso de la intervención

Para qué sirve: consultar qué hay armado (reglas, puntos, hilos detenidos), leer el log de intervenciones, deshacer todo y encender o apagar el permiso *Permitir intervenir* desde la PC.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 iv <pkg> status\|undo-all\|log […]\|allow on\|off` |
| **Permiso** | Ninguno para `status`, `undo-all` y `log` (`undo-all` funciona también con el permiso apagado) · `allow` es la puerta misma |
| **Equivalente MCP** | [`inspector_undo_all`](../mcp/primeros-pasos.md) y [`inspector_permission`](../mcp/primeros-pasos.md) |

### Subcomandos

| Subcomando | Para qué | Sintaxis |
|---|---|---|
| `status` | Reglas, puntos y hilos detenidos actuales | `iv <pkg> status` |
| `undo-all` | Quita todas las reglas y puntos y reanuda los hilos | `iv <pkg> undo-all` (devuelve `{undone:true}`) |
| `log` | Registro de intervenciones | `iv <pkg> log [--session id\|live] [--after seq] [--limit n]` |
| `allow` | Enciende o apaga *Permitir intervenir* | `iv <pkg> allow on\|off` (devuelve `{allowed, relaunch}`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `--session id\|live` | no | sesión viva | Sesión cuyo log leer (id numérico > 0 o `live`). | `--session live` |
| `--after seq` | no | 0 | Solo entradas con secuencia mayor (entero ≥ 0), para paginar. | `--after 100` |
| `--limit n` | no | 200 | Entradas a devolver: 1 a 1000. | `--limit 50` |
| `on\|off` | sí (`allow`) | — | Estado del permiso. | `on` |

### Ejemplos

```powershell
tools\ctl.ps1 iv com.example.app allow on
tools\ctl.ps1 iv com.example.app status
tools\ctl.ps1 iv com.example.app log --limit 50
tools\ctl.ps1 iv com.example.app undo-all
tools\ctl.ps1 iv com.example.app allow off
```

### Notas y límites
- `allow` se aplica **al instante** desde la PC, sin confirmar en el teléfono, y queda en el log con origen PC. `relaunch` en la respuesta es `true` si, tras encenderlo, queda pendiente relanzar la app para que el agente tome el permiso.
- Hacer `undo-all` al terminar cualquier prueba; deja la app limpia (los puntos pre-armados guardados se borran con `bp clear all`).

---

## `ctl net-rule` — Respuestas de red falsas

Para qué sirve: sirve una respuesta HTTP inventada a las peticiones que casen con un método y un patrón de URL. Sirve para simular un servidor que responde otra cosa (cuenta premium, configuración distinta).

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 net-rule <pkg> <MÉTODO\|%2A> <patrón> [--status n] [--header K:%20V]… [--body t \| --body-file <ruta>] [--once]` · `net-rule <pkg> list` · `net-rule <pkg> clear <id>` |
| **Permiso** | *Permitir intervenir* |
| **Equivalente MCP** | [`inspector_rule`](../mcp/llamar-e-intervenir.md) (`kind=net`) |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<MÉTODO\|%2A>` | sí | — | Método HTTP en mayúsculas (`GET`, `POST`…, hasta 16 letras `A-Z`), o `%2A` (`*`) para cualquiera. | `GET` |
| `<patrón>` | sí | — | Patrón de la URL, en `%XX`. Admite `*`. Si lleva `://`, el `*` de la autoridad (host) no cruza a la ruta; un `*` final tras la autoridad (`https://*`) sí toma también la ruta. Una URL de más de 8 KiB no casa con nada. | `example.com%2Fconfig` |
| `--status n` | no | 200 | Código HTTP: 100 a 599. | `--status 404` |
| `--header K:%20V` | no | — | Cabecera `Nombre: valor` con el espacio codificado (la cabecera decodificada debe contener `": "`). Se repite para varias. | `--header Content-Type:%20application%2Fjson` |
| `--body t` | no | cuerpo vacío | Cuerpo en texto, en `%XX`. | `--body %7B%22premium%22%3Atrue%7D` |
| `--body-file <ruta>` | no | — | Cuerpo desde un archivo **del dispositivo**: de 1 byte a 1 MiB. Excluyente con `--body`. | `--body-file /data/local/tmp/resp.json` |
| `--once` | no | desactivado | La respuesta se sirve una sola vez. | `--once` |
| `list` | — | — | Lista las reglas de red (`netRules`). | `list` |
| `clear <id>` | — | — | Quita la regla (id 1 a 65535). | `clear 2` |

### Cómo viaja `--body-file`
La línea del socket está limitada, así que `InspectorCtl` (`netRule`) abre el archivo, comprueba que existe (si no: `err no existe el archivo del cuerpo`, salida 1) y reemplaza `--body-file <ruta>` por `--body-len <bytes>`, enviando los bytes tras la línea. No escribas `--body-len` a mano: es interno (el parser sí lo acepta, pero espera los bytes después de la línea). El resto de argumentos pasa tal cual.

### Ejemplos

```powershell
# GET a example.com/config responde JSON fijo ({"premium":true} en %XX)
tools\ctl.ps1 net-rule com.example.app GET example.com%2Fconfig --status 200 --header Content-Type:%20application%2Fjson --body %7B%22premium%22%3Atrue%7D

# cualquier método, cuerpo desde un archivo del dispositivo, una sola vez
tools\ctl.ps1 net-rule com.example.app %2A https%3A%2F%2Fexample.com%2Fapi%2F%2A --body-file /data/local/tmp/resp.json --once

tools\ctl.ps1 net-rule com.example.app list
tools\ctl.ps1 net-rule com.example.app clear 2
```

### Notas y límites
- HTTP/2 se modifica forzando HTTP/1.1 en conexiones **nuevas**; las conexiones NIO no se pueden modificar. Para elegir el patrón, mira antes qué URLs pasan con `net`.
- El patrón no puede superar el tope en bytes del agente y la regla se guarda con el estado de la intervención: `iv undo-all` la quita.
- Variante sin app (directo al agente): el paso `net-rule` de `ivs`, que toma una respuesta HTTP/1.1 **completa** desde un archivo.

---

## `ctl ivs` — Pasos de intervención directos al agente

Para qué sirve: ejecuta un guion de pasos de intervención (reglas, puntos de parada, esperas, inspección del marco) contra el agente de un **pid**, en una sola conexión, sin pasar por la app Inspector. Útil para pruebas reproducibles.

| | |
|---|---|
| **Sintaxis** | `tools\ctl.ps1 ivs <pid> --steps <archivo>` |
| **Permiso** | *Permitir intervenir* (el cfg de arranque del agente debe tener `allow intervene`) |
| **Equivalente MCP** | — |

### Argumentos y opciones

| Argumento / opción | Obligatorio | Por defecto | Descripción | Ejemplo |
|---|---|---|---|---|
| `<pid>` | sí | — | Pid del proceso con agente (entero positivo, de `modules <pkg> --procs`). Debe existir en `/proc`. | `12345` |
| `--steps <archivo>` | sí | — | Archivo de pasos **en el dispositivo**. Exactamente tres argumentos tras `ivs`; otra forma imprime el `usage` (salida 2). | `--steps /data/local/tmp/iv.txt` |

Sin otros clientes: el agente atiende a uno solo. Si la burbuja o una sesión del Inspector están conectadas, falla con `err no se pudo conectar al agente de <pid> (@inspector.<pid>)…`. Si el agente no manda HELLO en 10 s: `el agente no respondió (sin HELLO)`.

### Formato del archivo
Un paso por línea, campos separados por espacios; se ignoran líneas vacías y las que empiezan por `#`. Los pasos se numeran 1, 2, … en el orden del archivo. Las reglas (y las reglas de red) se numeran 1, 2, … en un contador compartido; los puntos de parada tienen el suyo. `@k` = el parkId que guardó el `wait-park` del paso `k`; un `<parkId>` numérico literal y `all` también valen.

Valores (`<valor>`): `99`, `-3`, un largo, `1.5`, `true`, `false`, `null`, `"texto"` (con `%XX` dentro de las comillas) o `#handle`. Las opciones `clave=valor` pueden ir en cualquier posición después del nombre del paso; `if=<cond>` va en `%XX`.

### Pasos

| Paso | Sintaxis | Qué hace |
|---|---|---|
| `rule-return` | `rule-return <clase> <método> <firma> <valor> [if=<cond>] [once]` | Regla de retorno. |
| `rule-arg` | `rule-arg <clase> <método> <firma> <n> <valor> [if=<cond>] [once]` | Regla de argumento; `n` 0 a 255. |
| `rule-clear` | `rule-clear <id>` | Quita la regla de valores `id`. |
| `net-rule` | `net-rule <MÉTODO\|*> <patrón> <archivo> [once]` | Respuesta falsa; `<archivo>` es la respuesta HTTP/1.1 **completa**, en el dispositivo (debe existir). El patrón va tal cual, sin `%XX`. |
| `net-rule-clear` | `net-rule-clear <id>` | Quita la regla de red `id`. |
| `bp` | `bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>]` | Punto de parada. `line` por defecto −1 (entrada); `timeout` en **milisegundos**, 0 = por defecto. |
| `bp-clear` | `bp-clear <id>` | Quita el punto `id`. |
| `wait-park` | `wait-park` | Espera hasta 30 s el próximo hilo detenido y guarda su parkId como `@k`. |
| `resume` | `resume @k\|all\|<parkId> [continue\|into\|over\|out]` | Reanuda un hilo (modo por defecto `continue`). |
| `frame` | `frame @k [depth=<n>]` | Muestra las variables locales del marco `depth` (por defecto 0). |
| `set-local` | `set-local @k slot=<n> [depth=<n>] <valor>` | Cambia la local `slot` del marco `depth` (por defecto 0). |
| `clear-all` | `clear-all` | Quita todo lo armado. |
| `sleep` | `sleep <ms>` | Espera `ms` milisegundos, imprimiendo lo que llegue (eventos de intervención). |

Aquí `<clase>`, `<método>` y `<firma>` son tres campos separados (clase con puntos, método, firma JNI como `(I)Z`), no `Clase.método`.

### Ejemplos

Archivo `/data/local/tmp/iv.txt` en el dispositivo:

```text
# hacer que isPremium devuelva true y parar en login
rule-return com.example.app.license.Checker isPremium ()Z true
bp com.example.app.Auth login (Ljava/lang/String;)Z once
wait-park
frame @3 depth=0
set-local @3 slot=2 99
resume @3
sleep 2000
clear-all
```

```powershell
tools\ctl.ps1 ivs 12345 --steps /data/local/tmp/iv.txt
```

Salida: una línea `[iv] paso k: <línea>` por paso seguida de lo que responde el agente (`[iv] status … req=k`, `[iv] parked park=… bp=…`, `[iv] frame …`, `[iv] resumed …`, `[iv] evento …`) y `[net] net.iv.read …` cuando se sirve una respuesta falsa.

### Notas y límites
- Cada paso espera su respuesta hasta **30 s** (`sin respuesta en 30 s`); `wait-park` espera 30 s el aviso de parada (`no llegó IV_PARKED en 30 s`).
- Un paso mal formado imprime `[iv] paso k inválido: <motivo>` y se salta; el comando sale con código 1 si algún paso falló o el agente cerró la conexión.
- `@k` solo vale si el paso `k` fue un `wait-park` que sí recibió una parada (`el paso k no pausó ningún hilo`).
- `rule-arg` acepta `n` hasta 255 (`rule` del CLI normal solo hasta 254).
- Parecido a `mem` (pasos directos para memoria), pero para intervención.
