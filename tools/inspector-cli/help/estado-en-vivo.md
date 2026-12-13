# Estado en vivo

Vigilar el estado de una app Android mientras corre: qué valor tiene ahora, qué lo cambió, cuál era el anterior y dónde nació un valor. Cubre campos Java, contenedores estándar (StateFlow, LiveData, Compose) y memoria nativa. Sirve igual desde el CLI (`inspector state`), el MCP (`inspector_state`) y la pestaña "Estado" del panel web.

Contenido: [0 Receta para agentes](#0-receta-para-agentes) · [1 Qué hace](#1-qué-hace) · [2 Vigilar campos](#2-vigilar-campos) · [3 Historial](#3-historial-valor-anterior-y-agrupados) · [4 Búsqueda](#4-búsqueda) · [5 Límites](#5-límites) · [6 Contenedores](#6-contenedores-estándar) · [7 ¿Quién lo tiene?](#7-quién-lo-tiene) · [8 Memoria nativa](#8-memoria-nativa) · [9 Cómo funciona por dentro](#9-cómo-funciona-por-dentro) · [10 Panel web](#10-panel-web-pestaña-estado)

## 0. Receta para agentes

Qué hacer, en orden, según lo que pida el usuario. Los ejemplos son llamadas MCP; el CLI equivalente es `inspector state <pkg> <acción> …` (secciones 2-8).

### 0.1 Antes de empezar

- **Dispositivo**: `inspector_device` (`list`/`use`) si hay más de uno conectado.
- **App habilitada** en el Inspector (`inspector_apps`). Vigilar **no** necesita "Permitir llamar" ni "Permitir intervenir": solo observa.
- **App release ofuscada**: sube su `mapping.txt` (`mapping <pkg> <versión> <ruta en el dispositivo>`, o `tools\push-mapping.ps1` desde la PC). Después escribe siempre **nombres reales**; las respuestas también salen con nombres reales.
- **Modo solo lectura** (`--read-only`): `watch`, `watch-native`, `unwatch` y `frameworks` se rechazan; `current`, `list`, `history`, `search` y `owner` funcionan.

### 0.2 Elegir la fuente

| El usuario quiere… | Haz |
|---|---|
| ver cómo cambia un campo (`token`, `contador`, un flag) | `watch` con `target` = `paquete.Clase.campo` |
| todos los campos de una clase | `watch` con `paquete.Clase.*` (solo los declarados en esa clase, no los heredados) |
| el estado de un ViewModel con `StateFlow`/`LiveData`/Compose | `frameworks` con `on:true` |
| saber de dónde salió un valor o cuándo apareció | `search` con `text` (y `inspector_find_value`, que incluye la parte `state`) |
| no sé en qué campo está un valor | `inspector_find_value` con `where=heap`, luego vigila el campo que aparezca (un `search` sin coincidencias ya trae un `hint` que lo dice) |
| quiero lo que devuelve un método | `inspector_capture` (`set` con `method`, luego `list`/`get`; no pide "Permitir intervenir") |
| quiero vigilar la lista que alimenta lo que veo en pantalla | `from-view` (CLI `state <pkg> from-view [--class RecyclerView] [--watch]`): devuelve `candidates` `{recycler, adapter, field, tipo, size, elemento}` leyendo solo campos del adapter (sin llamar código); con `watch:true` los vigila (y, si es un `ListAdapter`, enciende `frameworks`) |
| saber quién retiene un objeto | `owner` con el `obj` de una fila |
| vigilar bytes de un `.so` | `watch-native`: `hw:true` si hace falta saber **quién escribe** (1/2/4/8 bytes alineados); `poll` para regiones más grandes |

### 0.3 Receta A: un campo, desde el arranque de la app

1. Vigila **antes** de lanzar, para no perder las escrituras del arranque:
   `{"tool":"inspector_state","pkg":"com.app","action":"watch","target":"com.app.Sesion.token"}`
   Sin sesión viva responde `applied:"relaunch"` y `status:"guardada (se aplica al relanzar la app)"`: queda guardada.
2. Lanza **con el Inspector**: `{"tool":"inspector_launch","pkg":"com.app","wait":true}`. Las vigilancias guardadas viajan en el archivo de arranque y se arman antes de `Application.onCreate`. Si la app se abrió por fuera del Inspector, o el sistema rechazó el arranque temprano (ver sección 5), las escrituras de los primeros instantes no se ven.
3. Valor actual: `{"tool":"inspector_state","pkg":"com.app","action":"current"}`. Busca la vigilancia por `id` y lee `objects[]`: `obj`, `value`, `changes`, `writer`, `lastTs`.
4. Línea de tiempo: `{"tool":"inspector_state","pkg":"com.app","action":"history","target":"com.app.Sesion.token"}`. Pagina pasando `next` como `after`, y filtra un objeto con `obj`.
5. Al terminar, `unwatch` con `target` = el id. Con vigilancias de campo armadas, ART desoptimiza la app y la hace más lenta.

**Variante con la app ya abierta**: `watch` con `initial:true` responde `applied:"now"` y emite el valor actual de las instancias que ya existen. No hay historia anterior a ese momento. Si la clase aún no se cargó, el estado es "se armará al cargar su clase", y se arma sola cuando la app la usa.

### 0.4 Receta B: contenedores estándar (StateFlow, LiveData, Compose)

1. `{"tool":"inspector_state","pkg":"com.app","action":"frameworks","on":true}`. Con la app abierta se aplica al instante (`applied:"now"`). Para ver también el arranque, enciéndelo antes de `inspector_launch`.
2. Comprueba que se armaron: `action:"list"` → `frameworksStatus`. Puede decir "Contenedores: 5 instalados, 3 no encontrados (sin mapping o la app no lo usa)" (medido en la fixture release: los holders de Compose que la app aún no usó; se arman solos si su clase carga), listar los "omitidos"/"no encontrados", o "Contenedores: apagados". Si dice "Relanza la app para vigilar contenedores", relanza.
3. `action:"current"` trae filas `state.flow`, `state.livedata`, `state.livedata.post` y `state.compose` (también `mutableIntStateOf` y demás holders primitivos), una por objeto (`obj`). El `writer` es el código de la app que hizo el cambio, no el interior de la librería. Un `StateFlow` puesto a `null` sale como un objeto (el símbolo `NULL` interno de kotlinx), no como `null`: ver §6. La app y sus librerías (Compose, lifecycle) tienen sus propios `StateFlow`: identifica el tuyo por el valor o por el escritor.
4. ¿De quién es ese `StateFlow`? `{"tool":"inspector_state","pkg":"com.app","action":"owner","obj":123}` devuelve quién lo retiene (p. ej. el ViewModel).
5. Al terminar, `frameworks` con `on:false`.

Lo que no se ve:
- el valor inicial del constructor (`MutableStateFlow(0)`, `mutableIntStateOf(0)`);
- en una app release con R8, `postValue` cuando R8 lo inlineó en quien lo llama. `frameworksStatus` lo lista como omitido. `update {}` y `compareAndSet` sí se ven aunque R8 los inlinee.

### 0.5 Receta C: memoria nativa de un `.so`

1. Consigue la dirección: el usuario te la da, o la obtienes con `inspector_modules` (base de la lib) e `inspector_native_find` (un patrón). `target` = `libx.so+0xOFF` o `0xDIRECCION`.
2. `{"tool":"inspector_state","pkg":"com.app","action":"watch-native","target":"libx.so+0x1a2c","len":4,"hw":true}`, o con `"poll":100` en lugar de `hw`. Las dos opciones se excluyen.
   - `hw`: escritor exacto (`libx.so+0xOFF`). Solo 1, 2, 4 u 8 bytes alineados, y el CPU da unos 4 watchpoints (banco aparte de los breakpoints de ejecución de `inspector_native_hook` `hw:true`, ~6); la tabla propia del agente, de 8 entradas, sí la comparten ambos.
   - `poll`: hasta 4096 bytes y periodo de 20 a 60000 ms. No da escritor y no ve las escrituras entre dos lecturas; la primera lectura es la línea base.
3. `current` da el valor en hex little-endian (un `uint32` 50 sale `32000000`). `history` añade `diff` (`off`, `old`, `new`).
4. Al terminar, `unwatch`. Los ids nativos no se reutilizan en una sesión: tras 32 vigilancias nativas hay que relanzar la app.

### 0.5b Receta D: lo que devuelve un método (`@return`)

1. `{"tool":"inspector_state","pkg":"com.app","action":"watch","target":"com.app.Repo.cargar@return"}`. El `target` es `paquete.Clase.método@return`. Si el método tiene sobrecargas, añade `"sig"` con la firma JNI (p. ej. `"(I)Ljava/lang/String;"`); sin mapping la firma es obligatoria. Solo lectura: no pone breakpoints ni pausa la app.
2. Cada llamada que devuelve es un cambio: `current`/`history`/`search` lo muestran como cualquier vigilancia. El `value` es lo que devolvió el método (cadenas y `byte[]` acotados como en los campos), el `writer` es el **llamador real** (el primer marco fuera de la clase del método) y el `obj` es la instancia en la que se llamó el método, tomada al **entrar** (`0` si el método es estático). Se agrupa como los contenedores (tope de 50/s por instancia; los agrupados cuentan en `changes`).
3. Cuenta en el tope de 32 vigilancias. Añadida con la app en marcha se arma al momento (`HOOKS_ADD`); guardada antes de lanzar viaja en el arranque. Se quita al relanzar (`unwatch` la borra de lo guardado).

### 0.6 Cómo leer las respuestas

- `applied`: `"now"` = armada en la sesión viva; `"relaunch"` = guardada, se aplica al próximo arranque con el Inspector.
- `status`:
  - en `watch`: "instalada", "se armará al cargar su clase" o "guardada (se aplica al relanzar la app)";
  - en `list`: "activa" = ya llegaron eventos.
- `changes`: total de escrituras, contadas las agrupadas. Por encima de 50 cambios/s por objeto y campo, `history` muestra una fila con `grouped` = N en vez de N filas. **`value` siempre es el valor actual exacto.**
- `prev → value`: valor anterior y nuevo. `prev` es `null` en el primer cambio.
- `writer`:
  - campo: `paquete.Clase.método`;
  - contenedor: el llamador en la app;
  - nativo `hw`: `libx.so+0xOFF`;
  - nativo `poll`: `""`.
  Con mapping, el escritor puede ser una lista de candidatos marcada `(ambiguo)`; el real está en ella. Las escrituras hechas con `inspector_call` también salen, con el método llamado como escritor.
- `obj`: identidad del objeto (etiqueta JVMTI). **Cambia tras reconectar**: no compares `obj` entre sesiones.
- `ts`/`lastTs`: hora del reloj en milisegundos (epoch).
- `search` devuelve `matches`, `first` (primera aparición por vigilancia), `total`, `truncated` y `scannedTo`. `truncated: true` significa que **faltan coincidencias** y tiene dos causas: la búsqueda se cortó por tiempo (`scannedTo` = último evento recorrido) o hay más coincidencias que `limit` (`scannedTo` = `seq` de la última devuelta). En ambos casos repite con `after` = `scannedTo` para seguir desde ahí (y así hasta que `truncated` sea `false`). `first` y `total` cuentan solo el tramo de cada llamada.

### 0.7 Errores y qué hacer

| Mensaje | Qué hacer |
|---|---|
| "Ya hay 32 vigilancias (máx. 32 por app)…" | `list` y `unwatch` las que sobren |
| "el campo X no está declarado en Y (¿lo declara una superclase?)" | vigila la clase que lo declara |
| "clase inválida…" / "campo inválido…" | usa el nombre Java real `paquete.Clase.campo`, sin `()`, `:` ni firma |
| "Este dispositivo no permite vigilar campos…" | el ROM no lo permite: usa `frameworks`, `inspector_get` o `inspector_heap_find`/`inspector_object` |
| "Relanza la app para vigilar estado (agente anterior)" / "…contenedores" | `inspector_launch` |
| "tope de 32 vigilancias nativas" | relanza la app (los ids nativos no se reutilizan en la sesión) |
| "las 8 ranuras de hardware del agente están ocupadas…" | quita una vigilancia `--hw` (`unwatch`) o un `native-hook --hw` (`inspector_native_hook` clear) |
| "el CPU no tiene más watchpoints libres (~4)…" | quita una vigilancia `--hw` o usa `--poll` (los native-hook `--hw` usan otro banco del CPU) |
| "perf_event_open denegado…" | el Inspector lo pide solo; si sigue, el usuario ejecuta `tools\start-daemon.ps1 -Force` |
| "err perf: no se pudo guardar el valor original" / "…no se pudo bajar perf_event_paranoid" | el daemon no toca el kernel sin dejar antes registro del valor original: usa `--poll`; el usuario revisa `/data/local/tmp/inspectord/` |
| "el módulo X no está cargado" | espera a que la app cargue la lib (revisa con `inspector_modules`) |
| "un watchpoint de hardware vigila 1, 2, 4 u 8 bytes" / "el sondeo vigila de 1 a 4096 bytes" / "el periodo del sondeo va de 20 a 60000 ms" | corrige `len` o `poll` |
| "…no está disponible en modo solo lectura" | el panel o el MCP corre con `--read-only`: avisa al usuario |
| "No hay ninguna vigilancia X" / "no existe esa vigilancia" | mira los ids con `list` |

## 1. Qué hace

- **Vigilar no exige "Permitir intervenir"**: solo observa. Sí exige que la app esté habilitada y con sesión viva.
- Tres fuentes de estado:
  - **Campos Java** (`Clase.campo` o `Clase.*`): cada escritura queda con valor anterior → nuevo y el método que hizo el `putfield`.
  - **Contenedores estándar** (`frameworks on`): StateFlow/LiveData/Compose de la app. El escritor es el llamador real del contenedor. Vienen **apagados por defecto** (interruptor por app).
  - **Memoria nativa** (`watch-native`): una región de un `.so` o una dirección, por watchpoint de hardware o por sondeo.
- Las vigilancias **sobreviven a la desconexión** del cliente: los eventos van al backlog y la historia no tiene huecos. Al reconectar no se duplica ninguna. Máx. **32 vigilancias por app**.
- La identidad de un objeto es la **etiqueta JVMTI**, no el hash: un objeto que abriste antes con `object` puede tener otro id tras reconectar.
- El **dueño** de un objeto (quién lo retiene) no viaja en cada evento: se pide bajo demanda con `owner` (usa `referrers`).
- Si la app es release ofuscada y diste el mapping, escribes nombres reales y todo se muestra con nombres reales.
- Si el dispositivo no da la capacidad de vigilar campos, hay un error claro y el resto del Inspector (memoria, ganchos, traza) sigue activo.

## 2. Vigilar campos

```
inspector state <pkg> watch <Clase.campo|Clase.*> [--initial] [--full]
inspector state <pkg> watch <Clase.método@return> [--sig <firma JNI>]
inspector state <pkg> list
inspector state <pkg> current [--session s]
inspector state <pkg> value <seq> [--session s] [--offset n] [--limit n]
inspector state <pkg> unwatch <id>
inspector state <pkg> frameworks on|off
inspector state <pkg> owner <obj>
inspector state <pkg> from-view [--class <clase>] [--watch]
inspector state <pkg> watch-native <mód+0xOFF|0xADDR> <len> [--hw|--poll ms]
```

- `watch` con una clase que todavía no cargó queda "se armará al cargar su clase" y pasa a activa cuando llegan eventos. `--initial` emite además el valor actual de las instancias existentes (solo al agregar la vigilancia en vivo; la lectura inicial puede no incluir subclases).
- `watch` con `target` = `Clase.método@return` vigila el valor que **devuelve** un método (solo lectura, sin breakpoints): cada retorno es un cambio con el valor devuelto, el llamador real como `writer` y la instancia en la que se llamó el método (tomada al entrar; `0` si es estático) como `obj`. `--sig` (firma JNI) desambigua sobrecargas; sin mapping es obligatoria. Cuenta en el tope de 32 y se agrupa como los contenedores.
- **`--full`**: ese campo emite el valor **completo** (sin el recorte de 4096), hasta **64 KiB** (cadenas, `byte[]`, `char[]`; el resto como siempre). El tope de 50 cambios/s por clave no cambia. El valor completo se guarda en el Inspector y se lee por trozos con `state value`. Nota: 64 KiB es el tope por valor del agente (cabe en el ring de ganchos); no 1 MiB. El flag se guarda y viaja también en el arranque.
- **`value <seq>`**: sirve por trozos el valor completo guardado del evento `seq` (el número de una fila de `history`/`search`): `{seq, total, offset, chunk, encoding: "text"|"hex", more}`. `--limit` 1..16384 bytes por llamada (por MCP, `limit` 1..4000, por defecto 4000); pagina con `--offset` = `offset + len` hasta que `more` sea `false`. Un trozo de texto no parte caracteres UTF-8: si el último quedaría cortado, `len` es algo menor que el límite y el carácter sale entero en el trozo siguiente.
- `current` da el valor actual por vigilancia y objeto de la sesión. `list` muestra las vigilancias y su estado.
- `frameworks on` vigila los contenedores estándar de la app; `off` los apaga.
- `from-view` (§0.2): busca los `RecyclerView` vivos (`--class` = otra clase; sin `.` se entiende `androidx.recyclerview.widget.<clase>`) y devuelve `candidates` `{recycler, adapter, field, tipo, size, elemento}` leyendo solo campos del adapter, sin llamar código; con `--watch` los vigila de inmediato (cuentan en el tope de 32) y, si es un `ListAdapter`, enciende `frameworks`. Si no hay ningún `RecyclerView` vivo o sus adapters no tienen colecciones legibles, trae un `hint`.
- `owner <obj>` responde quién retiene el objeto (número de objeto como en `object`/`current`).
- **Nativo con `--hw`**: watchpoint de hardware, 1, 2, 4 u 8 bytes alineados, con escritor (pc/módulo). El CPU da ~4 watchpoints (los `native-hook --hw` usan breakpoints de ejecución, otro banco, ~6); la tabla del agente, de 8 entradas, la comparten ambos. Necesita `perf`: el daemon lo habilita bajo demanda y lo restaura al quitar la última vigilancia `--hw`. Una escritura desde un hilo recién creado en sus primeros ~250 ms puede no verse.
- **Nativo con `--poll ms`** (o sin opción): sondeo cada 100 ms por defecto, mínimo 20 ms, región <= 4 KiB. No ve escrituras intermedias entre dos sondeos y no da escritor. El primer sondeo emite una línea base. `--hw` y `--poll` son excluyentes.
- MCP: `inspector_state` con `action` = `current`, `list`, `watch` (`target`, `initial`, `full`; o `target` = `Clase.método@return` con `sig` opcional), `value` (`seq`, `offset`, `limit` 1..4000), `unwatch` (`target` = id), `frameworks` (`on`), `owner` (`obj`), `from-view` (`class`, `watch`), `history`, `search`, `watch-native` (`target`, `len`, `hw`, `poll`). `watch`, `watch-native`, `unwatch`, `frameworks` y `from-view` con `watch:true` no están en `--read-only`.

## 3. Historial, valor anterior y agrupados

```
inspector state <pkg> history <id> [--session s] [--obj n] [--after n] [--limit n]
```

- Cada cambio se muestra como **valor anterior → nuevo**, con hilo y escritor. Pagina con `--after` (el `next` de la respuesta) y `--limit` (1..2000); `--obj` filtra un objeto.
- Tope de **50 cambios/s por (vigilancia, objeto, campo)**: por encima, el agente guarda solo la última escritura de la ventana y la emite al cerrarla como "(N cambios agrupados)". Los intermedios no se listan, pero se cuentan, y **el valor actual siempre es exacto**.
- En nativo, la línea de tiempo muestra los tramos cambiados (`+0xOFF viejo → nuevo`).

## 4. Búsqueda

```
inspector state <pkg> search "<texto>" [--session s] [--ci] [--after n] [--limit n]
inspector find-value <pkg> "<texto>" [--where all|trace|heap|captures|state]
```

- `state search` busca un texto en los valores vistos de todas las vigilancias: dónde nació un valor y cuándo cambió. `--ci` no distingue mayúsculas; `--limit` 1..500.
- `truncated: true` en una búsqueda tiene dos causas: la búsqueda tiene un plazo (en una sesión muy larga se corta y `scannedTo` es el último evento recorrido) o hay más coincidencias que `--limit` (`scannedTo` es el `seq` de la última devuelta). Repite con `--after <scannedTo>` (MCP: `after`) para seguir desde ahí; `first` y `total` cuentan solo el tramo recorrido en cada llamada. En el panel, el botón "seguir buscando" hace lo mismo y suma las coincidencias.
- `find-value` suma la parte `state` (campos de estado en vivo que contienen el texto) junto a `origin`, `heap` y `captures`; `--where state` la pide sola.

## 5. Límites

- **Deopt de ART**: mientras haya vigilancias de campos armadas, `FIELD_MODIFICATION` desoptimiza la app (más lenta, posible jank). Quita las vigilancias que no uses.
- **Vigilancias guardadas y arranque**: al lanzar con el Inspector, las vigilancias guardadas viajan en el archivo de arranque (líneas `watch`) y el agente las arma justo después de cargarse, antes de `Application.onCreate`, así que no se pierde ninguna escritura temprana (ni las del `<clinit>`). En el emulador el agente entra con `wrap` (VMInit); en un teléfono real se adjunta durante `bindApplication` (`am start --attach-agent-bind`, API 28+), ~0,1 s después de crear el proceso y antes del código de la app (medido en el Redmi). Si el sistema rechaza esa opción, el daemon cae al `attach-agent` a la app ya arrancada (~0,7 s tarde): entonces las escrituras del `<clinit>` y de `Application.onCreate` no se ven. El Inspector conoce el `watchId` un poco después (~1 s, al conectar); eso solo retrasa `state list`, no la captura. Verificado en el e2e con una escritura en `Application.onCreate`. Una vigilancia añadida con la app ya en marcha empieza a ver desde ese momento (`--initial` lee además el valor actual); no hay historia anterior.
  - Medido en el Redmi (fixture, hilo principal con `--main`, escenario `estado` con 1 000 000 de escrituras a `contador` en otro hilo): sin vigilancias 4 tirones (máx. 134 ms, suma 233 ms); con `contador` vigilado 6 tirones (máx. 141 ms, suma 354 ms). La diferencia es pequeña en el hilo principal porque el campo caliente se escribe en un hilo de fondo; los tirones del arranque dominan.
- **Escrituras que no se ven**: las hechas con `Unsafe`, `VarHandle` o `Atomic*FieldUpdater` no generan evento de campo. Para StateFlow/LiveData/Compose usa `frameworks on`. Las hechas por un método que corres con `inspector call` (en su hilo o con `--on-main`) **sí** se ven, con ese método como escritor; el resto de lo que hace el agente por dentro (lectura inicial, recorridos del heap) no genera eventos.
- **`--initial`** solo al agregar la vigilancia en vivo; la lectura inicial puede no incluir subclases.
- **Máx. 32 vigilancias por app**; 50 cambios/s por (vigilancia, objeto, campo), con agrupado.
- **Contenedores** apagados por defecto; el escritor es el llamador real, no el interior de la librería.
- **Nativo**: hw = 1/2/4/8 bytes alineados, ~4 ranuras, escrituras de hilos nuevos en sus primeros ~250 ms pueden perderse; poll = región <= 4 KiB, mínimo 20 ms, pierde escrituras intermedias.
- **Identidad**: etiqueta JVMTI; tras reconectar un objeto puede cambiar de id.

## 6. Contenedores estándar

```
inspector state <pkg> frameworks on|off
```

- `frameworks on` vigila estos puntos de las librerías estándar, con estos nombres de vigilancia: `state.flow` (`StateFlowImpl.updateState`, privado: por él pasan `value =`, `compareAndSet` y `update {}`; si R8 lo inlineó, se enganchan en su lugar `setValue` y `compareAndSet`, nunca los tres), `state.livedata` (`MutableLiveData.setValue`), `state.livedata.post` (`postValue`), `state.list` (listas de RecyclerView: `ListAdapter.submitList`, con y sin `Runnable`) y `state.compose` (`mutableStateOf` y los holders primitivos `mutableIntStateOf`, `mutableLongStateOf`, `mutableFloatStateOf` y `mutableDoubleStateOf`, cada uno con su setter). Vienen **apagados por defecto**: el interruptor es por app y se guarda.
- Con la app ya corriendo, `on`/`off` se aplica **al instante** (sin relanzar); si no hay sesión viva responde `applied: relaunch` y se aplica al abrir la app. Al lanzar con el interruptor encendido, el archivo de arranque lleva `frameworks on` y los presets: el agente los arma ya encendidos justo después de VMInit, antes de `Application.onCreate`, así que no se pierde ninguna escritura temprana (verificado en el e2e Fase 2 con un `StateFlow` escrito en `Application.onCreate`). El valor que un contenedor recibe en su constructor (`MutableStateFlow(0)`, `mutableStateOf(x)`) no se ve: no pasa por `setValue`. `state list` trae `frameworksStatus`: el resumen del agente ("Contenedores: 5 instalados, 3 no encontrados (sin mapping o la app no lo usa)" en la fixture release, o cuáles faltan; un holder que la app aún no usó cuenta como no encontrado y se arma solo si su clase carga). Al conectar muy temprano (antes de `Application.onCreate`) ninguna clase de contenedor cargó aún y todo sale como no encontrado: mientras quede alguno pendiente, el Inspector repite la consulta (a los 2, 4, 6 y 8 s) y el resumen pasa a contar lo que se armó después.
- Cada fila lleva el valor nuevo y el **escritor real**: el llamador del contenedor en el código de la app (el primer marco de otra clase que la del método enganchado: con `updateState`, el que llamó a `value =`/`update {}`), no el interior de la librería. Ejemplo medido: `state.flow` termina en `4` con 4 cambios y escritor `…EstadoScenario.runContenedores`.
- **`state.list`** (listas de RecyclerView): cada `submitList` es un cambio. La fila trae el objeto lista y, si el agente puede leer su campo `size` (`ArrayList` y las listas con ese campo; sin llamar `List.size()`), `List(size=N) java.util.ArrayList@1a2b`; una lista inmutable sin `size` (`List.of`, `Collections.unmodifiableList`) sale solo con el objeto. La fila (`obj`) es el adaptador; `history` da un cambio por `submitList` con su tamaño y el escritor es el código de la app que lo llamó. Para ver los elementos: `inspector object <pkg> java.util.ArrayList@1a2b [--from n]` (el texto tal cual sale en `value`, sin `List(size=N)`; pagina). Se engancha un solo nivel: `ListAdapter` si sus dos `submitList` existen; si R8 inlineó alguno, `AsyncListDiffer.submitList(List, Runnable)` (por el que pasan ambos). Límite: un `AsyncListDiffer` usado directamente, sin `ListAdapter`, solo se ve con mapping que no tenga `ListAdapter` o con `ListAdapter` inlineado; sin mapping solo se vigila `ListAdapter`. El tamaño es el del momento de enviarla: si la app modifica la lista después, no se actualiza. **R8**: `submitList` es un delegado corto y R8 suele inlinearlo en quien lo llama o estrecharle la firma (`List` → `ArrayList`); en ese caso el gancho sale como "no disponible" en `frameworksStatus` y no hay filas. Medido con la fixture release: sin regla keep no se ve; con `-keep,allowobfuscation class androidx.recyclerview.widget.ListAdapter { void submitList(java.util.List); }` (ver `fixture/proguard-rules.pro`) sí.
- Se agrega **por nombre de vigilancia**: varios objetos del mismo tipo salen como filas distintas (`obj`). `postValue` y `setValue` de un mismo `LiveData` comparten objeto: el valor publicado aparece bajo `state.livedata.post` y, cuando el principal lo aplica, bajo `state.livedata`.
- Con mapping, el Inspector traduce los presets a los nombres ofuscados. Si R8 inlineó o quitó el método, el resumen dice "no encontrado (sin mapping o la app no lo usa)" y el resto sigue funcionando; para `LiveData` se prueba además la clase base.
- Las escrituras que no pasan por esos métodos (por ejemplo `Unsafe`) no se ven.
- `null` en un `StateFlow`: kotlinx lo guarda como su símbolo interno `NULL`, y así llega a `updateState`; la fila muestra ese objeto (`kotlinx.coroutines.internal.Symbol@…`), no `null`. En release R8 puede fusionar `Symbol` con otra clase y el nombre cambia: en la fixture sale `PipelinePhase@…` (la clase de ktor con la que se fusionó).
- **R8 en una app release** (medido con la fixture release sin reglas keep): con mapping, el Inspector sigue a R8 y emite los ganchos con los nombres ofuscados.
  - Sobreviven: `StateFlowImpl.updateState` (R8 inlinea `setValue` y `compareAndSet` en la app, pero no `updateState`: así se ven `flow.value = x` y `update {}` sin reglas keep), `MutableLiveData.setValue` (aunque R8 haya quitado `LiveData`), `mutableStateOf` y los holders primitivos (R8 fusiona `SnapshotMutableStateImpl` y `SnapshotMutableIntStateImpl`… en sus `ParcelableSnapshotMutable*State`; el Inspector busca el método por su dueño original).
  - **Límite**: `postValue` suele quedar inlineado en quien lo llama y no existe como método que enganchar. Ese contenedor no emite; `state list` → `frameworksStatus` lo lista como "omitidos: sin equivalente en el mapping". Si R8 inlineara también `updateState`, el Inspector engancha `setValue` y `compareAndSet` (lo que de ellos quede).
  - Si lo necesitas, conserva `postValue` con `-keep,allowobfuscation` (ejemplo en `fixture/proguard-rules.pro`).
  - Un holder que la app no usa no está en el dex ni en el mapping, o está pero su clase no cargó: cuenta como "no encontrado" y no estorba.
  - Con mapping, el escritor puede salir como una lista de candidatos marcada `(ambiguo)` si varios métodos ofuscados comparten nombre; incluye el real.

## 7. ¿Quién lo tiene?

```
inspector state <pkg> owner <obj>
```

- El dueño no viaja en cada evento (sería caro): se pide **bajo demanda** con el `obj` de una fila de `current`/`history`. Usa `referrers` de memoria y devuelve quién retiene el objeto, p. ej. el `ViewModel` o el *holder* que guarda el `StateFlow`.
- Necesita la memoria del agente (sesión viva); la identidad es la etiqueta JVMTI, así que tras reconectar el `obj` puede ser otro.

## 8. Memoria nativa

```
inspector state <pkg> watch-native <mód+0xOFF|0xADDR> <len> [--hw|--poll ms]
```

- `target`: `libx.so+0x10` (módulo + desplazamiento) o `0xDIRECCION` absoluta. `len` es posicional. `--hw` y `--poll` son excluyentes; sin ninguno, sondeo cada 100 ms.
- **`--hw`**: watchpoint de hardware (`perf_event`, escritura). 1, 2, 4 u 8 bytes alineados. Cada cambio trae el **escritor** como `libx.so+0xOFF` (módulo y desplazamiento del código que escribió). Límites: ~4 watchpoints del CPU (`native-hook --hw` usa breakpoints de ejecución, otro banco, ~6) y la tabla del agente de 8 entradas, compartida por `state --hw` y `native-hook --hw`. Si no cabe, el error dice la causa: "las 8 ranuras de hardware del agente están ocupadas: quita alguna vigilancia --hw o native-hook --hw" o "el CPU no tiene más watchpoints libres (~4): quita alguna vigilancia --hw o usa --poll". El daemon activa `perf` (`perf_event_paranoid` a -1) al armar la primera y lo devuelve a su valor al quitar la última vigilancia `--hw` de cualquier app, al morir la app que las tenía (si solo se corta la conexión y la app sigue viva, se mantiene: la reconexión las repone), al parar el Inspector o al salir el daemon. Excepción: si se usó un `native-hook --hw`, queda en -1 hasta que el daemon o el Inspector se reinicien.
- **`--poll ms`**: un solo hilo del agente (`insp-statepoll`) lee todas las regiones (<= 4 KiB, mínimo 20 ms). Sin escritor (`""`); las escrituras intermedias entre dos lecturas no se ven. El primer valor leído (fase 0) es la línea base.
- Los ids son `0x7100 + i` y no se reutilizan en una sesión; tope de 32 vigilancias nativas.
- `state live` muestra el valor actual en hex (little-endian: un `uint32` 50 es `32000000`); `state history` agrega `diff`: los tramos que cambiaron (`off`, `old`, `new`). La vigilancia sobrevive a cortar el cliente: los cambios del corte llegan al reconectar.
- Ejemplo con la fixture: el escenario `estado-nativo` loguea `estado-nativo dir=0x…` (la dirección de `fx_estado` en `libcronet_fx.so`) y escribe 1..50 cada 100 ms; `tools\e2e-state.ps1 -Fase 3` lo valida con sondeo (y con `-Hw` en un teléfono real).
- Medido en el Redmi: `--hw` sobre `fx_estado` da valor final `32000000`, 50 cambios y escritor `libcronet_fx.so+0x1774`; con 4 vigilancias `--hw` armadas la quinta fue rechazada (entonces con el texto anterior "sin ranura de depuración libre…"; los mensajes actuales de causa separada no se han ejecutado en un dispositivo, solo se prueban en host); el hilo `insp-statepoll` con `--poll 100` queda en ~0 % de CPU en `top -H`. `perf_event_paranoid` vuelve a su valor al arrancar el siguiente daemon si el anterior murió sin salir (SIGTERM).
- Si el daemon se mata (SIGTERM), `perf_event_paranoid` queda en -1 hasta el próximo arranque del daemon: vuelve a arrancarlo (o reinicia el teléfono) para restaurarlo.

## 9. Cómo funciona por dentro

Esta sección explica el camino de un cambio, de la app a tu pantalla. No hace falta para usar la función; sirve para entender las respuestas raras. Los números salen del código (`agent/src/state*.cpp`, `app/.../state/*.kt`).

### 9.1 El camino de un dato

```
 PROCESO DE LA APP (agente, C++)
 ┌────────────────────────────────────────────────────────────────────┐
 │ campos Java      JVMTI FieldModification (solo campos vigilados)   │
 │ contenedores     ganchos dinámicos de categoría "state"            │
 │ memoria nativa   watchpoint perf (hw)  o  hilo insp-statepoll      │
 │          │                                                         │
 │          ▼                                                         │
 │ AGRUPADOR: máx. 50 eventos/s por (vigilancia, objeto, campo);      │
 │ lo que sobra se cuenta ("grouped") y la última escritura sale      │
 │ siempre al cerrar la ventana de 1 s                                │
 │          │  trama HOOK (categoría state)                           │
 └──────────┼─────────────────────────────────────────────────────────┘
            ▼   ids de vigilancia: 0x4000+ contenedores
 APP INSPECTOR                      0x7000+ campos, 0x7100+ nativas
 guarda cada HOOK en la base de la sesión (tabla `hooks`, categoría state)
            │
            ▼   socket de consultas: state · state-history · state-search
 CLI (`inspector state`) · MCP (`inspector_state`) · panel web (pestaña Estado)
```

- Lo que ves es **lo que quedó en la base de la sesión**. Las consultas no hablan con la app: leen esa base. Por eso `current`, `history` y `search` también sirven con la app muerta (con una sesión pasada: `--session`). Alta y baja de vigilancias sí van a la app (9.2).
- Cada trama HOOK lleva: hora del agente, hilo, id de vigilancia, fase (0 = valor leído sin que nadie escribiera, 1 = cambio), objeto, y los valores. En campos: valor nuevo, nombre del campo, clase del dueño y escritor. En nativo: los bytes, la ubicación y el escritor. Al final, siempre, el contador de agrupados.
- Los ids de cable: `0x4000+` son los contenedores (ganchos dinámicos), `0x7000+` los campos (tope del agente: 256) y `0x7100+` las nativas (tope: 32). El tope por app que pone el Inspector es 32 (§1).

### 9.2 Vida de una vigilancia

1. **Se guarda por app.** `watch` (CLI, MCP o panel) la escribe en un archivo del Inspector (`state-<pkg>.txt`). Máx. **32** por app; repetir la misma clave la reemplaza. Lo mismo el interruptor `frameworks`.
2. **Viaja en el arranque.** Al lanzar la app con el Inspector, las vigilancias de campo van en el archivo de arranque (líneas `watch clase|campo|firma|`, con nombres ofuscados si hay mapping) y también `frameworks on` si está encendido. Las nativas **no** van en ese archivo: se mandan por comando al conectar.
3. **Se arma al cargar el agente.** El agente lee esas líneas dentro de `VMInit`, antes de `Application.onCreate`. En un teléfono real el agente entra durante `bindApplication` (`am start --attach-agent-bind`) solo si la API es >= 28 **y** `ro.debuggable=1`. Si no, el daemon cae al attach tardío: la app ya corre y las escrituras tempranas (`<clinit>`, `Application.onCreate`) no se ven. En el emulador entra con `wrap`.
4. **Clase aún no cargada = pendiente.** El agente escanea las clases cargadas. Si la clase no está, deja la vigilancia como pendiente y la arma cuando JVMTI avisa `ClassPrepare` de esa clase. Si la clase está pero no tiene ese campo, responde error ("el campo … no está declarado en …").
5. **Se agrega y se quita en vivo.** Con la app corriendo, `state watch` / `unwatch` / `frameworks` se aplican al instante. Sin sesión viva queda guardado y se aplica al relanzar.
6. **Al reconectar se reenvían, sin duplicar.** Cada vez que el Inspector se conecta al agente (AGENT_CAPS), manda de nuevo todas las vigilancias guardadas. El agente identifica una vigilancia por (clase, campo, firma) o por (módulo, valor, modo y largo), así que reenviar la misma da el mismo id.
7. **Una baja no libera el id.** Una vigilancia quitada queda inactiva y su id no se vuelve a dar a otra, porque ya pudo emitir eventos y la historia los usa. (La única excepción: un alta que falló antes de emitir.)

Qué significan `applied` y `status` en la respuesta de `watch`:

| `applied` | `status` | Qué pasó |
|---|---|---|
| `now` | `instalada` | El agente la armó ya. Los eventos empiezan a llegar. |
| `now` | `se armará al cargar su clase` | Aceptada, pero la clase no está cargada: queda pendiente (paso 4). |
| `now` | un mensaje de error | El agente la rechazó (campo inexistente, sin ranura de hardware, módulo no cargado…). Sigue guardada, y se reintenta al relanzar o reconectar. |
| `relaunch` | `guardada (se aplica al relanzar la app)` | No hay sesión viva (o el agente no contestó a tiempo). Se aplicará en el próximo arranque o conexión. |

En `state list`, el `status` de cada vigilancia pasa por: `guardada` (sin sesión) → `instalada` o `se armará al cargar su clase` (la app la tiene) → `activa` (ya llegó al menos un evento de ese campo). Una vigilancia `Clase.*` se marca `activa` con el primer evento de cualquier campo de la clase.

### 9.3 Identidad y valores

- **Objeto (`obj`)**: es una **etiqueta JVMTI** que el agente le pone a la instancia la primera vez que la ve. No es el hash. Es estable mientras la app siga viva y conectada; tras reconectar, la misma instancia puede salir con otro número (§7). Un campo estático sale con `obj` 0.
- **Valor**: texto ya formateado. Cadenas entre comillas (con `…` si se cortaron; el tope es el menor entre el límite vigente de cadenas y 4096 bytes), números tal cual, caracteres entre apóstrofes, objetos como `Clase@hash` (nombre simple de la clase, con el nombre real si hay mapping, y el hash en hex), arreglos como `Clase[largo]@hash`.
- **Nativo**: el valor son los bytes en el orden de la memoria (little-endian) como hex, hasta 4096 bytes (`…` si hay más; en realidad min(límite vigente, 4096)). Un `uint32` 50 es `32000000`. Una región que no se pudo leer sale como no legible.
- **Valor anterior (`prev`)**: el agente **no** lo manda. El Inspector lo reconstruye: usa el último valor visto de esa (vigilancia, objeto, campo) dentro de la consulta y, si es el primer evento de la página, lo busca hacia atrás en la base (hasta 50 000 filas (`seq`) de la tabla de ganchos hacia atrás y dentro del plazo). Si no encuentra nada, `prev` es `null` (el panel muestra `—`).
- **`changes`** (en `current`) = suma de (1 + agrupados) de todos los eventos que no son lectura inicial. Cuenta también lo que el agrupador resumió. El **valor actual** es siempre el del último evento, exacto, aunque se hayan agrupado los intermedios.
- **Hora**: el agente usa su reloj monotónico (`CLOCK_MONOTONIC`). Al consultar, el Inspector lo convierte a hora de pared (ms) con el mismo reloj de su lado. Dos límites: ese reloj no avanza en reposo profundo (la hora puede salir más tarde que la real), y un evento de otro arranque del dispositivo no tiene hora válida (`ts: null`).
- **Escritor**: el método (campo Java: el que hizo el `putfield`; contenedor: el llamador, ver §6; nativo hw: `lib.so+0xOFF`; nativo sondeo: vacío). Con mapping sale con nombres reales; si varios métodos ofuscados comparten nombre sale una lista `(ambiguo)`.

### 9.4 Contenedores por dentro

- Son **ganchos dinámicos** (los mismos de `hooks`) de categoría `state`, no vigilancias de campo. Los métodos que se enganchan están listados en §6; la lista puede cambiar entre versiones.
- Cada gancho emite solo el evento de **entrada** del método (fase 1 = cambio) con el valor que recibe, el objeto `this` y el escritor. No emiten la lectura inicial.
- El **escritor** es el método que llamó al contenedor, tomado de la pila de la app en el momento (detalle en §6).
- **Agregación por nombre**: varios ganchos distintos (por ejemplo `setValue` y `compareAndSet` de un `StateFlow`) comparten un mismo nombre de vigilancia (`state.flow`). El agrupador del agente los cuenta juntos (mismo tope de 50/s por nombre y objeto) y el Inspector los junta bajo el primer id. Objetos distintos del mismo tipo son filas distintas.
- **Interruptor por app**, apagado por defecto. Al encenderlo el Inspector manda `frameworks on` al agente y la lista de ganchos (`HOOKS_ADD`). Con la app ya corriendo se aplica al instante; apagarlo deja de emitir, pero lo que ya estaba pendiente en el agrupador se termina de enviar.
- **Mapping (R8)**: los ganchos del preset se traducen a los nombres ofuscados antes de mandarlos. Se prueba, en orden: el método traducido; el método "hospedado" (R8 fusionó la clase en otra y el método sigue ahí); y, para `LiveData`, la clase base. Lo que no se puede enganchar queda en el resumen `frameworksStatus` de `state list` ("omitidos…" o "no encontrados…").
- **Qué pierde una app release**: lo que R8 inlineó o quitó no existe como método y no se puede enganchar; ese contenedor no emite. El detalle de qué sobrevive y qué no está en §6.
- Necesitan que el agente pueda leer `this` (capacidad de variables locales de JVMTI). Si el dispositivo no la da, el agente solo lo anota en su log y no anuncia la capacidad de contenedores (bit 1024). Con un agente actual (anuncia los comandos de estado, bit 512, pero no el 1024) el Inspector responde "Este dispositivo no permite vigilar contenedores…"; "Relanza la app para vigilar contenedores" sale solo con un agente más viejo. El resto sigue funcionando.

### 9.5 Nativo por dentro

- **`--hw`**: un watchpoint de hardware (`perf_event_open`, `HW_BREAKPOINT_W`) en cada hilo del proceso. Los hilos nuevos se enganchan al revisar cada ~250 ms. Al llegar una muestra, el agente lee los bytes **en ese momento** (puede ser un valor posterior si hubo varias escrituras seguidas; el valor final es exacto) y busca el módulo del `pc` para formar `lib.so+0xOFF`. Límites: 1, 2, 4 u 8 bytes alineados. La CPU da ~4 watchpoints en total, compartidos con `native-hook --hw` (la tabla propia del agente tiene 8 entradas, pero la CPU se acaba antes). Si no queda ranura, el error lo dice.
- **`--poll ms`** (el modo por omisión): **un solo hilo** del agente, `insp-statepoll`, lee todas las regiones con `process_vm_readv` cada `ms` (por defecto 100, entre 20 y 60 000). La primera lectura sale como línea base (fase 0) para que el primer cambio real traiga su diff. Después solo emite cuando los bytes cambian. No ve escrituras intermedias entre dos lecturas y no conoce al escritor. Si la región deja de leerse, a la 50ª lectura fallida seguida lo anota en el log del agente.
- Alta: el agente comprueba que el rango esté mapeado y sea legible (y que la dirección esté alineada, en hw) antes de aceptarla; si no, error en español. Una misma ubicación con otro largo o modo es **otra** vigilancia.
- Ids `0x7100 + i`; no se reutilizan dentro de una sesión (§9.2, punto 7).

### 9.6 Costos y límites

- **Campos Java**: mientras haya alguna vigilancia de campo armada, el agente tiene encendido el evento `FIELD_MODIFICATION` de JVMTI y ART desoptimiza la app (más lenta, posible jank). Cuando quitas la última, el evento se apaga. Mide el jank en §5.
- **Agrupador**: sigue como máximo 4096 claves (vigilancia, objeto, campo) a la vez. Si se llena, los eventos que no caben se cuentan como descartados (no hay error visible).
- **Lectura inicial** (`--initial`): hasta 256 instancias por clase y 1024 valores en total por lectura; lo que pasa de ahí se omite (queda en el log del agente).
- **Consultas** (siempre del lado del Inspector, con memoria acotada):
  - `current`: lee la base en páginas de 100 (máx. 128). Guarda lo ya sumado de hasta 8 sesiones, para que cada llamada lea solo lo nuevo.
  - `history`: páginas de 100 filas de la base; `--limit` 1..2000 (por omisión 200). `next` dice desde dónde seguir.
  - `search`: recorre hacia adelante sin cargar la sesión entera; guarda como mucho unos 4 millones de caracteres de "último valor por clave" para dar el `prev`; `--limit` 1..500 (por omisión 50).
  - **Plazo de 5 s por llamada** en las tres. Si se vence, la respuesta sale con `truncated: true`: en `history`, sigue con `--after <next>`; en `search`, con `--after <scannedTo>`; en `current`, repite la llamada (cada una avanza y los `changes` son una cota inferior hasta que termina).
- El resto de límites (32 vigilancias, 50/s, 4 KiB de sondeo…) están en §5.

## 10. Panel web: pestaña "Estado"

El panel es la misma información en el navegador, para mirar sin escribir comandos.

### 10.1 Abrirlo

- Solo: `node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only]`. Imprime `Panel del Inspector: http://127.0.0.1:<puerto>`. Sin `--port`, elige uno libre.
- Con el servidor MCP: `mcp.js --web [puerto]` (o `APP_INSPECTOR_WEB=1`); la URL sale por stderr como `panel web: …`.
- Solo escucha en `127.0.0.1`. Es el mismo panel de todas las pestañas: arriba eliges **app** y **sesión** (`live` o una pasada) y abres la pestaña **Estado**. Se actualiza solo cada ~1,5 s.
- **Modo solo lectura** (`--read-only`, o `APP_INSPECTOR_READ_ONLY=1`, o el `--read-only` del MCP): el servidor rechaza con 403 las acciones, y el panel deja desactivados los botones **vigilar**, **vigilar memoria**, **quitar** y el interruptor de contenedores. Seguir mirando, buscar, abrir líneas de tiempo y **¿quién lo tiene?** funcionan.

### 10.2 Recorrido de la pestaña

De arriba abajo:

1. **Filtro** ("filtrar (id, campo, dueño, valor, escritor)"): filtra la tabla mientras escribes. Varias palabras = todas deben aparecer. No toca la base ni busca nada nuevo.
2. **buscar en todo el historial**: usa el texto del mismo cuadro. Ver 10.4.
3. **Vigilar un campo**: cuadro `Clase.campo o Clase.*` (nombre completo, p. ej. `com.app.Sesion.token`), casilla **lectura inicial** (emite además el valor actual de las instancias existentes; ver `--initial` en §2) y botón **vigilar**. Un error (tope, nombre inválido…) sale en rojo arriba a la derecha.
4. **contenedores estándar**: casilla que enciende o apaga StateFlow, LiveData y Compose para esa app (§6). El panel **no** muestra el resumen de contenedores (el "5 instalados" o los que faltan): ese texto está en `inspector state <pkg> list` (campo `frameworksStatus`).
5. **Vigilar memoria nativa**: `mód+0xOFF o 0xDIR` (destino), `bytes` (largo), lista **sondeo / hardware** y `ms` (periodo del sondeo, por omisión 100; en hardware no se usa), botón **vigilar memoria**. Reglas de §8.
6. **La tabla**, una fila por (vigilancia, objeto, campo):

   | Columna | Qué es |
   |---|---|
   | vigilado | El id (`Clase.campo`, `state.flow`, `lib.so+0x10`…). El triángulo dice si la línea de tiempo está abierta. |
   | obj | `#` y la etiqueta del objeto (§9.3). |
   | valor actual | El último valor visto, exacto. En nativo, hex. |
   | cambios | `changes`: cuántas escrituras hubo, contando las agrupadas. |
   | última | Hora del último cambio (`—` si no hay hora válida). |
   | escritor | Quién hizo el último cambio. |
   | (botones) | **¿quién lo tiene?** y **quitar**. |

   Las vigilancias que todavía no tienen ningún evento aparecen igual, abajo, con su estado en vez de datos ("se armará al cargar su clase", "guardada"…) y solo el botón **quitar**.
7. **Línea de tiempo**: haz clic en una fila para abrirla (otro clic la cierra). Cada línea: `#seq`, hora, `anterior → nuevo`, hilo, escritor y, si hubo, `(N cambios agrupados)`. Si el valor anterior no se conoce, sale `—`. En nativo, además, `[+0xOFF viejo → nuevo]` con los tramos que cambiaron. Cada línea trae **ver completo**, que trae el valor completo guardado del evento por trozos (`state value`) y lo muestra entero debajo (útil con `--full`). Se cargan 200 por página; si hay más, aparece el botón **más**. Mientras la línea esté abierta y al día, cada refresco suma lo nuevo al final (guarda las últimas 2000 filas).
8. **¿quién lo tiene?**: pide el dueño del objeto (`owner`, §7) y lo muestra bajo la fila: clase, handle, tipo de referencia y camino. Necesita sesión viva. "sin referentes" = nadie lo retiene (o ya se liberó).

### 10.3 Quitar y cambiar de app o sesión

**quitar** hace lo mismo que `state <pkg> unwatch <id>`: borra la vigilancia de lo guardado y, si hay sesión viva, del agente. Al cambiar de app o de sesión las líneas de tiempo abiertas se cierran.

### 10.4 Buscar en todo el historial

- Escribe en el cuadro del filtro y pulsa **buscar en todo el historial**. Busca sin distinguir mayúsculas, hasta 50 coincidencias, en los valores nuevos, los anteriores y los nombres (id, campo, dueño, escritor) de toda la sesión, no solo lo visible en la tabla.
- Aparece el bloque **Coincidencias en el historial (N)**: `seq`, vigilancia, objeto, `anterior → nuevo`, escritor y **dónde** coincidió (`nuevo`, `anterior` o `nombre`). `N` es el total, aunque solo se listen 50.
- Haz clic en una coincidencia: el panel resalta la fila de esa vigilancia y objeto y abre su línea de tiempo empezando justo en ese evento.
- Si el título dice "recortado", la búsqueda se quedó sin plazo (§9.6) o hay más coincidencias que el límite: aparece **seguir buscando**, que continúa desde `scannedTo` y suma las coincidencias nuevas a la lista.
- Si esta versión del Inspector no soporta la búsqueda, el bloque muestra el motivo en gris en vez de resultados.

## 11. Leer un valor grande de cualquier handle: `read` y volcar a archivo

Para valores grandes que **no** son de una vigilancia de estado sino de un handle de Memoria/API (un `String`, `byte[]`, `char[]` o arreglo primitivo que viste en `object`, `heap`, `statics` o devolvió `call`), léelo por rangos sin el recorte de 8 KB:

```
inspector read <pkg> <handle> [--offset n] [--len n] [--enc text|hex|base64]
inspector read <pkg> <handle> --out <ruta-en-el-PC>
```

- `<handle>` es el número del objeto (el `handle` de `object`/`heap`). Devuelve `{total, offset, len, kind, encoding, chunk, more}`: `total` en bytes, `kind` = `string`|`bytes`|`chars`|`array`, `encoding` cómo viene `chunk` (por omisión `text` para `String`/`char[]`, `hex` para `byte[]`/arreglos). `--len` 1..16384 por llamada; pagina con `--offset` hasta `more: false`. El agente sirve UTF‑8 para `String`, los bytes crudos para `byte[]`, UTF‑16LE para `char[]` y los bytes little‑endian para otros arreglos primitivos.
- **`--out <ruta>`**: vuelca **todos** los bytes del handle a un archivo del PC y devuelve `{path, total, sha256}` **sin** pasar los bytes por la respuesta (para ciphertext/plaintext de 16 KB+). El cliente hace el bucle de lecturas por trozos (base64); el dispositivo solo sirve rangos. La ruta se resuelve contra tu directorio actual (tu propia máquina); nunca se sigue una ruta del dispositivo.
- Si el GC ya liberó el objeto, da un error claro ("El objeto ya no existe (GC): fíjalo con pin o con call --pin").
- MCP: `inspector_object` con `action: "read"` (`offset`, `len`, `enc`, o `out` para volcar a archivo). Solo lectura.
- Panel: en **Heap**, cada instancia trae **descargar**, que baja el valor completo (bucle de trozos base64 ensamblado en el navegador).

## 12. Breakpoints: plazo de la pausa, `hold`, `once` y `clear all`

- El plazo de una pausa (`timeoutSeconds` del `set`) cuenta **desde que el hilo se detiene**, no desde el `set`.
- `bp <pkg> hold <parkId|all>` (acción `hold` del MCP) renueva el plazo de un hilo detenido sin reanudarlo; `wait` y `frame` lo renuevan solos. Tope duro: 5 min desde la parada. Un agente sin soporte (sin el bit `HOLD`) responde que hay que actualizar el Inspector; `wait`/`frame` siguen sin renovar.
- Un breakpoint `once` deja de figurar en cuanto dispara, aunque el cliente no reanude.
- `bp <pkg> clear all` (MCP: `clear` con `all:true`) quita todos los breakpoints.
