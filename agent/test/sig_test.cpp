#include "doctest.h"
#include "sig.h"

TEST_CASE("parse") {
  insp::ParsedSig s;
  REQUIRE(insp::parseSignature("(Ljava/lang/String;I[JD)Lcom/x/Y;", s));
  CHECK(s.params == std::vector<insp::JType>{insp::JType::Object, insp::JType::Int, insp::JType::Array, insp::JType::Double});
  CHECK(s.ret == insp::JType::Object);
  CHECK_FALSE(insp::parseSignature("(Ljava/lang/String", s));
}
TEST_CASE("slots instancia con long") {  // this + (String, long, int): ins = 1+1+2+1 = 5, maxLocals = 8
  insp::ParsedSig s; insp::parseSignature("(Ljava/lang/String;JI)V", s);
  CHECK(insp::argSlots(s, false, 8, 5) == std::vector<int>{4, 5, 7});
}
TEST_CASE("slots estatico") {
  insp::ParsedSig s; insp::parseSignature("(ID)V", s);
  CHECK(insp::argSlots(s, true, 6, 3) == std::vector<int>{3, 4});
}
