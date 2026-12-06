#pragma once
// Pila Java en el disparo de una captura (copia "stack"): texto puro, sin JVMTI (lo prueba el doctest).
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace insp {

constexpr int kStackFrames = 16;          // marcos por disparo (desde el 1: sin el propio metodo)
constexpr size_t kFrameCacheCap = 4096;   // entradas de la cache de textos de marco

// Copias que caben antes de "stack": deja un hueco libre para ella aunque el metodo tenga muchos argumentos.
constexpr size_t copyLimit(size_t maxCopies, bool noStack) { return noStack ? maxCopies : maxCopies - 1; }

constexpr size_t kStackMaxBytes = 4096;     // tope del texto de la pila (16 marcos ~ 100 B)
constexpr uint32_t kStackHeaderMargin = 128;  // cabecera de la copia + valor: se descuenta de `bytes`
const std::string kStackMarker = "...";      // ultima linea si se cortaron marcos (por bytes o por tiempo)

// Presupuesto en bytes del texto de la pila: el MISMO para admitir el disparo y para serializar.
size_t stackBudget(uint32_t bytes);

// Une solo marcos enteros que quepan en `budget`; `truncated` entra (ya se corto antes, p. ej. por tiempo) y sale
// true si falto algun marco. Si se corto, agrega la linea "..." cuando cabe.
std::string fitFrames(const std::vector<std::string>& frames, size_t budget, bool& truncated);

// "Lclase;|metodo|firma|linea" (linea -1 = sin tabla o ilegible).
std::string frameText(const std::string& cls, const std::string& m, const std::string& sig, int line);

// Un marco por linea, sin salto final.
std::string joinFrames(const std::vector<std::string>& frames);

// jmethodID -> "Lclase;|metodo|firma", acotada: al llenarse se vacia (no crece). Mutex interno.
class FrameCache {
 public:
  explicit FrameCache(size_t cap) : cap_(cap) {}
  template <class F>
  std::string get(uintptr_t key, F&& make) {
    {
      std::lock_guard<std::mutex> g(mu_);
      auto it = map_.find(key);
      if (it != map_.end()) return it->second;
    }
    std::string v = make();  // fuera del mutex: llama a JVMTI
    std::lock_guard<std::mutex> g(mu_);
    if (map_.size() >= cap_) map_.clear();
    map_[key] = v;
    return v;
  }
  size_t size() const {
    std::lock_guard<std::mutex> g(mu_);
    return map_.size();
  }

 private:
  size_t cap_;
  mutable std::mutex mu_;
  std::unordered_map<uintptr_t, std::string> map_;
};

}  // namespace insp
