# Qué es App Inspector

App Inspector es una herramienta de **análisis dinámico de apps Android** en un dispositivo con **root**. Observa una app mientras se ejecuta (métodos y datos, red, pantalla, heap, memoria nativa), aunque sea una build *release* y esté ofuscada, y **no modifica ni re-firma el APK**. Con permiso explícito también puede llamar métodos y cambiar valores o respuestas de red.

Se maneja desde **Claude** mediante un servidor **MCP** ([referencia](mcp/index.md)), desde la PC con un **CLI** ([referencia](cli/index.md)) o en el propio teléfono con la **burbuja** flotante.

**Para quién es:** quien depura su propia app en producción, quien investiga cómo se comporta una app o un protocolo, y QA.

## Cómo encaja

```text
Agente JVMTI (dentro de la app objetivo)
      |   socket local
      v
App Inspector + daemon root (en el teléfono)
      |   adb
      v
CLI / servidor MCP (en la PC)
      |
      v
Claude
```

- **Agente JVMTI** (C/C++): se carga en la app objetivo y la observa.
- **App Inspector** (Kotlin) y **daemon root** `inspectord`: guardan las sesiones, lanzan las apps con el agente y atienden las consultas.
- **CLI y servidor MCP** (Node, en la PC): exponen las herramientas `inspector_*`.

Para instalarlo: [instalar la app](instalar-app.md) y [instalar el MCP](instalar-mcp.md).

## Ventajas

- **Sin tocar el APK.** Usa JVMTI, la interfaz de herramientas de ART. El agente se carga al arrancar la app o se adjunta a un proceso ya vivo (*late-attach*).
- **Pensado para IA.** 58 herramientas MCP con ayuda integrada (`inspector_help`): Claude inspecciona sin que escribas scripts.
- **Sesiones grabadas y buscables.** Todo se guarda en SQLite. `inspector_find_value` rastrea de dónde salió un valor (traza, red, heap, capturas); `inspector_state` da el estado en vivo con historial; `inspector_export_postman` exporta lo capturado a Postman.
- **Red desde dentro de la app.** `inspector_network` ve las peticiones de la pila Java de la app porque las observa con ganchos, sin proxy. Para TLS nativo (BoringSSL, Cronet) están `nativeTls`, `memcap` y los ganchos nativos, con `reconstruct` para TLS, UDP y HMAC.
- **Memoria.** Heap Java (instancias y objetos), memoria nativa (leer, buscar, volcar, localizar cripto por sus constantes) y volcado de los dex en memoria.
- **Breakpoints de hardware sin agente.** Un ayudante lanzado por el daemon root usa `perf_event_open` sobre los hilos del proceso: no inyecta agente ni usa `ptrace`, así que no cambia `TracerPid`. Un anti-tamper basado en `ptrace` no lo ve por esa vía; no es una garantía frente a cualquier otra detección.
- **Intervención controlada.** Cada app tiene puertas (habilitada, *Permitir llamar*, *Permitir intervenir*), las intervenciones quedan registradas, `inspector_undo_all` deshace lo activo y el servidor admite `--read-only`.
- **Panel web local y burbuja.** `inspector_panel` abre un panel en el navegador; en el teléfono, la burbuja flotante.

## Comparación

| | App Inspector | Frida / Objection | Xposed / LSPosed | Proxy MITM | jadx (estático) | Depurador de Android Studio |
|---|---|---|---|---|---|---|
| ¿Necesita root? | ✅ Sí, siempre | ⚠️ frida-server sí; el gadget no, pero reempaqueta | ✅ Sí | ❌ No (la CA en Android 7+ suele exigir root o modificar la app) | ❌ No | ⚠️ No, si la app es depurable |
| ¿Modifica el APK? | ❌ No | ⚠️ Solo con el gadget | ❌ No | ⚠️ A veces, para confiar en la CA | ❌ No | ❌ No |
| ¿Hay que escribir código o scripts? | ❌ No: lo hace Claude con herramientas | ⚠️ Scripts JS (Objection trae comandos listos) | ⚠️ Un módulo en Java | ❌ No | ❌ No | ❌ No |
| ¿Ve la app en ejecución? | ✅ | ✅ | ✅ | ⚠️ Solo su tráfico | ❌ No ejecuta la app | ✅ |
| HTTPS de la app sin instalar CA ni saltar pinning | ✅ Lee el claro en la capa TLS de Java (Conscrypt) antes de cifrar: OkHttp, HttpURLConnection y demás librerías que usan los sockets TLS de Android | ⚠️ Posible con scripts | ⚠️ Posible con un módulo | ⚠️ Requiere su CA; el pinning lo impide salvo que se desactive | ❌ | ⚠️ No es su función |
| TLS nativo | ⚠️ Con `nativeTls`, `memcap` y ganchos nativos | ⚠️ Posible con scripts | ⚠️ Los ganchos son de métodos Java | ❌ | ❌ | ⚠️ No es su función |
| Heap y objetos vivos | ✅ | ⚠️ Posible con scripts | ⚠️ Solo lo que enganche el módulo | ❌ | ❌ | ✅ En apps depurables |
| ¿Llamar métodos o cambiar valores? | ✅ Con permiso | ✅ Con scripts | ✅ Con un módulo | ⚠️ Puede modificar tráfico, no la app | ❌ | ⚠️ Evaluar expresiones en una pausa |
| Apps *release* u ofuscadas de terceros | ✅ Con las limitaciones de JVMTI (ver Límites) | ⚠️ Muchas apps detectan Frida | ✅ Sí, con el módulo adecuado | ⚠️ Solo su tráfico, sujeto a pinning | ✅ Lee código ofuscado, aunque más difícil | ⚠️ Requiere que sea depurable o `ro.debuggable` |
| ¿Manejado por IA (MCP)? | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Plataformas | Solo Android | Android, iOS y escritorio | Solo Android | Cualquiera que use proxy | Archivos Android/Java | Android |

!!! note "Sobre la tabla"
    Las celdas de otras herramientas resumen hechos generales y conservadores; consulta su documentación para el detalle. Los iconos responden a la pregunta de la fila (✅ = sí, ❌ = no), no son una valoración: «¿Necesita root? ✅» es un requisito, no una ventaja. Un ⚠️ significa «depende» o «es posible con trabajo extra».

## Cuándo usar cada una

App Inspector no reemplaza a todas las demás:

- **jadx + App Inspector:** jadx para leer el código, App Inspector para verlo ejecutarse con datos reales.
- **Frida:** si necesitas iOS, escritorio o scripts muy a medida.
- **Proxy MITM:** si solo necesitas el tráfico y la app no hace pinning.
- **Android Studio:** para tu propia app depurable.

!!! tip "Combínalas"
    Son complementarias: lo que lees en jadx lo compruebas en ejecución con App Inspector.

## Límites

- **Root obligatorio.** Solo funciona en un dispositivo o emulador con root, y solo en Android.
- **JVMTI limitado en teléfonos físicos con apps *release*:** la traza, el heap y las llamadas pueden no ser completas.
- **TLS nativo:** no se ve sin lanzar con `nativeTls` o sin técnicas nativas (`memcap`, ganchos nativos).
- **Un dispositivo por sesión MCP**; se cambia en caliente con `inspector_device`.
- **Arquitecturas del agente:** arm64 y x86_64.
- **No es un decompilador estático.**

## Uso previsto

App Inspector es una herramienta de análisis dinámico y depuración, para investigación técnica y desarrollo de integraciones. Úsala en dispositivos propios con apps instaladas legítimamente.

Siguiente paso: [instalar la app](instalar-app.md), [instalar el MCP](instalar-mcp.md) y la [referencia del MCP](mcp/index.md).
