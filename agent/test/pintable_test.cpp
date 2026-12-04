#include "doctest.h"
#include "pintable.h"

using namespace insp;

TEST_CASE("pin: agrega, repite, tope y suelta") {
  PinTable t;
  int a, b;
  CHECK(t.add(1, &a, 7) == PinTable::ADDED);
  CHECK(t.add(1, &b, 7) == PinTable::ALREADY);
  CHECK(t.size() == 1);
  CHECK(t.remove(1) == &a);
  CHECK(t.remove(1) == nullptr);
  for (int i = 0; i < (int)PinTable::kMax; i++) CHECK(t.add(100 + i, &a, 7) == PinTable::ADDED);
  CHECK(t.add(999, &a, 7) == PinTable::FULL);
  CHECK(t.removeIf(true, 0).size() == PinTable::kMax);
  CHECK(t.size() == 0);
}

TEST_CASE("pin: al irse el cliente se sueltan solo los de otra generacion") {
  PinTable t;
  int a, b;
  t.add(1, &a, 1);
  t.add(2, &b, 2);
  auto old = t.removeIf(false, 2);
  REQUIRE(old.size() == 1);
  CHECK(old[0] == &a);
  CHECK(t.size() == 1);
}
