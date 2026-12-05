#include "apiclasses.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("returnMatches: casa el retorno tras ')'") {
  CHECK(returnMatches("(I)[B", "[B"));
  CHECK_FALSE(returnMatches("(I)V", "[B"));
  CHECK(returnMatches("()Ljava/lang/String;", "Ljava/lang/String;"));
}

TEST_CASE("armable: nativo/abstracto/bridge/sintético no son armables") {
  CHECK(armable(ACC_PUBLIC));
  CHECK_FALSE(armable(ACC_ABSTRACT));
  CHECK_FALSE(armable(ACC_NATIVE));
  CHECK_FALSE(armable(ACC_BRIDGE));
  CHECK_FALSE(armable(ACC_SYNTHETIC));
}

TEST_CASE("hitBytes: estima el JSON (clase + interfaces + métodos + contadores)") {
  ClassHit h;
  h.sig = "La;";    // 3
  h.super = "Lb;";  // 3
  CHECK(hitBytes(h) == 3 + 3 + 50 + 4);
  h.interfaces = {"Lc;"};
  h.methods = {{"m", "()[B"}};
  CHECK(hitBytes(h) == 60 + (3 + 3) + (1 + 4 + 22));
}

TEST_CASE("pickClassByName: exacta prefiere el loader de la app; el sufijo ambiguo no se elige al azar") {
  bool amb = false;
  // exacta duplicada (plugin primero, app despues): gana la de la app
  std::vector<ClassCand> dup{{"Lcom/v/Base;", 0, false}, {"Lcom/v/Base;", 0, true}};
  CHECK(pickClassByName(dup, "com.v.Base", false, amb) == 1);
  CHECK_FALSE(amb);
  // exacta gana al sufijo
  std::vector<ClassCand> ex{{"Lx/Base;", 0, true}, {"Lcom/v/Base;", 0, false}};
  CHECK(pickClassByName(ex, "com.v.Base", false, amb) == 1);
  // dos homonimos por sufijo, ninguno exacto: ambiguo en assignable
  std::vector<ClassCand> two{{"La/Base;", 0, true}, {"Lb/Base;", 0, true}};
  CHECK(pickClassByName(two, "z.Base", false, amb) == -1);
  CHECK(amb);
  // el ambito preferido (app) desambigua: uno en la app y otro fuera
  std::vector<ClassCand> scope{{"La/Base;", 0, false}, {"Lb/Base;", 0, true}};
  CHECK(pickClassByName(scope, "z.Base", false, amb) == 1);
  CHECK_FALSE(amb);
  // la misma firma en dos loaders no es ambiguedad
  std::vector<ClassCand> same{{"La/Base;", 0, true}, {"La/Base;", 0, true}};
  CHECK(pickClassByName(same, "z.Base", false, amb) == 0);
  // implements: exige interfaz (0x200) y mantiene elegir sin error
  std::vector<ClassCand> ifs{{"La/I;", 0, true}, {"Lb/I;", 0x200, false}, {"Lc/I;", 0x200, false}};
  CHECK(pickClassByName(ifs, "z.I", true, amb) == 1);
  CHECK_FALSE(amb);
  CHECK(pickClassByName(ifs, "z.Nada", true, amb) == -1);
  CHECK_FALSE(amb);
}
