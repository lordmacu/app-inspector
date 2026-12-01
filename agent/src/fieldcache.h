#pragma once
#include <atomic>
#include <cstddef>
#include <cstring>
#include <memory>
#include <string>

namespace insp {

// Cache (clase exacta, nombre de campo) -> V, sin JNI para poder probarla. La "clase" es una clave opaca K (en hooks.cpp,
// una weak global ref a la clase) y la igualdad la decide quien llama (IsSameObject): dos clases homonimas de loaders
// distintos NUNCA comparten entrada y una clase descargada deja de acertar (sin fijarla).
//
// Lectura sin locks: las entradas son inmutables una vez publicadas (insert escribe la entrada y despues publica n con
// release; find lee n con acquire). insert lo serializa quien llama (un mutex). Acotada a Cap; los nombres tienen un tope.
template <class K, class V, size_t Cap>
class FieldCache {
 public:
  static constexpr size_t kMaxName = 48;

  // Primer valor cuyo nombre es `name` y cuya clave `eq(key)` acepta; nullptr si no hay.
  template <class Eq>
  const V* find(const char* name, Eq&& eq) const {
    size_t n = n_.load(std::memory_order_acquire);
    for (size_t i = 0; i < n; i++)
      if (std::strcmp(es_[i].name, name) == 0 && eq(es_[i].key)) return &es_[i].val;
    return nullptr;
  }

  // false si esta llena o el nombre es demasiado largo (el llamador libera la clave que no entro). Serializado por el llamador.
  bool insert(const char* name, const K& key, const V& val) {
    size_t n = n_.load(std::memory_order_relaxed);
    if (n >= Cap || std::strlen(name) >= kMaxName) return false;
    E& e = es_[n];
    std::strcpy(e.name, name);
    e.key = key;
    e.val = val;
    n_.store(n + 1, std::memory_order_release);
    return true;
  }

  size_t size() const { return n_.load(std::memory_order_acquire); }

 private:
  struct E {
    char name[kMaxName];
    K key;
    V val;
  };
  std::unique_ptr<E[]> storage_{new E[Cap]};
  E* es_ = storage_.get();
  std::atomic<size_t> n_{0};
};

}  // namespace insp
