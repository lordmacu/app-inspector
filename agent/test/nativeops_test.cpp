#include <sys/mman.h>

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

TEST_CASE("clipRegions: recorta a [max(from,after), to) y descarta vacias") {
  std::vector<AddrRange> rs = {{0x1000, 0x2000}, {0x3000, 0x4000}, {0x5000, 0x6000}};
  auto c = clipRegions(rs, 0x1800, 0x5800, 0);
  REQUIRE(c.size() == 3);
  CHECK(c[0].lo == 0x1800); CHECK(c[0].hi == 0x2000);
  CHECK(c[1].lo == 0x3000); CHECK(c[1].hi == 0x4000);
  CHECK(c[2].lo == 0x5000); CHECK(c[2].hi == 0x5800);
  c = clipRegions(rs, 0x1000, 0, 0x3800);  // after manda sobre from; to 0 = sin tope
  REQUIRE(c.size() == 2);
  CHECK(c[0].lo == 0x3800); CHECK(c[1].lo == 0x5000); CHECK(c[1].hi == 0x6000);
  CHECK(clipRegions(rs, 0x2000, 0x3000, 0).empty());  // hueco sin mapear
  CHECK(clipRegions(rs, 0, 0, 0).size() == 3);
}

namespace {
// hits y scannedTo del reply NATIVE_HITS (f[4]=tipo, reqId 5..8, trunc 9, scanned 10..17, count 18..19, hits, scannedTo)
struct Rep { std::set<uint64_t> addrs; bool truncated; uint64_t scannedTo; int firstPatOff = -1, firstCtxLen = -1; };
Rep runFind(MemCmd c, uint64_t maxBytes = 512ull << 20) {
  c.reqId = 1; c.gen = 1; if (!c.max) c.max = 50;
  gSent.clear();
  MemReply rep(1, 1, sendOk, curGen);
  nativeFindInto(c, rep, maxBytes);
  REQUIRE_FALSE(gSent.empty());
  const std::vector<uint8_t>& f = gSent[0];
  REQUIRE(f[4] == MSG_NATIVE_HITS);
  Rep r;
  r.truncated = f[9] != 0;
  uint16_t count = static_cast<uint16_t>(f[18] | (f[19] << 8));
  size_t p = 20;
  for (uint16_t i = 0; i < count; i++) { uint64_t a; std::memcpy(&a, &f[p], 8); r.addrs.insert(a); if (!i) { r.firstPatOff = f[p + 8]; r.firstCtxLen = f[p + 9]; } p += 10 + f[p + 9]; }
  std::memcpy(&r.scannedTo, &f[p], 8);
  return r;
}
}  // namespace

TEST_CASE("nativeFind from/to/after: rango acotado, cursor y scannedTo") {
  const size_t kLen = 3u << 20;
  void* m = mmap(nullptr, kLen, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  REQUIRE(m != MAP_FAILED);
  uint8_t* b = static_cast<uint8_t*>(m);
  std::memset(b, 0, kLen);
  const char pat[] = "ZÃá+D";
  const size_t pl = 8;
  const size_t offs[2] = {100, (2u << 20) + 100};  // uno en el 1er MiB, otro en el 3er
  for (size_t o : offs) std::memcpy(b + o, pat, pl);
  const uint64_t lo = reinterpret_cast<uintptr_t>(b);
  MemCmd c;
  c.pattern.assign(pat, pl);

  c.addrFrom = lo; c.addrTo = lo + kLen;  // todo el rango: scannedTo = to
  Rep r = runFind(c);
  CHECK(r.addrs.count(lo + offs[0]) == 1); CHECK(r.addrs.count(lo + offs[1]) == 1);
  CHECK_FALSE(r.truncated); CHECK(r.scannedTo == lo + kLen);

  c.addrTo = lo + (1u << 20);  // recorte: solo el primero
  r = runFind(c);
  CHECK(r.addrs.count(lo + offs[0]) == 1); CHECK(r.addrs.count(lo + offs[1]) == 0);
  CHECK(r.scannedTo == lo + (1u << 20));

  c.addrTo = lo + kLen;  // tope de bytes a mitad de region: 1 MiB y para
  r = runFind(c, 1u << 20);
  CHECK(r.truncated);
  CHECK(r.addrs.count(lo + offs[0]) == 1); CHECK(r.addrs.count(lo + offs[1]) == 0);
  CHECK(r.scannedTo > lo); CHECK(r.scannedTo < lo + (2u << 20) + 100);
  c.addrAfter = r.scannedTo;  // reanuda: halla el segundo y ya no el primero
  Rep r2 = runFind(c);
  CHECK(r2.addrs.count(lo + offs[0]) == 0); CHECK(r2.addrs.count(lo + offs[1]) == 1);
  CHECK_FALSE(r2.truncated); CHECK(r2.scannedTo == lo + kLen);

  // P3: reanudar con after = la direccion del hit conserva su contexto previo (patOff = 16, no 0)
  c.addrAfter = lo + offs[1];
  r = runFind(c);
  CHECK(r.addrs.count(lo + offs[1]) == 1);
  CHECK(r.firstPatOff == 16);

  MemCmd z;  // rango sin mapear: 0 hits, sin crash, scannedTo = to
  z.pattern.assign(pat, pl); z.addrFrom = 0x10000; z.addrTo = 0x20000;
  r = runFind(z);
  CHECK(r.addrs.empty()); CHECK_FALSE(r.truncated); CHECK(r.scannedTo == 0x20000);
  munmap(m, kLen);
}

TEST_CASE("nativeFind: el contexto previo no recorta una coincidencia larga (patron de 250 B)") {
  const size_t kLen = 1u << 16;
  void* m = mmap(nullptr, kLen, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  REQUIRE(m != MAP_FAILED);
  uint8_t* b = static_cast<uint8_t*>(m);
  std::memset(b, 0, kLen);
  std::string pat(250, 0);
  for (size_t i = 0; i < pat.size(); i++) pat[i] = static_cast<char>(0x91 + (i * 7) % 61);
  std::memcpy(b + 1000, pat.data(), pat.size());
  const uint64_t lo = reinterpret_cast<uintptr_t>(b);
  MemCmd c;
  c.pattern = pat; c.addrFrom = lo; c.addrTo = lo + kLen; c.addrAfter = lo + 1000;
  Rep r = runFind(c);
  REQUIRE(r.addrs.count(lo + 1000) == 1);
  CHECK(r.firstPatOff + 250 <= r.firstCtxLen);  // la coincidencia cabe entera en el contexto
  CHECK(r.firstPatOff <= 5);
  munmap(m, kLen);
}
