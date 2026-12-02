#include <atomic>
#include <string>
#include <vector>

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

TEST_CASE("el cliente A se va y B pide: los handles de A se borran antes de atender a B") {
  MemSlot s;
  std::atomic<bool> clear{false};
  std::vector<std::string> order;
  auto onClear = [&] { order.push_back("borrar"); };
  auto run = [&](const MemCmd& c) { order.push_back("atender " + std::to_string(c.reqId)); };
  clear = true;            // A se desconecto (memRequestClear) mientras el hilo esperaba
  REQUIRE(s.tryPost(cmd(7)));  // B ya pidio
  CHECK(memServeOnce(s, clear, 100, onClear, run));
  CHECK(order == std::vector<std::string>{"borrar", "atender 7"});
  CHECK_FALSE(clear.load());
  CHECK(s.tryPost(cmd(8)));  // done(): libre otra vez
  order.clear();
  CHECK(memServeOnce(s, clear, 100, onClear, run));
  CHECK(order == std::vector<std::string>{"atender 8"});  // sin borrado pendiente
  CHECK_FALSE(memServeOnce(s, clear, 10, onClear, run));  // sin pedido: espera y vuelve
}
