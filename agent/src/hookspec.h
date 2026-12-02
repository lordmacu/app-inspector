#pragma once
#include <cstddef>
#include <deque>
#include <string>
#include <string_view>

#include "hooktable.h"

namespace insp {

// Gramatica de ganchos (spec 8e.1; casos compartidos con el Inspector en agent/test/data/hooklines.txt, espejo en
// Kotlin: app/.../mapping/HookLine.kt):
//   <clase>|<metodo>|<firma>|<categoria>|<nombre>|<pasos de entrada>|<pasos de retorno>
// Categoria "capture" (fase 5): firma "*" (todas las sobrecargas), solo pasos de copia "this*n", "argN*n", "args*n" (entrada)
// y "ret*n" (retorno), n 1..8, y una 8.a columna opcional de opciones: nodos= campos= elems= bytes= ms= porSeg= rafaga= off.
// Produce un HookSpec del motor. Las cadenas (clase interna, metodo, firma, categoria, nombre, ruta "a.b.c" y tipo final)
// se internan en un almacen que nunca se libera (como MethodInfo): el motor recibe punteros. Una misma cadena se interna
// una sola vez (reenviar los ganchos en cada conexion no hace crecer el almacen).
// Mapeo: this -> THIS(); id -> THIS_ID(); argN -> ARG(N); ret -> RET() (solo retorno);
//        this.a:T.b:U -> FIELD(-1, "a.b", "U"); argN.a:T -> FIELD(N, "a", "T")  (1..3 saltos; los T intermedios se
//        validan y se descartan).
// La clase de la linea es un descriptor ("Landroid/view/View;"); HookSpec.cls es la forma interna ("android/view/View").
// No se llama desde callbacks de JVMTI (usa un mutex al internar).
// Falla con err = "almacén de ganchos lleno" si las cadenas nuevas de la linea no caben en kHookStoreCap.
bool parseHookLine(std::string_view line, HookSpec& out, std::string& err);

// parseHookLine en dos pasos (ganchos dinamicos: el cupo y la idempotencia se miran entre ambos, asi una linea que no
// se instala no gasta almacen). parseHookLineTemp valida sin internar: las cadenas de `out` viven en `tmp` (deque:
// direcciones estables) mientras viva. internHook las pasa al almacen (todo o nada; false = "almacén de ganchos lleno").
struct HookTemp : std::deque<std::string> {
  CaptureOpts opts;  // las de una linea capture mientras no se interna (HookSpec.capture apunta aqui)
};
bool parseHookLineTemp(std::string_view line, HookSpec& out, HookTemp& tmp, std::string& err);
bool internHook(HookSpec& h, std::string& err);

constexpr size_t kHookStoreCap = 512 * 1024;
// Bytes ocupados del almacen (cadenas + NUL).
size_t hookStoreBytes();
#ifdef INSPECTOR_TESTING
void hookStoreSetCapForTest(size_t cap);
#endif

}  // namespace insp
