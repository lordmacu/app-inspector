#include "apiclasses.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("returnMatches: casa el retorno tras ')'") {
  CHECK(returnMatches("(I)[B", "[B"));
  CHECK_FALSE(returnMatches("(I)V", "[B"));
  CHECK(returnMatches("()Ljava/lang/String;", "Ljava/lang/String;"));
}

TEST_CASE("armable: nativo/abstracto/bridge/sintético no son armables") {
  CHECK(armable(ACC_PUBLIC));
  CHECK_FALSE(armable(ACC_ABSTRACT));
  CHECK_FALSE(armable(ACC_NATIVE));
  CHECK_FALSE(armable(ACC_BRIDGE));
  CHECK_FALSE(armable(ACC_SYNTHETIC));
}

TEST_CASE("hitBytes: estima el JSON (clase + interfaces + métodos + contadores)") {
  ClassHit h;
  h.sig = "La;";    // 3
  h.super = "Lb;";  // 3
  CHECK(hitBytes(h) == 3 + 3 + 50 + 4);
  h.interfaces = {"Lc;"};
  h.methods = {{"m", "()[B"}};
  CHECK(hitBytes(h) == 60 + (3 + 3) + (1 + 4 + 22));
}
