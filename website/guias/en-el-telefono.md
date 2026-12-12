# La app en el teléfono: Apps, permisos y burbuja

Qué ves y qué puedes hacer en el dispositivo: la pantalla **Apps** de la app Inspector (donde habilitas apps y abres las puertas de permisos) y la **burbuja** flotante con su panel, que aparece encima de las apps habilitadas. Esta guía es para quien instala la app y quiere saber qué hace cada control, y cómo se relaciona con lo que consulta el MCP o el CLI desde la PC.

!!! note "Antes de empezar"
    Necesitas la app instalada en un dispositivo con root: ver [Instalar la app](../instalar-app.md). Para el lado de la PC, ver [Primeros pasos con el MCP](../mcp/primeros-pasos.md).

## 1. Requisitos y activación

La pantalla Apps muestra tarjetas de aviso cuando falta algo:

| Aviso | Qué significa | Qué hacer |
|---|---|---|
| **inspectord** | «inspectord responde (root listo)» o «inspectord no responde». | Si no responde, ejecuta `tools\start-daemon.ps1` en la PC. |
| **Permiso de superposición** | Permite «mostrarse sobre otras apps». Sin él no se pueden dibujar la burbuja ni el panel. | Botón *Conceder*. |
| **Servicio de accesibilidad «App Inspector»** | Ver abajo. | Botón *Abrir ajustes*. |

### El servicio de accesibilidad

Es el servicio `ForegroundWatcher` («App Inspector: burbuja sobre apps habilitadas»). Hace cuatro cosas:

- **Detecta qué app está en primer plano**, a partir de los eventos de cambio de ventana (ignora teclados y la barra del sistema).
- **Aloja la burbuja**.
- **Abre el socket `@inspector.app`** por el que la PC hace consultas.
- **Registra los toques sobre Views y los cambios de pantalla** de la app que tiene una sesión grabando.

Sin este servicio no hay burbuja ni responden los comandos que no hablan con el daemon.

!!! tip
    Si el servicio se apaga, el MCP lo repara solo antes del primer pedido, de cada `launch` y tras un fallo de conexión; `inspector_device prepare` lo fuerza.

La burbuja aparece **solo** cuando la app en primer plano está *habilitada* y no es el propio Inspector.

## 2. La pantalla Apps

Es la actividad principal. Arriba: el estado de `inspectord`, los avisos de permisos, el interruptor «Exportar cada sesión a Documents al cerrarla» (si el Inspector se cierra a la fuerza, exporta al volver a abrirse) y un buscador «Buscar app» (por nombre o paquete). Las apps habilitadas salen primero.

### Habilitar una app y las tres puertas

Cada app tiene **tres puertas**, todas apagadas por defecto:

| Puerta | Control en la tarjeta | Qué permite | Equivalente en la PC |
|---|---|---|---|
| **Habilitada** | Interruptor *Habilitada / Habilitar* | Mostrar la burbuja y lanzar la app con inspector. El resto de controles de la tarjeta aparece solo si está habilitada. | — |
| **Permitir llamar** | «Permitir llamar métodos desde la PC/Claude» | Ejecutar código de la app con sus datos desde `adb`/Claude. Al activarlo pide confirmación («Actívalo solo si confías en tu PC»). Se aplica al próximo lanzamiento. | `inspector_permission {pkg, permission: "call", on}` · `ctl allow-call <pkg> on\|off` |
| **Permitir intervenir** | «Permitir intervenir (puntos de parada, cambiar valores, modificar red)» | Habilita la pestaña Intervenir y los comandos `bp`, `rule` y `net-rule`. Al activarlo avisa que puede cambiar el comportamiento de la app: úsalo solo en apps tuyas o de prueba. Aplica al relanzar. | `inspector_permission {pkg, permission: "intervene", on}` · `ctl iv <pkg> allow on\|off` |

!!! note "Cambiar las puertas desde la PC"
    `inspector_permission` (MCP) o `ctl` cambian estas puertas desde la PC **al instante y sin confirmar en el teléfono**; la app debe estar habilitada y el cambio queda en el log de intervenciones. Sin permiso, la herramienta correspondiente responde `isError`. Detalle en [Llamar e intervenir](../mcp/llamar-e-intervenir.md) y en la [referencia del CLI](../cli/ctl-intervenir.md).

### Otros controles de la tarjeta

- **Lanzar con inspector** y la casilla **capturar desde el arranque** (traza desde el inicio). Si la sesión quedó *Desconectada*, aparece **Reconectar** (misma app, mismo pid; la captura vuelve apagada).
- **Registrar dónde se atrapan las excepciones** (más lento; se aplica al próximo lanzamiento).
- **Mapping de R8**: línea de estado y botón **Importar**. Elige el `mapping.txt` de la **misma versión instalada** de la app para desofuscar nombres.
- **Estado de la sesión viva**, p. ej. «Traza grabando · N eventos · N ganchos · N descartados».
- **Sesiones guardadas**: cada una muestra nombre, fecha, versión, eventos, descartes y «abierta/cerrada», con **Exportar**, **Renombrar** y **Borrar**. La sesión que se está grabando no se puede borrar ni exportar. Si la app usa red nativa, se avisa que ese tráfico no pasa por los ganchos Java.

## 3. La burbuja

- Círculo flotante sobre la app habilitada. Se arrastra y se pega al borde; tocarla abre o cierra el panel.
- **Punto central**: rojo = capturando traza; gris = pausado o sin sesión. El borde es blanco con sesión activa.
- **Insignias**:
    - Naranja, arriba a la derecha: eventos descartados (hasta «999+»).
    - «!» ámbar, abajo a la izquierda: hay un aviso del freno automático.
    - Abajo a la derecha, con intervención activa: `⚡N` (reglas + reglas de red + puntos) o, en rojo, `⏸N` (hilos detenidos).
- Si algún hilo queda detenido por un punto de parada, el panel se abre solo (un hilo detenido bloquea la app).

## 4. El panel

Se abre sobre la parte baja de la pantalla (55 % de alto) con un asa arriba: arrástrala para cambiar la altura (entre 20 % y 92 %). La tecla Atrás lo cierra, igual que **Cerrar**. La cabecera muestra el paquete y el estado de la sesión.

Si no hay sesión viva (nunca se lanzó con inspector, terminó, falló o se desconectó), el panel muestra solo el mensaje correspondiente y: **Reconectar** (si se perdió la conexión pero la app sigue viva) y **Relanzar con inspector**, con la casilla «desde el arranque». Mientras conecta dice «Conectando con el agente…».

Con la sesión grabando aparecen estas pestañas, en este orden: **Traza, Red, Eventos, Pantallas, Interfaz, Filtros, Memoria, Intervenir**.

### Traza

Lista en vivo de entradas y salidas de métodos, con el hilo entre corchetes.

- **Grabar / Pausar**: enciende o pausa la captura sin reiniciar la app.
- **Seguir**: reaparece al subir con el dedo (se deja de seguir al desplazarte hacia arriba) y vuelve al final.
- Buscador «Buscar clase o método (toda la sesión)», con «Cargar más resultados», «Continuar la búsqueda» y **Cancelar**; chips **Hilo** y **Pantalla**.
- Chip **R8 · nombres reales / ofuscados** si la app tiene mapping importado.
- Tocar una fila abre el **Detalle** (argumentos, retorno, si lanzó excepción). Mantenerla pulsada ofrece **silenciar** ese prefijo o clase (un prefijo ofuscado puede cubrir varios paquetes reales).
- Desde el detalle, si la intervención está permitida: **Parar aquí**, **Hacer que devuelva…** y **Cambiar argumento…** (llevan a Intervenir con el formulario pre-llenado). Siempre está **Capturar objetos de este método** (lleva a Memoria › Capturas).
- **Seguir objeto**: desde un `Clase@hash` abre una vista con todas las apariciones de ese objeto en la sesión.

### Red

Lista de intercambios HTTP(S), WebSocket y otros, con tamaño (↑ enviados, ↓ recibidos) y n.º de mensajes WebSocket.

- Tocar una fila **copia la petición**; mantenerla pulsada **abre el detalle**.
- **Seguir** y **Mostrar/Ocultar tráfico cifrado (N)**.
- Avisos de eventos de ganchos descartados y de red nativa no visible.
- Detalle: **← Volver**, **Copiar**, **Copiar como cURL (bash)**, pestañas **Petición** / **Respuesta** y, con «Permitir intervenir» activo, **Modificar esta respuesta** (abre Intervenir › Red con la respuesta pre-llenada).

### Eventos

Eventos del sistema agrupados por categoría con chips (**Todos** y una por categoría presente). **Pausar/Seguir**. Tocar una fila abre el «Detalle del evento». También indica qué ganchos no están disponibles o están desactivados por opción.

### Pantallas

«Ahora» (la pantalla abierta) y una línea de tiempo con sangría de Activities, Fragments, diálogos y destinos de navegación; con el chip **Ventanas**, también ventanas. Tocar un tramo filtra la Traza a sus eventos. El botón **Ayuda** explica «tras clic en X»: solo cuentan clics de Views, medidos; los toques en Compose no se pueden atribuir.

### Interfaz

- **Señalar**: cierra el panel; tocas un elemento de la app y vuelve con su detalle (clase, id/testTag, texto, descripción, límites, banderas, ancestros tocables, hijos), que queda resaltado (**Quitar resalte**). En Compose el id solo aparece si la app usa `testTagsAsResourceId`.
- **Instantánea**: guarda el árbol y una captura de pantalla dentro de la sesión. Puede mostrar datos sensibles; se borra con la sesión.
- **Últimos toques**: toques de Views registrados en la sesión.

### Filtros

Editor de filtros de la traza: «Incluir (vacío = todo)» y «Excluir», un prefijo por línea con puntos. **Aplicar**, **Preset app** (carga las exclusiones de framework) y la lista «Silenciados en esta versión».

### Memoria

Requiere agente reciente y conexión viva; si no, explica por qué. Cinco sub-pestañas:

| Sub-pestaña | Para qué sirve |
|---|---|
| **Clases** | **Instantánea** del histograma (qué clases ocupan memoria), filtro por nombre, «Abrir clase…» con **Instancias** y **Estáticos**, y comparación de crecimiento entre dos instantáneas. |
| **Objetos** | Navegador de objetos (campos, paginación, **Retenido por**). Se llena desde Clases, Texto o Capturas. |
| **Texto** | Busca un texto en el heap (`String`, `char[]`, `byte[]`), con sus retenedores. |
| **Capturas** | Métodos configurados («Capturas configuradas: N de M»), con **Nueva**, **Editar**, **Quitar**; profundidad 1–8 y ritmo máximo 10/100/1000 por segundo (se aplica al relanzar o reconectar). |
| **Asignaciones** | **Grabar** / **Detener** / **Cancelar** con duración 5/10/30 s y muestreo 1 de 16/64/256; resultado **Por clase** y **Por sitio**. |

Una consulta larga muestra «Consultando la app…» con **Cancelar**.

### Intervenir

Requiere «Permitir intervenir» (hay un interruptor en la propia pestaña; mientras esté apagado no se manda nada al agente). **Deshacer todo** siempre está a mano. Cuatro sub-pestañas:

- **Puntos**: lista y **Quitar**; «Nuevo punto de parada» (clase/método, «una vez», «solo el hilo principal»).
- **Reglas**: «Hacer que devuelva» / «Cambiar argumento», con valor, condición y «una vez».
- **Red**: «Nueva regla de red» con el editor «Respuesta falsa» (estado, cabeceras, cuerpo, **Formatear JSON**, **Probar patrón** contra las URLs de la sesión). HTTP/2 se modifica forzando HTTP/1.1 en conexiones nuevas; las conexiones NIO no se pueden modificar.
- **Registro**: cada valor devuelto, argumento cambiado y respuesta servida; tocar una fila lleva a Red o a Traza.

**Aviso de pausa** (encima de todas las pestañas): cuando un hilo queda detenido muestra «⏸ …» con **Continuar**, **Paso por encima**, **Entrar**, **Salir**, **Continuar todo (N hilos)**, la lista de marcos (toca uno para ver sus variables), **Ver objeto** y **Cambiar** para escribir un nuevo valor en una variable local. Avisa si el hilo principal espera a uno detenido (la app no responde hasta continuar).

## 5. Relación con el MCP y el CLI

La burbuja, `inspector_*` (MCP) y `ctl` (CLI) **consultan la misma sesión**: lo que ves en una pestaña es lo mismo que devuelven las herramientas de la PC. Úsala para mirar y apuntar con el dedo; usa la PC para automatizar.

| En la burbuja | Desde la PC |
|---|---|
| Traza, Eventos | `inspector_trace`, `inspector_events` ([Traza y estado](../mcp/traza-y-estado.md)) |
| Red | `inspector_network` ([Red](../mcp/red.md)) |
| Interfaz, Pantallas | `inspector_ui_tree`, `inspector_screen` ([Pantalla](../mcp/pantalla.md)) |
| Memoria | `inspector_heap_find` y afines ([Heap Java](../mcp/heap-java.md)) |
| Intervenir | `inspector_breakpoint`, `inspector_rule`, `inspector_undo_all` ([Llamar e intervenir](../mcp/llamar-e-intervenir.md)) |

!!! note "Análisis fuera de la burbuja"
    No hay pestaña de Análisis en la burbuja. «¿Qué corrió cuando toqué esto?» y los tiempos o tirones del hilo principal se consultan por CLI/MCP (`taps`, `tap`, `profile`, `jank`).

## Relacionado

- [Instalar la app](../instalar-app.md)
- [Primeros pasos con el MCP](../mcp/primeros-pasos.md)
- [Referencia del MCP](../mcp/index.md) · [Referencia del CLI](../cli/index.md)
- [Recetas](../recetas/index.md)
