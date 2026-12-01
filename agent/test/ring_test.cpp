#include "doctest.h"
#include "emitter.h"
#include "ring.h"

TEST_CASE("ring todo o nada") {
  insp::Ring r(64);
  std::vector<uint8_t> a(40, 1), b(40, 2);
  CHECK(r.push(a.data(), a.size()));
  CHECK_FALSE(r.push(b.data(), b.size()));
  CHECK(r.dropped() == 1);
  std::vector<uint8_t> out;
  CHECK(r.drainTo(out) == 40);
  CHECK(out == a);
  CHECK(r.push(b.data(), b.size()));  // tras drenar hay espacio (con wrap)
  out.clear(); r.drainTo(out);
  CHECK(out == b);
}
TEST_CASE("ring de capacidad 0 rechaza sin dividir por cero") {
  insp::Ring r(0);
  uint8_t x = 1;
  CHECK_FALSE(r.push(&x, 1));
  CHECK(r.dropped() == 1);
  std::vector<uint8_t> out;
  CHECK(r.drainTo(out) == 0);
  CHECK(out.empty());
}
TEST_CASE("ring con bufer mmap: wrap y capacidad real de 128 KiB") {
  insp::Ring r(insp::kRingBytes);
  CHECK(r.ok());
  std::vector<uint8_t> a(100 * 1024, 7), b(60 * 1024, 9);
  CHECK(r.push(a.data(), a.size()));
  CHECK_FALSE(r.push(b.data(), b.size()));  // no cabe: todo o nada
  std::vector<uint8_t> out;
  CHECK(r.drainTo(out) == a.size());
  CHECK(r.push(b.data(), b.size()));  // da la vuelta
  out.clear(); r.drainTo(out);
  CHECK(out == b);
  std::vector<uint8_t> huge(insp::kRingBytes + 1, 1);
  CHECK_FALSE(r.push(huge.data(), huge.size()));
}
TEST_CASE("ring mmap: releaseMemory vacia y el ring sigue usable (capacidad no multiplo de pagina)") {
  insp::Ring r(5000);
  REQUIRE(r.ok());
  std::vector<uint8_t> a(4000, 3);
  CHECK(r.push(a.data(), a.size()));
  r.releaseMemory();
  CHECK(r.used() == 0);
  std::vector<uint8_t> b(4500, 5), out;
  CHECK(r.push(b.data(), b.size()));
  CHECK(r.drainTo(out) == b.size());
  CHECK(out == b);
}
