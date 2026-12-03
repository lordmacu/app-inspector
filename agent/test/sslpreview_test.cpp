#include <cstring>
#include "doctest.h"
#include "sslpreview.h"

TEST_CASE("preview: imprimible, no imprimible y tope") {
  char out[8];
  CHECK(insp::sslPreview(out, 7, "GET /\r\n", 7) == 7);
  CHECK(std::strcmp(out, "GET /..") == 0);
  CHECK(insp::sslPreview(out, 3, "abcdef", 6) == 3);  // tope
  CHECK(std::strcmp(out, "abc") == 0);
  CHECK(insp::sslPreview(out, 7, "abcdef", 2) == 2);  // len manda: no lee mas alla
  CHECK(std::strcmp(out, "ab") == 0);
  const unsigned char b[] = {0x00, 0x7f, 0x80, 0xff, 0x41};
  CHECK(insp::sslPreview(out, 7, b, 5) == 5);
  CHECK(std::strcmp(out, "....A") == 0);
  CHECK(insp::sslPreview(out, 7, nullptr, 5) == 0);
  CHECK(out[0] == '\0');
}
