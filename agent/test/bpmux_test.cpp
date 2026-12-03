#include <atomic>
#include <thread>
#include <vector>

#include "bpmux.h"
#include "doctest.h"

using namespace insp;

namespace {
int gSets, gClears;
bool fakeSet(jmethodID, jlocation) { gSets++; return true; }
void fakeClear(jmethodID, jlocation) { gClears++; }
bool failSet(jmethodID, jlocation) { return false; }
jmethodID M(uintptr_t v) { return reinterpret_cast<jmethodID>(v); }
}  // namespace

TEST_CASE("primer oyente pone el breakpoint y el último lo quita") {
  gSets = gClears = 0;
  BpMux mux(fakeSet, fakeClear);
  REQUIRE(mux.add(M(0x1000), 0, {BpKind::Hook, 3}));
  REQUIRE(mux.add(M(0x1000), 0, {BpKind::Rule, 1}));
  REQUIRE(mux.add(M(0x1000), 7, {BpKind::Rule, 1}));  // otra location: su propio breakpoint
  CHECK(gSets == 2);
  mux.remove(M(0x1000), 0, {BpKind::Rule, 1});
  CHECK(gClears == 0);  // el gancho sigue
  mux.remove(M(0x1000), 0, {BpKind::Rule, 9});  // no esta: nada
  CHECK(gClears == 0);
  mux.remove(M(0x1000), 0, {BpKind::Hook, 3});
  CHECK(gClears == 1);
  BpListener out[4];
  CHECK(mux.listeners(M(0x1000), 0, out, 4) == 0);
  CHECK(mux.listeners(M(0x2000), 0, out, 4) == 0);
  REQUIRE(mux.add(M(0x1000), 0, {BpKind::Break, 2}));  // vuelve a ponerlo
  CHECK(gSets == 3);
  BpMux bad(failSet, fakeClear);
  CHECK_FALSE(bad.add(M(0x1000), 0, {BpKind::Rule, 1}));
  CHECK(bad.listeners(M(0x1000), 0, out, 4) == 0);
}

TEST_CASE("listeners en orden Hook, Rule, Break") {
  gSets = gClears = 0;
  BpMux mux(fakeSet, fakeClear);
  REQUIRE(mux.add(M(0x40), 0, {BpKind::Break, 1}));
  REQUIRE(mux.add(M(0x40), 0, {BpKind::Rule, 5}));
  REQUIRE(mux.add(M(0x40), 0, {BpKind::Rule, 2}));
  REQUIRE(mux.add(M(0x40), 0, {BpKind::Hook, 9}));
  BpListener out[8];
  REQUIRE(mux.listeners(M(0x40), 0, out, 8) == 4);
  CHECK(out[0].kind == BpKind::Hook);
  CHECK((out[1].kind == BpKind::Rule && out[1].id == 2));
  CHECK((out[2].kind == BpKind::Rule && out[2].id == 5));
  CHECK(out[3].kind == BpKind::Break);
  CHECK(mux.listeners(M(0x40), 0, out, 2) == 2);  // tope del llamador
  // sitio lleno
  for (uint32_t id = 6; mux.listeners(M(0x40), 0, out, 8) < BpMux::kPerSite; id++) REQUIRE(mux.add(M(0x40), 0, {BpKind::Rule, id}));
  CHECK_FALSE(mux.add(M(0x40), 0, {BpKind::Rule, 99}));
  CHECK_FALSE(mux.add(M(0x41), 0, {BpKind::Rule, 0x1000000}));  // id de mas de 24 bits
  CHECK(gSets == 1);
}

TEST_CASE("altas desde 1 hilo y lecturas desde 8 hilos: nunca un oyente a medias") {
  gSets = gClears = 0;
  BpMux mux(fakeSet, fakeClear);
  REQUIRE(mux.add(M(0x80), 0, {BpKind::Hook, 0xABCD}));
  std::atomic<bool> stop{false};
  std::atomic<int> bad{0};
  std::vector<std::thread> readers;
  for (int t = 0; t < 8; t++) {
    readers.emplace_back([&] {
      BpListener out[BpMux::kPerSite];
      while (!stop.load()) {
        size_t n = mux.listeners(M(0x80), 0, out, BpMux::kPerSite);
        if (n < 1 || n > 3 || out[0].kind != BpKind::Hook || out[0].id != 0xABCD) bad++;
        for (size_t i = 1; i < n; i++)  // reglas: id = 1000 + i y nunca un valor a medias
          if (out[i].kind != BpKind::Rule || out[i].id < 1000 || out[i].id > 1001 || (i == 2 && out[1].id >= out[2].id)) bad++;
      }
    });
  }
  for (int i = 0; i < 20000; i++) {
    REQUIRE(mux.add(M(0x80), 0, {BpKind::Rule, 1001}));
    REQUIRE(mux.add(M(0x80), 0, {BpKind::Rule, 1000}));
    mux.remove(M(0x80), 0, {BpKind::Rule, 1001});
    mux.remove(M(0x80), 0, {BpKind::Rule, 1000});
  }
  stop = true;
  for (auto& t : readers) t.join();
  CHECK(bad.load() == 0);
  CHECK(gSets == 1);
  CHECK(gClears == 0);
}

TEST_CASE("dos dueños en la misma location: quitar uno no quita el breakpoint real (STOP vs regla / bpmux Main)") {
  gSets = gClears = 0;
  BpMux mux(fakeSet, fakeClear);
  REQUIRE(mux.add(M(0x2000), 0, {BpKind::Hook, 5}));   // gancho async (categoria)
  REQUIRE(mux.add(M(0x2000), 0, {BpKind::Rule, 2}));   // regla del usuario en el mismo metodo
  REQUIRE(mux.add(M(0x2000), 0, {BpKind::Main, 0}));   // CALL --on-main
  CHECK(gSets == 1);
  mux.remove(M(0x2000), 0, {BpKind::Hook, 5});         // STOP de la captura
  mux.remove(M(0x2000), 0, {BpKind::Main, 0});         // fin de la llamada
  CHECK(gClears == 0);
  BpListener out[BpMux::kPerSite];
  REQUIRE(mux.listeners(M(0x2000), 0, out, BpMux::kPerSite) == 1);
  CHECK(out[0].kind == BpKind::Rule);
  mux.remove(M(0x2000), 0, {BpKind::Rule, 2});
  CHECK(gClears == 1);
  REQUIRE(mux.add(M(0x2000), 0, {BpKind::Hook, 5}));   // re-encender: vuelve a ponerlo
  CHECK(gSets == 2);
}
