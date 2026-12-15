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

// Largo del prefijo mas largo de v que coincide con name; -1 si ninguno.
static int longestPrefix(const std::vector<std::string>& v, std::string_view name) {
  int best = -1;
  for (const auto& p : v)
    if (static_cast<int>(p.size()) > best && name.substr(0, p.size()) == p) best = static_cast<int>(p.size());
  return best;
}

// Gana el prefijo mas largo entre include y exclude (un include explicito "com.google.android.exoplayer." vence al
// exclude del preset "com.google."); a igual largo gana el exclude. Sin include, todo lo no excluido coincide.
bool Filter::matches(std::string_view sig) const {
  if (!sig.empty() && sig[0] == 'L') sig.remove_prefix(1);
  int exc = longestPrefix(exclude_, sig);
  if (include_.empty()) return exc < 0;
  return longestPrefix(include_, sig) > exc;
}

std::vector<std::string> Filter::appExclude() {
  return {"android.", "androidx.", "java.", "javax.", "jdk.", "kotlin.", "kotlinx.", "com.android.",
          "com.google.", "dalvik.", "libcore.", "sun.", "org.json.", "org.apache.harmony.", "org.apache.http.",
          "org.xmlpull.", "org.xml.", "org.w3c.", "gov.nist.",
          "miui.", "miuix.", "com.miui.",  // framework MIUI (Xiaomi): ruido de sistema en el trace, no es la app
          "$Proxy"};
}

Filter Filter::appPreset() {
  Filter f;
  f.set({}, appExclude());
  return f;
}

}  // namespace insp
