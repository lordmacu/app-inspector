# Guía de la burbuja y de la app Inspector

Qué ves y qué puedes hacer en el dispositivo: la pantalla **Apps** de la app Inspector y la **burbuja** con su panel que aparece encima de las apps habilitadas. Para el equivalente desde la PC, ver [`cli-referencia.md`](cli-referencia.md) y [`mcp-app-inspector.md`](mcp-app-inspector.md).

## 1. Requisitos y activación

La pantalla Apps muestra tarjetas de aviso cuando falta algo:

- **inspectord**: «inspectord responde (root listo)». Si no, «inspectord no responde» y te indica ejecutar `tools\start-daemon.ps1` en la PC.
- **Permiso de superposición** («mostrarse sobre otras apps»): botón *Conceder*. Sin él la burbuja y el panel no se pueden dibujar.
- **Servicio de accesibilidad «App Inspector»**: botón *Abrir ajustes*. Es el servicio `ForegroundWatcher` («App Inspector: burbuja sobre apps habilitadas»). Detecta qué app está en primer plano (eventos de cambio de ventana, ignorando teclados y la barra del sistema), aloja la burbuja, abre el socket `@inspector.app` de consultas desde la PC y registra los toques sobre Views y los cambios de pantalla de la app con sesión grabando. Sin este servicio no hay burbuja ni responden los comandos que no hablan con el daemon.

La burbuja aparece **solo** cuando la app en primer plano está *habilitada* (interruptor «Habilitada» en Apps) y no es el propio Inspector.

## 2. Pantalla Apps

Es la actividad principal (`MainActivity`). Arriba: estado de `inspectord`, avisos de permisos, el interruptor «Exportar cada sesión a Documents al cerrarla» (si el Inspector se cierra a la fuerza, exporta al volver a abrirse) y un buscador «Buscar app» (por nombre o paquete). Las apps habilitadas salen primero.

Por cada app:

- **Habilitada / Habilitar**: interruptor. Solo las habilitadas muestran burbuja y se pueden lanzar con inspector. El resto de controles de la tarjeta aparece únicamente si está habilitada.
- **Lanzar con inspector** y casilla **capturar desde el arranque** (traza desde el inicio). Si la sesión quedó *Desconectada*, aparece **Reconectar** (misma app, mismo pid; la captura vuelve apagada).
- **Registrar dónde se atrapan las excepciones** (casilla; más lento; se aplica al próximo lanzamiento).
- **Permitir llamar métodos desde la PC/Claude** (interruptor, «Permitir llamar»): permite ejecutar código de la app con sus datos desde `adb`/Claude. Al activarlo pide confirmación («Actívalo solo si confías en tu PC»). Se aplica al próximo lanzamiento. Equivale a `allow-call <pkg> on|off`.
- **Permitir intervenir (puntos de parada, cambiar valores, modificar red)** (interruptor): habilita la pestaña Intervenir y los comandos `bp`/`rule`/`net-rule`. Al activarlo se muestra una advertencia: puede cambiar el comportamiento de la app; úsalo solo en apps tuyas o de prueba; aplica al relanzar.
- **Mapping de R8**: línea de estado y botón **Importar**; eliges el `mapping.txt` de la **misma versión instalada** de la app (te lo recuerda un diálogo) para desofuscar nombres.
- **Estado de la sesión viva** (p. ej. «Traza grabando · N eventos · N ganchos · N descartados»).
- **Sesiones guardadas**: cada una muestra nombre, fecha, versión, eventos, descartes y «abierta/cerrada», con **Exportar**, **Renombrar** y **Borrar** (la sesión que se está grabando no se puede borrar ni exportar). Si la app usa red nativa se avisa que ese tráfico no pasa por los ganchos Java.

## 3. La burbuja

- Círculo flotante sobre la app habilitada. Se arrastra y se pega al borde; tocarla abre o cierra el panel.
- **Punto central**: rojo = capturando traza, gris = pausado o sin sesión. El borde es blanco con sesión activa.
- **Insignias**: naranja arriba a la derecha = eventos descartados (hasta «999+»); «!» ámbar abajo a la izquierda = hay un aviso del freno automático; abajo a la derecha, si hay intervención activa, `⚡N` (reglas + reglas de red + puntos) o, en rojo, `⏸N` (hilos detenidos).
- Si algún hilo queda detenido por un punto de parada, el panel se abre solo (un hilo detenido bloquea la app).

## 4. El panel

Se abre sobre la parte baja de la pantalla (55 % de alto) con un asa arriba: arrástrala para cambiar la altura (entre 20 % y 92 %). La tecla Atrás lo cierra, igual que **Cerrar**. Cabecera: paquete y estado de la sesión.

Si no hay sesión viva (nunca se lanzó con inspector, terminó, falló o se desconectó) el panel muestra solo el mensaje correspondiente y: **Reconectar** (si se perdió la conexión pero la app sigue viva) y **Relanzar con inspector** con la casilla «desde el arranque». Mientras conecta: «Conectando con el agente…».

Con la sesión grabando aparecen estas pestañas (en este orden): **Traza, Red, Eventos, Pantallas, Interfaz, Filtros, Memoria, Intervenir**. Encima de todas, si hay hilos detenidos, el aviso de pausa (ver Intervenir).

### Traza
Lista en vivo de entradas y salidas de métodos con el hilo entre corchetes.
- **Grabar / Pausar**: enciende o pausa la captura sin reiniciar la app.
- **Seguir**: reaparece al subir con el dedo (se deja de seguir al desplazarte hacia arriba) y vuelve al final.
- Buscador «Buscar clase o método (toda la sesión)» (recorre toda la sesión, con estado «Buscando…», «Cargar más resultados», «Continuar la búsqueda», **Cancelar**), chip **Hilo** y chip **Pantalla**.
- Chip **R8 · nombres reales / ofuscados** si la app tiene mapping importado.
- Chip «Pantalla: … ✕» cuando llegas desde Pantallas (filtra a ese tramo).
- Tocar una fila: **Detalle** (argumentos, retorno, si lanzó excepción). Mantener pulsada: ofrece silenciar ese prefijo/clase («Silenciar …»; «Método desconocido» si no se resuelve; avisa que un prefijo ofuscado puede cubrir varios paquetes reales). Desde el detalle, si la intervención está permitida: **Parar aquí**, **Hacer que devuelva…**, **Cambiar argumento…** (llevan a Intervenir con el formulario pre-llenado); y siempre **Capturar objetos de este método** (lleva a Memoria › Capturas).
- **Seguir objeto** (`ObjectPanel`): desde un `Clase@hash` se abre una vista «Seguir Clase@hash» con todas las apariciones del objeto en la sesión (indexando con avance en %, «Cargar más», «Mostrando las primeras N apariciones»), con acceso a la traza.

### Red
Lista de intercambios HTTP(S), WebSocket y otros, con tamaño (↑ enviados, ↓ recibidos) y n.º de mensajes WebSocket.
- Tocar una fila: **copia la petición**. Mantener pulsada: **abre el detalle**.
- **Seguir**; **Mostrar/Ocultar tráfico cifrado (N)**.
- Avisos: eventos de ganchos descartados y red nativa no visible.
- Detalle: **← Volver**, **Copiar**, **Copiar como cURL (bash)**, pestañas **Petición** / **Respuesta**, y (si «Permitir intervenir» está activo) **Modificar esta respuesta**, que abre Intervenir › Red con la respuesta pre-llenada.

### Eventos
Eventos del sistema agrupados por categoría con chips: **Todos** y una por cada categoría presente. **Pausar/Seguir**. Tocar una fila abre «Detalle del evento». Muestra además qué ganchos no están disponibles o están desactivados por opción.

### Pantallas
«Ahora» (la pantalla abierta) y una línea de tiempo con sangría de Activities, Fragments, diálogos y destinos de navegación (y, con el chip **Ventanas**, también ventanas). Tocar un tramo filtra la Traza a sus eventos. Botón **Ayuda** (explica «tras clic en X»: solo clics de Views, medidos; los toques en Compose no se pueden atribuir) y **Seguir**. Avisa si algún gancho de pantalla falló o se armará al cargar su clase.

### Interfaz
- **Señalar**: cierra el panel; tocas un elemento de la app y vuelve con su detalle (clase, id/testTag, texto, descripción, límites, banderas, ancestros tocables, hijos); el elemento se resalta (**Quitar resalte**). En Compose el id solo aparece si la app usa `testTagsAsResourceId`.
- **Instantánea**: guarda el árbol y una captura de pantalla dentro de la sesión (puede mostrar datos sensibles; se borra con la sesión). La lista «Instantáneas (N)» abre un visor (**Volver**) donde tocas un elemento de la imagen para ver su detalle.
- **Últimos toques**: toques de Views registrados en la sesión.

### Filtros
Editor de filtros de la traza: «Incluir (vacío = todo)» y «Excluir», un prefijo por línea con puntos; **Aplicar**, **Preset app** (carga las exclusiones de framework) y la lista «Silenciados en esta versión».

### Memoria
Requiere agente reciente y conexión viva; si no, explica por qué (desconectada, sesión terminada, agente antiguo con botón «Relanzar con inspector», o aún no lista). Tiene cinco sub-pestañas:
- **Clases**: **Instantánea** del histograma (qué clases ocupan memoria); filtro por nombre; «Abrir clase…» con **Instancias** y **Estáticos**; comparación de crecimiento entre dos instantáneas.
- **Objetos**: navegador de objetos (campos, paginación ‹ Anterior / Siguiente ›, **← Volver**, **Retenido por**). Se llena desde Clases, Texto o Capturas.
- **Texto**: busca un texto en el heap; opciones de mayúsculas/hex y «Dónde: String, char[], byte[]»; **Buscar**; cada resultado con sus retenedores.
- **Capturas**: métodos configurados («Capturas configuradas: N de M»), **Nueva**, **Editar**, **Quitar**; editor «Capturar objetos de un método» (qué copiar, profundidad 1–8, ritmo máx. 10/100/1000 por segundo; se aplica al relanzar o reconectar); búsqueda de texto en las capturas y filtro por método; vista de una captura (entrada/retorno, navegación por la copia, **Ver estado actual**).
- **Asignaciones**: **Grabar** / **Detener** / **Cancelar** con duración 5/10/30 s y muestreo 1 de 16/64/256; resultado **Por clase** y **Por sitio**.
Una consulta larga muestra «Consultando la app…» con **Cancelar** (deja de esperar; el agente termina la consulta).

### Intervenir
Requiere «Permitir intervenir» (hay un interruptor en la propia pestaña y se puede activar desde Apps; mientras esté apagado no se manda nada al agente). **Deshacer todo** siempre a mano. Cuatro sub-pestañas:
- **Puntos**: lista y **Quitar**; «Nuevo punto de parada» (clase/método, casillas «una vez» y «solo el hilo principal», **Parar aquí**).
- **Reglas**: «Hacer que devuelva» / «Cambiar argumento», valor, condición, «una vez»; lista y **Quitar**.
- **Red**: «Nueva regla de red» con el editor «Respuesta falsa» (estado, cabeceras, cuerpo, **Formatear JSON**, **Probar patrón** contra las URLs de la sesión, «una vez», **Aplicar regla**). Aviso: HTTP/2 se modifica forzando HTTP/1.1 en conexiones nuevas; las conexiones NIO no se pueden modificar.
- **Registro**: cada valor devuelto, argumento cambiado y respuesta servida; tocar una fila lleva a Red o a Traza.

**Aviso de pausa** (encima de todas las pestañas): cuando un hilo queda detenido muestra «⏸ …» con **Continuar**, **Paso por encima**, **Entrar**, **Salir**, **Continuar todo (N hilos)**, la lista de marcos (toca uno para ver sus variables), **Ver objeto** (abre Memoria) y **Cambiar** para escribir un nuevo valor de una variable local. Avisa si el hilo principal espera a uno detenido (la app no responde hasta continuar).

## 5. Vistas que existen en el código pero no están enganchadas

- `ui/bubble/analysis/TapsView.kt` («¿Qué corrió cuando toqué esto?») y `TimesView.kt` («Tiempos» y tirones del hilo principal) están implementadas, pero ningún panel las invoca: no hay pestaña de Análisis en la burbuja. Ese análisis se consulta hoy por CLI/MCP (`taps`, `tap`, `profile`, `jank`).
