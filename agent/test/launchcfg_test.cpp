#include <string>

#include "doctest.h"
#include "launchcfg.h"

using namespace insp;

TEST_CASE("hook, inc, exc y comentarios") {
  LaunchConfig c = parseLaunchConfig(
      "# planeado por el Inspector\r\n"
      "hook La/B;|m|()V|screen|x.y|this|\n"
      "\n"
      "inc com.x.\n"
      "exc com.x.y.Z;\r\n"
      "  # sangrado\n"
      "hook La/C;|n|()V|screen|x.z||");  // sin salto final
  CHECK(c.hooks == std::vector<std::string>{"La/B;|m|()V|screen|x.y|this|", "La/C;|n|()V|screen|x.z||"});
  CHECK(c.include == std::vector<std::string>{"com.x."});
  CHECK(c.exclude == std::vector<std::string>{"com.x.y.Z;"});
  CHECK(c.badLines == 0);
  CHECK(parseLaunchConfig("").hooks.empty());
}

TEST_CASE("más de 256 hooks: recorta y cuenta") {
  std::string t;
  for (int i = 0; i < 300; i++) t += "hook La/B;|m" + std::to_string(i) + "|()V|screen|x||\n";
  LaunchConfig c = parseLaunchConfig(t);
  CHECK(c.hooks.size() == kLaunchMaxHooks);
  CHECK(c.hooks.back() == "La/B;|m255|()V|screen|x||");
  CHECK(c.badLines == 300 - 256);
}

TEST_CASE("línea desconocida se cuenta") {
  LaunchConfig c = parseLaunchConfig("hookx La/B;|m|()V|c|n||\nfoo bar\ninc\nexc \nhook\ninc a.\n");
  CHECK(c.hooks.empty());
  CHECK(c.include == std::vector<std::string>{"a."});
  CHECK(c.badLines == 5);
}

TEST_CASE("allow call se lee") {
  LaunchConfig c = parseLaunchConfig("inc com.x.\nallow call\nhook La/B;|m|()V|c|n||\n");
  CHECK(c.allowCall);
  CHECK(c.badLines == 0);
  CHECK(c.include == std::vector<std::string>{"com.x."});
  CHECK_FALSE(parseLaunchConfig("inc com.x.\n").allowCall);      // sin la linea: apagado
  CHECK_FALSE(parseLaunchConfig("allow bogus\n").allowCall);  // otra cosa no la enciende
  CHECK(parseLaunchConfig("allow bogus\n").badLines == 1);    // y se cuenta como desconocida
  CHECK(parseLaunchConfig("allow\n").badLines == 1);               // "allow" sin valor: linea invalida
}

TEST_CASE("sangría, tabs y espacios finales") {
  LaunchConfig c = parseLaunchConfig("  hook La/B;|m|()V|screen|x||  \n\tinc\tcom.x. \nexc  a.b. \t\n");
  CHECK(c.hooks == std::vector<std::string>{"La/B;|m|()V|screen|x||"});
  CHECK(c.include == std::vector<std::string>{"com.x."});
  CHECK(c.exclude == std::vector<std::string>{"a.b."});
  CHECK(c.badLines == 0);
}

TEST_CASE("allow intervene se lee; allow otra cosa cuenta como línea mala") {
  LaunchConfig off = parseLaunchConfig("hook La/B;|m|()V|screen|x||\n");
  CHECK_FALSE(off.allowIntervene);
  LaunchConfig c = parseLaunchConfig("allow intervene\r\nallow\tintervene \nallow todo\nallow\nallow intervene ya\n");
  CHECK(c.allowIntervene);
  CHECK(c.badLines == 3);
  CHECK_FALSE(parseLaunchConfig("allow todo\n").allowIntervene);
}

TEST_CASE("watch: se guarda la linea, sin valor es mala, y hay tope") {
  auto c = insp::parseLaunchConfig("watch Lx/Y;|t||\nwatch\n");
  CHECK(c.watches == std::vector<std::string>{"Lx/Y;|t||"});
  CHECK(c.badLines == 1);
  std::string big;
  for (size_t i = 0; i < insp::kLaunchMaxWatches + 3; i++) big += "watch Lx;|a||\n";
  c = insp::parseLaunchConfig(big);
  CHECK(c.watches.size() == insp::kLaunchMaxWatches); CHECK(c.badLines == 3);
}

TEST_CASE("frameworks on enciende los contenedores desde el arranque") {
  LaunchConfig c = parseLaunchConfig("hook La/B;|m|()V|state|state.flow|arg0,this|\nframeworks on\n");
  CHECK(c.frameworks);
  CHECK(c.badLines == 0);
  CHECK_FALSE(parseLaunchConfig("hook La/B;|m|()V|state|state.flow|arg0,this|\n").frameworks);  // sin la linea: apagado
  CHECK_FALSE(parseLaunchConfig("frameworks off\n").frameworks);
  CHECK(parseLaunchConfig("frameworks off\n").badLines == 1);  // otra cosa no la enciende y se cuenta
}

TEST_CASE("nhook y bp pre-armados: se guardan, sin valor son malos, y hay tope") {
  LaunchConfig c = parseLaunchConfig(
      "nhook libcrypto.so|SHA256_Update|x1:64|0|1\n"
      "bp Lcom/x/Auth;|login|(Ljava/lang/String;)Z|-1|3|0|\n"
      "nhook\n");  // sin valor: linea mala
  CHECK(c.nhooks == std::vector<std::string>{"libcrypto.so|SHA256_Update|x1:64|0|1"});
  CHECK(c.bps == std::vector<std::string>{"Lcom/x/Auth;|login|(Ljava/lang/String;)Z|-1|3|0|"});
  CHECK(c.badLines == 1);

  std::string many;
  for (int i = 0; i < 12; i++) many += "nhook lib" + std::to_string(i) + ".so|sym|||1\n";
  LaunchConfig n = parseLaunchConfig(many);
  CHECK(n.nhooks.size() == insp::kLaunchMaxNhooks);
  CHECK(n.badLines == 12 - static_cast<int>(insp::kLaunchMaxNhooks));
}

TEST_CASE("parseNhookLine: campos, rangos y vacios") {
  NhookLine n;
  REQUIRE(parseNhookLine("libcrypto.so|SHA256_Update|x1:64,x2|1|3", n));
  CHECK(n.module == "libcrypto.so"); CHECK(n.loc == "SHA256_Update"); CHECK(n.dump == "x1:64,x2"); CHECK(n.hw); CHECK(n.maxHits == 3);
  REQUIRE(parseNhookLine("libx.so|+0x10a1fc||0|1", n));
  CHECK(n.dump.empty()); CHECK_FALSE(n.hw); CHECK_FALSE(n.all);  // 5 campos (sin all): all = false (compat)
  REQUIRE(parseNhookLine("libcrypto.so|SHA256_Update|x1:64|0|1|1", n));  // 6o campo opcional: all
  CHECK(n.all); CHECK(n.maxHits == 1);
  REQUIRE(parseNhookLine("libcrypto.so|SHA256_Update|x1:64|0|1|0", n));
  CHECK_FALSE(n.all);
  REQUIRE(parseNhookLine("conscrypt/lib64/libcrypto.so|SHA256_Update|x1:64|0|1", n));  // ruta parcial como modulo
  CHECK(n.module == "conscrypt/lib64/libcrypto.so");
  CHECK_FALSE(parseNhookLine("libx.so|+0x10||0", n));         // faltan campos
  CHECK_FALSE(parseNhookLine("|sym||0|1", n));                 // sin modulo
  CHECK_FALSE(parseNhookLine("libx.so|sym||2|1", n));          // hw fuera de 0/1
  CHECK_FALSE(parseNhookLine("libx.so|sym||0|0", n));          // maxHits 0
  CHECK_FALSE(parseNhookLine("libx.so|sym||0|1x", n));         // numero con basura
  CHECK_FALSE(parseNhookLine("libx.so|sym||0|1|2", n));        // all fuera de 0/1
  CHECK_FALSE(parseNhookLine("libx.so|sym||0|1|0|x", n));      // 7 campos: sobra
}

TEST_CASE("parseBpLine: campos, rangos y condicion con barras") {
  BpLine b;
  REQUIRE(parseBpLine("Lcom/x/a;|b|(I)V|42|3|20000|arg0 == \"x|y\"", b));
  CHECK(b.classSig == "Lcom/x/a;"); CHECK(b.method == "b"); CHECK(b.sig == "(I)V");
  CHECK(b.line == 42); CHECK(b.flags == 3); CHECK(b.timeoutMs == 20000u);
  CHECK(b.cond == "arg0 == \"x|y\"");                          // la condicion se queda con el resto
  REQUIRE(parseBpLine("La;|m|()V|-1|0|0|", b));
  CHECK(b.line == -1); CHECK(b.cond.empty());
  CHECK_FALSE(parseBpLine("com.x.A|m|()V|-1|0|0|", b));       // clase sin forma Lx;
  CHECK_FALSE(parseBpLine("La;|m|()V|-1|4|0|", b));           // flags fuera de rango
  CHECK_FALSE(parseBpLine("La;|m|()V|-1|0|600001|", b));      // timeout fuera de rango
  CHECK_FALSE(parseBpLine("La;|m|()V|-1|0", b));              // faltan campos
  CHECK(prearmBpId(0) == 0xFFFF); CHECK(prearmBpId(63) == 0xFFC0);
}
