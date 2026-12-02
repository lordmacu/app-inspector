#include "doctest.h"
#include "netserve.h"

using namespace insp;

TEST_CASE("respuesta de 10 000 bytes con len 4096 -> 4096, 4096, 1808, -1, -1") {
  std::vector<uint8_t> src(10000);
  for (size_t i = 0; i < src.size(); i++) src[i] = (uint8_t)i;
  ServedResponse r(src);
  std::vector<uint8_t> dst(4096), all;
  std::vector<int> got;
  for (int k = 0; k < 5; k++) {
    int n = r.next(dst.data(), 4096);
    got.push_back(n);
    if (n > 0) all.insert(all.end(), dst.begin(), dst.begin() + n);
  }
  CHECK(got == std::vector<int>{4096, 4096, 1808, -1, -1});
  CHECK(all == src);
  CHECK(r.done());
}

TEST_CASE("len 1") {
  ServedResponse r({'a', 'b'});
  uint8_t c;
  CHECK(r.next(&c, 1) == 1); CHECK(c == 'a');
  CHECK_FALSE(r.done());
  CHECK(r.next(&c, 1) == 1); CHECK(c == 'b');
  CHECK(r.done());
  CHECK(r.next(&c, 1) == -1);
}

TEST_CASE("respuesta vacia -> -1") {
  ServedResponse r({});
  uint8_t c;
  CHECK(r.done());
  CHECK(r.next(&c, 10) == -1);
  CHECK(r.next(&c, 10) == -1);
}

TEST_CASE("len 0 no avanza") {
  ServedResponse r({'x'});
  uint8_t c = 0;
  CHECK(r.next(&c, 0) == 0);
  CHECK(r.next(&c, 5) == 1);
}

TEST_CASE("len 0 con la respuesta agotada o vacia devuelve 0, no -1") {
  ServedResponse r({'x'});
  uint8_t c = 0;
  CHECK(r.next(&c, 1) == 1);
  CHECK(r.next(&c, 0) == 0);
  CHECK(r.next(&c, -3) == 0);
  CHECK(r.next(&c, 1) == -1);
  ServedResponse e({});
  CHECK(e.next(&c, 0) == 0);
}
