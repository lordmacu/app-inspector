#include <sys/mman.h>

#include <cstring>
#include <vector>

#include "dexdump.h"
#include "doctest.h"
#include "memthread.h"

using namespace insp;

namespace {
std::vector<std::vector<uint8_t>> gSent;
bool sendOk(uint64_t, const uint8_t* f, size_t n) noexcept { gSent.emplace_back(f, f + n); return true; }
uint64_t curGen() noexcept { return 1; }

void put32(uint8_t* p, uint32_t v) { std::memcpy(p, &v, 4); }
uint32_t adler(const uint8_t* p, size_t n) {
  uint32_t a = 1, b = 0;
  for (size_t i = 0; i < n; i++) { a = (a + p[i]) % 65521; b = (b + a) % 65521; }
  return b << 16 | a;
}
// dex sintetico minimo valido de `size` bytes (cabecera de 0x70 y relleno)
std::vector<uint8_t> makeDex(uint32_t size, const char* magic = "dex\n035", bool goodSum = true) {
  std::vector<uint8_t> d(size, 0x5A);
  std::memset(d.data(), 0, 0x88);
  std::memcpy(d.data(), magic, 7);
  const uint32_t hdr = std::memcmp(magic, "cdex", 4) == 0 ? 0x88 : std::memcmp(magic, "dex\n041", 7) == 0 ? 0x78 : 0x70;  // por formato
  put32(&d[32], size); put32(&d[36], hdr); put32(&d[40], 0x12345678);
  if (hdr == 0x78) { put32(&d[0x70], size); put32(&d[0x74], 0); }  // 041: container_size, header_offset
  put32(&d[52], size - 8); put32(&d[60], 0x70); put32(&d[100], 0x80);  // map_off, string_ids_off, class_defs_off
  put32(&d[8], adler(d.data() + 12, size - 12) + (goodSum ? 0 : 1));
  return d;
}
struct Hit { uint64_t addr; uint32_t size; uint8_t ver, flags; std::string region; };
struct Res { std::vector<Hit> hits; bool truncated; uint64_t nextFrom; };
// reqId 5..8, trunc 9, scanned 10..17, nextFrom 18..25, n 26..27, hits
Res run(MemCmd c, uint64_t maxBytes = 512ull << 20) {
  c.reqId = 1; c.gen = 1; if (!c.max) c.max = 64;
  gSent.clear();
  MemReply rep(1, 1, sendOk, curGen);
  dexScanInto(c, rep, maxBytes);
  REQUIRE_FALSE(gSent.empty());
  const std::vector<uint8_t>& f = gSent[0];
  REQUIRE(f[4] == MSG_DEX_HITS);
  Res r;
  r.truncated = f[9] != 0;
  std::memcpy(&r.nextFrom, &f[18], 8);
  uint16_t n = static_cast<uint16_t>(f[26] | f[27] << 8);
  size_t p = 28;
  for (uint16_t i = 0; i < n; i++) {
    Hit h; uint32_t sl;
    std::memcpy(&h.addr, &f[p], 8); std::memcpy(&h.size, &f[p + 8], 4); h.ver = f[p + 12]; h.flags = f[p + 13];
    std::memcpy(&sl, &f[p + 14], 4);
    h.region.assign(reinterpret_cast<const char*>(&f[p + 18]), sl);
    p += 18 + sl;
    r.hits.push_back(h);
  }
  return r;
}
struct Map {
  size_t len; uint8_t* b;
  explicit Map(size_t l) : len(l), b(static_cast<uint8_t*>(mmap(nullptr, l, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0))) { REQUIRE(b != MAP_FAILED); std::memset(b, 0, l); }
  ~Map() { munmap(b, len); }
  uint64_t lo() const { return reinterpret_cast<uintptr_t>(b); }
};
MemCmd range(const Map& m) { MemCmd c; c.addrFrom = m.lo(); c.addrTo = m.lo() + m.len; return c; }
}  // namespace

TEST_CASE("dexScan: 2 dex + ruido, salta por file_size, version y checksum") {
  Map m(1u << 20);
  auto d1 = makeDex(5000), d2 = makeDex(70000, "dex\n039", false);
  std::memcpy(m.b + 4096, d1.data(), d1.size());
  std::memcpy(m.b + 100000, d2.data(), d2.size());
  std::memcpy(m.b + 200000, "dex\n035\0 solo un string", 24);  // magic falso: sin cabecera
  std::memcpy(m.b + 4096 + 1000, "dex\n035", 8);               // magic dentro del dex 1: se salta por file_size
  put32(m.b + 4096 + 8, adler(m.b + 4096 + 12, 5000 - 12));    // el checksum incluye ese cambio
  Res r = run(range(m));
  REQUIRE(r.hits.size() == 2);
  CHECK(r.hits[0].addr == m.lo() + 4096); CHECK(r.hits[0].size == 5000); CHECK(r.hits[0].ver == 35);
  CHECK((r.hits[0].flags & 1) == 1);
  CHECK(r.hits[1].addr == m.lo() + 100000); CHECK(r.hits[1].size == 70000); CHECK(r.hits[1].ver == 39);
  CHECK((r.hits[1].flags & 1) == 0);  // checksum roto: se informa, no se descarta
  CHECK_FALSE(r.truncated); CHECK(r.nextFrom == m.lo() + m.len);
}

TEST_CASE("dexScan: endian malo, dex truncado por el final del mapa y tope max") {
  Map m(1u << 20);
  auto good = makeDex(3000), endian = makeDex(3000);
  put32(&endian[40], 0x78563412);
  std::memcpy(m.b + 0, good.data(), 3000);
  std::memcpy(m.b + 8192, good.data(), 3000);
  std::memcpy(m.b + 16384, endian.data(), 3000);
  std::memcpy(m.b + (1u << 20) - 1000, good.data(), 1000);  // file_size pasa del final del mapa
  Res r = run(range(m));
  REQUIRE(r.hits.size() == 2);
  MemCmd c = range(m); c.max = 1;
  r = run(c);
  REQUIRE(r.hits.size() == 1); CHECK(r.truncated); CHECK(r.nextFrom == m.lo() + 8192);  // reanuda en el que no entro
}

TEST_CASE("dexScan: regiones contiguas valen, hueco no mapeado se descarta, cdex ver 0") {
  const size_t pg = 4096;
  Map m(8 * pg);
  auto d = makeDex(2 * pg);
  std::memcpy(m.b + 3 * pg - 100, d.data(), d.size());  // cruza paginas contiguas: vale
  auto d2 = makeDex(2 * pg);
  std::memcpy(m.b + 6 * pg, d2.data(), d2.size());
  auto d3 = makeDex(pg);
  std::memcpy(m.b + 5 * pg - 64, d3.data(), 64);  // su file_size llega al hueco de la pagina 5
  auto cd = makeDex(2000, "cdex001");
  std::memcpy(m.b, cd.data(), cd.size());
  REQUIRE(munmap(m.b + 5 * pg, pg) == 0);
  MemCmd c; c.addrFrom = m.lo(); c.addrTo = m.lo() + 8 * pg;
  Res r = run(c);
  bool sawD = false, sawD2 = false, sawD3 = false, sawCd = false;
  for (const Hit& h : r.hits) {
    if (h.addr == m.lo() + 3 * pg - 100) sawD = true;
    if (h.addr == m.lo() + 6 * pg) sawD2 = true;
    if (h.addr == m.lo() + 5 * pg - 64) sawD3 = true;
    if (h.addr == m.lo()) { sawCd = true; CHECK(h.ver == 0); }
  }
  CHECK(sawD); CHECK(sawD2); CHECK_FALSE(sawD3); CHECK(sawCd);
}

TEST_CASE("parseReadableMaps / isDiskDuplicate") {
  std::string maps =
    "12c00000-12c40000 rw-p 00000000 00:00 0                                  [anon:dalvik-DEX data]\n"
    "70000000-70001000 r--p 00000000 fd:01 123   /system/framework/boot.oat\n"
    "71000000-71002000 ---p 00000000 00:00 0\n"
    "72000000-72003000 r-xp 00001000 fd:01 9   /data/app/x/base.apk\n"
    "73000000-73003000 rw-p 00000000 00:00 0\n";
  auto r = parseReadableMaps(maps);
  REQUIRE(r.size() == 4);
  CHECK(r[0].path == "[anon:dalvik-DEX data]"); CHECK(r[0].lo == 0x12c00000);
  CHECK(r[1].path == "/system/framework/boot.oat");
  CHECK(r[3].path == "");
  CHECK(isDiskDuplicate("/system/framework/boot.oat"));
  CHECK(isDiskDuplicate("/data/app/x/base.apk"));
  CHECK_FALSE(isDiskDuplicate("/data/app/x/base.apk (deleted)"));  // ya no esta en el disco: se conserva
  CHECK_FALSE(isDiskDuplicate("[anon:dalvik-DEX data]"));
  CHECK_FALSE(isDiskDuplicate("/data/data/pkg/files/x.bin"));
  CHECK(isDiskDuplicate("/apex/com.android.art/javalib/core.vdex"));
}

TEST_CASE("dexScan: cabecera por formato (041 = 0x78, cdex = 0x88) y rechazo de un header_size ajeno") {
  Map m(1u << 16);
  auto d41 = makeDex(3000, "dex\n041"), bad = makeDex(3000);
  put32(&bad[36], 0x78);  // dex 035 con header de 041: no es valido
  std::memcpy(m.b + 0, d41.data(), 3000);
  std::memcpy(m.b + 8192, bad.data(), 3000);
  Res r = run(range(m));
  REQUIRE(r.hits.size() == 1);
  CHECK(r.hits[0].addr == m.lo()); CHECK(r.hits[0].ver == 41);
}

TEST_CASE("dexScan: un dex que empieza en los ultimos 4 bytes de un mapping y sigue en el contiguo se halla") {
  const size_t pg = 4096;
  Map m(2 * pg);
  auto d = makeDex(1000);
  std::memcpy(m.b + pg - 4, d.data(), d.size());
  REQUIRE(mprotect(m.b, pg, PROT_READ) == 0);  // otro mapping en maps (r--p vs rw-p)
  Res r = run(range(m));
  REQUIRE(r.hits.size() == 1);
  CHECK(r.hits[0].addr == m.lo() + pg - 4); CHECK((r.hits[0].flags & 1) == 1);
}

TEST_CASE("dexScan: contenedor multi-DEX 041 se informa y baja entero (offsets mas alla del file_size del 1er header)") {
  Map m(1u << 16);
  const char* mg = "dex\n041";
  auto d1 = makeDex(2000, mg), d2 = makeDex(4000, mg);
  put32(&d1[0x70], 6000); put32(&d1[52], 5000);                 // container_size 6000; map_off dentro del contenedor, fuera del file_size
  put32(&d1[8], adler(d1.data() + 12, 2000 - 12));
  put32(&d2[0x70], 6000); put32(&d2[0x74], 2000);               // 2.o header: header_offset 2000
  std::memcpy(m.b + 4096, d1.data(), 2000);
  std::memcpy(m.b + 4096 + 2000, d2.data(), 4000);
  Res r = run(range(m));
  REQUIRE(r.hits.size() == 1);
  CHECK(r.hits[0].addr == m.lo() + 4096); CHECK(r.hits[0].size == 6000); CHECK(r.hits[0].ver == 41); CHECK((r.hits[0].flags & 1) == 1);
}
