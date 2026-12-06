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

TEST_CASE("stackBudget: acotado por 4096 y por bytes menos la cabecera") {
  CHECK(stackBudget(16384) == kStackMaxBytes);
  CHECK(stackBudget(1000) == 1000 - kStackHeaderMargin);
  CHECK(stackBudget(100) == 0);
}

TEST_CASE("fitFrames: solo marcos enteros; si corta, marcador final; nunca pasa del presupuesto") {
  std::vector<std::string> fr = {"Laaaa;|m|()V|1", "Lbbbb;|m|()V|2", "Lcccc;|m|()V|3"};  // 14 B cada uno
  bool t = false;
  CHECK(fitFrames(fr, 100, t) == joinFrames(fr));
  CHECK_FALSE(t);
  t = false;
  std::string s = fitFrames(fr, 35, t);  // caben 2 marcos (29 B) + "\n..." = 33
  CHECK(t);
  CHECK(s == fr[0] + "\n" + fr[1] + "\n...");
  CHECK(s.size() <= 35);
  t = false;
  s = fitFrames(fr, 20, t);  // un marco (14) + "\n..." = 18
  CHECK(s == fr[0] + "\n...");
  t = true;  // ya cortado antes (tiempo): aunque todo quepa, lleva marcador y sigue truncado
  s = fitFrames(fr, 100, t);
  CHECK(t);
  CHECK(s == joinFrames(fr) + "\n...");
  t = false;
  CHECK(fitFrames(fr, 0, t) == "");
  CHECK(t);
}

TEST_CASE("fitFrames: sin marcos por plazo/lectura devuelve solo el marcador (no una pila vacia)") {
  bool t = true;
  CHECK(fitFrames({}, 100, t) == "...");
  CHECK(t);
  t = true;
  CHECK(fitFrames({}, 2, t) == "");  // ni el marcador cabe
  t = true;
  CHECK(fitFrames({}, 3, t) == "...");  // ajuste exacto: sin marco no hay salto de linea que presupuestar
  t = false;
  CHECK(fitFrames({"Laaaa;|m|()V|1"}, 3, t) == "...");  // el marco no cabe: solo el marcador, en 3 bytes
  CHECK(t);
}

TEST_CASE("fitFrames: truncated entrante con marcos que caben justos igual termina en el marcador") {
  std::vector<std::string> fr = {"Laaaa;|m|()V|1", "Lbbbb;|m|()V|2", "Lcccc;|m|()V|3"};  // 44 B unidos
  bool t = true;
  std::string s = fitFrames(fr, 44, t);  // caben justos, pero el corte venia del plazo
  CHECK(t);
  CHECK(s.size() <= 44);
  CHECK(s.size() >= 3);
  CHECK(s.substr(s.size() - 3) == "...");
  CHECK(s == fr[0] + "\n" + fr[1] + "\n...");  // se suelta el ultimo marco para hacer sitio al marcador
  t = true;
  CHECK(fitFrames({"a", "b"}, 3, t) == "...");
}

TEST_CASE("fitFrames: un maxStr menor que el presupuesto de pila encaja marcos enteros bajo ese tope") {
  std::vector<std::string> fr = {"Laaaa;|m|()V|1", "Lbbbb;|m|()V|2", "Lcccc;|m|()V|3"};
  size_t cap = std::min<size_t>(stackBudget(16384), 20);  // lo que pasa hooks.cpp: min(stackBudget, c.maxStr)
  bool t = false;
  std::string s = fitFrames(fr, cap, t);
  CHECK(s.size() <= 20);
  CHECK(s == fr[0] + "\n...");
  CHECK(t);
}

TEST_CASE("joinFrames: un marco por linea, sin salto final") {
  CHECK(joinFrames({}) == "");
  CHECK(joinFrames({"a", "b"}) == "a\nb");
}
