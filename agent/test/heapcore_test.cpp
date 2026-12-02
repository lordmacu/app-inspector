#include "doctest.h"
#include "heapcore.h"

using namespace insp;

TEST_CASE("top N por bytes, empate por firma") {
  ClassRegistry r;
  uint32_t a = r.add("Lb;"), b = r.add("La;"), c = r.add("Lc;");
  HistoAcc h;
  h.reset(r.size());
  h.add(a, 10);
  h.add(a, 10);  // Lb; 20
  h.add(b, 20);  // La; 20 (empata con Lb;: va primero por firma)
  h.add(c, 50);  // Lc; 50
  auto t = h.top(2, r);
  REQUIRE(t.size() == 2);
  CHECK(std::get<0>(t[0]) == c);
  CHECK(std::get<2>(t[0]) == 50);
  CHECK(std::get<0>(t[1]) == b);
  auto all = h.top(10, r);
  REQUIRE(all.size() == 3);
  CHECK(std::get<0>(all[2]) == a);
  CHECK(std::get<1>(all[2]) == 2);
}

TEST_CASE("clase sin id va a (otras)") {
  ClassRegistry r;
  uint32_t a = r.add("La;");
  HistoAcc h;
  h.reset(r.size());
  h.add(0, 8);     // clase sin tag
  h.add(9999, 8);  // id fuera del arreglo
  h.add(a, 1);
  auto t = h.top(5, r);
  REQUIRE(t.size() == 2);
  CHECK(std::get<0>(t[0]) == 0);
  CHECK(std::get<1>(t[0]) == 2);
  CHECK(std::get<2>(t[0]) == 16);
  CHECK(histoSig(0, r) == "(otras)");
  CHECK(histoSig(a, r) == "La;");
}

TEST_CASE("TargetSet por id") {
  TargetSet s;
  CHECK(s.empty());
  s.set(3);
  s.set(70000);
  CHECK(s.has(3));
  CHECK(s.has(70000));
  CHECK_FALSE(s.has(4));
  CHECK_FALSE(s.has(1u << 30));
  CHECK_FALSE(s.empty());
}

namespace {
FieldDecl fd(const char* n, const char* s, bool st, uintptr_t id) { return FieldDecl{n, s, st, id}; }
}  // namespace

TEST_CASE("orderFields: clase real primero, estáticos fuera, orden estable") {
  ClassFields real{{fd("clave", "Ljava/lang/String;", false, 1), fd("CONST", "I", true, 2), fd("valor", "I", false, 3)}};
  ClassFields super{{fd("base", "J", false, 4), fd("S", "I", true, 5)}};
  ClassFields object{{fd("shadow$_klass_", "Ljava/lang/Class;", false, 6), fd("shadow$_monitor_", "I", false, 7)}};
  auto f = orderFields({real, super, object});  // los shadow$_ internos de ART no se listan
  REQUIRE(f.size() == 3);
  CHECK(f[0].name == "clave");
  CHECK(f[0].owner == 0);
  CHECK(f[1].name == "valor");
  CHECK(f[1].id == 3);
  CHECK(f[2].name == "base");
  CHECK(f[2].owner == 1);
  CHECK(orderFields({real, super, object})[1].name == f[1].name);
}

TEST_CASE("orderStatics: solo los estáticos declarados, en el orden de JVMTI") {
  ClassFields c{{fd("INSTANCE", "LConfig;", true, 1), fd("x", "I", false, 2), fd("MODO", "Ljava/lang/String;", true, 3),
                 fd("NIVEL", "I", true, 4)}};
  auto s = orderStatics(c);
  REQUIRE(s.size() == 3);
  CHECK(s[0].name == "INSTANCE");
  CHECK(s[1].name == "MODO");
  CHECK(s[2].name == "NIVEL");
  CHECK(s[2].sig == "I");
}

TEST_CASE("jvmtiFieldName: desde Object, todos los campos, tras los de las interfaces") {
  ClassFields real{{fd("elementData", "[Ljava/lang/Object;", false, 1), fd("size", "I", false, 2)}};
  ClassFields super{{fd("modCount", "I", false, 3), fd("S", "I", true, 4)}};
  ClassFields object{{fd("shadow$_klass_", "Ljava/lang/Class;", false, 5)}};
  std::vector<ClassFields> chain{real, super, object};
  CHECK(jvmtiFieldName(chain, 0, 0) == "shadow$_klass_");
  CHECK(jvmtiFieldName(chain, 0, 2) == "S");
  CHECK(jvmtiFieldName(chain, 0, 3) == "elementData");
  CHECK(jvmtiFieldName(chain, 2, 5) == "elementData");
  CHECK(jvmtiFieldName(chain, 2, 1).empty());
  CHECK(jvmtiFieldName(chain, 0, 9).empty());
  CHECK(jvmtiFieldName(chain, 0, -1).empty());
}

TEST_CASE("isClassHandle: bit 62 sí, handle de objeto no") {
  CHECK(isClassHandle((uint64_t{1} << 62) | 3));
  CHECK_FALSE(isClassHandle(1));
  CHECK_FALSE(isClassHandle((uint64_t{1} << 62) - 1));
}

TEST_CASE("refKind: FIELD/ARRAY_ELEMENT/STATIC_FIELD → 0, JNI_GLOBAL → 1, STACK_LOCAL → 4") {
  CHECK(refKind(JVMTI_HEAP_REFERENCE_FIELD) == 0);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT) == 0);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_STATIC_FIELD) == 0);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_JNI_GLOBAL) == 1);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_SYSTEM_CLASS) == 2);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_THREAD) == 3);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_STACK_LOCAL) == 4);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_MONITOR) == 5);
  CHECK(refKind(JVMTI_HEAP_REFERENCE_OTHER) == 6);
  CHECK(refHasReferrer(JVMTI_HEAP_REFERENCE_STATIC_FIELD));
  CHECK_FALSE(refHasReferrer(JVMTI_HEAP_REFERENCE_JNI_GLOBAL));
}
