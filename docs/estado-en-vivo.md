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
- **Vigilancias guardadas y arranque**: al lanzar con el Inspector, las vigilancias guardadas viajan en el archivo de arranque (líneas `watch`) y el agente las arma justo después de VMInit (~0,1 s), antes de `Application.onCreate`, así que no se pierde ninguna escritura temprana. El Inspector conoce el `watchId` un poco después (~1 s, al conectar); eso solo retrasa `state list`, no la captura. Verificado en el e2e con una escritura en `Application.onCreate`. Una vigilancia añadida con la app ya en marcha empieza a ver desde ese momento (`--initial` lee además el valor actual); no hay historia anterior.
  - Medido en el Redmi (fixture, hilo principal con `--main`, escenario `estado` con 1 000 000 de escrituras a `contador` en otro hilo): sin vigilancias 4 tirones (máx. 134 ms, suma 233 ms); con `contador` vigilado 6 tirones (máx. 141 ms, suma 354 ms). La diferencia es pequeña en el hilo principal porque el campo caliente se escribe en un hilo de fondo; los tirones del arranque dominan.
- **Escrituras que no se ven**: las hechas con `Unsafe`, `VarHandle` o `Atomic*FieldUpdater` no generan evento de campo. Para StateFlow/LiveData/Compose usa `frameworks on`.
- **`--initial`** solo al agregar la vigilancia en vivo; la lectura inicial puede no incluir subclases.
- **Máx. 32 vigilancias por app**; 50 cambios/s por (vigilancia, objeto, campo), con agrupado.
- **Contenedores** apagados por defecto; el escritor es el llamador real, no el interior de la librería.
- **Nativo**: hw = 1/2/4/8 bytes alineados, ~4 ranuras, escrituras de hilos nuevos en sus primeros ~250 ms pueden perderse; poll = región <= 4 KiB, mínimo 20 ms, pierde escrituras intermedias.
- **Identidad**: etiqueta JVMTI; tras reconectar un objeto puede cambiar de id.
