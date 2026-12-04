#include "doctest.h"
#include "memcapfilter.h"
#include <cstring>
#include <string>

using namespace insp;

static bool http(const std::string& s) { return looksLikeHttp(s.data(), s.size()); }
static bool out(const std::string& s) { return httpOutgoing(s.data(), s.size()); }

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
}
