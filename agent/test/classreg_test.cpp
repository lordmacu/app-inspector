#include <set>
#include <string>
#include <thread>
#include <vector>

#include "classreg.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("ids únicos y firma recuperable") {
  ClassRegistry r;
  uint32_t a = r.add("La;"), b = r.add("Lb;");
  CHECK(a != 0);
  CHECK(b != 0);
  CHECK(a != b);
  REQUIRE(r.sig(a) != nullptr);
  CHECK(*r.sig(a) == "La;");
  CHECK(*r.sig(b) == "Lb;");
  CHECK(r.sig(0) == nullptr);
  CHECK(r.sig(b + 1) == nullptr);
  CHECK(r.idForTag(r.tagFor(a)) == a);
}

TEST_CASE("tag de clase con bit 62 nunca choca con un handle") {
  ClassRegistry r;
  uint32_t id = r.add("La;");
  jlong t = r.tagFor(id);
  CHECK(((static_cast<uint64_t>(t) >> 62) & 1) == 1);
  CHECK(t > 0);
  // Los handles de objeto son < 2^62: nunca se leen como clase.
  for (jlong h : {jlong{1}, jlong{id}, (jlong{1} << 62) - 1}) CHECK(r.idForTag(h) == 0);
  CHECK(r.idForTag(0) == 0);
}

TEST_CASE("8 hilos agregando: sin ids repetidos") {
  ClassRegistry r;
  constexpr int kThreads = 8, kEach = 2000;
  std::vector<std::vector<uint32_t>> got(kThreads);
  std::vector<std::thread> ts;
  for (int t = 0; t < kThreads; t++)
    ts.emplace_back([&, t] {
      for (int i = 0; i < kEach; i++) got[t].push_back(r.add("L" + std::to_string(t) + "_" + std::to_string(i) + ";"));
    });
  for (auto& t : ts) t.join();
  std::set<uint32_t> all;
  for (int t = 0; t < kThreads; t++)
    for (int i = 0; i < kEach; i++) {
      uint32_t id = got[t][i];
      REQUIRE(id != 0);
      all.insert(id);
      REQUIRE(r.sig(id) != nullptr);
      CHECK(*r.sig(id) == "L" + std::to_string(t) + "_" + std::to_string(i) + ";");
    }
  CHECK(all.size() == static_cast<size_t>(kThreads * kEach));
}

TEST_CASE("registro lleno devuelve 0") {
  ClassRegistry r;
  uint32_t last = 0;
  for (uint32_t i = 1; i < ClassRegistry::kCap; i++) last = r.add("x");
  CHECK(last == ClassRegistry::kCap - 1);
  CHECK(r.add("y") == 0);
}
