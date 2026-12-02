#pragma once
#include <atomic>
#include <cstdint>
#include <memory>
#include <vector>

#include <jni.h>
#include "heapcore.h"
#include "jvmti.h"

namespace insp {

// Layouts de campos de instancia por id de clase (ClassRegistry) para la copia de las capturas (fase 5). Distinta de
// FieldCache (clase + nombre, hooks.cpp): aqui va la lista completa, de la clase real hacia arriba (orderFields, el
// mismo orden que OBJ_OPEN). Inmutables una vez publicados y nunca se liberan.
struct FieldInfo { const char* name; const char* type; jfieldID id; char kind; };   // kind = primer caracter del descriptor
struct ClassLayout { uint16_t n; const FieldInfo* f; };                               // inmutable; real -> superclases (orderFields)

// Un solo bloque (ClassLayout + FieldInfo[n] + cadenas); nullptr sin memoria. A lo sumo 65535 campos.
ClassLayout* makeLayout(const std::vector<FieldRef>& fs) noexcept;
void freeLayout(ClassLayout* l) noexcept;

// 64 Ki casillas (una por id del registro), publicacion por CAS sin locks.
class LayoutCache {
 public:
  static constexpr uint32_t kSlots = ClassRegistry::kCap;
  const ClassLayout* get(uint32_t id) const noexcept {
    return id > 0 && id < kSlots ? slots_[id].load(std::memory_order_acquire) : nullptr;
  }
  // Publica `fresh` si la casilla esta vacia; si otro gano, libera `fresh` y devuelve el ganador. Id 0 o fuera de
  // rango: libera `fresh` y devuelve nullptr (sin layout).
  const ClassLayout* publish(uint32_t id, ClassLayout* fresh) noexcept;

 private:
  std::unique_ptr<std::atomic<const ClassLayout*>[]> slots_{new std::atomic<const ClassLayout*>[kSlots]()};
};

LayoutCache& layoutCache();  // el del proceso (nunca se destruye)

// Layout de la clase k (con id `classId` del registro): de la cache o calculado con GetClassFields/GetFieldName/
// GetFieldModifiers (nunca GetFieldID) y publicado. nullptr si el id no vale, JVMTI falla o falta memoria.
const ClassLayout* layoutFor(jvmtiEnv* ti, JNIEnv* jni, jclass k, uint32_t classId);

}  // namespace insp
