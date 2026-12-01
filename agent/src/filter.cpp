#include "filter.h"

namespace insp {

// Un prefijo vacio coincidiria con todo (un exclude vacio apagaria la traza): se ignora.
static std::vector<std::string> toInternal(std::vector<std::string> v) {
  std::vector<std::string> r;
  for (auto& s : v) {
    if (s.empty()) continue;
    for (auto& c : s) if (c == '.') c = '/';
    r.push_back(std::move(s));
  }
  return r;
}

void Filter::set(std::vector<std::string> inc, std::vector<std::string> exc) {
  include_ = toInternal(std::move(inc));
  exclude_ = toInternal(std::move(exc));
}

static bool anyPrefix(const std::vector<std::string>& v, std::string_view name) {
  for (const auto& p : v) if (name.substr(0, p.size()) == p) return true;
  return false;
}

bool Filter::matches(std::string_view sig) const {
  if (!sig.empty() && sig[0] == 'L') sig.remove_prefix(1);
  if (anyPrefix(exclude_, sig)) return false;
  return include_.empty() || anyPrefix(include_, sig);
}

std::vector<std::string> Filter::appExclude() {
  return {"android.", "androidx.", "java.", "javax.", "jdk.", "kotlin.", "kotlinx.", "com.android.",
          "com.google.", "dalvik.", "libcore.", "sun.", "org.json.", "org.apache.harmony.", "org.apache.http.",
          "org.xmlpull.", "org.xml.", "org.w3c.", "gov.nist.", "$Proxy"};
}

Filter Filter::appPreset() {
  Filter f;
  f.set({}, appExclude());
  return f;
}

}  // namespace insp
