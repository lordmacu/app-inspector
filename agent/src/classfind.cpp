#include "classfind.h"

namespace insp {

Pick pickClass(const std::vector<uint64_t>& loaders, uint64_t appLoader) {
  if (loaders.empty()) return {PickKind::NotFound, 0};
  if (loaders.size() == 1) return {PickKind::Found, 0};
  size_t hit = 0, n = 0;
  for (size_t i = 0; i < loaders.size(); i++) if (loaders[i] == appLoader) { hit = i; n++; }
  return n == 1 ? Pick{PickKind::Found, hit} : Pick{PickKind::Ambiguous, 0};
}

}  // namespace insp
