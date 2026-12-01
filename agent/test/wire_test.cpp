#include "doctest.h"
#include "wire.h"
#include <string>

static std::vector<uint8_t> hex(const char* s) {
  std::vector<uint8_t> v; int hi = -1;
  for (; *s; ++s) {
    if (*s == ' ') continue;
    int d = (*s <= '9') ? *s - '0' : (*s | 0x20) - 'a' + 10;
    if (hi < 0) hi = d; else { v.push_back((uint8_t)(hi * 16 + d)); hi = -1; }
  }
  return v;
}

TEST_CASE("trama dorada") {
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.begin(0x03); w.u64(1); w.u32(2); w.u16(3); w.u64(4); w.u8(2);
  w.valueInt(5); w.valueString("hi", 4096); w.end();
  CHECK(b == hex("25000000 03 0100000000000000 02000000 0300 0400000000000000 02 0205000000 0800 02000000 6869"));
}
TEST_CASE("string truncado") {
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.begin(3); w.valueString(std::string(2'000'000, 'x'), 4096); w.end();
  // len(4) type(1) tag(1) trunc(1) strlen(4) bytes
  CHECK(b[5] == 8); CHECK(b[6] == 1);
  CHECK(b[7] == 0x00); CHECK(b[8] == 0x10);
  CHECK(b.size() == 4 + 1 + 1 + 1 + 4 + 4096);
}
TEST_CASE("string no parte utf8") {
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.begin(3); w.valueString("a\xC3\xB1", 2); w.end();
  CHECK(b[6] == 1);
  CHECK(b[7] == 1); CHECK(b[11] == 'a'); CHECK(b.size() == 12);
}
