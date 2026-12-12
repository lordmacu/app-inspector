# Glosario

Lista alfabética de los términos que aparecen en el sitio, con una definición corta y el enlace a la página donde se usan a fondo. Sirve para quien llega a una receta o a la referencia y se topa con una palabra que no conoce (*wrap*, *memcap*, *handle*…).

!!! note "Sobre los enlaces"
    Cada término apunta a la página de la referencia (MCP o CLI) o a la receta donde se explica con detalle. Si una definición menciona una herramienta `inspector_*`, su ficha completa está en la [tabla de herramientas](../mcp/index.md).

## A

**Agente JVMTI**
:   Biblioteca nativa (C/C++) que se carga dentro de la app objetivo y la observa usando JVMTI, la interfaz de herramientas de ART. Es lo que permite ver métodos, heap y red sin modificar ni re-firmar el APK. Se carga al arrancar la app o se adjunta a un proceso ya vivo (*late-attach*). Ver [Qué es App Inspector](../que-es.md).

**Anti-tamper**
:   Código de una app que, al arrancar o periódicamente, busca señales de que alguien la inspecciona (módulos cargados, `/proc/self/maps`, `TracerPid`, modificaciones del código) y reacciona: se cuelga en el splash o aborta. Es la razón de ser del *late-attach* y de los breakpoints de hardware sin agente. Ver [Entrar a una app con anti-tamper](../recetas/anti-tamper-late.md).

## B

**Breakpoint (software o de hardware)**
:   Dos cosas distintas. El **breakpoint de software** es `inspector_breakpoint`: detiene hilos de la app en un método (o línea) para ver y cambiar variables, forzar el retorno o continuar paso a paso; exige *Permitir intervenir*. El **breakpoint de hardware** es una ranura de depuración de la CPU (ejecución, lectura o escritura) sobre una dirección de memoria; lo arman `inspector_native_hwbp` y `native_hook` con `hw:true`. Ver [llamar e intervenir](../mcp/llamar-e-intervenir.md), [hwbp](../mcp/hwbp.md) y la receta [Breakpoints](../recetas/breakpoints.md).

**Burbuja**
:   Botón flotante del propio Inspector que se dibuja sobre las apps habilitadas en el teléfono (necesita el permiso de superposición y el servicio de accesibilidad). Es la forma de manejar el Inspector sin PC. Ver [Instalar la app](../instalar-app.md).

## C

**Captura (`inspector_capture`)**
:   Guarda una copia de `this`, de los argumentos y del retorno cada vez que la app llama a un método, con la pila de llamadores. No cambia el comportamiento de la app: solo copia. Tiene un preset de cripto y acciones `set`, `list`, `get`, `ops`, `clear` y `diff`. Ver [Capturas](../mcp/capturas.md) y la receta [Capturas de método](../recetas/capturas-de-metodo.md).

## D

**Daemon (`inspectord`)**
:   Proceso que corre como root en el dispositivo (una clase Kotlin ejecutada con `app_process`). Mantiene el *wrap*, lanza y detiene las apps con el agente, y lanza los ayudantes de hardware. Si no responde, `inspector_device` con `action: "prepare"` lo arranca. Ver [Instalar la app](../instalar-app.md) y [primeros pasos](../mcp/primeros-pasos.md).

**Desofuscar**
:   Mostrar los nombres reales de clases y métodos en lugar de los cortos que deja R8/ProGuard (`a.b.c`). Se logra subiendo el `mapping.txt` con `inspector_mapping`; afecta a la traza, el heap y el estado. Ver *mapping.txt* abajo y [primeros pasos](../mcp/primeros-pasos.md).

## H

**Handle (`#n`, `Clase@hash`)**
:   Referencia a un objeto vivo de la app, devuelta por las herramientas del heap. Se escribe como `#3` o como `com.example.app.net.ApiClient@1a2b3c` y se pasa como `ref`, `on`, etc. Puede dejar de existir tras un GC; `inspector_pin` lo fija. Ver [Referencia del MCP](../mcp/index.md) y [heap Java](../mcp/heap-java.md).

**Heap**
:   Memoria donde viven los objetos Java de la app. El Inspector busca instancias de una clase (`inspector_heap_find`), abre su contenido (`inspector_object`, `inspector_get`) y puede llamarles métodos. Es distinta de la memoria nativa. Ver [heap Java](../mcp/heap-java.md).

**Hook nativo (inline o hw)**
:   Gancho sobre una función de una biblioteca nativa (`.so`), creado con `inspector_native_hook`. En modo **inline** (por defecto) parchea el prólogo de la función, por lo que modifica `.text` y un chequeo de integridad puede detectarlo; hay 8 ranuras. Con **`hw:true`** usa un breakpoint de hardware (`perf_event_open`), no toca `.text` y permite capturar en retorno (token `ret`), con límites propios de la CPU. Ver [hooks nativos](../mcp/hooks-nativos.md).

## I

**Intervención**
:   Todo cambio que altera el comportamiento de la app: llamar métodos, breakpoints, reglas, hooks nativos, toques y texto. Exige las puertas *Permitir llamar* o *Permitir intervenir*, queda en un registro (`inspector_intervention`) y `inspector_undo_all` deshace lo activo. Opuesto a *observar*. Ver [llamar e intervenir](../mcp/llamar-e-intervenir.md).

## L

**Late-attach**
:   Adjuntar el agente a una app que ya está abierta y asentada, sin relanzarla (`inspector_launch` con `late:true`). Evita que un anti-tamper de arranque vea al agente; no graba el arranque, solo lo que ocurre después. Se activa solo si se detecta un packer. Ver [Entrar a una app con anti-tamper](../recetas/anti-tamper-late.md) y [primeros pasos](../mcp/primeros-pasos.md).

## M

**`mapping.txt` (R8)**
:   Archivo que R8/ProGuard genera al compilar con la correspondencia entre nombres originales y ofuscados. Se sube con `inspector_mapping` (de 1 byte a 200 MiB), una vez por versión de la app, y debe ser el de **la misma build** instalada. Ver [primeros pasos](../mcp/primeros-pasos.md).

**`memcap`**
:   Modo de lanzamiento que reescribe por GOT, acotado a un módulo nativo, las llamadas a `memcpy`/`memmove`/`__memcpy_chk` y guarda como evento de categoría `memcap` cada buffer que parece HTTP o JSON en claro. Sirve para ver el claro de un cliente nativo con BoringSSL sin símbolos, donde `nativeTls` no llega. Ver [red](../mcp/red.md) y el [manual de memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).

## N

**`nativeTls`**
:   Opción de `inspector_launch` que captura el TLS nativo (BoringSSL/Cronet) de la app, para que `inspector_network` vea tráfico que no pasa por la pila Java. Por defecto está apagada. Ver [primeros pasos](../mcp/primeros-pasos.md) y la receta [Captura de TLS nativo](../recetas/captura-tls-nativo.md).

## O

**Oráculo (de firma)**
:   Técnica para producir firmas válidas sin reimplementar el algoritmo: se localiza con `inspector_heap_find` la instancia viva que firma y se le pide a la propia app, con `inspector_call`, que firme la entrada que tú elijas. Basta mientras tengas el dispositivo a mano. Ver [Usar la app como oráculo de firma](../recetas/oraculo-de-firma.md).

## P

**`perf_event_open`**
:   Llamada del kernel de Linux que permite poner breakpoints y watchpoints de hardware sobre los hilos de un proceso. El Inspector la usa desde un ayudante lanzado por el daemon root: no inyecta agente ni usa `ptrace`, así que no cambia `TracerPid`. En teléfonos físicos puede exigir SELinux permisivo. Ver [hwbp](../mcp/hwbp.md).

**Pin (`inspector_pin`)**
:   Fija un handle para que el GC no lo recolecte entre llamadas, o lo suelta después (`unpin`, con `ref:"all"` para todos). Ver [heap Java](../mcp/heap-java.md).

## R

**Red nativa**
:   Tráfico de red que no pasa por la pila Java observada por `inspector_network`: TLS en un `.so` (Cronet, BoringSSL estático) o en código Go/gomobile. Se atiende con `nativeTls`, `memcap`, ganchos nativos y `reconstruct`. Ver [red](../mcp/red.md) y [hooks nativos](../mcp/hooks-nativos.md).

## S

**SELinux permissive**
:   Modo de SELinux en que las infracciones se registran pero no se bloquean (`setenforce 0`, se revierte al reiniciar). En un teléfono físico en *Enforcing* la sesión no engancha y los watchpoints pueden quedar vacíos hasta ponerlo en permisivo. Ver [Instalar el MCP](../instalar-mcp.md) y la receta [Quién lee un valor](../recetas/quien-lee-un-valor.md).

**Servicio de accesibilidad**
:   Servicio de Android que el Inspector necesita activo (Ajustes → Accesibilidad → App Inspector). Detecta la app en primer plano, sirve el socket de consultas y permite leer el árbol de vistas y tocar nodos. Si está apagado, el MCP intenta encenderlo solo. Ver [Instalar la app](../instalar-app.md) y [pantalla](../mcp/pantalla.md).

**Sesión**
:   Grabación de una app (la viva y las guardadas). Muchas herramientas aceptan `session`: un id numérico o `"live"`; `inspector_sessions` los lista. La traza, los eventos y las capturas se graban mientras la app corre lanzada con el agente. Ver [Referencia del MCP](../mcp/index.md).

## T

**Traza**
:   Registro de los métodos que la app ejecuta: cuál, en qué hilo, con qué argumentos y qué devolvió. Se activa lanzando con `trace:true` y se lee con `inspector_trace`, paginando con `next`/`after`. Ver [traza y estado](../mcp/traza-y-estado.md).

## W

**Watchpoint**
:   Breakpoint de hardware sobre una **dirección de datos** (lectura o escritura), en lugar de código: avisa de qué instrucción (`pc`) toca un valor. Lo usan `inspector_native_trace_value`, la opción `chain` de hwbp y `inspector_state` `watch-native` con `hw`. La CPU limita a unos 4. Ver [hooks nativos](../mcp/hooks-nativos.md), [hwbp](../mcp/hwbp.md) y la receta [Quién lee un valor](../recetas/quien-lee-un-valor.md).

**Wrap (`wrap.<pkg>`)**
:   Preparación que hace el daemon para relanzar una app con el agente cargado desde el arranque. `inspector_stop` lo limpia. Es lo que vigila un anti-tamper de arranque; por eso existe *late-attach*. Ver [ctl-lanzar](../cli/ctl-lanzar.md) y [Entrar a una app con anti-tamper](../recetas/anti-tamper-late.md).

## Relacionado

- [Referencia del MCP](../mcp/index.md)
- [Referencia del CLI](../cli/index.md)
- [Recetas](../recetas/index.md)
- [Qué es App Inspector](../que-es.md)
