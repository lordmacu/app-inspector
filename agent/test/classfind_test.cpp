#include "classfind.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("una sola → Found") {
  auto p = pickClass({7}, 1);
  CHECK(p.kind == PickKind::Found); CHECK(p.index == 0);
}
TEST_CASE("varias, una de la app → Found esa") {
  auto p = pickClass({0, 5, 9}, 5);
  CHECK(p.kind == PickKind::Found); CHECK(p.index == 1);
}
TEST_CASE("varias, ninguna o dos de la app → Ambiguous") {
  CHECK(pickClass({0, 5, 9}, 1).kind == PickKind::Ambiguous);
  CHECK(pickClass({5, 5, 9}, 5).kind == PickKind::Ambiguous);
}
TEST_CASE("ninguna → NotFound") { CHECK(pickClass({}, 1).kind == PickKind::NotFound); }
