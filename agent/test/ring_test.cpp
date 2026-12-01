#include "doctest.h"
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
