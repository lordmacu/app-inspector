#include <stdlib.h>
#include "doctest.h"
#include "elfsym.h"

TEST_CASE("elfFindLoaded resuelve un simbolo de libc sin dlsym") {
  char path[256];
  void* a = insp::elfFindLoaded("libc.so", "malloc", path);
  CHECK(a == reinterpret_cast<void*>(&malloc));
  CHECK(insp::elfFindLoaded("libc.so", "simbolo_que_no_existe_xyz") == nullptr);
  CHECK(insp::elfFindLoaded("modulo_que_no_existe.so", "malloc") == nullptr);
}
