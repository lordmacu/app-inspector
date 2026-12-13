# Capturar TLS y UDP con ganchos de hardware

Esta guía explica la técnica para sacar el **claro** de `SSL_write`/`SSL_read` (TLS) y de `sendto`/`recvfrom` (UDP) con `inspector_native_hook` y `hw:true`, sin parchear `.text` (invisible a un anti-tamper que haga checksum), y reconstruir los flujos con `reconstruct`. Complementa, sin repetirlas:

- [Capturar TLS nativo](../recetas/captura-tls-nativo.md): la vía `nativeTls` paso a paso.
- [Hooks nativos](../mcp/hooks-nativos.md): referencia completa de `inspector_native_hook`.
- [Breakpoints de hardware](../mcp/hwbp.md): el mecanismo y sus límites.
- [Red nativa](red-nativa.md): cuándo toca esta vía en vez de la red Java.

## Qué hace

Un gancho `hw:true` arma un breakpoint de hardware en la función y vuelca registros y buffers a la entrada. Con eso:

- **`SSL_write`** entrega el claro **a la entrada** (el buffer ya está lleno).
- **`SSL_read`** y **`recvfrom`** solo tienen el claro **al retornar**: para ellos existe el token `ret` en `dump`.
- **`reconstruct`** post-procesa los eventos `nhook` ya grabados (no toca el dispositivo) y arma mensajes legibles.

Requiere *Permitir intervenir* para el `set` ([Permisos](permisos.md)). `reconstruct` no lo exige.

## Formato de `dump`

Lista separada por comas, evaluada con los registros **de la entrada** de la función (arm64):

| Elemento | Qué vuelca |
|---|---|
| `x0` | El valor del registro (para TLS, el `SSL*`; para UDP, el `fd`). |
| `x1:4096` | Hasta 4096 bytes de la memoria a la que apunta `x1` (tamaño `:N` de 1 a 8192). |
| `x2` | Un registro más (típicamente el largo pedido). |
| `ret` | El valor devuelto (`w0`) **al salir**, solo con `hw:true`. Convierte el gancho en captura-en-retorno. |

Con `ret`, el gancho gasta 1 breakpoint de entrada (guarda los registros por hilo) más 1 por cada instrucción `RET` de la función. El agente localiza los `RET` por heurística; si la función tiene demasiados o no se puede delimitar, el `set` se rechaza con un mensaje que sugiere engancharla por `0xADDR` en su `RET` real.

Los eventos salen con `category:"nhook"`; en un `SSL_read` verás `ret=0x77` con el buffer de 119 bytes, y `ret=0xffffffff` con buffer a ceros cuando la lectura falló (no se inventan bytes).

## Receta A: TLS en claro

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_write", "dump": "x0,x1:4096,x2", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libssl.so", "pattern": "SSL_read", "dump": "x0,x1:4096,ret", "hw": true }
```

1. Arma los dos ganchos (idealmente antes de lanzar; si no hay sesión viva queda guardado y se aplica en el siguiente lanzamiento).
2. Lanza la app y provoca el tráfico.
3. Lee los disparos:

```json
{ "pkg": "com.example.app", "category": "nhook" }
```

4. Reconstruye:

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "tls" }
```

`reconstruct` empareja por conexión (`x0` = `SSL*`) los `SSL_write` (petición) con los `SSL_read` (respuesta) y devuelve `{conns:[{ssl, request, response}]}`.

Si la app lleva un BoringSSL estático sin símbolos, no hay `SSL_write` que nombrar: localiza la función con `inspector_native_find` y engancha por `0xADDR` (ver [Hooks nativos](../mcp/hooks-nativos.md)).

## Receta B: UDP con el peer de cada datagrama

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "sendto", "dump": "x0,x1:1024,x2,x4:28", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "set", "module": "libc.so", "pattern": "recvfrom", "dump": "x0,x1:1024,x4:28,ret", "hw": true }
```

```json
{ "pkg": "com.example.app", "action": "reconstruct", "algo": "udp" }
```

- `x4:28` vuelca el `sockaddr` (cubre `sockaddr_in` y `sockaddr_in6`); `reconstruct` lo decodifica a `host:port`.
- Agrupa por `fd` (`x0`) y devuelve `{flows:[{fd, messages:[{dir, peer, len, text}]}]}`.
- `recvfrom` de bionic es un stub de syscall: la heurística de `RET` trata una instrucción `BTI` como inicio de la función siguiente, así que `recvfrom` queda con un solo `RET` y solo gasta 2 breakpoints.

Notas:

- Un socket UDP **conectado** envía con `sockaddr` nulo (`x4` = 0): no habrá `peer`. La decodificación del peer luce en un P2P real con UDP no conectado.
- La telemetría de la propia herramienta también usa `sendto`; si ves muchos datagramas con un `fd` alto cuyo payload es un evento `nhook`, es eso, no la app.
- El payload P2P suele ir cifrado: obtienes quién, cuándo y cuánto, más el buffer crudo.

## Límites y trampas

- **Banco de hardware**: unos 6 breakpoints de ejecución por CPU y por hilo. Si el `set` responde que no quedan libres, quita ganchos (`action:"clear"`) o reduce los `ret`.
- **Tope de tasa**: cada ranura `hw` admite unos 5 disparos por segundo con ráfaga de 16; el exceso se descarta antes de leer memoria. Un `SSL_read` en un bucle caliente perderá eventos: es esperado.
- **Veneers**: si `recvfrom` en otra `libc` es un trampolín (`adrp; add; br`) en vez de un stub, se rechaza limpio; engancha el `RET` real por `0xADDR`.
- **Buffers grandes**: una llamada con buffer > 8192 B satura el volcado; `reconstruct` lo marca con `complete:false` y nunca rellena huecos.
- **`ret` sin `hw:true`** se rechaza.
- **Esquema cacheado**: si el servidor MCP se arrancó antes de que existieran `algo:"tls"`/`"udp"` o el token `ret`, reinícialo para que su esquema los exponga.
- **Al terminar**: `{ "pkg": "com.example.app", "action": "clear", "id": "all" }`. Los ganchos siguen armados aunque el PC se desconecte.

## Si el gancho no engancha

- Falla la conexión con la sesión (`connect: Permission denied`): en algunos teléfonos con ROM restrictiva, SELinux impide que la app Inspector hable con el socket del objetivo. Ver [Solución de problemas](solucion-de-problemas.md) y [Teléfono físico](telefono-fisico.md).
- La app ni arranca desde el Inspector (`no-running-pid`): ver [Solución de problemas](solucion-de-problemas.md).
- Tras recompilar el Inspector, reinstala la APK **y reinicia el daemon**: se lanza desde la copia verificada del módulo, no desde tu `install -r` directo.
