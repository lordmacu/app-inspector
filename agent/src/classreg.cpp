#include "classreg.h"

#include <new>

namespace insp {

uint32_t ClassRegistry::add(std::string sig) {
  auto* s = new (std::nothrow) std::string;
  if (!s) return 0;
  try { *s = std::move(sig); } catch (...) { delete s; return 0; }
  uint32_t id = next_.load(std::memory_order_relaxed);
  do {
    if (id >= kCap) { delete s; return 0; }
  } while (!next_.compare_exchange_weak(id, id + 1, std::memory_order_acq_rel));
  slots_[id].store(s, std::memory_order_release);
  return id;
}

const std::string* ClassRegistry::sig(uint32_t id) const {
  return id > 0 && id < kCap ? slots_[id].load(std::memory_order_acquire) : nullptr;
}

ClassRegistry& classRegistry() {
  static ClassRegistry* r = new ClassRegistry;  // nunca se destruye: lo leen callbacks hasta el final del proceso
  return *r;
}

}  // namespace insp
