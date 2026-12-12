#include "doctest.h"
#include "memcapfilter.h"
#include <cstring>
#include <string>

using namespace insp;

static bool http(const std::string& s) { return looksLikeHttp(s.data(), s.size()); }
static bool out(const std::string& s) { return httpOutgoing(s.data(), s.size()); }
static bool p2p(const std::string& s) { return looksLikeP2P(s.data(), s.size()); }

TEST_CASE("looksLikeHttp: HTTP/1, JSON (HTTP/2) y basura") {
  // Peticiones/respuestas HTTP/1 clasicas.
  CHECK(http("GET /v3/client HTTP/1.1\r\nHost: x\r\n\r\n"));
  CHECK(http("POST /movie-variants HTTP/1.1\r\n\r\n"));
  CHECK(http("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n"));

  // HTTP/2 (Cronet) mueve el claro como JSON: eso es lo que queremos capturar.
  CHECK(http("{\"movieId\":123,\"variants\":[]}"));
  CHECK(http("  [{\"id\":1}]"));                 // JSON tras espacios
  CHECK(http("{\"grantId\":\"abc\"}"));          // antes se descartaba; ahora casa

  // Linea de peticion no al offset 0 (headers movidos en bloque): casa por la ventana.
  CHECK(http("algo previo\nPOST /x HTTP/1.1\r\n"));

  // Un metodo al inicio basta (señal fuerte de peticion, aunque la version no quepa en el preview).
  CHECK(http("POST /algo que sigue sin la version aun"));

  // Basura que no es ni HTTP ni JSON (no empieza por metodo ni por `{`/`[`).
  CHECK_FALSE(http("solo texto plano cualquiera 123"));
  CHECK_FALSE(http("nada de metodos ni llaves aqui dentro"));
  CHECK_FALSE(http("corto"));                    // < 12 bytes
  CHECK_FALSE(looksLikeHttp(nullptr, 0));
}

TEST_CASE("httpOutgoing: respuesta = entrante; peticion/JSON = saliente") {
  CHECK(out("GET / HTTP/1.1\r\n"));
  CHECK(out("POST /x HTTP/1.1\r\n"));
  CHECK(out("{\"movieId\":123}"));               // JSON suelto: saliente por heuristica
  CHECK_FALSE(out("HTTP/1.1 200 OK\r\n"));
  // Response-envelope del portal (HTTP/2): status+headers dentro del JSON -> entrante, aunque no haya linea de estado HTTP/1.
  CHECK_FALSE(out("{\"body\":\"{}\",\"headers\":\"content-type: application/json\",\"status\":\"200\"}"));
  CHECK(out("{\"apkVersion\":\"54605\",\"portalCode\":\"exampleod\"}"));  // request-envelope: saliente
  // Envelope real: claves en orden alfabetico, el cuerpo (KB) va PRIMERO y status/headers quedan pasados los 512 bytes.
  const std::string big = "{\"body\":\"{\\\"returnCode\\\":\\\"0\\\",\\\"data\\\":\\\"" + std::string(4096, 'x') +
                          "\\\"}\",\"data\":\"{}\",\"err\":\"0\",\"headers\":\"content-type: application/json\",\"status\":\"200\"}";
  CHECK_FALSE(out(big));
  CHECK_FALSE(out("  {\"returnCode\":\"0\",\"errorMessage\":\"ok\",\"data\":{}}"));  // cuerpo suelto ya descifrado
  CHECK(out("{\"bodyless\":1}"));                                                     // solo el prefijo exacto {"body":
}

TEST_CASE("looksLikeP2P: control P2P (ruido) vs request real") {
  // Frames de control P2P: pasan looksLikeHttp (abren JSON) pero son la "reproduccion", no la "vista".
  CHECK(p2p("{\"peer_id\":\"abc\",\"x\":1}"));
  CHECK(p2p("{\"center_ip\":\"10.0.0.1\"}"));
  CHECK(p2p("{\"topic\":\"file\",\"n\":2}"));
  CHECK(p2p("POST /track HTTP/1.1\r\nHost: node.peer\r\n\r\n"));   // host *.peer
  CHECK(p2p("algo previo {\"peer_id\":\"z\"}"));                   // marcador no al offset 0

  // Reproduccion (media/stream): tambien es ruido, no la vista.
  CHECK(p2p("{\"play_url\":\"mem://127.0.0.1:42419\",\"title\":\"X\"}"));  // prep de media (proxy local)
  CHECK(p2p("{\"err\":\"0\",\"event\":\"media_prepared\",\"instance\":\"0\"}"));
  CHECK(p2p("HTTP/1.1 206 Partial Content\r\nContent-Type: video/MP2T\r\n\r\n"));  // segmento
  CHECK(p2p("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\n\r\n"));  // playlist

  // Requests/responses reales del portal y de la VISTA: NO deben casar (si no, perdemos lo que queremos).
  CHECK_FALSE(p2p("GET /v3/client HTTP/1.1\r\nHost: dcs.example.com\r\n\r\n"));
  CHECK_FALSE(p2p("{\"movieId\":123,\"variants\":[]}"));
  CHECK_FALSE(p2p("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n"));
  CHECK_FALSE(p2p("{\"apkVersion\":\"54605\",\"appId\":\"com.example.app4b\",\"portalCode\":\"exampleod\"}"));
  CHECK_FALSE(p2p("{\"data\":{\"groupList\":[{\"groupName\":\"Group A\"}]},\"returnCode\":\"0\"}"));
  CHECK_FALSE(p2p("{\"returnCode\":\"0\",\"data\":{\"freeProductList\":[{\"preAuthDays\":4}]}}"));
  CHECK_FALSE(p2p("corto"));
  CHECK_FALSE(looksLikeP2P(nullptr, 0));
}
