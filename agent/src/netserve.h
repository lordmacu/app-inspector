#pragma once
#include <cstddef>
#include <cstdint>
#include <utility>
#include <vector>

namespace insp {

// Respuesta preparada de una conexion, servida en trozos a los read([BII)I de la app (fase 7, Task 5). Puro.
class ServedResponse {
 public:
  explicit ServedResponse(std::vector<uint8_t> bytes) : b_(std::move(bytes)) {}
  // Copia hasta `len` bytes en dst y devuelve n > 0; con len <= 0 devuelve 0 sin avanzar. Agotada (o vacia): -1 para siempre.
  int next(uint8_t* dst, int len);
  bool done() const { return pos_ >= b_.size(); }
  size_t size() const { return b_.size(); }

 private:
  std::vector<uint8_t> b_;
  size_t pos_ = 0;
};

}  // namespace insp
