#pragma once
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Prefijos en forma con puntos ("com.foo."); se comparan contra firmas "Lcom/foo/...;".
// Regla: el prefijo mas largo que coincide decide (include o exclude); a igual largo gana exclude.
class Filter {
 public:
  void set(std::vector<std::string> includeDotted, std::vector<std::string> excludeDotted);
  bool matches(std::string_view classSig) const;
  bool operator==(const Filter& o) const { return include_ == o.include_ && exclude_ == o.exclude_; }
  static Filter appPreset();
  static std::vector<std::string> appExclude();  // misma lista que Presets.APP_EXCLUDE en Kotlin
 private:
  std::vector<std::string> include_, exclude_;  // ya en forma interna "com/foo/"
};

}  // namespace insp
