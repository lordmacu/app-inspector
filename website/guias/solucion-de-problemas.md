# Solución de problemas y límites

Esta página reúne en un solo lugar los problemas más comunes al usar App Inspector y sus límites reales, con la forma **síntoma → causa → solución**. Está pensada para quien ya instaló la app y el MCP ([instalar la app](../instalar-app.md), [instalar el MCP](../instalar-mcp.md)) y se topa con una respuesta vacía, un error o algo que "no hace nada". Los mensajes entre comillas están tal como salen del código o de los manuales del repo.

!!! tip "Primer gesto"
    Ante cualquier duda llama `inspector_help` sin argumentos: devuelve el índice completo (flujo, todas las herramientas y los temas). `inspector_help estado` muestra la situación actual del Inspector (dispositivo, solo lectura, apps y permisos).

## Conexión y arranque

| Síntoma | Causa | Solución |
|---|---|---|
| `inspector_trace` o `inspector_methods_live` salen vacíos; "la sesión no quedó grabando" | La app no estaba habilitada, o se lanzó directo (`am start`, `ctl launch`), que **no graba** | Habilita la app (`inspector_apps`) y relanza con `inspector_launch {trace:true, wait:true}` |
| `inspector_launch` falla con `la app no quedó grabando en <N>s: …` | La sesión no llegó a "grabando" dentro de `waitSeconds` | Sube el plazo (máx. 120) y revisa con `inspector_sessions` |
| El launch responde `started:true` pero la app nunca arranca | La app no está en la lista de habilitadas: el daemon contesta `err not-enabled` en su hilo asíncrono (la respuesta inmediata siempre es "starting") | Habilítala; el mensaje que ve la herramienta es "la app no está habilitada en el Inspector" |
| Las consultas fallan o no hay socket `@inspector.app` | El servicio de accesibilidad del Inspector está apagado (una reinstalación lo apaga) | `inspector_device prepare` lo fuerza; el MCP también lo intenta solo antes del primer pedido, de cada launch y tras un fallo de conexión |
| "el daemon no responde" | `inspectord` no está corriendo o no contesta | `inspector_device prepare`; detalle en el [runbook de despliegue](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md) |
| "sin sesión viva de `<pkg>`: lánzala con app-launch y espera a que esté grabando" | Nunca se lanzó con el Inspector | `inspector_launch` |
| "se perdió el enlace con `<pkg>` …: relánzala con app-launch para reengancharla" / "la sesión de `<pkg>` terminó" | La sesión se desconectó o la app murió o se reinició sola | Relanza con `inspector_launch` |
| "la sesión de `<pkg>` aún no está grabando: espera un momento" | La sesión está arrancando | Espera unos segundos y repite |
| La app se cuelga o aborta al lanzar con traza | Un anti-tamper vio el agente al arrancar | Relanza con `late:true`; ver la receta [Anti-tamper: late-attach](../recetas/anti-tamper-late.md) |
| Tras `late`, la traza no muestra nada del arranque | Es esperado: `late` solo ve lo que ocurre después de adjuntarse | Si necesitas el arranque, usa el lanzamiento normal cuando la app lo tolere |
| Nada aparece justo tras el arranque | Los ganchos tardan unos segundos tras conectar | Espera ~20 s antes de disparar el escenario |

## Teléfono físico: SELinux y reinstalaciones

!!! warning "SELinux Enforcing"
    Bajo **Enforcing**, la app Inspector no puede conectarse al socket `@inspector.<pid>` del agente que corre dentro de la app objetivo. Síntoma: el agente se inyecta y abre su socket, pero `sessions` queda `[]` y en logcat del proceso Inspector sale `avc: denied { connectto }`. Los hw breakpoints (`perf_event_open`) también pueden fallar: `samples` vacío, o el mensaje "el breakpoint no se pudo poner (perf_event_open falló; ¿perf_event_paranoid?)".

- **Solución (pruebas):** SELinux en permisivo.

    ```bash
    adb -s SERIAL shell "su -c 'setenforce 0'"
    ```

    Se revierte al reiniciar el teléfono; hay que repetirlo. En el emulador casi nada de esto aplica (ahí ya va en Permissive).
- **Reinstalar o relanzar el APK del Inspector** rompe la sesión: apaga el servicio de accesibilidad (reactívalo, ver arriba) y el daemon se cierra solo si el Inspector cambia de uid o se reinstala; el módulo Magisk lo relanza en ≤ ~20 s. Si cambias la llave de firma del Inspector, hay que reconstruir y reinstalar el módulo.
- **No uses el `wrap` en físico** con apps que tengan anti-tamper: el camino sigiloso (attach-agent) ya lo evita.
- **Varios dispositivos conectados** ("hay varios dispositivos") con `ctl.ps1`: define `ANDROID_SERIAL` antes de llamarlo.

Detalle completo en el [runbook de despliegue en un dispositivo físico](https://github.com/lordmacu/app-inspector/blob/main/docs/despliegue-redmi-runbook.md).

## Límites honestos de JVMTI en físico release

El propio servidor MCP lo declara en "No puede:": **garantizar traza, heap y llamadas completas en apps release de teléfonos físicos (JVMTI limitado)**. Al verificar las recetas en un teléfono físico lo confirmamos:

- **Forzar un retorno puede no estar disponible.** En el teléfono físico probado, `force-return` no se pudo reproducir (`can_force_early_return=0`): la capacidad depende del runtime. Ver [Breakpoints](../recetas/breakpoints.md).
- **Las reglas de valor por retorno** (forzar el retorno o un argumento) y alguna regla de red no siempre reproducen en físico; en la receta [Falsear una respuesta](../recetas/falsear-respuesta.md) una regla de red fue rechazada en ese dispositivo. Si una regla no hace efecto, comprueba con `inspector_help intervenir` y pasa por la vía alternativa (`set-local` en un breakpoint, o memoria nativa).
- **Los ganchos Java de TLS pueden no entregar las lecturas** (`tls.read` devolvía `<?>`), de ahí que la red salga vacía (siguiente sección).
- **Una condición ilegible cuenta como falsa**, incluso con `!=` (reglas condicionales); `argN` empieza en 0 y sin `this`.
- **Conexiones NIO** no se pueden modificar con reglas de red.
- **Sin root no hay nada:** el Inspector necesita un dispositivo con root.

Cuando una vía JVMTI no alcance, la alternativa es la [memoria nativa](../mcp/memoria-nativa.md) y los [hw breakpoints](../mcp/hwbp.md), que no dependen del agente.

## Red: `inspector_network` vacío pese a tener tráfico

- **Causa:** el TLS es nativo (Cronet, BoringSSL estático, Go) y no pasa por la pila Java.
- **Solución:** relanza con `nativeTls:true` ([Captura TLS nativa](../recetas/captura-tls-nativo.md)). Si sigue vacío y el logcat no muestra "SSL_read enganchado", la app lleva un BoringSSL propio y stripped: usa `memcap` ([Cripto en memoria](../recetas/cripto-en-memoria.md)). Si la app es Go, mira [Red por Go](../recetas/red-por-go.md).
- `nativeTls` vacío aunque el logcat diga que se emiten claros: lanzaste sin sesión (`ctl launch` directo) o en físico sin SELinux permisivo. Usa `inspector_launch`.
- Peticiones con `status:0` o respuestas que faltan: el búfer de ganchos se saturó, casi siempre por usar `trace` a la vez; relanza sin `trace`.
- Error al usar `pin` o `rule-add`: falta `id` o `pattern`; en modo `--read-only` solo está `rule-list`.
- Un `.pcap` no se crea: el archivo `out` ya existe (no se pisan).
- La red no aparece en la sesión viva con `find_value`: los intercambios se indexan al cerrarla; `inspector_stop` y consulta la sesión guardada (o `where:"all"`).

Ver también [Capturar y leer el tráfico de red](../recetas/capturar-red.md) y la [referencia de red](../mcp/red.md).

## Permisos

- **Síntoma:** la herramienta responde `isError` ("intervención apagada", error de permiso al llamar, o "Esta app no admite llamar métodos: relánzala con «Permitir llamar» activo").
- **Causa:** las puertas "Permitir llamar" y "Permitir intervenir" de la app vienen **apagadas por defecto**; y la app debe estar habilitada.
- **Solución:**

    ```text
    inspector_permission {"pkg":"com.example.app","permission":"call","on":true}
    inspector_permission {"pkg":"com.example.app","permission":"intervene","on":true}
    ```

    Se aplica al instante, sin confirmar en el teléfono, y queda en el log de intervenciones. Al terminar, `inspector_undo_all`.
- `inspector_call` con "El método o el objeto ya no existe en la app (GC: fija el objeto con pin …)": usa `inspector_pin`. "Firma ambigua: indica cuál sobrecarga con --sig": añade `sig`. "La app está ocupada con otra llamada; reintenta en un momento".
- Si el MCP corre con `--read-only`, las herramientas de escritura (`capture set`, `pin`, `rule-add`, …) no están disponibles.

Referencia: [Llamar métodos e intervenir](../mcp/llamar-e-intervenir.md).

## Respuestas recortadas y paginación

Las respuestas se recortan a ~24 KB (`truncated:true`). `inspector_trace` y los eventos paginan con `next` → `after`: pasa el `next` recibido como `after` para continuar. En la búsqueda en memoria, `truncated:true` con pocos resultados significa que se llegó al tope de bytes, tiempo o `max`: repite con `after` = `scannedTo`, o acota con `module`/`from`/`to`.

## Un dispositivo por sesión MCP

Cada sesión del MCP habla con **un solo dispositivo a la vez**. `inspector_device list` muestra los conectados y el activo; `inspector_device use <serial>` cambia en caliente. Para trabajar con dos teléfonos a la vez, usa dos sesiones MCP.

## Memoria nativa y hw breakpoints: errores frecuentes

| Mensaje o síntoma | Qué significa |
|---|---|
| "la app no está instalada" / "esa app corre con un uid de sistema: no se lee su memoria por pid" | La app objetivo no es válida para leer memoria por pid |
| "ese pid no existe" / "ese pid no es de `<pkg>`" / "el proceso cambió mientras se leía; reintenta" | El pid cambió: relee el pid tras cada arranque (ASLR: las direcciones cambian) |
| "rango no legible en ese proceso …" | La región no está mapeada o no es legible; reduce `length` o valida con `inspector_modules` (`regions:true`) |
| "patrón inválido: hex en pares de dígitos (1..256 bytes)" | Corrige el patrón |
| "módulo no cargado en ese pid: …" | Usa `inspector_modules` para ver la lista |
| "ese token no es de una vigilancia viva de esta app …" | La vigilancia ya se detuvo o `inspectord` se reinició: arma otra con `inspector_native_hwbp_watch` |
| La app queda colgada tras `stop:true` | Olvidaste reanudar: `inspector_native_hwbp_resume` con el `pid` |

## Sigue atascado

- Pregunta al subagente `inspector-experto` qué herramienta usar y con qué invocación exacta.
- Revisa los "Errores típicos" al final de cada receta.

## Relacionado

- [Recetas](../recetas/index.md)
- [Referencia del MCP](../mcp/index.md)
- [Primeros pasos con el MCP](../mcp/primeros-pasos.md)
- [Instalar el MCP](../instalar-mcp.md)
