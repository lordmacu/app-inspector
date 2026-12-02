#include "apimethods.h"

#include "doctest.h"

using namespace insp;

namespace {
MethodOut m(const char* cls, const char* name, const char* sig, uint32_t mods = 0) { return MethodOut{cls, name, sig, mods}; }
}  // namespace

TEST_CASE("heredados no repiten nombre+firma") {
  std::vector<MethodOut> decl{m("LC;", "sumar", "(II)I"), m("LC;", "toString", "()Ljava/lang/String;")};
  std::vector<MethodOut> inh{
      m("Ljava/lang/Object;", "toString", "()Ljava/lang/String;"),  // repite (declarado gana): se descarta
      m("Ljava/lang/Object;", "hashCode", "()I"),
  };
  auto out = mergeInherited(decl, inh);
  // No aparece el toString heredado de Object.
  int toStringObj = 0, hashCode = 0;
  for (auto& x : out) {
    if (x.name == "toString" && x.cls == "Ljava/lang/Object;") toStringObj++;
    if (x.name == "hashCode") hashCode++;
  }
  CHECK(toStringObj == 0);
  CHECK(hashCode == 1);
  CHECK(out.size() == 3);  // sumar, toString(C), hashCode
}

TEST_CASE("entre heredados gana la superclase más cercana") {
  std::vector<MethodOut> inh{m("LBase;", "f", "()V"), m("LObject;", "f", "()V")};
  auto out = mergeInherited({}, inh);
  CHECK(out.size() == 1);
  CHECK(out[0].cls == "LBase;");  // la primera (mas cercana) gana
}

TEST_CASE("orden estable: clase, nombre, firma") {
  std::vector<MethodOut> decl{
      m("LC;", "sumar", "(JJ)J"),
      m("LC;", "sumar", "(II)I"),
      m("LC;", "abrir", "()V"),
  };
  std::vector<MethodOut> inh{m("Ljava/lang/Object;", "hashCode", "()I")};
  auto out = mergeInherited(decl, inh);
  REQUIRE(out.size() == 4);
  // Clase "LC;" < "Ljava/lang/Object;"; dentro de LC: abrir < sumar; sumar (II)I < (JJ)J.
  CHECK(out[0].name == "abrir");
  CHECK(out[1].name == "sumar"); CHECK(out[1].sig == "(II)I");
  CHECK(out[2].name == "sumar"); CHECK(out[2].sig == "(JJ)J");
  CHECK(out[3].cls == "Ljava/lang/Object;"); CHECK(out[3].name == "hashCode");
}
