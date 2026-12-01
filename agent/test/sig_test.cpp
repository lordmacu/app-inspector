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
TEST_CASE("firmas mal formadas") {
  insp::ParsedSig s;
  CHECK_FALSE(insp::parseSignature("(I", s));       // falta )
  CHECK_FALSE(insp::parseSignature("(I)", s));      // falta retorno
  CHECK_FALSE(insp::parseSignature("(I)VX", s));    // basura final
  CHECK_FALSE(insp::parseSignature("([)V", s));     // [ suelto
  CHECK_FALSE(insp::parseSignature("(V)V", s));     // V como parametro
  CHECK_FALSE(insp::parseSignature("(L;)V", s));    // L;
}
TEST_CASE("parse resetea out") {
  insp::ParsedSig s; s.params = {insp::JType::Int}; s.ret = insp::JType::Int;
  REQUIRE(insp::parseSignature("()V", s));
  CHECK(s.params.empty()); CHECK(s.ret == insp::JType::Void);
  s.ret = insp::JType::Int;
  CHECK_FALSE(insp::parseSignature("bad", s));
  CHECK(s.params.empty()); CHECK(s.ret == insp::JType::Void);
}
