#include "valuesfmt.h"

#include <cstdio>

namespace insp {

std::string bigIntHex(int signum, const std::vector<uint32_t>& magBE) {
  size_t i = 0;
  while (i < magBE.size() && magBE[i] == 0) ++i;  // defensivo: mag ya viene sin ceros
  if (i == magBE.size()) return "0x0";
  std::string s = signum < 0 ? "-0x" : "0x";
  char b[9];
  for (bool first = true; i < magBE.size(); ++i, first = false) {
    snprintf(b, sizeof b, first ? "%x" : "%08x", static_cast<unsigned>(magBE[i]));
    s += b;
    if (s.size() > 512) { s.resize(512); return s + "\xE2\x80\xA6"; }
  }
  return s;
}

}  // namespace insp
