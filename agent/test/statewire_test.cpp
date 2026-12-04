#include <string>
#include <vector>

#include "doctest.h"
#include "statewire.h"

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
bool parseWatch(const char* payload, StateCmd& c) {
  auto p = hex(payload);
  return parseStateCmd(CMD_STATE_WATCH, p.data(), p.size(), c);
}
}  // namespace

TEST_CASE("STATE_WATCH campo: trama dorada") {  // = protocol.md
  auto f = hex("17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 1); CHECK(c.kind == STATE_KIND_FIELD); CHECK(c.known);
  CHECK(c.cls == "La;"); CHECK(c.field == "x"); CHECK(c.sig.empty()); CHECK(c.flags == STATE_FLAG_INITIAL);
}

TEST_CASE("STATE_WATCH mal formado: reqId 0, clase sin L..;, campo vacio o con '|', flags 2, bytes de sobra") {
  StateCmd c;
  CHECK_FALSE(parseWatch("00000000 00 03000000 4c613b 01000000 78 00000000 01", c));  // reqId 0
  CHECK_FALSE(parseWatch("01000000 00 01000000 61 01000000 78 00000000 01", c));      // clase "a"
  CHECK_FALSE(parseWatch("01000000 00 03000000 4c613b 00000000 00000000 01", c));      // campo vacio
  CHECK_FALSE(parseWatch("01000000 00 03000000 4c613b 01000000 7c 00000000 01", c));   // campo "|"
  CHECK_FALSE(parseWatch("01000000 00 03000000 4c613b 01000000 78 00000000 02", c));   // flags 2
  CHECK_FALSE(parseWatch("01000000 00 03000000 4c613b 01000000 78 00000000 01 00", c));  // bytes de sobra
  CHECK_FALSE(parseWatch("01000000 00 03000000 4c613b 01000000 78 00000000", c));      // cortada
}

TEST_CASE("STATE_WATCH tipo desconocido: se acepta sin leer el resto (known=false)") {
  auto p = hex("01000000 09 deadbeef"); StateCmd c;
  REQUIRE(parseStateCmd(CMD_STATE_WATCH, p.data(), p.size(), c)); CHECK_FALSE(c.known);
  CHECK(c.reqId == 1);
}

TEST_CASE("STATE_WATCH hw: trama dorada") {
  auto f = hex("21000000 9f 01000000 01 07000000 6c6962782e736f 1000000000000000 04000000 00000000");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 1); CHECK(c.kind == STATE_KIND_NATIVE_HW); CHECK(c.known);
  CHECK(c.module == "libx.so"); CHECK(c.value == 0x10); CHECK(c.len == 4); CHECK(c.periodMs == 0);
}

TEST_CASE("STATE_WATCH sondeo: trama dorada") {
  auto f = hex("1a000000 9f 02000000 02 00000000 00100000f7ffffff 40000000 64000000");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.kind == STATE_KIND_NATIVE_POLL); CHECK(c.module.empty()); CHECK(c.value == 0xfffffff700001000ull); CHECK(c.len == 64); CHECK(c.periodMs == 100);
}

TEST_CASE("STATE_WATCH sondeo: largo 4096 y 20 ms valen; 4097, 19 ms, hw de 3 bytes y hw con periodo no") {
  StateCmd c;
  CHECK(parseWatch("01000000 02 00000000 0000000000000000 00100000 14000000", c));  // 4096, 20
  CHECK(parseWatch("01000000 02 00000000 0000000000000000 01000000 60ea0000", c));  // 1, 60000
  CHECK_FALSE(parseWatch("01000000 02 00000000 0000000000000000 01100000 14000000", c));  // 4097
  CHECK_FALSE(parseWatch("01000000 02 00000000 0000000000000000 00100000 13000000", c));  // 19 ms
  CHECK_FALSE(parseWatch("01000000 02 00000000 0000000000000000 00100000 61ea0000", c));  // 60001
  CHECK_FALSE(parseWatch("01000000 02 00000000 0000000000000000 00000000 64000000", c));  // largo 0
  CHECK_FALSE(parseWatch("01000000 01 00000000 0000000000000000 03000000 00000000", c));  // hw 3 bytes
  CHECK_FALSE(parseWatch("01000000 01 00000000 0000000000000000 04000000 64000000", c));  // hw con periodo
  CHECK(parseWatch("01000000 01 00000000 0000000000000000 08000000 00000000", c));
  CHECK_FALSE(parseWatch("01000000 01 00000000 0000000000000000 08000000 00000000 00", c));  // sobra
}

TEST_CASE("STATE_UNWATCH: trama dorada") {
  auto f = hex("07000000 a0 02000000 0070"); StateCmd c;
  REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 2); CHECK(c.watchId == 0x7000);
  CHECK_FALSE(parseStateCmd(CMD_STATE_UNWATCH, f.data() + 5, f.size() - 6, c));
}

TEST_CASE("STATE_FRAMEWORKS: trama dorada") {
  auto f = hex("06000000 a1 03000000 01"); StateCmd c;
  REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 3); CHECK(c.on == 1);
  auto off = hex("03000000 00");
  REQUIRE(parseStateCmd(CMD_STATE_FRAMEWORKS, off.data(), off.size(), c)); CHECK(c.on == 0);
  auto two = hex("03000000 02");
  CHECK_FALSE(parseStateCmd(CMD_STATE_FRAMEWORKS, two.data(), two.size(), c));       // on 2
  CHECK_FALSE(parseStateCmd(CMD_STATE_FRAMEWORKS, f.data() + 5, f.size() - 6, c));  // cortada
  auto extra = hex("03000000 01 00");
  CHECK_FALSE(parseStateCmd(CMD_STATE_FRAMEWORKS, extra.data(), extra.size(), c));  // bytes de sobra
}

TEST_CASE("linea watch del cfg") {
  StateCmd c;
  REQUIRE(parseWatchLine("Lcom/x/Y;|token||", c));
  CHECK(c.cls == "Lcom/x/Y;"); CHECK(c.field == "token"); CHECK(c.sig.empty()); CHECK(c.flags == 0); CHECK(c.known);
  REQUIRE(parseWatchLine("Lcom/x/Y;|*||", c)); CHECK(c.field == "*");
  REQUIRE(parseWatchLine("Lx;|a|I|", c)); CHECK(c.sig == "I");
  CHECK_FALSE(parseWatchLine("com.x.Y|t||", c)); CHECK_FALSE(parseWatchLine("Lx;|t|", c));
  CHECK_FALSE(parseWatchLine("Lx;|t||i", c));  // no hay 4.a columna
  CHECK_FALSE(parseWatchLine("Lx;||I|", c));
}
