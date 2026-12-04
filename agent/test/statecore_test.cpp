#include <string>
#include <vector>

#include "doctest.h"
#include "statecore.h"
#include "statewatch.h"

using namespace insp;

namespace {
std::vector<uint8_t> hex(const char* s) {
  std::vector<uint8_t> v; int hi = -1;
  for (; *s; ++s) {
    if (*s == ' ') continue;
    int d = (*s <= '9') ? *s - '0' : (*s | 0x20) - 'a' + 10;
    if (hi < 0) hi = d; else { v.push_back((uint8_t)(hi * 16 + d)); hi = -1; }
  }
  return v;
}
void p32(std::vector<uint8_t>& f, uint32_t v) { for (int i = 0; i < 4; i++) f.push_back(uint8_t(v >> (8 * i))); }
// HOOK con un valor INT: len | 08 | ts | tid | hookId | fase 1 | obj | n=1 | INT v
std::vector<uint8_t> hookWithInt(uint16_t hookId, uint64_t obj, int32_t v) {
  std::vector<uint8_t> f(4, 0);
  f.push_back(0x08);
  for (int i = 0; i < 8; i++) f.push_back(0);
  p32(f, 1);
  f.push_back(uint8_t(hookId)); f.push_back(uint8_t(hookId >> 8));
  f.push_back(1);
  for (int i = 0; i < 8; i++) f.push_back(uint8_t(obj >> (8 * i)));
  f.push_back(1);
  f.push_back(0x02); p32(f, uint32_t(v));
  uint32_t len = uint32_t(f.size() - 4);
  for (int i = 0; i < 4; i++) f[i] = uint8_t(len >> (8 * i));
  return f;
}
int32_t rd(const std::vector<uint8_t>& f, size_t at) {
  return int32_t(f[at] | f[at + 1] << 8 | f[at + 2] << 16 | uint32_t(f[at + 3]) << 24);
}
int32_t firstInt(const std::vector<uint8_t>& f) { return rd(f, 30); }  // tras n (28) y el tag (29)
int32_t lastInt(const std::vector<uint8_t>& f) { return rd(f, f.size() - 4); }
}  // namespace

TEST_CASE("hookFrameAppendInt sobre la trama dorada de HOOK") {
  auto f = hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869");
  hookFrameAppendInt(f, 7);
  CHECK(f == hex("2a000000 08 0100000000000000 02000000 0300 01 0400000000000000 02 0d 00 02000000 02000000 6869 02 07000000"));
}

TEST_CASE("hookFrameAppendString agrega STRING sin truncar") {
  auto f = hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869");
  hookFrameAppendString(f, "ab");
  CHECK(f == hex("2d000000 08 0100000000000000 02000000 0300 01 0400000000000000 02 0d 00 02000000 02000000 6869 08 00 02000000 6162"));
}

TEST_CASE("StateWatchTable: misma clave = mismo id; baja y alta reactiva el mismo id; tope") {
  StateWatchTable t(0x7000, 2); uint16_t a, b, c;
  CHECK(t.add({"La;", "x", ""}, a) == StateWatchTable::Add::Added); CHECK(a == 0x7000);
  CHECK(t.add({"La;", "x", ""}, b) == StateWatchTable::Add::Existing); CHECK(b == a);
  CHECK(t.remove(a)); CHECK_FALSE(t.remove(a));
  CHECK_FALSE(t.active(a));
  CHECK(t.add({"La;", "x", ""}, b) == StateWatchTable::Add::Reactivated); CHECK(b == a);
  CHECK(t.active(a));
  CHECK(t.key(a)->b == "x");
  t.add({"La;", "y", ""}, c); CHECK(t.add({"La;", "z", ""}, c) == StateWatchTable::Add::Full);
}

TEST_CASE("coalescer: 10 000 escrituras en 1 s -> 50 enseguida y la ultima al cerrar la ventana") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 10000; i++) { auto f = hookWithInt(0x7000, 12, i); co.offer(0x7000, 12, i * 100000ull, f, sink); }
  CHECK(out.size() == 50);
  co.flush(1000100000ull + 1, sink);
  REQUIRE(out.size() == 51);
  CHECK(firstInt(out.back()) == 10000);
  CHECK(lastInt(out.back()) == 10000 - 50 - 1);
  int64_t total = 0; for (auto& f : out) total += 1 + lastInt(f); CHECK(total == 10000);
}

TEST_CASE("coalescer: una escritura tras la ventana saca primero la pendiente vencida") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 52; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 1000 + i, f, sink); }
  CHECK(out.size() == 50);
  auto f = hookWithInt(0x7000, 1, 99); co.offer(0x7000, 1, 2000000000ull, f, sink);
  REQUIRE(out.size() == 52);
  CHECK(firstInt(out[50]) == 52); CHECK(lastInt(out[50]) == 1);  // pendiente: 2 escrituras, 1 escondida
  CHECK(firstInt(out[51]) == 99); CHECK(lastInt(out[51]) == 0);
}

TEST_CASE("coalescer: tabla llena -> offer false; clave inactiva 2 ventanas se libera en flush") {
  StateCoalescer co; StateSink sink = [](const uint8_t*, size_t) { return true; };
  for (size_t i = 0; i < kStateKeys; i++) { auto f = hookWithInt(0x7000, i, 1); CHECK(co.offer(0x7000, i, 10, f, sink)); }
  auto f = hookWithInt(0x7000, kStateKeys, 1);
  CHECK_FALSE(co.offer(0x7000, kStateKeys, 20, f, sink));
  co.flush(10 + 2 * kStateWindowNs, sink);
  f = hookWithInt(0x7000, kStateKeys, 1);
  CHECK(co.offer(0x7000, kStateKeys, 10 + 2 * kStateWindowNs, f, sink));
}

TEST_CASE("coalescer: flushWatch saca solo las pendientes de esa vigilancia") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (uint16_t w : {0x7000, 0x7001})
    for (int i = 1; i <= 52; i++) { auto f = hookWithInt(w, 1, i); co.offer(w, 1, 100 + i, f, sink); }
  CHECK(out.size() == 100);
  co.flushWatch(0x7001, sink);
  REQUIRE(out.size() == 101);
  CHECK(firstInt(out.back()) == 52);
  co.flushWatch(0x7001, sink);
  CHECK(out.size() == 101);
}

namespace { std::vector<std::vector<uint8_t>>* gOut; bool grab(const uint8_t* p, size_t n) { gOut->emplace_back(p, p + n); return true; } }
TEST_CASE("stateEmitHooks usa el destino inyectado") {
  std::vector<std::vector<uint8_t>> out; gOut = &out;
  stateSetEmitHooksForTest(grab);
  uint8_t b[2] = {1, 2};
  CHECK(stateEmitHooks(b, 2));
  stateSetEmitHooksForTest(nullptr);
  CHECK(out.size() == 1);
}

TEST_CASE("coalescer: un now que retrocede se trata como dentro de la ventana") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 50; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 1000000000ull + i, f, sink); }
  CHECK(out.size() == 50);
  auto f = hookWithInt(0x7000, 1, 51); co.offer(0x7000, 1, 500, f, sink);  // reloj leido antes, llega tarde
  CHECK(out.size() == 50);  // no abre ventana nueva
  co.flush(400, sink);       // el reloj del emisor tambien va atrasado
  CHECK(out.size() == 50);
}
