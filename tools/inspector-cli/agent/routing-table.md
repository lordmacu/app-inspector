# Tabla de ruteo — App Inspector (fast-path del agente experto)

> GENERADO desde `inspector_help` (tema `herramientas`, "catálogo generado del código") + los esquemas de las tools del MCP. NO editar a mano: regenerar corriendo `inspector_help herramientas` y los temas, y volcando objetivo→tool→flags→tema→permiso. Si una fila y `inspector_help` discrepan, manda `inspector_help` (es la fuente de verdad).

Permiso: **RO** = solo lectura (sin permiso) · **mut** = muta/relanza pero sin puerta · **call** = exige "Permitir llamar" · **intervenir** = exige "Permitir intervenir". Las apps vienen con call/intervene APAGADOS: enciéndelos con `inspector_permission {pkg, permission, on}`.

## Arranque / sesión
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Ver qué apps puedo inspeccionar | `inspector_apps` | — | flujo | RO |
| Elegir/cambiar de dispositivo, dejarlo listo | `inspector_device` | `list` / `use`+serial / `prepare` | estado | RO |
| Empezar a analizar (relanza con traza) | `inspector_launch` | `trace:true`, `wait:true`→{sessionId,pid} | flujo | mut |
| Recuperar una sesión caída sin relanzar | `inspector_reconnect` | `pkg`,`pid` | flujo | mut |
| Detener la app (daemon: wrap + force-stop) | `inspector_stop` | `pkg` | flujo | mut |
| Listar sesiones (viva + guardadas) y sus id | `inspector_sessions` | — | flujo | RO |
| Desofuscar: subir el mapping.txt de R8 | `inspector_mapping` | `path`, `version?` | flujo | mut |
| Ver estado/registro de intervenciones | `inspector_intervention` | `status` / `log` | intervenir | RO |
| Resumen de la sesión (qué pasó, hilos, red, excepciones) | `inspector_summary` | — | flujo | RO |
| Abrir el panel web | `inspector_panel` | `open`/`status` | panel | RO |
| Encender/apagar permisos (call/intervene) | `inspector_permission` | `{pkg, permission:call\|intervene, on}` | permisos | RO (cambia puertas) |

## Observar ejecución
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Ver métodos que corren con args/ret | `inspector_trace` | `after=next`, limit≤2000 | flujo | RO |
| Ver eventos de sistema (red, UI, logs) | `inspector_events` | `after=next` | flujo | RO |
| Saber de dónde sale un valor | `inspector_find_value` | `text`, `where` | memoria | RO |
| Pantalla/actividad actual + toques | `inspector_screen` | — | flujo | RO |

| Dónde gasta tiempo la app / tirones del hilo principal | `inspector_analysis` | `action:profile\|jank`, `tid`,`top`,`appOnly` | flujo | RO |
| Toques del usuario y qué corrió tras cada uno | `inspector_analysis` | `action:taps\|tap`, `n` | flujo | RO |
| Seguir un objeto por la sesión / ver excepciones | `inspector_analysis` | `action:follow\|exceptions`, `hash` o `method`+`ret` | flujo | RO |

## Clases / métodos / nombres ofuscados
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Hallar clases por interfaz | `inspector_classes` | `implements` | memoria | RO |
| …que devuelven cierto tipo JNI | `inspector_classes` | `returns` (p.ej. `[B`) | memoria | RO |
| …subclases de una clase/interfaz | `inspector_classes` | `assignableTo` | memoria | RO |
| …que declaran un método (nombre corto repetido por R8) | `inspector_classes` | `declares`, `inApp` | memoria | RO |
| …por anotación (Retrofit, @SerializedName…) | `inspector_classes` | `annotated`, `inApp` (corre `<clinit>`, ver note) | memoria | RO |
| Listar métodos de una clase | `inspector_methods` | `inherited` | memoria | RO |

## Capturar objetos / crypto (ver qué devuelve un método)
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Capturar this/args/ret de un método | `inspector_capture` | `set` method,depth,this/args/ret,rate,stack | api | mut (no intervene) |
| Capturar todos los métodos con cierto retorno (ofuscado) | `inspector_capture` | `set` where.returns+inApp; dry-run→`arm:true` | api | mut |
| Capturar un método en todas las clases que lo declaran | `inspector_capture` | `set` where.declares | api | mut |
| Leer capturas / una completa con pila | `inspector_capture` | `list` / `get` id (byte[] entero) | api | RO |
| Reconstruir HMAC/firma hecha en Java | `inspector_capture` | `ops` (Mac.init/update/doFinal o MessageDigest.digest, depth 2) → recomputed | api | RO |
| Comparar N llamadas de la app a un método | `inspector_capture` | `diff` method, limit 2..16 | api | RO |
| Vaciar todas las capturas | `inspector_capture` | `clear` | api | mut |

## Heap / objetos / valores
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Instancias vivas de una clase | `inspector_heap_find` | `max` | memoria | RO |
| Histograma de clases / estáticos de una clase / asignaciones | `inspector_heap_stats` | `action:histo\|statics\|alloc`, `top`, `class`,`field`, `seconds`,`every` | memoria | RO (alloc ralentiza ~3×) |
| Campos de un objeto / leer valor grande | `inspector_object` | `fields` / `read` (rangos, `out`) | memoria | RO |
| Leer un campo estático / handle | `inspector_get` | — | memoria | RO |
| Fijar un handle para que no lo recoja el GC | `inspector_pin` | — | memoria | mut |

## Estado en vivo (campos/contenedores) — lee receta primero: `inspector_help estado-en-vivo`
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Valores actuales vigilados | `inspector_state` | `current` | estado-en-vivo | RO |
| Vigilar un campo / Clase.* / return de método | `inspector_state` | `watch` target,initial | estado-en-vivo | intervenir* |
| Vigilar contenedores estándar (StateFlow/LiveData/Compose) | `inspector_state` | `frameworks on:true` | estado-en-vivo | intervenir* |
| Vigilar memoria nativa | `inspector_state` | `watch-native` module+off/addr,hw/poll | memoria-nativa | intervenir* |
| Historial / buscar / quién lo retiene / leer valor completo | `inspector_state` | `history`/`search`/`owner`/`value` | estado-en-vivo | RO |
*watch/watch-native/unwatch/frameworks cambian qué se vigila: no son solo-lectura.

## Red
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Listar/detallar peticiones | `inspector_network` | `url` / `id` | red | RO |
| Retener una petición sin recorte | `inspector_network` | `pin`/`unpin` | red | RO |
| Guardar req+resp completos de URLs que casen | `inspector_network` | `rule-add`/`rule-list`/`rule-clear` | red | RO |

## Archivos / prefs / memoria nativa / dex
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Leer SharedPreferences | `inspector_prefs` | `name` | memoria | RO |
| Leer un archivo del data dir | `inspector_file` | offset/len/enc (ruta sin `..`) | memoria | RO |
| Módulos nativos cargados (.so) | `inspector_modules` | — | memoria-nativa | RO |
| Leer memoria nativa | `inspector_native_read` | address o module+offset | memoria-nativa | RO |
| Buscar bytes/texto en memoria nativa | `inspector_native_find` | `module` (acota), `after=scannedTo` | memoria-nativa | RO |
| Leer memoria de un proceso hijo (fork) | `inspector_native_read` / `inspector_native_find` con `pid`; `inspector_modules {procs:true}` para listarlos, `{pid, regions:true}` para ver sus regiones | `pid`, `regions` | memoria-nativa | RO |
| Volcar registros en una dirección sin disparar anti-tamper (sacar claves/KDF) | `inspector_native_hwbp` | `pid`, `address`, `type` x/w/rw, `count` | memoria-nativa | RO |
| Volcar dex descifrado por un packer al PC | `inspector_dex_dump` | `outDir` / `list` / `from`,`to` | memoria-nativa | RO |

## Intervenir (exige "Permitir intervenir"; limpia con inspector_undo_all)
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Pausar un hilo en un método | `inspector_breakpoint` | `set`/`wait`/`resume`/`frame`/`hold` | intervenir | intervenir |
| Forzar valor de retorno/arg o respuesta de red | `inspector_rule` | `value`(return/arg) / `net` | intervenir | intervenir |
| Enganchar una función nativa arbitraria / X-Sign nativo | `inspector_native_hook` | `set` module+pattern\|insn,dump; `reconstruct` | hooks-nativos | intervenir |
| Deshacer TODAS las intervenciones | `inspector_undo_all` | — | intervenir | intervenir |

## Llamar / WebView (exige "Permitir llamar")
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Ejecutar un método de la app | `inspector_call` | `target`,`args`,`on`/`onNew`,`observe` | api | call |
| Depurar/evaluar JS/red en un WebView | `inspector_webview` | `enable`/`targets`/`eval`/`network`/`navigate` | api | call (enable/eval) |

## UI (exige "Permitir intervenir")
| Quiero… | Tool | Flags/action clave | Tema help | Permiso |
|---|---|---|---|---|
| Árbol de vistas / screenshot | `inspector_ui_tree` / `inspector_screenshot` | — | flujo | RO |
| Tocar / long-press un nodo | `inspector_tap` | `view` o `id`,`longPress` | intervenir | intervenir |
| Deslizar / scroll | `inspector_swipe` | nodo+dir o coords | intervenir | intervenir |
| Escribir texto / tecla | `inspector_input` | `text`/`key` | intervenir | intervenir |

## Límites y paginación
Respuestas recortadas a ~24 KB (`truncated:true`); trace/events/capturas/native_find/dex paginan con `next`/`after`/`scannedTo`. No puede: sin root; TLS nativo (Cronet/BoringSSL) sin lanzar con nativeTls; garantía total de traza/heap/llamadas en release de teléfono físico (JVMTI limitado). Detalle: `inspector_help limites`.
