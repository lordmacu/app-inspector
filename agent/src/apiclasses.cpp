#include "apiclasses.h"

namespace insp {

bool armable(int modifiers) { return !(modifiers & ACC_UNARMABLE); }

bool returnMatches(const std::string& jniSig, const std::string& want) {
  auto p = jniSig.rfind(')');
  return p != std::string::npos && jniSig.compare(p + 1, std::string::npos, want) == 0;
}

}  // namespace insp
