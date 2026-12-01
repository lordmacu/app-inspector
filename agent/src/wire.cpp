#include "wire.h"

namespace insp {

void WireWriter::valueString(std::string_view s, size_t maxBytes) {
  bool trunc = s.size() > maxBytes;
  if (trunc) {
    size_t cut = maxBytes;
    while (cut > 0 && (static_cast<uint8_t>(s[cut]) & 0xC0) == 0x80) cut--;
    s = s.substr(0, cut);
  }
  u8(8); u8(trunc ? 1 : 0); str(s);
}

}  // namespace insp
