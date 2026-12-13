# El panel web

El panel web es una vista en el navegador de lo que captura el Inspector: traza, eventos, red, excepciones, heap, objetos y valores vigilados. Esta guía explica qué es, cómo abrirlo (desde el agente, junto al MCP o por separado) y qué límites de seguridad tiene. Es para quien usa el MCP o el CLI y prefiere mirar los datos en pantalla en vez de leer JSON.

## Qué es

Es una sola página servida por un proceso Node local, en `http://127.0.0.1:<puerto>`. No se instala nada más: la sirve el mismo `tools/inspector-cli` que ya usas.

- Muestra, entre otras, pestañas de traza, eventos, red, excepciones, heap, objeto y **Estado** (valores vigilados con su historial, búsqueda y «¿quién lo tiene?»). Cuando hay decodificadores cargados, el detalle de una petición añade una pestaña **Descifrado**.
- **Sigue al dispositivo activo**: si cambias con `inspector_device use <serial>`, el panel del mismo proceso MCP cambia con él.

!!! warning "Solo tu máquina"
    El panel escucha **solo en `127.0.0.1`** y rechaza con 403 las peticiones cuyo `Host` no sea `127.0.0.1:<puerto>` o `localhost:<puerto>`. Además, toda petición que no sea GET debe traer la cabecera `x-inspector: 1`. Esto frena el DNS rebinding y que otra web abierta en tu navegador lo use. No es accesible desde otra máquina. Si necesitas verlo remotamente, usa un túnel SSH (`ssh -L <puerto>:127.0.0.1:<puerto> host`).

## Las pestañas

Capturas reales del panel contra la app de prueba del repo (`com.lordmacu.fixture`).

### Resumen
Estado de la sesión viva: pid, versión, cuándo arrancó, eventos capturados, hooks instalados, peticiones de red y sesiones totales.

![Panel — Resumen](../assets/panel/resumen.png)

### Red
Lista las peticiones (método, tipo, estado, ms, URL), con filtros por dominio y tipo, búsqueda en cabeceras/cuerpo, exportar y reglas de captura. La red de una sesión viva se indexa al cerrarla, así que puede verse «sin peticiones» hasta entonces o al elegir una sesión guardada.

![Panel — Red](../assets/panel/red.png)

### Traza
La traza de métodos en tiempo real: hilo, entrada (`→`) y retorno (`←`), argumentos y valores devueltos; se autodesplaza.

![Panel — Traza](../assets/panel/traza.png)

### Eventos
Eventos del sistema por categoría (red, UI, logs, SQL, prefs, excepciones, ganchos nativos…).

![Panel — Eventos](../assets/panel/eventos.png)

### Pantalla y Vistas
**Pantalla** muestra la actividad y la captura actual; **Vistas** da el árbol de vistas accesible (clase, viewId, texto, bounds).

![Panel — Pantalla](../assets/panel/pantalla.png)

![Panel — Vistas](../assets/panel/vistas.png)

### Heap
Instancias vivas por clase, para abrir un objeto y leer sus campos.

![Panel — Heap](../assets/panel/heap.png)

### Estado
Valores vigilados en vivo, con su valor actual, el historial anterior → nuevo y quién lo cambió.

![Panel — Estado](../assets/panel/estado.png)

### Herramientas
Lanza las herramientas del MCP desde el panel, eligiéndolas de una lista.

![Panel — Herramientas](../assets/panel/herramientas.png)

## Cómo abrirlo

### Desde el agente: `inspector_panel`

| Parámetro | Valores | Ejemplo |
|---|---|---|
| `action` | `open` o `status` (obligatorio) | `"open"` |
| `port` | entero 0..65535, solo para `open`; por defecto uno libre | `8765` |

```json
{ "action": "open" }
```

`open` devuelve `{open, url, readOnly, serial}` y es idempotente: abrirlo dos veces da la misma URL. `status` dice si está abierto (`{open: false}` si no). Dale la URL al usuario para que la abra en el navegador. La herramienta sigue disponible aunque el MCP esté en `--read-only`.

### Junto al servidor MCP

```bash
node tools/inspector-cli/bin/mcp.js --web [puerto]
```

Equivale a `APP_INSPECTOR_WEB=1` (y opcionalmente `APP_INSPECTOR_WEB_PORT=<n>`). La URL sale por stderr como `panel web: …`. Dentro del MCP el panel se cierra al terminar el proceso.

### Binario independiente

```bash
node tools/inspector-cli/bin/web.js [--serial s] [--port n] [--read-only] [--no-verify-peer] [--decoders ruta]
```

| Opción | Efecto |
|---|---|
| `--serial s` | Dispositivo a usar (si falta, se resuelve el único conectado). |
| `--port n` | Puerto (0..65535; 0 = uno libre, por defecto). |
| `--read-only` | Modo solo lectura (también `APP_INSPECTOR_READ_ONLY=1`). |
| `--no-verify-peer` | Omite la verificación del Inspector del dispositivo. |
| `--decoders ruta` | Recetas de descifrado de respuestas. |

Al arrancar imprime `Panel del Inspector: http://127.0.0.1:<puerto>`; sal con Ctrl+C.

## Modo solo lectura

Con `--read-only`, las acciones que modifican (por ejemplo deshacer intervenciones) responden **403** «el panel está en modo solo lectura», y el panel no puede llamar métodos ni intervenir. Sin él, el panel puede llamar métodos de la app y poner reglas, puntos de parada o vigilancias, igual que el MCP, y siguen valiendo los permisos de cada app.

!!! note
    `inspector_panel` e `inspector_analyze` no aparecen dentro del panel: no tienen sentido desde él.

## Relacionado

- [Instalar el MCP](../instalar-mcp.md)
- [Referencia del CLI](../cli/index.md)
