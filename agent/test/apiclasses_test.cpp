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
