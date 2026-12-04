#include <cstring>
#include <set>
#include <vector>

#include "doctest.h"
#include "memthread.h"
#include "nativemem.h"
#include "nativeops.h"

using namespace insp;

namespace {
std::vector<std::vector<uint8_t>> gSent;
bool sendOk(uint64_t, const uint8_t* f, size_t n) noexcept { gSent.emplace_back(f, f + n); return true; }
uint64_t curGen() noexcept { return 1; }
}  // namespace

TEST_CASE("nativeFind halla el patron en memoria conocida y no reporta el bufer de escaneo ni la copia del patron") {
  // Patron poco probable en el resto del proceso; la unica copia viva "natural" es `known`.
  std::vector<char> known(40);
  for (size_t i = 0; i < known.size(); i++) known[i] = static_cast<char>(0x91 + (i * 7) % 61);
  MemCmd c;
  c.reqId = 1;
  c.gen = 1;
  c.max = 50;
  c.pattern.assign(known.begin(), known.end());
  gSent.clear();
  MemReply rep(1, 1, sendOk, curGen);
  nativeFindInto(c, rep);

  REQUIRE_FALSE(gSent.empty());
  const std::vector<uint8_t>& f = gSent[0];
  REQUIRE(f[4] == MSG_NATIVE_HITS);
  uint16_t count = static_cast<uint16_t>(f[18] | (f[19] << 8));
  std::set<uint64_t> addrs;
  size_t p = 20;
  for (uint16_t i = 0; i < count; i++) {
    uint64_t a;
    std::memcpy(&a, &f[p], 8);
    addrs.insert(a);
    p += 8 + 1 + 1 + f[p + 9];
  }
  CHECK(addrs.count(reinterpret_cast<uintptr_t>(known.data())) == 1);
  CHECK(addrs.count(reinterpret_cast<uintptr_t>(c.pattern.data())) == 0);  // la copia del patron
}

TEST_CASE("nativeFind rechaza patron vacio") {
  MemCmd c;
  c.reqId = 1;
  gSent.clear();
  MemReply rep(1, 1, sendOk, curGen);
  nativeFindInto(c, rep);
  REQUIRE(gSent.size() == 1);
  CHECK(gSent[0][4] == MSG_REPLY_STATUS);
  CHECK(gSent[0][9] == 6);
}

TEST_CASE("isScanSelfHit: copia del patron y bufer de escaneo se descartan, lo demas no") {
  char pat[4], buf[16], other[4];
  auto A = [](const void* p) { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(p)); };
  CHECK(isScanSelfHit(A(pat), pat, buf, sizeof buf));
  CHECK(isScanSelfHit(A(buf), pat, buf, sizeof buf));
  CHECK(isScanSelfHit(A(buf + 15), pat, buf, sizeof buf));
  CHECK_FALSE(isScanSelfHit(A(buf + 16), pat, buf, sizeof buf));  // justo despues del bufer
  CHECK_FALSE(isScanSelfHit(A(other), pat, buf, sizeof buf));
}
