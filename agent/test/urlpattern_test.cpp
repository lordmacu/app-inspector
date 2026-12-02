#include <cstdlib>
#include <fstream>
#include <string>

#include "doctest.h"
#include "urlpattern.h"

using namespace insp;

// tools/native-test.ps1 sube urlpatterns.txt a INSPECTOR_TEST_DATA (los mismos casos que UrlPatternTest de Kotlin).
TEST_CASE("urlpatterns.txt") {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::string path = std::string(dir ? dir : "/data/local/tmp/agent_test_data") + "/urlpatterns.txt";
  std::ifstream in(path);
  REQUIRE_MESSAGE(in.good(), "falta " << path);
  int n = 0;
  for (std::string line; std::getline(in, line);) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    bool ok = line.rfind("ok ", 0) == 0, no = line.rfind("no ", 0) == 0;
    if (!ok && !no) continue;
    size_t sp = line.find(' ', 3);
    REQUIRE_MESSAGE(sp != std::string::npos, line);
    std::string pat = line.substr(3, sp - 3), url = line.substr(sp + 1);
    CHECK_MESSAGE(urlMatches(pat, url) == ok, line);
    n++;
  }
  CHECK(n >= 20);
}

TEST_CASE("patternMayMatchHost") {
  CHECK(patternMayMatchHost("*/config", "127.0.0.1:4430"));
  CHECK(patternMayMatchHost("*", "x.com:443"));
  CHECK(patternMayMatchHost("https://*.ejemplo.com/*", "api.ejemplo.com:443"));
  CHECK_FALSE(patternMayMatchHost("https://*.ejemplo.com/*", "otro.com:443"));
  CHECK(patternMayMatchHost("https://API.ejemplo.com/x", "api.ejemplo.com:443"));
  CHECK(patternMayMatchHost("https://127.0.0.1:4430/config", "127.0.0.1:4430"));
  CHECK_FALSE(patternMayMatchHost("https://127.0.0.1:4430/config", "127.0.0.1:4431"));
  CHECK(patternMayMatchHost("https://raw.githubusercontent.com/*", "raw.githubusercontent.com:443"));
  CHECK(patternMayMatchHost("http*://x.com/a", "x.com:443"));
  CHECK_FALSE(patternMayMatchHost("ftp*", "x.com:21"));
  CHECK_FALSE(patternMayMatchHost("sin-comodin", "x.com:443"));
}

TEST_CASE("patron vacio, autoridad que no cruza la ruta y sin puerto") {
  CHECK_FALSE(urlMatches("", "https://x.com/a"));
  CHECK(urlMatches("", ""));
  CHECK(urlMatches("https://*", "https://x.com/a/b?q=1"));
  CHECK_FALSE(urlMatches("https://*/config", "https://evil.com/a/config"));
  CHECK_FALSE(patternMayMatchHost("", "x.com:443"));
  // sin puerto en un lado se compara solo el host
  CHECK(patternMayMatchHost("https://127.0.0.1:4430/config", "127.0.0.1"));
  CHECK(patternMayMatchHost("https://api.ejemplo.com/*", "api.ejemplo.com"));
  CHECK(patternMayMatchHost("https://api.ejemplo.com/*", "api.ejemplo.com:8443"));
  CHECK_FALSE(patternMayMatchHost("https://api.ejemplo.com/*", "evil.com"));
  CHECK_FALSE(patternMayMatchHost("https://*.ejemplo.com/*", "evil.com:443"));
  CHECK(patternMayMatchHost("https://*", "cualquiera.com:443"));
  CHECK(patternMayMatchHost("https://[::1]:443/x", "[::1]:443"));
  CHECK(patternMayMatchHost("https://[::1]/x", "[::1]"));
}

TEST_CASE("una URL de mas de 8 KiB no coincide con nada") {
  std::string big = "https://x.com/" + std::string(9000, 'a');
  CHECK_FALSE(urlMatches("*", big));
  CHECK_FALSE(urlMatches("https://x.com/*", big));
  CHECK(urlMatches("https://x.com/*", "https://x.com/" + std::string(100, 'a')));
}
