#include "capstack.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("frameText: Lclase;|metodo|firma|linea") {
  CHECK(frameText("Lk1/d;", "b", "(I)[B", 15) == "Lk1/d;|b|(I)[B|15");
  CHECK(frameText("Lk1/d;", "b", "(I)[B", -1) == "Lk1/d;|b|(I)[B|-1");
}

TEST_CASE("FrameCache: al llenarse se vacia (no crece) y la misma clave se calcula una vez") {
  FrameCache c(2);
  int calls = 0;
  auto mk = [&](const char* s) { return [&calls, s] { calls++; return std::string(s); }; };
  CHECK(c.get(1, mk("a")) == "a");
  CHECK(c.get(1, mk("zzz")) == "a");  // cacheado
  CHECK(calls == 1);
  CHECK(c.get(2, mk("b")) == "b");
  CHECK(c.size() == 2);
  CHECK(c.get(3, mk("c")) == "c");  // lleno: se vacia antes de insertar
  CHECK(c.size() <= 2);
  CHECK(c.get(3, mk("zzz")) == "c");
}

TEST_CASE("copyLimit: con pila queda un hueco libre aunque kMaxCopies este lleno") {
  CHECK(copyLimit(16, false) == 15);
  CHECK(copyLimit(16, true) == 16);
}

TEST_CASE("joinFrames: un marco por linea, sin salto final") {
  CHECK(joinFrames({}) == "");
  CHECK(joinFrames({"a", "b"}) == "a\nb");
}
