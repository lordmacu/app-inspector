#include <vector>

#include "doctest.h"
#include "memthread.h"

using namespace insp;

namespace {
// emitterReply falso: acepta `acceptData` tramas de datos y rechaza los REPLY_STATUS mientras statusRejects > 0.
struct Fake {
  int acceptData = 0;
  int statusRejects = 0;
  int statusTries = 0;
  int sleeps = 0;
  uint64_t gen = 7;
  std::vector<std::vector<uint8_t>> sent;
};
Fake gFake;
bool fakeSend(uint64_t gen, const uint8_t* f, size_t n) noexcept {
  if (gen != gFake.gen) return false;
  if (f[4] == MSG_REPLY_STATUS) {
    gFake.statusTries++;
    if (gFake.statusRejects > 0) { gFake.statusRejects--; return false; }
  } else if (gFake.acceptData-- <= 0) {
    return false;
  }
  gFake.sent.emplace_back(f, f + n);
  return true;
}
uint64_t fakeGen() noexcept { return gFake.gen; }
void fakeSleep(int) { gFake.sleeps++; }
std::vector<uint8_t> dataFrame(uint8_t b) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  beginHeapObject(w, 1, b, "La;", 0, 0, kArrayLenNone, 0, 0);
  w.end();
  return f;
}
}  // namespace

TEST_CASE("rechazo desde la N-ésima trama: ninguna trama de datos después y el cierre se reintenta") {
  gFake = Fake{};
  gFake.acceptData = 2;
  gFake.statusRejects = 3;
  MemReply r(7, 1, fakeSend, fakeGen, fakeSleep);
  CHECK(r.data(dataFrame(1)));
  CHECK(r.data(dataFrame(2)));
  CHECK_FALSE(r.data(dataFrame(3)));  // la tercera no entra
  gFake.acceptData = 100;             // ya habria lugar: igual no sale nada mas de este pedido
  CHECK_FALSE(r.data(dataFrame(4)));
  CHECK(r.failed());
  CHECK(r.status(0, 4, 0, "ok"));
  CHECK(gFake.statusTries == 4);  // 3 rechazos + el que entro
  CHECK(gFake.sleeps == 3);
  REQUIRE(gFake.sent.size() == 3);
  CHECK(gFake.sent[0][4] == MSG_HEAP_OBJECT);
  CHECK(gFake.sent[1][4] == MSG_HEAP_OBJECT);
  CHECK(gFake.sent[2][4] == MSG_REPLY_STATUS);
  CHECK(gFake.sent[2][9] == 5);  // truncado
}

TEST_CASE("el cierre deja de reintentar si cambia el cliente") {
  gFake = Fake{};
  gFake.statusRejects = 1000000;
  MemReply r(6, 1, fakeSend, fakeGen, fakeSleep);  // gen 6; el cliente actual es 7
  CHECK_FALSE(r.status(0, 0, 0, "ok"));
  CHECK(gFake.sleeps == 0);
  CHECK(gFake.sent.empty());
}

TEST_CASE("trama terminal que no entra: cierre con REPLY_STATUS 5") {
  gFake = Fake{};
  gFake.acceptData = 0;
  MemReply r(7, 9, fakeSend, fakeGen, fakeSleep);
  r.final(dataFrame(1));
  REQUIRE(gFake.sent.size() == 1);
  CHECK(gFake.sent[0][4] == MSG_REPLY_STATUS);
  CHECK(gFake.sent[0][9] == 5);
}
