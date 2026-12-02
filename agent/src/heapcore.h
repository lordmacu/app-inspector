#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <tuple>
#include <vector>

#include "classreg.h"
#include "jvmti.h"

namespace insp {

// Piezas puras del heap (fase 5): sin JNI ni JVMTI, para probarlas en el host.

// Handle de clase (bit 62, ClassRegistry::tagFor) o de objeto (< 2^62).
inline bool isClassHandle(uint64_t h) { return (h >> 62) & 1; }

constexpr std::string_view kOtherClasses = "(otras)";  // fila del histograma de los objetos cuya clase no tiene id
// Firma con la que se muestra un id del histograma: la del registro o "(otras)".
std::string_view histoSig(uint32_t id, const ClassRegistry& reg);

// Acumulador del histograma. add() solo toca arreglos ya dimensionados (reset antes del recorrido): apto para el
// callback de IterateThroughHeap. Un id fuera de rango (o 0, clase sin tag) va a la fila 0, "(otras)".
struct HistoAcc {
  std::vector<uint64_t> count, bytes;
  void reset(size_t ids) { count.assign(ids ? ids : 1, 0); bytes.assign(ids ? ids : 1, 0); }
  void add(uint32_t id, uint64_t size) {
    if (count.empty()) return;
    if (id >= count.size()) id = 0;
    count[id]++;
    bytes[id] += size;
  }
  // (id, count, bytes) de las n filas con mas bytes; empate por firma (histoSig) ascendente.
  std::vector<std::tuple<uint32_t, uint64_t, uint64_t>> top(size_t n, const ClassRegistry& reg) const;
};

// Clases objetivo de HEAP_FIND por id del registro (bits). set() aloca: llamarlo antes del recorrido.
struct TargetSet {
  std::vector<uint8_t> bits;
  void set(uint32_t id) {
    if (id / 8 >= bits.size()) bits.resize(id / 8 + 1, 0);
    bits[id / 8] |= static_cast<uint8_t>(1u << (id % 8));
  }
  bool has(uint32_t id) const { return id / 8 < bits.size() && (bits[id / 8] >> (id % 8) & 1); }
  bool empty() const {
    for (uint8_t b : bits) if (b) return false;
    return true;
  }
};

// Campo tal como lo da GetClassFields + GetFieldName + GetFieldModifiers. id = jfieldID (opaco aqui).
struct FieldDecl {
  std::string name, sig;
  bool isStatic = false;
  uintptr_t id = 0;
};
struct ClassFields {
  std::vector<FieldDecl> fields;  // en el orden de GetClassFields
};
struct FieldRef {
  std::string name, sig;
  uintptr_t id = 0;
  uint32_t owner = 0;  // posicion de la clase que lo declara en la cadena (0 = la real)
};

// Campos de instancia de un objeto: de la clase real hacia arriba (chainFromReal[0] = clase real, luego superclases),
// cada clase en el orden de JVMTI; sin estaticos. Es el orden de OBJ_OPEN (el indice significa lo mismo en ambos lados).
std::vector<FieldRef> orderFields(const std::vector<ClassFields>& chainFromReal);
// Vista de estaticos: solo los estaticos declarados en esa clase, en el orden de JVMTI.
std::vector<FieldRef> orderStatics(const ClassFields& declared);
// Nombre del campo con indice `index` de FollowReferences (FIELD / STATIC_FIELD), segun la regla de la spec de JVMTI:
// todos los campos (de instancia y estaticos) desde java.lang.Object hasta la clase real, cada clase en el orden de
// GetClassFields, numerados desde `interfaceFields` (campos de todas las interfaces que implementa). Vacio si no cae.
std::string jvmtiFieldName(const std::vector<ClassFields>& chainFromReal, uint32_t interfaceFields, int32_t index);

// Tipo de HEAP_REFS: 0 campo de objeto, 1 raiz JNI global, 2 clase del sistema, 3 hilo, 4 local de pila, 5 monitor,
// 6 otra raiz.
uint8_t refKind(jvmtiHeapReferenceKind k);
// true si en esa clase de referencia hay un objeto referente (no es una raiz).
inline bool refHasReferrer(jvmtiHeapReferenceKind k) { return k < JVMTI_HEAP_REFERENCE_JNI_GLOBAL; }

}  // namespace insp
