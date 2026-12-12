#include "apiclasses.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("nameMatches: subcadena del nombre con puntos; solo clases L...;") {
  CHECK(nameMatches("Lcom/module/net/GetRecommendsResult;", "Result"));
  CHECK(nameMatches("Lcom/module/net/GetRecommendsResult;", "com.module.net"));  // casa con puntos, no con '/'
  CHECK_FALSE(nameMatches("Lcom/module/net/GetRecommendsResult;", "com/module"));
  CHECK_FALSE(nameMatches("Lcom/module/bean/Channel;", "Result"));
  CHECK_FALSE(nameMatches("[Lcom/module/net/GetRecommendsResult;", "Result"));  // arrays fuera
  CHECK_FALSE(nameMatches("I", "I"));                                           // primitivos fuera
  CHECK_FALSE(nameMatches("", "Result"));
}

TEST_CASE("libExcluded: prefijos de framework/libs grandes; no la app") {
  CHECK(libExcluded("Landroidx/room/Room;"));
  CHECK(libExcluded("Lcom/google/gson/Gson;"));
  CHECK(libExcluded("Lkotlin/Unit;"));
  CHECK(libExcluded("Lanet/channel/Session;"));
  CHECK(libExcluded("Ljava/lang/String;"));
  CHECK(libExcluded("Lmiui/process/IActivityChangeListener;"));          // vendor/ROM
  CHECK(libExcluded("Lcom/miui/whetstone/server/IWhetstoneActivityManager;"));
  CHECK_FALSE(libExcluded("Lcom/module/net/GetRecommendsResult;"));  // código de la app: no se excluye
  CHECK_FALSE(libExcluded("La8/f1;"));                               // paquete ofuscado corto de la app
  CHECK_FALSE(libExcluded("[Landroidx/room/Room;"));                 // no es clase L...;
  // la propia app no se excluye aunque su paquete caiga bajo un prefijo de librería (antes: nameContains no veía NADA de ella)
  CHECK(libExcluded("Lorg/telegram/tgnet/TLRPC;", "org.telegram.messenger"));  // otro paquete org.* (aunque sea del mismo autor): sí
  CHECK_FALSE(libExcluded("Lorg/telegram/messenger/SendResult;", "org.telegram.messenger"));
  CHECK_FALSE(libExcluded("Lcom/xiaomi/smarthome/net/Result;", "com.xiaomi.smarthome"));
  CHECK(libExcluded("Lcom/xiaomi/push/Result;", "com.xiaomi.smarthome"));             // librería de otro paquete xiaomi
  CHECK(libExcluded("Lorg/telegram/messengerX/A;", "org.telegram.messenger"));      // prefijo de paquete, no de texto
}

TEST_CASE("libPrefixed: la consulta pide explícitamente un prefijo de librería") {
  CHECK(libPrefixed("org.telegram"));
  CHECK(libPrefixed("com.google.android.youtube"));
  CHECK_FALSE(libPrefixed("Result"));
  CHECK_FALSE(libPrefixed("com.module.net"));
}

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

TEST_CASE("methodMatches: retorno (modo 1) y nombre exacto (modo 3)") {
  CHECK(methodMatches(MODE_RETURNS, "a", "(I)[B", "[B"));
  CHECK_FALSE(methodMatches(MODE_RETURNS, "[B", "(I)V", "[B"));
  CHECK(methodMatches(MODE_DECLARES, "mkSumStrings", "(Ljava/lang/String;Ljava/lang/String;)J", "mkSumStrings"));
  CHECK(methodMatches(MODE_DECLARES, "mkSumStrings", "()V", "mkSumStrings"));  // sin argumentos tambien
  CHECK_FALSE(methodMatches(MODE_DECLARES, "mkSumStringsX", "()V", "mkSumStrings"));  // un prefijo no casa
  CHECK_FALSE(methodMatches(MODE_DECLARES, "kSumStrings", "()V", "mkSumStrings"));
  CHECK_FALSE(methodMatches(MODE_IMPLEMENTS, "a", "()V", "a"));
  CHECK(methodMatches(MODE_ALL, "cualquiera", "()V", ""));  // modo 5: casa todo (volcado de clases inApp)
  CHECK(methodMatches(MODE_ALL, "x", "(I)Ljava/lang/String;", "ignorado"));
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

TEST_CASE("pagina anotada: prefijo contiguo, sin duplicar tras una clase grande") {
  const size_t budget = 16 * 1024;
  // coincidencias en orden: A (6000), B grande (11000), C chica (100)
  std::vector<size_t> hits = {6000, 11000, 100};
  size_t bytes = 0;
  size_t cursor = hits.size();
  std::vector<size_t> page;
  for (size_t i = 0; i < hits.size(); i++) {
    if (!admitAnnotated(bytes, hits[i], page.empty(), budget)) { cursor = i; break; }  // igual que enumClasses: se para, no se salta
    bytes += hits[i];
    page.push_back(i);
  }
  CHECK(page == std::vector<size_t>{0});  // C no se cuela detras de B
  CHECK(cursor == 1);                     // la siguiente pagina empieza en B: sin duplicar A ni C
  CHECK(admitAnnotated(0, 12 * 1024, true, budget));  // la primera siempre entra
}

TEST_CASE("clipHit: un hit enorme se recorta y lo quitado queda declarado") {
  ClassHit h;
  h.sig = "La;";
  h.super = "Lb;";
  for (int i = 0; i < 400; i++) h.interfaces.push_back("Lcom/ejemplo/Interfaz" + std::to_string(i) + ";");
  for (int i = 0; i < 100; i++) h.anns.push_back({1, "m" + std::to_string(i) + "()V", std::string(250, 'x')});
  REQUIRE(hitBytes(h) > 12 * 1024);
  CHECK(clipHit(h, 12 * 1024));
  CHECK(hitBytes(h) <= 12 * 1024);
  REQUIRE_FALSE(h.anns.empty());
  CHECK(h.anns.back().kind == 4);
  CHECK(h.anns.back().text.find("omitidos") != std::string::npos);
  ClassHit small;
  small.sig = "La;";
  CHECK_FALSE(clipHit(small, 12 * 1024));
  CHECK(small.anns.empty());
}

TEST_CASE("clipHit: los marcadores no impiden quitar anotaciones y se conservan") {
  ClassHit h;
  h.sig = "La;";
  h.super = "Lb;";
  for (int i = 0; i < 20; i++) h.methods.push_back({"m" + std::to_string(i), "()V"});
  for (int i = 0; i < 60; i++) h.anns.push_back({1, "m()V", std::string(250, 'x')});
  h.anns.push_back({4, "", "40 anotaciones mas omitidas"});
  h.anns.push_back({5, "", "plazo agotado"});
  const size_t methodsBefore = h.methods.size();
  CHECK(clipHit(h, 8 * 1024));
  CHECK(hitBytes(h) <= 8 * 1024);
  CHECK(h.methods.size() == methodsBefore);  // las firmas de metodo se salvan quitando anotaciones
  int k4 = 0, k5 = 0, ordinary = 0;
  for (const AnnHit& a : h.anns) (a.kind == 4 ? k4 : a.kind == 5 ? k5 : ordinary)++;
  CHECK(k5 == 1);
  CHECK(k4 == 2);  // el original + el de este recorte
  CHECK(ordinary < 60);
}

TEST_CASE("clipHit: miles de metodos e interfaces, sin reescanear en cada expulsion") {
  ClassHit h;
  h.sig = "La;";
  h.super = "Lb;";
  for (int i = 0; i < 30000; i++) h.methods.push_back({"metodo" + std::to_string(i), "(Ljava/lang/String;)V"});
  for (int i = 0; i < 30000; i++) h.interfaces.push_back("Lcom/x/I" + std::to_string(i) + ";");
  CHECK(clipHit(h, 12 * 1024));  // con O(n^2) esto tardaria minutos
  CHECK(hitBytes(h) <= 12 * 1024);
}

TEST_CASE("clipHit: si los campos fijos no caben, diagnostico acotado") {
  ClassHit h;
  h.sig = "L" + std::string(20000, 'a') + ";";
  h.super = "L" + std::string(20000, 'b') + ";";
  h.methods.push_back({"m", "()V"});
  h.anns.push_back({5, "", "plazo agotado"});
  h.anns.push_back(reflectErrorMarker(3));
  CHECK(clipHit(h, 12 * 1024));
  CHECK(hitBytes(h) <= 12 * 1024);
  CHECK(h.methods.empty());
  int k5 = 0;
  for (const AnnHit& m : h.anns) k5 += m.kind == 5;
  int k6 = 0;
  for (const AnnHit& m : h.anns) k6 += m.kind == 6;
  CHECK(k5 == 1);  // el marcador de timeout sobrevive al fallback
  CHECK(k6 == 1);  // y el de error de reflexion: una clase devuelta solo por un fallo sigue distinguiendose de "no casa"
  REQUIRE_FALSE(h.anns.empty());
  CHECK(h.anns.back().kind == 4);
}

TEST_CASE("fallos de reflexion: marcador kind 6 y la clase se devuelve como diagnostico") {
  // getDeclaredMethods lanzando NoClassDefFoundError, o PushLocalFrame fallando, dejan errors > 0 y ninguna anotacion confirmada
  AnnHit m = reflectErrorMarker(2);
  CHECK(m.kind == 6);
  CHECK(m.text.find("2 llamada(s)") != std::string::npos);
  CHECK(m.text.find("causa no determinada") != std::string::npos);
  CHECK(annKeep(false, false, 2));      // sin coincidencias pero con fallos: se devuelve (no desaparece en silencio)
  CHECK(annKeep(true, false, 1));       // coincidencia parcial + fallos
  CHECK_FALSE(annKeep(false, false, 0));  // no casa y se inspecciono entera: no se devuelve
  // el marcador kind 6 sobrevive al recorte como cualquier aviso
  ClassHit h;
  h.sig = "La;";
  h.super = "Lb;";
  for (int i = 0; i < 80; i++) h.anns.push_back({1, "m()V", std::string(250, 'x')});
  h.anns.push_back(reflectErrorMarker(1));
  CHECK(clipHit(h, 8 * 1024));
  int k6 = 0;
  for (const AnnHit& a : h.anns) k6 += a.kind == 6;
  CHECK(k6 == 1);
}

TEST_CASE("clipText no corta entre los dos grupos de un par sustituto (UTF-8 modificado)") {
  std::string s(10, 'a');
  s += "\xED\xA0\xBD\xED\xB8\x80";  // U+1F600 como par sustituto
  CHECK(clipText(s, 13) == std::string(10, 'a'));  // corte entre alto y bajo: se retira el par entero
  CHECK(clipText(s, 16) == s);
}
