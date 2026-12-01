#pragma once
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Prefijos en forma con puntos ("com.foo."); se comparan contra firmas "Lcom/foo/...;".
class Filter {
 public:
  void set(std::vector<std::string> includeDotted, std::vector<std::string> excludeDotted);
  bool matches(std::string_view classSig) const;
  static Filter appPreset();
 private:
  std::vector<std::string> include_, exclude_;  // ya en forma interna "com/foo/"
};

}  // namespace insp
