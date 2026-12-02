#pragma once
#include <atomic>
#include <cstdint>
#include <memory>
#include <string>

#include <jni.h>

namespace insp {

// Registro id -> firma de clase (fase 5, spec §8b.1 punto 2), compartido por el heap y las asignaciones. Solo agrega,
// sin locks: el id se reserva con CAS y la firma se publica con release (sig() devuelve nullptr hasta entonces). Las
// firmas nunca se liberan. Ids desde 1 (0 = sin id / lleno). La clase se etiqueta con tagFor(id): bit 62, asi un tag de
// clase nunca choca con un handle de objeto (< 2^62).
class ClassRegistry {
 public:
  static constexpr uint32_t kCap = 64 * 1024;
  static constexpr jlong kClassBit = jlong{1} << 62;

  uint32_t idForTag(jlong tag) const {
    if (!(tag & kClassBit) || tag < 0) return 0;
    uint64_t id = static_cast<uint64_t>(tag & ~kClassBit);
    return id > 0 && id < kCap ? static_cast<uint32_t>(id) : 0;
  }
  jlong tagFor(uint32_t id) const { return kClassBit | static_cast<jlong>(id); }
  uint32_t add(std::string sig);              // 0 si esta lleno o sin memoria
  const std::string* sig(uint32_t id) const;  // nullptr si el id no existe (o aun no se publico)
  uint32_t size() const { return next_.load(std::memory_order_acquire); }  // ids reservados + 1

 private:
  std::unique_ptr<std::atomic<const std::string*>[]> slots_{new std::atomic<const std::string*>[kCap]()};
  std::atomic<uint32_t> next_{1};
};

ClassRegistry& classRegistry();  // el del proceso

}  // namespace insp
