# Red nativa: por dónde empezar

Esta guía es la brújula para cuando `inspector_network` sale vacío aunque la app claramente habla con un servidor. Los ganchos de red normales miran las clases Java de Conscrypt (`SSLOutputStream.write` / `SSLInputStream.read`); si el TLS ocurre en código nativo, no pasan por ahí y el tráfico queda como «cifrado / no visible». Aquí decides qué vía usar según dónde esté el cifrado.

## Punto de partida

1. Habilita la app y lánzala con sesión (`inspector_launch`). Usa la app un rato.
2. Llama `inspector_network`. Si sale vacío o casi vacío pese a haber tráfico, sigue esta guía.
3. Mira qué librerías nativas carga: `inspector_modules {pkg}`.

!!! warning "Regla de oro: sin traza"
    Al capturar TLS nativo lanza **sin `trace`**. La traza pesada satura el ring de ganchos (256 KiB) y descarta fragmentos de la respuesta (queda media conexión, `status:0`). Sin traza, los descartados son casi 0.

## El árbol de decisión

```text
inspector_network vacío, hay tráfico
└─ inspector_modules
   ├─ libssl/libcrypto de /apex/com.android.conscrypt o /system, libcronet*  → A: nativeTls
   ├─ .so propia grande, no exporta SSL_read/SSL_write                      → B: --memcap
   └─ .so de Go (libgojni, lib*_go.so) / nombres de función Go al enganchar → C: Go
```

### A. BoringSSL del sistema: `nativeTls`

**Señal:** la app usa `libcronet*.so`, el cliente HTTP del NDK u okhttp sobre la Conscrypt nativa. El TLS lo hace la `libssl.so` del apex o de `/system`, y `inspector_modules` la lista con esa ruta.

**Cómo funciona:** el agente engancha `SSL_read` y `SSL_write` de esa `libssl` con un inline hook. El claro sale como eventos `tls.native.write` / `tls.native.read`, que entran al mismo pipeline que los ganchos Java: `inspector_network` reensambla HTTP/2, HPACK y gzip.

**Cómo levantarlo:**

```json
{ "pkg": "com.example.app", "nativeTls": true }
```

(llamada a `inspector_launch`; sin `trace`). Después lee con `inspector_network`.

- Receta paso a paso: [Captura TLS nativo](../recetas/captura-tls-nativo.md).
- Referencia de la herramienta: [Red](../mcp/red.md).

!!! note "El agente reintenta"
    La captura nativa no depende de la traza de métodos. El agente reintenta enganchar en cada carga de librería y cada 30 s, así que no importa que la app cargue su BoringSSL/Cronet tarde (al dar Play, al navegar).

### B. BoringSSL propio y stripped en el `.so` de la app: `--memcap`

**Señal:** la app no usa la `libssl` del sistema. Cifra dentro de su propio `.so` con un BoringSSL estático que no exporta `SSL_read` / `SSL_write` (Cronet embebido, SDKs propios). El gancho por símbolo de A no encuentra nada. Señal fuerte: `inspector_modules` muestra una `.so` grande propia y `inspector_network` sigue vacío aunque la app use HTTPS.

**Cómo funciona:** esa librería igual mueve el claro con `memcpy` / `memmove` de libc. `--memcap <módulo>` reescribe por GOT, acotado a ese módulo, esas entradas y emite los buffers que parecen HTTP o JSON en claro como eventos de categoría `memcap`. No van a `inspector_network`: son fragmentos sin identidad de conexión.

**Cómo levantarlo** (por ahora solo CLI; `inspector_launch` del MCP aún no expone `--memcap`):

```bash
tools/ctl.ps1 app-launch com.example.app --native-tls --memcap libejemplo.so
```

**Cómo leer:** `events <pkg> live --category memcap` para los buffers en claro, `find-value` para ver dónde salió un valor, y `inspector_export_postman {source:"memcap"}` para emparejar request y response.

- Manual completo: [memcap](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-memcap.md).
- Receta: [Cripto en memoria](../recetas/cripto-en-memoria.md).

### C. Go / gomobile

**Señal:** `inspector_modules` muestra una `.so` grande de Go (`libgojni.so`, `lib*_go.so`) y, al enganchar una dirección en ella, el «where» sale como nombre de función Go (`crypto/tls.(*Conn).Read`, `main.*`). El inspector resuelve esos nombres por el `.gopclntab` del módulo aunque el `.symtab` esté stripped.

**Por qué es distinto:** Go trae su propio `crypto/tls` en Go puro. No hay `SSL_read` / `SSL_write` que enganchar, así que `nativeTls` (A) no aplica. De más fácil a más trabajosa:

1. **memcap** sobre la `.so` de Go, si el runtime mueve el claro por `memcpy` / `memmove` de libc. Es lo primero que conviene probar.
2. **Enganchar la función Go de I/O por nombre** (`crypto/tls.(*Conn).Read` / `Write`, o la de la app que arma el request) con `native_find` y `native_hook` / `native_hwbp`. Go no usa la ABI de C: usa `--hw` y `--stack` para ubicar el buffer y el llamador.
3. **Cripto por patrón de instrucciones:** si buscas la firma y no el stream, un hook por patrón (`insn:"sha256"`) localiza `crypto/sha256.block` por sus instrucciones ARMv8 aunque no haya símbolo.

!!! warning "Estado honesto"
    El inspector resuelve nombres Go y localiza su cripto por patrón, pero no tiene un «capturar TLS de Go» de un botón como A.

- Receta: [Cuando la red va por Go](../recetas/red-por-go.md).

## Tabla de decisión: síntoma → vía

| Lo que ves | Vía | Cómo |
|---|---|---|
| `libssl.so` de `/apex` o `/system`, `libcronet*` | A: inline hook de `SSL_read/write` | `inspector_launch {nativeTls:true}` |
| `.so` propia grande, red vacía, no exporta `SSL_*` | B: memcap por `memcpy` | `--native-tls --memcap <lib.so>` (CLI) |
| Nombres de función Go al enganchar; `libgojni` / `*_go.so` | C: memcap, o hook de la función Go por nombre | `--memcap <lib.so>` / `native_hook` |
| Lanzaste con `nativeTls` y no engancha nada, red sigue vacía | Probablemente B | Añade `--memcap` |

## Cómo diagnosticar cuál es

1. **`inspector_modules`**: ¿`libssl`/`libcrypto` del apex o sistema (A)? ¿una `.so` grande propia (B)? ¿una `.so` de Go (C)?
2. **Prueba cruzada A/B:** lanza con `nativeTls`. Si el logcat (tag `inspector`) dice `nativetls: SSL_read enganchado en …`, A funcionó. Si no engancha nada y la red sigue vacía, pasa a B.
3. **Prueba cruzada con Go:** engancha cualquier dirección de la `.so` sospechosa; si el «where» sale como función Go, es C.
4. **Contadores:** `nativetls: claros emitidos=N descartados=M`. Con `descartados` alto, quita la traza.

## Límites

- **A:** solo la primera copia resuelta de cada símbolo; no engancha `SSL_read_ex`, `SSL_peek` ni BIO. Una Conscrypt empaquetada con BoringSSL estático no se ve con A y sale por los eventos `tls.*` de Java.
- **B:** `--memcap` solo por CLI; los procesos hijos necesitan que el hijo cargue la lib y sea enganchado. El ring descarta bajo diluvio.
- **C:** sin captura de TLS de Go de un botón; la ABI de Go complica el volcado del buffer.
- **Sigilo:** A parchea el `.text` de la `libssl` del sistema (por proceso); B solo reescribe el GOT del módulo de la app.
- **Teléfono físico:** SELinux permisivo para que el Inspector consuma la sesión.

## Relacionado

- [Red (MCP)](../mcp/red.md) · [Hooks nativos](../mcp/hooks-nativos.md)
- [Captura TLS nativo](../recetas/captura-tls-nativo.md) · [Cripto en memoria](../recetas/cripto-en-memoria.md) · [Cuando la red va por Go](../recetas/red-por-go.md)
- [Captura TLS nativa (manual)](https://github.com/lordmacu/app-inspector/blob/main/docs/captura-tls-nativa.md) · [Red nativa BoringSSL/Go (manual)](https://github.com/lordmacu/app-inspector/blob/main/docs/manual-red-nativa-boringssl-go.md)
