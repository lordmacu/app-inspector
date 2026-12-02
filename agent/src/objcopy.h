#pragma once
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string_view>

#include "hooktable.h"
#include "layoutcache.h"
#include "memwire.h"

namespace insp {

// Copia profunda acotada de un objeto (captura automatica, fase 5; formato "copia" de docs/protocol.md). Sin JNI: el
// recorrido es generico sobre un acceso A (objcopy_jni.cpp lo implementa con JNI/JVMTI; los tests con un grafo falso).
//
// A provee:
//   using Ref;                                   // Ref{} = null; una referencia que no se encola se suelta con drop()
//   bool info(Ref o, CopyObj& out);              // clase (firma estable, id del registro) y clase de valor; false = ilegible
//   uint32_t hash(Ref o); bool same(Ref a, Ref b); uint32_t length(Ref arr);
//   const ClassLayout* layout(Ref o, uint32_t classId);           // nullptr = sin campos legibles
//   void writeLeaf(Ref o, std::string_view sig, WireWriter&, size_t maxStr); // String -> STRING, boxed -> BOXED (o lo
//                                                                  // que sea); sig = firma de su clase o {} si no se sabe
//   void writeBytes(Ref arr, WireWriter&, size_t maxBytes);       // byte[] -> BYTES
//   void writeChars(Ref arr, WireWriter&, size_t maxStr);         // char[] -> STRING
//   void writePrimField(Ref o, const FieldInfo&, WireWriter&);    Ref readRefField(Ref o, const FieldInfo&);
//   void writePrimElem(Ref arr, char kind, uint32_t i, WireWriter&); Ref readElem(Ref arr, uint32_t i);
//   void drop(Ref); uint64_t nowNs(); bool takeError();           // takeError: hubo excepcion JNI (ya limpia)
//   CopyScratch<Ref>* scratch();                                  // memoria del recorrido (una por hilo); nullptr = no se copia
enum : uint8_t { kCopyTime = 1, kCopyBytes = 2, kCopyNodes = 4, kCopyFields = 8, kCopyJni = 16 };
enum class CopyKind : uint8_t { Leaf, Bytes, Chars, PrimArray, ObjArray, Object };
struct CopyObj {
  std::string_view sig;
  uint32_t classId = 0;
  CopyKind kind = CopyKind::Object;
};
constexpr uint16_t kMaxCopyNodes = 1024;
constexpr uint16_t kNoChild = 0xFFFF;

// Clase de valor por la firma: las de java.lang no se pueden redefinir en otro loader.
inline CopyKind copyKindOf(std::string_view sig) {
  if (sig == "Ljava/lang/String;") return CopyKind::Leaf;
  static constexpr std::string_view kBoxed[] = {"Ljava/lang/Integer;", "Ljava/lang/Long;", "Ljava/lang/Boolean;",
                                                "Ljava/lang/Double;", "Ljava/lang/Float;", "Ljava/lang/Character;",
                                                "Ljava/lang/Short;", "Ljava/lang/Byte;"};
  for (std::string_view b : kBoxed)
    if (sig == b) return CopyKind::Leaf;
  if (sig == "[B") return CopyKind::Bytes;
  if (sig == "[C") return CopyKind::Chars;
  if (sig.size() == 2 && sig[0] == '[') return CopyKind::PrimArray;
  if (!sig.empty() && sig[0] == '[') return CopyKind::ObjArray;
  return CopyKind::Object;
}

template <class Ref>
struct CopyScratch {
  struct Item {
    Ref ref;
    CopyObj obj;
    uint32_t hash, len;
    uint8_t level;
  };
  Item q[kMaxCopyNodes];
  uint16_t table[2 * kMaxCopyNodes];  // hash de identidad -> nodo + 1 (direccionamiento abierto)
};

namespace copydetail {

template <class A>
struct Walk {
  using Ref = typename A::Ref;
  A& acc;
  CopyScratch<Ref>& s;
  CopyWriter& cw;
  const CaptureOpts& o;
  uint8_t depth;
  size_t maxStr, maxBytes;
  uint32_t mask = 0;
  uint64_t deadline = 0;
  uint16_t qn = 0;
  uint8_t flags = 0;
  bool rootOk = false;
  bool stop = false;  // un nodo no entro: no se escribe ninguno mas (los indices siguen el orden de la cola)

  int find(uint32_t h, Ref r) {
    for (uint32_t i = h & mask;; i = (i + 1) & mask) {
      uint16_t v = s.table[i];
      if (!v) return -1;
      if (s.q[v - 1].hash == h && acc.same(s.q[v - 1].ref, r)) return v - 1;
    }
  }
  void remember(uint32_t h, uint16_t node) {
    uint32_t i = h & mask;
    while (s.table[i]) i = (i + 1) & mask;
    s.table[i] = static_cast<uint16_t>(node + 1);
  }

  // Valor de una referencia (campo, elemento o raiz) y, si es un objeto/arreglo a copiar, su nodo. level = nivel del
  // nodo que la contiene (0 = la raiz). Escribe la cabecera del campo con fieldName (nullptr = raiz).
  void ref(Ref r, const char* fieldName, std::string_view type, uint8_t level, std::string_view step) {
    auto head = [&](uint16_t child) -> WireWriter* {
      if (fieldName) return cw.field(fieldName, type, child);
      WireWriter* w = cw.root(step, child);
      rootOk = w != nullptr;
      return w;
    };
    if (!r) {
      if (WireWriter* w = head(kNoChild)) w->valueNull();
      return;
    }
    // Tipo declarado final (String, boxed, arreglo de primitivos): la clase real es esa y no hace falta info().
    CopyObj ob{type, 0, copyKindOf(type)};
    bool isFinal = ob.kind != CopyKind::Object && ob.kind != CopyKind::ObjArray;
    if (!isFinal && !acc.info(r, ob)) {  // sin clase legible: el valor como lo escribe la traza, sin nodo
      if (WireWriter* w = head(kNoChild)) acc.writeLeaf(r, {}, *w, maxStr);
      acc.drop(r);
      return;
    }
    if (ob.kind == CopyKind::Leaf || ob.kind == CopyKind::Bytes || ob.kind == CopyKind::Chars) {
      if (WireWriter* w = head(kNoChild)) {
        if (ob.kind == CopyKind::Leaf) acc.writeLeaf(r, ob.sig, *w, maxStr);
        else if (ob.kind == CopyKind::Bytes) acc.writeBytes(r, *w, maxBytes);
        else acc.writeChars(r, *w, maxStr);
      }
      acc.drop(r);
      return;
    }
    uint32_t h = acc.hash(r);
    bool isArr = ob.kind != CopyKind::Object;
    uint32_t len = isArr ? acc.length(r) : 0;
    uint16_t child = kNoChild;
    bool enqueue = false;
    if (int seen = find(h, r); seen >= 0) {
      child = static_cast<uint16_t>(seen);
    } else if (level < depth) {
      if (qn < o.nodes && qn < kMaxCopyNodes) { child = qn; enqueue = true; }
      else flags |= kCopyNodes;
    }
    WireWriter* w = head(child);
    if (!w) { acc.drop(r); return; }
    if (isArr) w->valueArray(ob.sig, len, h);
    else w->valueObject(ob.sig, h);
    if (!enqueue) { acc.drop(r); return; }
    s.q[qn] = typename CopyScratch<Ref>::Item{r, ob, h, len, static_cast<uint8_t>(level + 1)};
    remember(h, qn);
    qn++;
  }

  // Corta el bucle de campos: ya no entra nada (tope de bytes) o, cada 32 campos, se paso el tiempo del disparo.
  bool late(uint32_t k) {
    if (cw.cut()) return true;
    if (k && k % 32 == 0 && acc.nowNs() > deadline) { flags |= kCopyTime; return true; }
    return false;
  }

  void node(uint16_t i) {
    auto& it = s.q[i];
    char name[16];
    if (it.obj.kind == CopyKind::Object) {
      const ClassLayout* l = acc.layout(it.ref, it.obj.classId);
      uint16_t n = l ? l->n : 0;
      if (!l) flags |= kCopyJni;
      if (n > o.fields) { n = o.fields; flags |= kCopyFields; }
      if (!cw.node(it.obj.sig, it.hash, kArrayLenNone, n)) { stop = true; return; }
      for (uint16_t k = 0; k < n && !late(k); k++) {
        const FieldInfo& f = l->f[k];
        if (f.kind == 'L' || f.kind == '[') {
          ref(acc.readRefField(it.ref, f), f.name, f.type, it.level, {});
        } else if (WireWriter* w = cw.field(f.name, f.type, kNoChild)) {
          acc.writePrimField(it.ref, f, *w);
        }
      }
    } else {
      uint32_t n = it.len;
      if (n > o.elems) { n = o.elems; flags |= kCopyFields; }
      if (!cw.node(it.obj.sig, it.hash, it.len, static_cast<uint16_t>(n))) { stop = true; return; }
      std::string_view comp = it.obj.sig.substr(1);
      for (uint32_t k = 0; k < n && !late(k); k++) {
        std::snprintf(name, sizeof name, "[%u]", k);
        if (it.obj.kind == CopyKind::ObjArray) {
          ref(acc.readElem(it.ref, k), name, comp, it.level, {});
        } else if (WireWriter* w = cw.field(name, comp, kNoChild)) {
          acc.writePrimElem(it.ref, comp[0], k, *w);
        }
      }
    }
    cw.endNode(0);
  }
};

}  // namespace copydetail

// Copia `root` (referencia; un primitivo lo escribe quien llama) a profundidad `depth` (1 = solo la raiz como nodo).
// Nodo 0 = raiz; cola en anchura; ciclos y objetos compartidos apuntan al nodo ya visto (hash de identidad + same).
// Topes de `o`: nodos, campos, elems, tiempo (reloj de A antes de cada nodo despues de la raiz y cada 32 campos; hasta
// deadlineNs, el del disparo, o o.ms si es 0: si ya se paso, de la raiz salen la cabecera y sus primeros 32 campos) y bytes (cap del CopyWriter). Al pasarse deja de
// expandir y marca la bandera (1 tiempo, 2 bytes, 4 nodos, 8 campos/elementos, 16 error JNI). Devuelve las banderas;
// el largo es lo que escribio cw (0 = ni la cabecera entro).
template <class A>
uint8_t copyGraph(A& acc, typename A::Ref root, std::string_view step, uint8_t depth, const CaptureOpts& o, size_t maxStr,
                  size_t maxBytes, CopyWriter& cw, uint64_t deadlineNs = 0) {
  using Ref = typename A::Ref;
  CopyScratch<Ref>* s = acc.scratch();
  if (!s) {
    acc.drop(root);
    if (WireWriter* w = cw.root(step, kNoChild)) w->valueUnreadable();
    cw.finish(kCopyJni, 0);
    return kCopyJni | (cw.cut() ? kCopyBytes : 0);
  }
  copydetail::Walk<A> wk{acc, *s, cw, o, depth, maxStr, maxBytes};
  uint32_t cap = 1;
  while (cap < 2u * std::min<uint32_t>(o.nodes, kMaxCopyNodes)) cap <<= 1;
  wk.mask = cap - 1;
  std::memset(s->table, 0, cap * sizeof(uint16_t));
  // deadlineNs: el del disparo entero (captureFire); 0 = esta copia sola con o.ms.
  wk.deadline = deadlineNs ? deadlineNs : acc.nowNs() + static_cast<uint64_t>(o.ms) * 1000000ull;
  wk.ref(root, nullptr, {}, 0, step);
  if (wk.rootOk) cw.beginNodes();  // sin cabecera no hay copia (finish devuelve 0)
  for (uint16_t i = 0; wk.rootOk && i < wk.qn && !wk.stop && !cw.cut(); i++) {
    if (i > 0 && acc.nowNs() > wk.deadline) { wk.flags |= kCopyTime; break; }  // la raiz siempre (acotada por campos/bytes)
    wk.node(i);
  }
  for (uint16_t k = 0; k < wk.qn; k++) acc.drop(s->q[k].ref);  // los nodos se comparan (same) hasta el final
  if (acc.takeError()) wk.flags |= kCopyJni;
  cw.finish(wk.flags, 0);
  return wk.flags | (cw.cut() ? kCopyBytes : 0);
}

}  // namespace insp
