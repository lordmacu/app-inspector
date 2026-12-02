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

static std::vector<uint8_t> val(void (*f)(insp::WireWriter&)) {
  std::vector<uint8_t> b; insp::WireWriter w(b); f(w); return b;
}

TEST_CASE("helpers de valor: tags 0-7 y 12") {
  CHECK(val([](insp::WireWriter& w) { w.valueVoid(); }) == hex("00"));
  CHECK(val([](insp::WireWriter& w) { w.valueNull(); }) == hex("01"));
  CHECK(val([](insp::WireWriter& w) { w.valueInt(-2); }) == hex("02 feffffff"));
  CHECK(val([](insp::WireWriter& w) { w.valueLong(0x0102030405060708LL); }) == hex("03 0807060504030201"));
  CHECK(val([](insp::WireWriter& w) { w.valueLong(-1); }) == hex("03 ffffffffffffffff"));
  CHECK(val([](insp::WireWriter& w) { w.valueFloat(1.0f); }) == hex("04 0000803f"));
  CHECK(val([](insp::WireWriter& w) { w.valueDouble(1.0); }) == hex("05 000000000000f03f"));
  CHECK(val([](insp::WireWriter& w) { w.valueBool(true); }) == hex("06 01"));
  CHECK(val([](insp::WireWriter& w) { w.valueBool(false); }) == hex("06 00"));
  CHECK(val([](insp::WireWriter& w) { w.valueChar(0x00F1); }) == hex("07 f100"));
  CHECK(val([](insp::WireWriter& w) { w.valueUnreadable(); }) == hex("0c"));
}
TEST_CASE("helpers de valor: STRING, OBJECT, ARRAY, BOXED") {
  CHECK(val([](insp::WireWriter& w) { w.valueString("ok", 4096); }) == hex("08 00 02000000 6f6b"));
  CHECK(val([](insp::WireWriter& w) { w.valueObject("LA;", 0x11223344); }) == hex("09 03000000 4c413b 44332211"));
  // ARRAY: classSig, luego length, luego hash
  CHECK(val([](insp::WireWriter& w) { w.valueArray("[I", 7, 0xAABBCCDD); }) == hex("0a 02000000 5b49 07000000 ddccbbaa"));
  // BOXED: classSig seguido de un value completo (con su tag)
  CHECK(val([](insp::WireWriter& w) { w.valueBoxedHeader("LI;"); w.valueInt(5); }) == hex("0b 03000000 4c493b 02 05000000"));
  CHECK(val([](insp::WireWriter& w) { w.valueBoxedHeader("LJ;"); w.valueLong(1); }) == hex("0b 03000000 4c4a3b 03 0100000000000000"));
  CHECK(val([](insp::WireWriter& w) { w.valueBoxedHeader("LZ;"); w.valueBool(true); }) == hex("0b 03000000 4c5a3b 06 01"));
}
TEST_CASE("truncado utf8 no parte secuencias de 3 y 4 bytes") {
  auto s = [](const char* in, size_t max) {
    std::vector<uint8_t> b; insp::WireWriter w(b); w.valueString(in, max); return b;
  };
  // "a€" = 61 e2 82 ac
  CHECK(s("a\xE2\x82\xAC", 2) == hex("08 01 01000000 61"));
  CHECK(s("a\xE2\x82\xAC", 3) == hex("08 01 01000000 61"));
  CHECK(s("a\xE2\x82\xAC", 4) == hex("08 00 04000000 61e282ac"));
  // "a😀" = 61 f0 9f 98 80
  CHECK(s("a\xF0\x9F\x98\x80", 2) == hex("08 01 01000000 61"));
  CHECK(s("a\xF0\x9F\x98\x80", 4) == hex("08 01 01000000 61"));
  CHECK(s("a\xF0\x9F\x98\x80", 5) == hex("08 00 05000000 61f09f9880"));
  CHECK(s("\xF0\x9F\x98\x80", 0) == hex("08 01 00000000"));
}

// --- Protocolo v2 ---

TEST_CASE("v2: version del protocolo y tipos nuevos") {
  CHECK(insp::kProtocolVersion == 3);
  CHECK(insp::MSG_HOOK_DEF == 0x07);
  CHECK(insp::MSG_HOOK == 0x08);
}
TEST_CASE("v2: trama dorada de HOOK") {
  std::vector<uint8_t> b; insp::WireWriter w(b);
  const uint8_t hi[] = {'h', 'i'};
  w.begin(insp::MSG_HOOK); w.u64(1); w.u32(2); w.u16(3); w.u8(1); w.u64(4); w.u8(1);
  w.valueBytes(hi, 2, 64 * 1024); w.end();
  CHECK(b == hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869"));
}
TEST_CASE("v2: HOOK_DEF") {
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.begin(insp::MSG_HOOK_DEF); w.u16(0x0102); w.str("net"); w.str("ssl.read"); w.end();
  CHECK(b == hex("16000000 07 0201 03000000 6e6574 08000000 73736c2e72656164"));
}
TEST_CASE("v2: BYTES truncado lleva el largo original") {
  const uint8_t d[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
  CHECK(val([](insp::WireWriter& w) { const uint8_t x[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}; w.valueBytes(x, 10, 4); }) ==
        hex("0d 01 0a000000 04000000 01020304"));
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.valueBytes(d, 10, 10);
  CHECK(b == hex("0d 00 0a000000 0a000000 0102030405060708090a"));
  b.clear();
  w.valueBytes(nullptr, 0, 4);
  CHECK(b == hex("0d 00 00000000 00000000"));
  b.clear();
  w.valueBytes(d, 3, 0);
  CHECK(b == hex("0d 01 03000000 00000000"));
}

// --- Protocolo v3 ---

TEST_CASE("HOOKS_RESULT dorado") {
  CHECK(insp::MSG_HOOKS_RESULT == 0x09);
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.hooksResult(7, 0, {{0x4000, 0}, {0x4001, 2}});
  CHECK(b == hex("0e000000 09 07000000 00 0200 0040 00 0140 02"));
}

TEST_CASE("NATIVE_LIBS dorado") {
  CHECK(insp::MSG_NATIVE_LIBS == 0x0A);
  std::vector<uint8_t> b; insp::WireWriter w(b);
  w.nativeLibs({{insp::NativeKind::Cronet, "a", "b"}});
  CHECK(b == hex("0e000000 0a 0100 03 01000000 61 01000000 62"));
}
