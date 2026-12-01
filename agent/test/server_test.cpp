#include <string>
#include <vector>

#include "doctest.h"
#include "server.h"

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
}  // namespace

TEST_CASE("HOOKS_ADD dorado") {
  auto f = hex("0c000000 85 01000000 0100 01000000 61");  // la misma que CommandsTest.hooksAddGolden
  REQUIRE(f.size() == 4 + 12);
  CHECK(f[4] == 0x85);
  uint32_t req = 0;
  std::vector<std::string> lines{"viejo"};
  REQUIRE(insp::parseHooksAdd(f.data() + 5, f.size() - 5, req, lines));
  CHECK(req == 1);
  CHECK(lines == std::vector<std::string>{"a"});
}

TEST_CASE("HOOKS_ADD truncado se rechaza") {
  auto f = hex("0c000000 85 01000000 0200 01000000 61 02000000 6263");
  const uint8_t* p = f.data() + 5;
  size_t n = f.size() - 5;
  uint32_t req = 0;
  std::vector<std::string> lines;
  REQUIRE(insp::parseHooksAdd(p, n, req, lines));
  CHECK(lines == std::vector<std::string>{"a", "bc"});
  for (size_t k = 0; k < n; k++) CHECK_FALSE(insp::parseHooksAdd(p, k, req, lines));  // cualquier corte
  std::vector<uint8_t> extra(p, p + n);
  extra.push_back(0);
  CHECK_FALSE(insp::parseHooksAdd(extra.data(), extra.size(), req, lines));  // bytes de sobra
  // Mas de 64 lineas se acepta aqui: el agente responde status 1.
  std::vector<uint8_t> many{1, 0, 0, 0, 65, 0};
  for (int i = 0; i < 65; i++) many.insert(many.end(), {0, 0, 0, 0});
  REQUIRE(insp::parseHooksAdd(many.data(), many.size(), req, lines));
  CHECK(lines.size() == 65);
}
