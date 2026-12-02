#include "netserve.h"

#include <algorithm>
#include <cstring>

namespace insp {

int ServedResponse::next(uint8_t* dst, int len) {
  if (done()) return -1;
  if (len <= 0) return 0;
  size_t n = std::min((size_t)len, b_.size() - pos_);
  std::memcpy(dst, b_.data() + pos_, n);
  pos_ += n;
  return (int)n;
}

}  // namespace insp
