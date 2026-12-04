#include <unistd.h>

#include "doctest.h"
#include "elfgot.h"

namespace {
// Tomar la direccion de una funcion importada desde el propio ejecutable crea un reloc GLOB_DAT en su GOT.
__attribute__((noinline)) void* gotView() {
  void* volatile p = reinterpret_cast<void*>(&usleep);
  return p;
}
int fakeUsleep(unsigned) { return 0; }
}  // namespace

TEST_CASE("elfGotHook reescribe el slot GOT de un simbolo importado y se puede restaurar") {
  void* real = gotView();
  void* old = nullptr;
  int n = insp::elfGotHook("agent_tests", "usleep", reinterpret_cast<void*>(&fakeUsleep), &old);
  CHECK(n >= 1);
  CHECK(old == real);
  CHECK(gotView() == reinterpret_cast<void*>(&fakeUsleep));
  CHECK(insp::elfGotHook("agent_tests", "usleep", real) == n);  // restaura
  CHECK(gotView() == real);
}

TEST_CASE("elfGotHook: simbolo no importado, modulo ausente o args nulos = 0") {
  CHECK(insp::elfGotHook("agent_tests", "simbolo_que_no_existe_xyz", reinterpret_cast<void*>(&fakeUsleep)) == 0);
  CHECK(insp::elfGotHook("modulo_que_no_existe.so", "usleep", reinterpret_cast<void*>(&fakeUsleep)) == 0);
  CHECK(insp::elfGotHook(nullptr, "usleep", reinterpret_cast<void*>(&fakeUsleep)) == 0);
  CHECK(insp::elfGotHook("agent_tests", "usleep", nullptr) == 0);
}
