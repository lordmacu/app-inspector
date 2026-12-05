#include <dlfcn.h>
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

TEST_CASE("elfModuleSymbol: por basename exacto, la direccion de dlsym y nada de IFUNC en addrs") {
  insp::ModuleSym m = insp::elfModuleSymbol("libc.so", "open");
  CHECK(m.mods >= 1);
  REQUIRE(m.addrs.size() == 1);
  CHECK(m.addrs[0] == reinterpret_cast<uintptr_t>(dlsym(RTLD_DEFAULT, "open")));
  CHECK(insp::elfModuleSymbol("libc.so", "simbolo_que_no_existe_xyz").addrs.empty());
  CHECK(insp::elfModuleSymbol("libc", "open").mods == 0);  // nombre parcial: no casa (native-hook pide el basename)
  CHECK(insp::elfModuleSymbol("modulo_que_no_existe.so", "open").mods == 0);
}
