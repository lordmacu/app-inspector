#include <vector>

#include "doctest.h"
#include "hookstate.h"

using namespace insp;

namespace {

struct E {
  int32_t depth;
  const void* key;
  bool ambiguous;
  int id;
};

int A, B;  // direcciones usadas como key
const void* ka = &A;
const void* kb = &B;

struct Released {
  std::vector<int> ids;
  void operator()(E& e) { ids.push_back(e.id); }
};

}  // namespace

TEST_CASE("transiciones de estado de un gancho") {
  CHECK(hookTransition(kHookPending, kHookAvailable, false));
  CHECK(hookTransition(kHookPending, kHookUnavailable, false));
  CHECK(hookTransition(kHookUnavailable, kHookAvailable, false));  // aparece en otro class loader
  CHECK_FALSE(hookTransition(kHookAvailable, kHookAvailable, false));
  CHECK_FALSE(hookTransition(kHookUnavailable, kHookUnavailable, true));
  CHECK_FALSE(hookTransition(kHookAvailable, kHookUnavailable, false));  // no se baja uno que funciona
  CHECK(hookTransition(kHookAvailable, kHookUnavailable, true));         // fallo al armar y no queda otro armado
}

TEST_CASE("FrameStack: entrada y retorno a la misma profundidad se emparejan") {
  static FrameStack<E, 4> s;  // estatica: arranca en cero como el thread_local
  Released rel;
  s.clear(rel);
  CHECK_FALSE(s.push({10, ka, false, 1}, rel));
  E out{};
  CHECK(s.popMatch(10, ka, out, rel));
  CHECK(out.id == 1);
  CHECK(s.n == 0);
  CHECK(rel.ids.empty());
}

TEST_CASE("FrameStack: anidados (ganchos dentro de ganchos)") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({10, ka, false, 1}, rel);
  s.push({14, kb, false, 2}, rel);  // mas profundo: SSL read llama a socket read
  E out{};
  CHECK(s.popMatch(14, kb, out, rel));
  CHECK(out.id == 2);
  CHECK(s.popMatch(10, ka, out, rel));
  CHECK(out.id == 1);
  CHECK(rel.ids.empty());
}

TEST_CASE("FrameStack: una entrada que salio por excepcion no se empareja con la siguiente llamada") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({10, ka, false, 1}, rel);  // read(null, ...) lanza: no hay retorno
  s.push({10, ka, false, 2}, rel);  // siguiente read a la misma profundidad: descarta la vieja
  CHECK(rel.ids == std::vector<int>{1});
  E out{};
  CHECK(s.popMatch(10, ka, out, rel));
  CHECK(out.id == 2);
}

TEST_CASE("FrameStack: el retorno descarta lo mas profundo que quedo colgado") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({10, ka, false, 1}, rel);
  s.push({15, kb, false, 2}, rel);  // interno salio por excepcion atrapada dentro de ka
  E out{};
  CHECK(s.popMatch(10, ka, out, rel));
  CHECK(out.id == 1);
  CHECK(rel.ids == std::vector<int>{2});
}

TEST_CASE("FrameStack: retorno sin entrada guardada no toma la de otro metodo") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({10, ka, false, 1}, rel);
  E out{};
  CHECK_FALSE(s.popMatch(10, kb, out, rel));  // misma profundidad, otro metodo
  CHECK(s.n == 1);
  CHECK_FALSE(s.popMatch(12, ka, out, rel));  // otra profundidad
  CHECK(s.n == 1);
  s.clear(rel);
  CHECK(rel.ids == std::vector<int>{1});
}

TEST_CASE("FrameStack: llena, desaloja la mas vieja y lo avisa (se cuenta como descarte)") {
  static FrameStack<E, 3> s;
  Released rel;
  CHECK_FALSE(s.push({1, ka, false, 1}, rel));
  CHECK_FALSE(s.push({2, ka, false, 2}, rel));
  CHECK_FALSE(s.push({3, ka, false, 3}, rel));
  CHECK(s.push({4, ka, false, 4}, rel));
  CHECK(rel.ids == std::vector<int>{1});
  CHECK(s.n == 3);
  CHECK(s.items[0].id == 2);
  E out{};
  CHECK(s.popMatch(4, ka, out, rel));
  CHECK(out.id == 4);
}

TEST_CASE("FrameStack: topIs detecta la re-entrada por un bucle a la location 0") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({7, ka, false, 1}, rel);
  CHECK(s.topIs(7, ka));
  CHECK_FALSE(s.topIs(7, kb));
  CHECK_FALSE(s.topIs(8, ka));
  s.clear(rel);
  CHECK_FALSE(s.topIs(7, ka));
}

TEST_CASE("FrameStack: bucle a la location 0 tras una llamada que salio por excepcion -> frame ambiguo") {
  static FrameStack<E, 4> s;
  Released rel;
  s.clear(rel);
  s.push({7, ka, false, 1}, rel);  // llamada 1: sale por excepcion (no hay retorno)
  // Llamada 2 a la misma profundidad entra por la location 0 (cabeza de bucle): el tope coincide y no se sabe si es
  // otra vuelta o una llamada nueva. No se reutiliza: se suelta lo capturado y se marca ambiguo.
  REQUIRE(s.topIs(7, ka));
  s.markTopAmbiguous(rel);
  CHECK(rel.ids == std::vector<int>{1});
  E out{};
  REQUIRE(s.popMatch(7, ka, out, rel));
  CHECK(out.ambiguous);  // el retorno emite UNREADABLE en lo capturado, no datos de la llamada 1
  CHECK(s.n == 0);
  // Una llamada normal despues vuelve a ser no ambigua.
  s.push({7, ka, false, 3}, rel);
  REQUIRE(s.popMatch(7, ka, out, rel));
  CHECK_FALSE(out.ambiguous);
  CHECK(out.id == 3);
}

TEST_CASE("FrameStack: fin del hilo suelta todo") {
  static FrameStack<E, 4> s;
  Released rel;
  s.push({1, ka, false, 1}, rel);
  s.push({2, kb, false, 2}, rel);
  s.clear(rel);
  CHECK(rel.ids == std::vector<int>{2, 1});
  CHECK(s.n == 0);
}

TEST_CASE("entrada descartada por el tope: popFrom(depth) saca el frame viejo y el retorno no empareja con el") {
  FrameStack<E, 4> st{};
  Released rel;
  st.push(E{5, ka, false, 1}, rel);  // llamada que lanzo: su estado queda a profundidad 5
  // La siguiente llamada (misma profundidad) cae en el tope: no apila, pero libera lo de frames que ya no existen.
  Released dropped;
  st.popFrom(5, dropped);
  CHECK(dropped.ids == std::vector<int>{1});  // aqui se emite su "threw"
  E out{};
  Released none;
  CHECK_FALSE(st.popMatch(5, ka, out, none));  // su retorno no encuentra el frame viejo: no sale "ok" con datos ajenos
  CHECK(st.n == 0);
}

TEST_CASE("entrada descartada por el tope con location 0 cabeza de bucle: el tope se marca ambiguo, no se saca") {
  FrameStack<E, 4> st{};
  Released rel;
  st.push(E{5, ka, false, 1}, rel);
  REQUIRE(st.topIs(5, ka));
  Released marked;
  st.markTopAmbiguous(marked);  // lo que hace el camino del tope cuando zeroIsTarget && topIs
  CHECK(marked.ids == std::vector<int>{1});
  CHECK(st.n == 1);
  CHECK(st.items[0].ambiguous);
  E out{};
  Released none;
  CHECK(st.popMatch(5, ka, out, none));  // el retorno desapila el frame, pero sin datos (ambiguo)
  CHECK(out.ambiguous);
}

TEST_CASE("hookWireId: estáticos igual, dinámicos desde 0x4000") {
  CHECK(hookWireId(0, 108) == 0);
  CHECK(hookWireId(107, 108) == 107);
  CHECK(hookWireId(108, 108) == 0x4000);
  CHECK(hookWireId(108 + 255, 108) == 0x40FF);
  CHECK(hookWireId(5, 0) == 0x4005);
}

#include "hooks.h"

TEST_CASE("hookIdsForLoadedSig: filtra las firmas cargadas contra la tabla") {
  std::unordered_map<std::string_view, std::vector<uint16_t>> full{{"Lorg/conscrypt/Foo;", {3, 4}}};
  std::unordered_map<std::string_view, std::vector<uint16_t>> bare{{"org/conscrypt/Foo", {7}}};
  const auto* a = hookIdsForLoadedSig(full, "Lorg/conscrypt/Foo;", true);
  REQUIRE(a);
  CHECK(a->size() == 2);
  CHECK(hookIdsForLoadedSig(full, "Lorg/conscrypt/Bar;", true) == nullptr);
  const auto* b = hookIdsForLoadedSig(bare, "Lorg/conscrypt/Foo;", false);
  REQUIRE(b);
  CHECK((*b)[0] == 7);
  CHECK(hookIdsForLoadedSig(bare, "I", false) == nullptr);
}
