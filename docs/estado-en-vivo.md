# Estado en vivo

Vigilar el estado de una app Android mientras corre: qué valor tiene ahora, qué lo cambió, cuál era el anterior y dónde nació un valor. Cubre campos Java, contenedores estándar (StateFlow, LiveData, Compose) y memoria nativa. Sirve igual desde el CLI (`inspector state`), el MCP (`inspector_state`) y la pestaña "Estado" del panel web.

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
inspector state <pkg> watch <Clase.campo|Clase.*> [--initial]
inspector state <pkg> list
inspector state <pkg> current [--session s]
inspector state <pkg> unwatch <id>
inspector state <pkg> frameworks on|off
inspector state <pkg> owner <obj>
inspector state <pkg> watch-native <mód+0xOFF|0xADDR> <len> [--hw|--poll ms]
```

- `watch` con una clase que todavía no cargó queda "se armará al cargar su clase" y pasa a activa cuando llegan eventos. `--initial` emite además el valor actual de las instancias existentes (solo al agregar la vigilancia en vivo; la lectura inicial puede no incluir subclases).
- `current` da el valor actual por vigilancia y objeto de la sesión. `list` muestra las vigilancias y su estado.
- `frameworks on` vigila los contenedores estándar de la app; `off` los apaga.
- `owner <obj>` responde quién retiene el objeto (número de objeto como en `object`/`current`).
- **Nativo con `--hw`**: watchpoint de hardware, 1, 2, 4 u 8 bytes alineados, con escritor (pc/módulo). Hay ~4 ranuras de CPU, compartidas con `native-hook --hw`. Necesita `perf`: el daemon lo habilita bajo demanda. Una escritura desde un hilo recién creado en sus primeros ~250 ms puede no verse.
- **Nativo con `--poll ms`** (o sin opción): sondeo cada 100 ms por defecto, mínimo 20 ms, región <= 4 KiB. No ve escrituras intermedias entre dos sondeos y no da escritor. El primer sondeo emite una línea base. `--hw` y `--poll` son excluyentes.
- MCP: `inspector_state` con `action` = `current`, `list`, `watch` (`target`, `initial`), `unwatch` (`target` = id), `frameworks` (`on`), `owner` (`obj`), `history`, `search`, `watch-native` (`target`, `len`, `hw`, `poll`). `watch`, `watch-native`, `unwatch` y `frameworks` no están en `--read-only`.

## 3. Historial, valor anterior y agrupados

```
inspector state <pkg> history <id> [--session s] [--obj n] [--after n] [--limit n]
```

- Cada cambio se muestra como **valor anterior → nuevo**, con hilo y escritor. Pagina con `--after` (el `next` de la respuesta) y `--limit` (1..2000); `--obj` filtra un objeto.
- Tope de **50 cambios/s por (vigilancia, objeto, campo)**: por encima, el agente guarda solo la última escritura de la ventana y la emite al cerrarla como "(N cambios agrupados)". Los intermedios no se listan, pero se cuentan, y **el valor actual siempre es exacto**.
- En nativo, la línea de tiempo muestra los tramos cambiados (`+0xOFF viejo → nuevo`).

## 4. Búsqueda

```
inspector state <pkg> search "<texto>" [--session s] [--ci] [--limit n]
inspector find-value <pkg> "<texto>" [--where all|trace|heap|captures|state]
```

- `state search` busca un texto en los valores vistos de todas las vigilancias: dónde nació un valor y cuándo cambió. `--ci` no distingue mayúsculas; `--limit` 1..500.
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

- `frameworks on` vigila cinco puntos de las librerías estándar, con estos nombres de vigilancia: `state.flow` (`StateFlow`: `setValue` y `compareAndSet`, así también se ve `update {}`), `state.livedata` (`MutableLiveData.setValue`), `state.livedata.post` (`postValue`) y `state.compose` (`mutableStateOf`). Vienen **apagados por defecto**: el interruptor es por app y se guarda.
- Con la app ya corriendo, `on`/`off` se aplica **al instante** (sin relanzar); si no hay sesión viva responde `applied: relaunch` y se aplica al abrir la app. Al lanzar con el interruptor encendido, el archivo de arranque lleva `frameworks on` y los presets: el agente los arma ya encendidos justo después de VMInit, antes de `Application.onCreate`, así que no se pierde ninguna escritura temprana (verificado en el e2e Fase 2 con un `StateFlow` escrito en `Application.onCreate`). El valor que un contenedor recibe en su constructor (`MutableStateFlow(0)`, `mutableStateOf(x)`) no se ve: no pasa por `setValue`. `state list` trae `frameworksStatus`: el resumen del agente ("Contenedores: 5 instalados", o cuáles faltan).
- Cada fila lleva el valor nuevo y el **escritor real**: el llamador del contenedor en el código de la app (marco 1 de la pila), no el interior de la librería. Ejemplo medido: `state.flow` termina en `4` con 4 cambios y escritor `…EstadoScenario.runContenedores`.
- Se agrega **por nombre de vigilancia**: varios objetos del mismo tipo salen como filas distintas (`obj`). `postValue` y `setValue` de un mismo `LiveData` comparten objeto: el valor publicado aparece bajo `state.livedata.post` y, cuando el principal lo aplica, bajo `state.livedata`.
- Con mapping, el Inspector traduce los presets a los nombres ofuscados. Si R8 inlineó o quitó el método, el resumen dice "no encontrado (sin mapping o la app no lo usa)" y el resto sigue funcionando; para `LiveData` se prueba además la clase base.
- Las escrituras que no pasan por esos métodos (por ejemplo `Unsafe`) no se ven.
- Los *holders* primitivos de Compose (`mutableIntStateOf`, `mutableLongStateOf`, `mutableFloatStateOf`, `mutableDoubleStateOf`) no se vigilan: usan sus propias clases (`SnapshotMutableIntStateImpl`…), no `SnapshotMutableStateImpl.setValue`.
- **R8 en una app release** (medido con la fixture release sin reglas keep): con mapping, el Inspector sigue a R8 y emite los ganchos con los nombres ofuscados.
  - Sobreviven: `StateFlowImpl.setValue` (`flow.value = x`), `MutableLiveData.setValue` (aunque R8 haya quitado `LiveData`) y `mutableStateOf` (Compose: R8 fusiona `SnapshotMutableStateImpl` en `ParcelableSnapshotMutableState`; el Inspector busca el método por su dueño original).
  - **Límite**: `StateFlow.update {}`/`compareAndSet` y `postValue` suelen quedar inlineados en quien los llama y no existen como método que enganchar. Ese contenedor no emite; `state list` → `frameworksStatus` lo lista como "omitidos: sin equivalente en el mapping" (o "no encontrados"). Arreglarlo para `update {}` exigiría enganchar `updateState`, que es privado, y elegir el escritor fuera del paquete de la librería en el agente.
  - Si lo necesitas, conserva esos métodos con `-keep,allowobfuscation` (ejemplo en `fixture/proguard-rules.pro`).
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
- **`--hw`**: watchpoint de hardware (`perf_event`, escritura). 1, 2, 4 u 8 bytes alineados. Cada cambio trae el **escritor** como `libx.so+0xOFF` (módulo y desplazamiento del código que escribió). Las ranuras de depuración de la CPU (~4) se comparten con `native-hook --hw`: si no queda ninguna libre, el error lo dice en español. El daemon activa `perf` al armar y lo restaura al salir.
- **`--poll ms`**: un solo hilo del agente (`insp-statepoll`) lee todas las regiones (<= 4 KiB, mínimo 20 ms). Sin escritor (`""`); las escrituras intermedias entre dos lecturas no se ven. El primer valor leído (fase 0) es la línea base.
- Los ids son `0x7100 + i` y no se reutilizan en una sesión; tope de 32 vigilancias nativas.
- `state live` muestra el valor actual en hex (little-endian: un `uint32` 50 es `32000000`); `state history` agrega `diff`: los tramos que cambiaron (`off`, `old`, `new`). La vigilancia sobrevive a cortar el cliente: los cambios del corte llegan al reconectar.
- Ejemplo con la fixture: el escenario `estado-nativo` loguea `estado-nativo dir=0x…` (la dirección de `fx_estado` en `libcronet_fx.so`) y escribe 1..50 cada 100 ms; `tools\e2e-state.ps1 -Fase 3` lo valida con sondeo (y con `-Hw` en un teléfono real).
- Medido en el Redmi: `--hw` sobre `fx_estado` da valor final `32000000`, 50 cambios y escritor `libcronet_fx.so+0x1774`; con 4 vigilancias `--hw` armadas la quinta responde "sin ranura de depuración libre…"; el hilo `insp-statepoll` con `--poll 100` queda en ~0 % de CPU en `top -H`. `perf_event_paranoid` vuelve a su valor al arrancar el siguiente daemon si el anterior murió sin salir (SIGTERM).
- Si el daemon se mata (SIGTERM), `perf_event_paranoid` queda en -1 hasta el próximo arranque del daemon: vuelve a arrancarlo (o reinicia el teléfono) para restaurarlo.
