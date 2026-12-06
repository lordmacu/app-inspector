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

TEST_CASE("pickClassByName: con onlyIface la exacta tambien debe ser interfaz antes de preferir loader") {
  bool amb = false;
  // clase concreta de la app con el mismo nombre que la interfaz de otro loader
  std::vector<ClassCand> cs{{"Lcom/v/I;", 0x200, false}, {"Lcom/v/I;", 0, true}};
  CHECK(pickClassByName(cs, "com.v.I", true, amb) == 0);
  // assignable acepta cualquiera y prefiere la de la app
  CHECK(pickClassByName(cs, "com.v.I", false, amb) == 1);
}

TEST_CASE("anotaciones: tipo, filtro por subcadena, recorte de texto y member por kind") {
  CHECK(annType("@fixture.api.Firma(value=X-Sign)") == "fixture.api.Firma");
  CHECK(annType("@a.B()") == "a.B");
  CHECK(annType("sin arroba") == "");
  CHECK(annMatches("@retrofit2.http.POST(value=/api/sign)", "retrofit2.http."));
  CHECK(annMatches("@com.google.gson.annotations.SerializedName(value=x)", "SerializedName"));
  CHECK_FALSE(annMatches("@a.B(value=SerializedName)", "SerializedName"));  // solo el nombre del tipo, no el valor
  CHECK(annMatches("@a.B()", "*"));
  CHECK(clipText(std::string(300, 'a')).size() == 256);
  CHECK(clipText("corto") == "corto");
  std::string u(255, 'a');
  u += "Ã©";  // la e con tilde cruza el limite 256: no se parte a medias
  CHECK(clipText(u).size() == 255);
  CHECK(annMember(0, "", "", 0) == "");
  CHECK(annMember(1, "m", "(I)V", 0) == "m(I)V");
  CHECK(annMember(2, "f", "Ljava/lang/String;", 0) == "f:Ljava/lang/String;");
  CHECK(annMember(3, "m", "(I)V", 1) == "m(I)V#1");
}

TEST_CASE("hitBytes: las anotaciones entran en el presupuesto") {
  ClassHit h;
  h.sig = "La;";
  h.super = "Lb;";
  size_t base = hitBytes(h);
  h.anns.push_back({1, "m()V", "@a.B()"});
  CHECK(hitBytes(h) == base + 4 + 6 + 50);
}

TEST_CASE("presupuesto sobre el JSON escapado, y cursor de timeout") {
  CHECK(jsonLen("ab") == 2);
  CHECK(jsonLen("a\"b\\") == 6);
  CHECK(jsonLen("\n") == 6);
  CHECK(jsonLen("\xC3\xA9") == 6);  // no ASCII: peor caso 3 por byte
  AnnHit a{3, "m", std::string(256, '"')};  // 256 comillas escapan a 512
  CHECK(annBytes(a) == 1 + 512 + 50);
  CHECK(timeoutCursor(false, 7, 40) == 40);  // sin omision previa: reanudar en la clase actual
  CHECK(timeoutCursor(true, 7, 40) == 7);    // ya se omitio una coincidencia: no saltarla
}
