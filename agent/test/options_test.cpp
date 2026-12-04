#include "doctest.h"
#include "options.h"

TEST_CASE("opciones completas") {
  auto o = insp::parseOptions("uid=10213;proc=com.x;trace=1");
  CHECK(o.uid == 10213);
  CHECK(o.process == "com.x");
  CHECK(o.traceFromStart);
}
TEST_CASE("prefijos de include desde el launch") {
  auto o = insp::parseOptions("uid=1;proc=a.b;trace=1;inc=com.a.,$Proxy,,x.y");
  CHECK(o.include == std::vector<std::string>{"com.a.", "$Proxy", "x.y"});
  CHECK(insp::parseOptions("uid=1;proc=a.b").include.empty());
}
TEST_CASE("falta uid") {
  auto o = insp::parseOptions("proc=com.x");
  CHECK(o.uid == -1);
  CHECK(o.process == "com.x");
  CHECK_FALSE(o.traceFromStart);
}
TEST_CASE("claves desconocidas y uid invalido") {
  auto o = insp::parseOptions("foo=bar;uid=12x;trace=0;proc=a.b");
  CHECK(o.uid == -1);
  CHECK(o.process == "a.b");
  CHECK_FALSE(o.traceFromStart);
  CHECK(insp::parseOptions("").uid == -1);
  CHECK(insp::parseOptions("uid=;proc=").uid == -1);
}

#include "server.h"

TEST_CASE("payload de CMD_FILTERS") {
  // include ["a."], exclude ["bc", ""]
  const uint8_t ok[] = {1, 0, 2, 0, 0, 0, 'a', '.', 2, 0, 2, 0, 0, 0, 'b', 'c', 0, 0, 0, 0};
  std::vector<std::string> inc, exc;
  REQUIRE(insp::parseFilters(ok, sizeof ok, inc, exc));
  CHECK(inc == std::vector<std::string>{"a."});
  CHECK(exc == std::vector<std::string>{"bc", ""});
  CHECK_FALSE(insp::parseFilters(ok, sizeof ok - 1, inc, exc));  // str cortado
  const uint8_t big[] = {1, 0, 0xff, 0xff, 0xff, 0xff, 'a', 0, 0};  // longitud fuera de rango
  CHECK_FALSE(insp::parseFilters(big, sizeof big, inc, exc));
  const uint8_t extra[] = {0, 0, 0, 0, 9};  // basura al final
  CHECK_FALSE(insp::parseFilters(extra, sizeof extra, inc, exc));
}

TEST_CASE("opcion exc: por defecto 1; 0, 1 y 2 validos; otros valores se ignoran") {
  CHECK(insp::parseOptions("uid=1;proc=a;trace=0").exc == 1);
  CHECK(insp::parseOptions("uid=1;proc=a;trace=0;exc=0").exc == 0);
  CHECK(insp::parseOptions("uid=1;proc=a;trace=0;exc=2").exc == 2);
  CHECK(insp::parseOptions("uid=1;proc=a;trace=0;exc=9").exc == 1);
  CHECK(insp::parseOptions("uid=1;proc=a;exc=x;trace=1").exc == 1);
}

TEST_CASE("opcion memcap: vacia por defecto; guarda el nombre del modulo") {
  CHECK(insp::parseOptions("uid=1;proc=a;trace=0").memCapModule.empty());
  CHECK(insp::parseOptions("uid=1;proc=a;memcap=libapp2_.so").memCapModule == "libapp2_.so");
}

TEST_CASE("opciones de medicion hooks= y stats=: por defecto ganchos si, estadisticas no") {
  auto d = insp::parseOptions("uid=1;proc=a;trace=0");
  CHECK(d.hooks);
  CHECK_FALSE(d.stats);
  auto o = insp::parseOptions("uid=1;proc=a;trace=0;hooks=0;stats=1");
  CHECK_FALSE(o.hooks);
  CHECK(o.stats);
  CHECK(insp::parseOptions("uid=1;proc=a;hooks=x;stats=9").hooks);
  CHECK_FALSE(insp::parseOptions("uid=1;proc=a;hooks=x;stats=9").stats);
}
TEST_CASE("cfg=") {
  auto o = insp::parseOptions("uid=1;proc=a.b;trace=0;exc=2;inc=a.;cfg=/data/local/tmp/inspectord/launch-a.b.cfg");
  CHECK(o.cfgPath == "/data/local/tmp/inspectord/launch-a.b.cfg");
  CHECK(o.include == std::vector<std::string>{"a."});
  CHECK(insp::parseOptions("uid=1;proc=a.b").cfgPath.empty());
}

TEST_CASE("webviewdbg apagado por defecto") {
  CHECK_FALSE(insp::parseOptions("uid=1;proc=a.b").webviewDbg);
  CHECK(insp::parseOptions("uid=1;proc=a.b;webviewdbg=1").webviewDbg);
  CHECK_FALSE(insp::parseOptions("uid=1;proc=a.b;webviewdbg=0").webviewDbg);
}

TEST_CASE("nativetls apagado por defecto") {
  CHECK_FALSE(insp::parseOptions("uid=1;proc=a.b").nativeTls);
  CHECK(insp::parseOptions("uid=1;proc=a.b;nativetls=1").nativeTls);
  CHECK_FALSE(insp::parseOptions("uid=1;proc=a.b;nativetls=2").nativeTls);
}
TEST_CASE("main=1 incluye el hilo principal; compuerta por hilo") {
  CHECK(insp::parseOptions("uid=0;proc=x;trace=1;main=1").traceMain);
  CHECK_FALSE(insp::parseOptions("uid=0;proc=x;trace=1").traceMain);
  CHECK(insp::shouldSkipThread(false, 100, 100));
  CHECK_FALSE(insp::shouldSkipThread(false, 101, 100));
  CHECK_FALSE(insp::shouldSkipThread(true, 100, 100));
}
