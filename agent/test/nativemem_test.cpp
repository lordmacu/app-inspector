#include "doctest.h"
#include "nativemem.h"

using namespace insp;

static const char* kMaps =
    "1000-2000 r-xp 00000000 00:00 0 /a.so\n"
    "2000-3000 r--p 00001000 00:00 0 /a.so\n"
    "3000-4000 -w-p 00000000 00:00 0\n"
    "4000-5000 ---p 00000000 00:00 0\n"
    "7ffffffff000-800000000000 r--p 00000000 00:00 0 [stack]\n";

TEST_CASE("rangeReadable: dentro de una region r") {
  CHECK(rangeReadable(kMaps, 0x1000, 0x1000));
  CHECK(rangeReadable(kMaps, 0x1800, 1));
  CHECK(rangeReadable(kMaps, 0x2fff, 1));
}
TEST_CASE("rangeReadable: cruza dos regiones (aunque contiguas y legibles) = no") {
  CHECK_FALSE(rangeReadable(kMaps, 0x1fff, 2));
  CHECK_FALSE(rangeReadable(kMaps, 0x1000, 0x2000));
}
TEST_CASE("rangeReadable: region sin r = no") {
  CHECK_FALSE(rangeReadable(kMaps, 0x3000, 1));
  CHECK_FALSE(rangeReadable(kMaps, 0x4000, 1));
}
TEST_CASE("rangeReadable: no mapeado, len 0, desbordes") {
  CHECK_FALSE(rangeReadable(kMaps, 0x9000, 1));
  CHECK_FALSE(rangeReadable(kMaps, 0x1000, 0));
  CHECK_FALSE(rangeReadable(kMaps, 0x1000, 0x1001));
  CHECK_FALSE(rangeReadable(kMaps, UINT64_MAX, 2));
  CHECK_FALSE(rangeReadable(kMaps, 0x1000, UINT64_MAX));
  CHECK(rangeReadable(kMaps, 0x7ffffffff000ULL, 0x1000));
  CHECK_FALSE(rangeReadable("", 0x1000, 1));
}
TEST_CASE("writeNativeBytes / writeModules: formato") {
  std::vector<uint8_t> f;
  WireWriter w(f);
  const uint8_t d[2] = {0xAA, 0xBB};
  writeNativeBytes(w, 7, 0x1122, d, 2);
  CHECK(f[4] == MSG_NATIVE_BYTES);
  CHECK(f.size() == 4 + 1 + 4 + 8 + 4 + 2);
  CHECK(f.back() == 0xBB);
  f.clear();
  writeModules(w, 7, {{"a.so", "/x/a.so", 0x1000, 0x2000}}, 1 << 20);
  CHECK(f[4] == MSG_MODULES);
}

using Offs = std::vector<size_t>;
TEST_CASE("findInBuffer") {
  CHECK(findInBuffer("abcdef", "abc") == Offs{0});          // al inicio
  CHECK(findInBuffer("abcdef", "def") == Offs{3});          // al final
  CHECK(findInBuffer("abXabYab", "ab") == Offs{0, 3, 6});   // varios
  CHECK(findInBuffer("aaaa", "aa") == Offs{0, 1, 2});       // solapados
  CHECK(findInBuffer("abcdef", "xyz").empty());
  CHECK(findInBuffer("ab", "abc").empty());                 // patron mayor que el buffer
  CHECK(findInBuffer("abc", "").empty());
  CHECK(findInBuffer(std::string_view("a\0b\0", 4), std::string_view("\0b", 2)) == Offs{1});  // bytes nulos
}

static std::vector<uint8_t> dexHdr(const char* magic) {  // 8 bytes: magic (7) + NUL
  std::vector<uint8_t> v(magic, magic + 7);
  v.push_back(0);
  return v;
}
TEST_CASE("isDexMagic: reconoce dex 035..041 y cdex, rechaza lo demas") {
  CHECK(isDexMagic(dexHdr("dex\n035").data(), 8));
  CHECK(isDexMagic(dexHdr("dex\n041").data(), 8));
  CHECK(isDexMagic(dexHdr("cdex001").data(), 8));
  CHECK_FALSE(isDexMagic(dexHdr("dex\n034").data(), 8));  // version fuera de rango
  CHECK_FALSE(isDexMagic(dexHdr("dex\n042").data(), 8));
  CHECK_FALSE(isDexMagic(dexHdr("dey\n035").data(), 8));  // magic ajeno
  const uint8_t eight[8] = {0};
  CHECK_FALSE(isDexMagic(eight, 8));                      // los 8 bytes nulos de EventScenario no son dex
  CHECK_FALSE(isDexMagic(dexHdr("dex\n035").data(), 7));  // menos de 8 bytes
}
TEST_CASE("retainDex: retiene solo dex, acota por cantidad y libera") {
  retainDexResetForTest();
  auto dex = dexHdr("dex\n035");  // magic valido (el header completo lo revalida el escaner, no retainDex)
  CHECK(retainDex(dex.data(), dex.size()) != 0);
  CHECK(retainedDexCount() == 1);
  CHECK(retainedDexBytes() == 8);
  const uint8_t eight[8] = {0};
  CHECK(retainDex(eight, 8) == 0);     // no es dex: no retiene
  CHECK(retainDex(dex.data(), 4) == 0);  // menos de 8: no retiene
  CHECK(retainedDexCount() == 1);
  for (int i = 0; i < 40; i++) retainDex(dex.data(), dex.size());  // pasa del tope de 32
  CHECK(retainedDexCount() == 32);
  CHECK(retainedDexBytes() == 32 * 8);
  retainDexResetForTest();
  CHECK(retainedDexCount() == 0);
}
