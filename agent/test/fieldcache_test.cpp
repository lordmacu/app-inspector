#include "doctest.h"
#include "fieldcache.h"

using namespace insp;

TEST_CASE("FieldCache: la misma clase y nombre acierta; clases homonimas (claves distintas) no comparten") {
  FieldCache<int, long, 8> c;
  const int loaderA = 1, loaderB = 2;  // "la misma clase" cargada por dos class loaders = dos claves
  CHECK(c.insert("key", loaderA, 100));
  CHECK(c.find("key", [&](int k) { return k == loaderA; }) != nullptr);
  CHECK(*c.find("key", [&](int k) { return k == loaderA; }) == 100);
  CHECK(c.find("key", [&](int k) { return k == loaderB; }) == nullptr);  // la otra clase no hereda el jfieldID
  CHECK(c.insert("key", loaderB, 200));
  CHECK(*c.find("key", [&](int k) { return k == loaderB; }) == 200);
  CHECK(*c.find("key", [&](int k) { return k == loaderA; }) == 100);
  CHECK(c.find("otro", [&](int) { return true; }) == nullptr);  // otro nombre
}

TEST_CASE("FieldCache: acotada y con entradas negativas por clave") {
  FieldCache<int, bool, 2> c;
  CHECK(c.insert("a", 1, false));  // negativa: el campo no existe en esa clase
  CHECK(c.insert("b", 1, true));
  CHECK_FALSE(c.insert("c", 1, true));  // llena
  CHECK(c.size() == 2);
  const bool* v = c.find("a", [](int k) { return k == 1; });
  REQUIRE(v != nullptr);
  CHECK_FALSE(*v);
  CHECK(c.find("a", [](int k) { return k == 2; }) == nullptr);
}

TEST_CASE("FieldCache: nombre demasiado largo no entra") {
  FieldCache<int, int, 4> c;
  CHECK_FALSE(c.insert(std::string(100, 'x').c_str(), 1, 1));
  CHECK(c.size() == 0);
}
