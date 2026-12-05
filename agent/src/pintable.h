#pragma once
#include <cstddef>
#include <cstdint>
#include <map>
#include <mutex>
#include <vector>

namespace insp {

// Tabla de handles fijados (pin): handle -> global ref (opaca aqui, para probarla en host) y generacion del cliente.
// Con hilos: la tocan el hilo de memoria (pin/unpin/clear) y el de call (call --pin).
class PinTable {
 public:
  static constexpr size_t kMax = 256;  // por app
  enum Add { ADDED, ALREADY, FULL };
  Add add(int64_t handle, void* ref, uint64_t gen) {
    std::lock_guard<std::mutex> g(mu_);
    if (m_.count(handle)) return ALREADY;
    if (m_.size() >= kMax) return FULL;
    m_[handle] = {ref, gen};
    return ADDED;
  }
  void* remove(int64_t handle) {  // la ref que hay que soltar, o nullptr si no estaba fijado
    std::lock_guard<std::mutex> g(mu_);
    auto it = m_.find(handle);
    if (it == m_.end()) return nullptr;
    void* r = it->second.ref;
    m_.erase(it);
    return r;
  }
  std::vector<void*> removeIf(bool all, uint64_t keepGen) {  // todas, o las de una generacion distinta de keepGen
    std::lock_guard<std::mutex> g(mu_);
    std::vector<void*> out;
    for (auto it = m_.begin(); it != m_.end();) {
      if (all || it->second.gen != keepGen) { out.push_back(it->second.ref); it = m_.erase(it); } else ++it;
    }
    return out;
  }
  size_t size() { std::lock_guard<std::mutex> g(mu_); return m_.size(); }

 private:
  struct E { void* ref; uint64_t gen; };
  std::mutex mu_;
  std::map<int64_t, E> m_;
};

}  // namespace insp
