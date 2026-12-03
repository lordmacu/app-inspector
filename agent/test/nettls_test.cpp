#include <cstring>
#include "doctest.h"
#include "nettls.h"
#include "wire.h"

TEST_CASE("trama del claro nativo: HOOK con objId = SSL* y BYTES") {
  std::vector<uint8_t> f;
  const uint8_t d[] = {'G', 'E', 'T', ' ', '/'};
  insp::buildNativeTlsFrame(f, 7, 9, 0x1234, true, 0xABCDEF, d, 5, 4096);
  CHECK(f[4] == insp::MSG_HOOK);
  CHECK(f[4 + 1 + 8 + 4] == 0x34);  // hookId LE
  CHECK(f[4 + 1 + 8 + 4 + 2] == 0);  // fase 0 = saliente
  size_t objAt = 4 + 1 + 8 + 4 + 2 + 1;
  CHECK(f[objAt] == 0xEF);
  CHECK(f[objAt + 8] == 1);          // un valor
  CHECK(f[objAt + 9] == 13);         // BYTES
  CHECK(f[objAt + 10] == 0);         // sin recortar
  CHECK(std::memcmp(f.data() + f.size() - 5, "GET /", 5) == 0);
  std::vector<uint8_t> g;
  insp::buildNativeTlsFrame(g, 7, 9, 1, false, 1, d, 5, 3);  // lectura, tope 3
  CHECK(g[4 + 1 + 8 + 4 + 2] == 1);
  CHECK(g[20 + 10] == 1);  // recortado
  CHECK(std::memcmp(g.data() + g.size() - 3, "GET", 3) == 0);
}
