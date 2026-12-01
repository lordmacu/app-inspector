#pragma once
#include <cstddef>
#include <cstring>
#include <string>
#include <vector>

namespace insp {

// Cache (clase exacta, nombre de campo) -> V, sin JNI para poder probarla. La "clase" es una clave opaca K (en hooks.cpp,
// una weak global ref a la clase) y la igualdad la decide quien llama (IsSameObject): dos clases homonimas de loaders
// distintos NUNCA comparten entrada, y una clase descargada simplemente deja de acertar. Acotada; lineal por nombre.
template <class K, class V>
class FieldCache {
 public:
  explicit FieldCache(size_t cap) : cap_(cap) {}

  // Primer valor cuyo nombre es `name` y cuya clave `eq(key)` acepta; nullptr si no hay.
  template <class Eq>
  const V* find(const char* name, Eq&& eq) const {
    for (const E& e : es_)
      if (std::strcmp(e.name.c_str(), name) == 0 && eq(e.key)) return &e.val;
    return nullptr;
  }

  // false si esta llena (el llamador libera la clave que no entro).
  bool insert(const char* name, const K& key, const V& val) {
    if (es_.size() >= cap_) return false;
    es_.push_back(E{name, key, val});
    return true;
  }

  size_t size() const { return es_.size(); }

 private:
  struct E {
    std::string name;
    K key;
    V val;
  };
  size_t cap_;
  std::vector<E> es_;
};

}  // namespace insp
