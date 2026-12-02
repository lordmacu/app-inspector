#include <atomic>
#include <thread>
#include <vector>

#include "doctest.h"
#include "layoutcache.h"

using namespace insp;

TEST_CASE("8 hilos publican el mismo id: todos ven el mismo layout, los perdedores liberan") {
  LayoutCache cache;
  std::vector<FieldRef> fs{FieldRef{"a", "I", 1, 0}, FieldRef{"b", "Ljava/lang/String;", 2, 1}};
  const ClassLayout* seen[8] = {};
  std::atomic<int> go{0};
  std::vector<std::thread> ts;
  for (int k = 0; k < 8; k++)
    ts.emplace_back([&, k] {
      ClassLayout* fresh = makeLayout(fs);
      go.fetch_add(1);
      while (go.load() < 8) {}
      seen[k] = cache.publish(77, fresh);  // el perdedor libera el suyo (si no, ASan/valgrind lo verian)
    });
  for (auto& th : ts) th.join();
  const ClassLayout* l = cache.get(77);
  REQUIRE(l);
  for (const ClassLayout* s : seen) CHECK(s == l);
  REQUIRE(l->n == 2);
  CHECK(std::string(l->f[0].name) == "a");
  CHECK(l->f[0].kind == 'I');
  CHECK(std::string(l->f[1].type) == "Ljava/lang/String;");
  CHECK(l->f[1].kind == 'L');
  CHECK(reinterpret_cast<uintptr_t>(l->f[1].id) == 2);
}

TEST_CASE("id 0 o fuera de rango: sin layout") {
  LayoutCache cache;
  std::vector<FieldRef> fs{FieldRef{"a", "I", 1, 0}};
  CHECK(cache.publish(0, makeLayout(fs)) == nullptr);
  CHECK(cache.publish(LayoutCache::kSlots, makeLayout(fs)) == nullptr);
  CHECK(cache.get(0) == nullptr);
  CHECK(cache.get(LayoutCache::kSlots) == nullptr);
  CHECK(cache.get(5) == nullptr);
}
