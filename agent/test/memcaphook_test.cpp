#include "doctest.h"
#include "memcaphook.h"

using namespace insp;

using Fn = void* (*)(void*, const void*, size_t);
static void* realCpy(void* d, const void*, size_t) { return d; }

TEST_CASE("gotHookOnce: un primer intento sin modulo mapeado deja reintentar el parche") {
  bool done = false;
  std::atomic<Fn> orig{nullptr};
  int patches = 0, slots = 0;
  auto resolve = [] { return &realCpy; };
  auto patch = [&] { patches++; return slots; };

  CHECK_FALSE(gotHookOnce<Fn>(done, orig, resolve, patch));  // VMInit: el .so aun no esta: 0 slots
  CHECK(orig.load() == &realCpy);                             // el original queda listo para el fake

  slots = 1;                                                  // el .so se cargo (al dar Play)
  CHECK(gotHookOnce<Fn>(done, orig, resolve, patch));
  CHECK(patches == 2);                                        // se volvio a parchear: no basta con tener orig

  CHECK(gotHookOnce<Fn>(done, orig, resolve, patch));         // ya enganchado: no reescribe otra vez
  CHECK(patches == 2);
}

TEST_CASE("gotHookOnce: sin simbolo en libc no parchea") {
  bool done = false;
  std::atomic<Fn> orig{nullptr};
  int patches = 0;
  CHECK_FALSE(gotHookOnce<Fn>(done, orig, [] { return static_cast<Fn>(nullptr); }, [&] { patches++; return 1; }));
  CHECK(patches == 0);
}
