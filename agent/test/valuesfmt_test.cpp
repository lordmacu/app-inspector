#include "doctest.h"
#include "valuesfmt.h"

using insp::bigIntHex;

TEST_CASE("bigIntHex") {
  CHECK(bigIntHex(0, {}) == "0x0");
  CHECK(bigIntHex(1, {0x1a}) == "0x1a");
  CHECK(bigIntHex(-1, {0xff}) == "-0xff");
  CHECK(bigIntHex(1, {0x1, 0x0}) == "0x100000000");
  CHECK(bigIntHex(1, {0xabc}) == "0xabc");
  CHECK(bigIntHex(1, std::vector<uint32_t>(100, 0xffffffffu)).size() == 512 + 3);
}
