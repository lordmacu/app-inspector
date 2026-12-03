#include "sslpreview.h"

namespace insp {

size_t sslPreview(char* out, size_t cap, const void* in, size_t len) {
  if (!in) len = 0;
  size_t n = len < cap ? len : cap;
  const unsigned char* p = static_cast<const unsigned char*>(in);
  for (size_t i = 0; i < n; i++) out[i] = (p[i] >= 0x20 && p[i] < 0x7f) ? static_cast<char>(p[i]) : '.';
  out[n] = '\0';
  return n;
}

}  // namespace insp
