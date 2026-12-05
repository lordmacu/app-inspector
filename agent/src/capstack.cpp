#include "capstack.h"

namespace insp {

std::string frameText(const std::string& cls, const std::string& m, const std::string& sig, int line) {
  return cls + "|" + m + "|" + sig + "|" + std::to_string(line);
}

std::string joinFrames(const std::vector<std::string>& frames) {
  std::string out;
  for (size_t i = 0; i < frames.size(); i++) {
    if (i) out += '\n';
    out += frames[i];
  }
  return out;
}

}  // namespace insp
