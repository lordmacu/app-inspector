#include <string>

#include "doctest.h"
#include "httpsniff.h"

using namespace insp;

namespace {
void feed(HttpReqSniffer& s, const std::string& x, bool tls = true) { s.feedWrite((const uint8_t*)x.data(), x.size(), tls); }
}  // namespace

TEST_CASE("peticion partida en 3 escrituras -> una SniffedRequest con host y ruta") {
  HttpReqSniffer s;
  feed(s, "GET /config?x=1 HT");
  CHECK_FALSE(s.takeRequest());
  feed(s, "TP/1.1\r\nHost: 127.0.0.1:4430\r\nAccept: */*\r\n\r");
  CHECK_FALSE(s.takeRequest());
  feed(s, "\n");
  auto r = s.takeRequest();
  REQUIRE(r);
  CHECK(r->method == "GET"); CHECK(r->path == "/config?x=1"); CHECK(r->host == "127.0.0.1:4430");
  CHECK(r->url == "https://127.0.0.1:4430/config?x=1");
  CHECK_FALSE(r->expectContinue);
  CHECK_FALSE(s.takeRequest());
  CHECK_FALSE(s.pipelined());
}

TEST_CASE("sin TLS la URL es http") {
  HttpReqSniffer s;
  feed(s, "GET /a HTTP/1.1\r\nhost: x.com\r\n\r\n", false);
  auto r = s.takeRequest();
  REQUIRE(r);
  CHECK(r->url == "http://x.com/a");
}

TEST_CASE("dos peticiones sin respuesta -> pipelined") {
  HttpReqSniffer s;
  feed(s, "GET /a HTTP/1.1\r\nHost: h\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.pipelined());
  CHECK(s.takeRequest()->path == "/a");
  CHECK(s.takeRequest()->path == "/b");
  s.noteResponseStarted();
  CHECK(s.pipelined());   // pegajoso tras un pipelining
  // keep-alive normal: peticion, respuesta, otra peticion
  HttpReqSniffer k;
  feed(k, "GET /a HTTP/1.1\r\nHost: h\r\n\r\n");
  k.noteResponseStarted();
  feed(k, "GET /b HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK_FALSE(k.pipelined());
}

TEST_CASE("Expect: 100-continue marcado") {
  HttpReqSniffer s;
  feed(s, "POST /u HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\nabc");
  auto r = s.takeRequest();
  REQUIRE(r);
  CHECK(r->expectContinue); CHECK(r->method == "POST");
}

TEST_CASE("cabeceras de mas de 32 KiB: se rinde sin crecer") {
  HttpReqSniffer s;
  feed(s, "GET /a HTTP/1.1\r\nX: ");
  std::string big(100 * 1024, 'a');
  feed(s, big);
  CHECK(s.gaveUp());
  CHECK_FALSE(s.takeRequest());
  feed(s, "\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n\r\n");   // ya no mira nada
  CHECK_FALSE(s.takeRequest());
}

TEST_CASE("cuerpo de la peticion no se confunde con otra peticion") {
  HttpReqSniffer s;
  std::string body = "GET /falsa HTTP/1.1\r\nHost: h\r\n\r\n";   // un cuerpo que parece una peticion
  feed(s, "POST /real HTTP/1.1\r\nHost: h\r\nContent-Length: " + std::to_string(body.size()) + "\r\n\r\n" + body.substr(0, 10));
  feed(s, body.substr(10));
  feed(s, "GET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.takeRequest()->path == "/real");
  CHECK(s.takeRequest()->path == "/otra");
  CHECK_FALSE(s.takeRequest());
}

TEST_CASE("cuerpo chunked se salta") {
  HttpReqSniffer s;
  feed(s, "POST /c HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n");
  feed(s, "1C\r\nGET /falsa HTTP/1.1\r\nH: \r\n\r\n");   // 28 bytes de datos
  feed(s, "\r\n0\r\n\r\nGET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.takeRequest()->path == "/c");
  CHECK(s.takeRequest()->path == "/otra");
  CHECK_FALSE(s.takeRequest());
  CHECK_FALSE(s.gaveUp());
}

TEST_CASE("no HTTP -> se rinde") {
  HttpReqSniffer s;
  feed(s, "\x16\x03\x01 basura que no es http\r\n\r\n");
  CHECK(s.gaveUp());
  CHECK_FALSE(s.takeRequest());
}

TEST_CASE("noteResponseStarted en cada lectura: solo la primera tras la peticion cuenta") {
  HttpReqSniffer s;
  feed(s, "GET /a HTTP/1.1\r\nHost: h\r\n\r\n");
  s.noteResponseStarted(); s.noteResponseStarted(); s.noteResponseStarted();
  feed(s, "GET /b HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK_FALSE(s.pipelined());
}

TEST_CASE("Content-Length y Transfer-Encoding a la vez: gana chunked") {
  HttpReqSniffer s;
  feed(s, "POST /c HTTP/1.1\r\nHost: h\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n");
  feed(s, "3\r\nabc\r\n0\r\n\r\nGET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.takeRequest()->path == "/c");
  CHECK(s.takeRequest()->path == "/otra");
  CHECK_FALSE(s.gaveUp());
}

TEST_CASE("linea de tamano de chunk partida entre escrituras") {
  HttpReqSniffer s;
  feed(s, "POST /c HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n1");
  feed(s, "C");
  feed(s, "\r");
  feed(s, "\nGET /falsa HTTP/1.1\r\nH: \r\n\r\n\r\n0\r\n\r\nGET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.takeRequest()->path == "/c");
  CHECK(s.takeRequest()->path == "/otra");
  CHECK_FALSE(s.takeRequest());
}

TEST_CASE("trailers no vacios se saltan") {
  HttpReqSniffer s;
  feed(s, "POST /c HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n0\r\nX-T: 1\r\nY-T: 2\r\n\r\n");
  feed(s, "GET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(s.takeRequest()->path == "/c");
  CHECK(s.takeRequest()->path == "/otra");
  CHECK_FALSE(s.gaveUp());
}

TEST_CASE("Content-Length repetido: igual se acepta, distinto se rinde") {
  HttpReqSniffer a;
  feed(a, "POST /c HTTP/1.1\r\nHost: h\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nabGET /otra HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK(a.takeRequest()->path == "/c");
  CHECK(a.takeRequest()->path == "/otra");
  HttpReqSniffer b;
  feed(b, "POST /c HTTP/1.1\r\nHost: h\r\nContent-Length: 2\r\nContent-Length: 5\r\n\r\nab");
  CHECK(b.gaveUp());
  CHECK_FALSE(b.takeRequest());
}

TEST_CASE("CONNECT y Upgrade se marcan y cortan el seguimiento") {
  HttpReqSniffer a;
  feed(a, "CONNECT x.com:443 HTTP/1.1\r\nHost: x.com:443\r\n\r\n\x16\x03\x01 tunel");
  auto r = a.takeRequest();
  REQUIRE(r);
  CHECK(r->tunnelOrUpgrade);
  CHECK(a.gaveUp());
  HttpReqSniffer b;
  feed(b, "GET /ws HTTP/1.1\r\nHost: h\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n");
  r = b.takeRequest();
  REQUIRE(r);
  CHECK(r->tunnelOrUpgrade);
  HttpReqSniffer c;
  feed(c, "GET /a HTTP/1.1\r\nHost: h\r\n\r\n");
  CHECK_FALSE(c.takeRequest()->tunnelOrUpgrade);
}
