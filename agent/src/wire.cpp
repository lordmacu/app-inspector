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

void WireWriter::valueBytes(const uint8_t* p, size_t n, size_t maxBytes) {
  size_t k = n < maxBytes ? n : maxBytes;
  if (k > 0xFFFFFFFFu) k = 0xFFFFFFFFu;
  u8(13); u8(k < n ? 1 : 0); u32(n > 0xFFFFFFFFu ? 0xFFFFFFFFu : static_cast<uint32_t>(n)); u32(static_cast<uint32_t>(k));
  if (k) o_.insert(o_.end(), p, p + k);
}

}  // namespace insp
