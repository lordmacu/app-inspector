#include "doctest.h"
#include "memthread.h"

using namespace insp;

namespace {
MemCmd cmd(uint32_t req) {
  MemCmd c;
  c.type = CMD_HEAP_HISTO;
  c.reqId = req;
  return c;
}
}  // namespace

TEST_CASE("con un trabajo en curso, tryPost devuelve false") {
  MemSlot s;
  CHECK(s.tryPost(cmd(1)));
  CHECK_FALSE(s.tryPost(cmd(2)));  // uno esperando
  MemCmd got;
  REQUIRE(s.take(got, 100));
  CHECK(got.reqId == 1);
  CHECK_FALSE(s.tryPost(cmd(3)));  // en curso
  MemCmd none;
  CHECK_FALSE(s.take(none, 10));  // nada nuevo entro
}

TEST_CASE("done() libera el casillero") {
  MemSlot s;
  REQUIRE(s.tryPost(cmd(1)));
  MemCmd got;
  REQUIRE(s.take(got, 100));
  s.done();
  CHECK(s.tryPost(cmd(4)));
  REQUIRE(s.take(got, 100));
  CHECK(got.reqId == 4);
}
