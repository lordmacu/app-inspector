#include <thread>
#include <vector>

#include "alloc.h"
#include "doctest.h"

using namespace insp;

namespace {
SiteKey key(uint32_t cls, uintptr_t m, int64_t loc = 0) {
  SiteKey k;
  k.classId = cls;
  k.n = 1;
  k.m[0] = reinterpret_cast<jmethodID>(m);
  k.loc[0] = loc;
  return k;
}
uint64_t sumCount(const AllocTable::Snapshot& s) {
  uint64_t n = 0;
  for (auto& r : s.sites) n += r.count;
  return n;
}
}  // namespace

TEST_CASE("misma clave suma en el mismo sitio") {
  AllocTable t;
  t.begin(1);
  t.add(key(1, 0x10), 100);
  t.add(key(1, 0x10), 50);
  t.add(key(1, 0x20), 7);
  auto s = t.snapshot();
  REQUIRE(s.sites.size() == 2);
  CHECK(s.sites[0].count == 2);
  CHECK(s.sites[0].bytes == 150);
  CHECK(s.classes.size() == 1);
  CHECK(s.classes[0].count == 3);
  CHECK(s.sampled == 3);
}

TEST_CASE("8 hilos x 100 000 add: suma exacta") {
  AllocTable t;
  t.begin(1);
  std::vector<std::thread> th;
  for (int i = 0; i < 8; i++)
    th.emplace_back([&t, i] {
      for (int j = 0; j < 100000; j++) t.add(key(1 + (j % 5), 0x100 + static_cast<uintptr_t>((i + j) % 40)), 3);
    });
  for (auto& x : th) x.join();
  auto s = t.snapshot();
  CHECK(s.lost == 0);
  CHECK(sumCount(s) == 800000);
  uint64_t bytes = 0;
  for (auto& r : s.sites) bytes += r.bytes;
  CHECK(bytes == 2400000);
}

TEST_CASE("tabla llena: perdidos contados, nunca se pisa") {
  AllocTable t;
  t.begin(1);
  const uint64_t n = AllocTable::kSlots * 2;
  for (uint64_t i = 0; i < n; i++) t.add(key(1, 0x1000 + i), 1);
  auto s = t.snapshot();
  CHECK(s.lost > 0);
  CHECK(sumCount(s) + s.lost == n);
  CHECK(s.sites.size() <= AllocTable::kSlots);
  for (auto& r : s.sites) CHECK(r.count == 1);  // ningun sitio recibio dos claves
}

TEST_CASE("generacion nueva ignora sitios viejos") {
  AllocTable t;
  t.begin(1);
  t.add(key(1, 0x10), 10);
  t.begin(1);
  CHECK(t.snapshot().sites.empty());
  t.add(key(2, 0x10), 5);  // misma casilla, distinta clave: se reclama
  auto s = t.snapshot();
  REQUIRE(s.sites.size() == 1);
  CHECK(s.sites[0].key.classId == 2);
  CHECK(s.sites[0].count == 1);
  CHECK(s.sampled == 1);
}

TEST_CASE("sample(): 1 de cada N por hilo") {
  AllocTable t;
  t.begin(4);
  auto count = [&t] { int n = 0; for (int i = 0; i < 40; i++) n += t.sample(); return n; };
  CHECK(count() == 10);
  int other = 0;
  std::thread([&] { other = count(); }).join();
  CHECK(other == 10);
}

TEST_CASE("snapshot ordena clases y sitios por bytes") {
  AllocTable t;
  t.begin(1);
  t.add(key(1, 0x10), 10);
  t.add(key(2, 0x20), 300);
  t.add(key(3, 0x30), 50);
  t.add(key(3, 0x31), 60);
  auto s = t.snapshot();
  REQUIRE(s.classes.size() == 3);
  CHECK(s.classes[0].classId == 2);
  CHECK(s.classes[1].classId == 3);
  CHECK(s.classes[1].bytes == 110);
  CHECK(s.classes[2].classId == 1);
  REQUIRE(s.sites.size() == 4);
  CHECK(s.sites[0].bytes == 300);
  CHECK(s.sites[3].bytes == 10);
}

TEST_CASE("maxMs se recorta a 60 s") {
  CHECK(allocClampMs(600000) == 60000);
  CHECK(allocClampMs(5000) == 5000);
  CHECK(allocClampMs(60000) == 60000);
}
