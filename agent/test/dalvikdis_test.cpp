#include <string>
#include <vector>

#include "dalvikdis.h"
#include "doctest.h"

using insp::disasmDalvik;

TEST_CASE("return-void") {
  const uint8_t c[] = {0x0e, 0x00};
  CHECK(disasmDalvik(c, sizeof c) == "    0000: return-void            0e00\n");
}

TEST_CASE("const/4 y add-int/2addr") {
  const uint8_t c[] = {0x12, 0x34, 0xb0, 0x10};
  std::string s = disasmDalvik(c, sizeof c);
  CHECK(s.find("0000: const/4") != std::string::npos);
  CHECK(s.find("0001: add-int/2addr") != std::string::npos);
}

TEST_CASE("invoke-virtual (3 unidades) y return-void") {
  const uint8_t c[] = {0x6e, 0x10, 0x01, 0x00, 0x00, 0x00, 0x0e, 0x00};
  std::string s = disasmDalvik(c, sizeof c);
  CHECK(s.find("0000: invoke-virtual") != std::string::npos);
  CHECK(s.find("0003: return-void") != std::string::npos);
}

TEST_CASE("payload packed-switch se salta entero") {
  const uint8_t c[] = {0x00, 0x01, 0x01, 0x00, 0, 0, 0, 0, 1, 0, 0, 0, 0x0e, 0x00};
  std::string s = disasmDalvik(c, sizeof c);
  CHECK(s.find("0000: packed-switch-payload") != std::string::npos);
  CHECK(s.find("0006: return-void") != std::string::npos);
}

TEST_CASE("truncado por tope y mal formada") {
  std::vector<uint8_t> c(2000, 0);  // 1000 nops
  CHECK(disasmDalvik(c.data(), c.size(), 200).find("truncado") != std::string::npos);
  const uint8_t bad[] = {0x6e, 0x10};  // invoke necesita 3 unidades
  CHECK(disasmDalvik(bad, sizeof bad).find("mal formada") != std::string::npos);
}
