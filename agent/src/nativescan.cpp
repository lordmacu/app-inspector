#include "nativescan.h"

#include <algorithm>
#include <cstring>
#include <set>

namespace insp {
namespace {

bool starts(std::string_view s, std::string_view p) { return s.substr(0, p.size()) == p; }
bool hasSo(std::string_view s) { return s.find(".so") != std::string_view::npos; }

// 0 = no es de red nativa.
int classify(std::string_view path, std::string_view f) {
  if (f == "libflutter.so") return static_cast<int>(NativeKind::Flutter);
  if (f == "libapp.so") return starts(path, "/data/app/") ? static_cast<int>(NativeKind::DartAot) : 0;
  if (starts(f, "libcronet") && hasSo(f)) return static_cast<int>(NativeKind::Cronet);
  if (f == "libunity.so") return static_cast<int>(NativeKind::Unity);
  if ((f == "libwebviewchromium.so" || (starts(f, "libmonochrome") && hasSo(f)))) return static_cast<int>(NativeKind::WebView);
  if ((starts(f, "libssl") || starts(f, "libcrypto")) && hasSo(f)) {
    for (const char* sys : {"/system/", "/system_ext/", "/apex/", "/vendor/", "/product/", "/odm/"})
      if (starts(path, sys)) return 0;  // el del sistema (Conscrypt/BoringSSL de la plataforma) lo cubren los ganchos Java
    return static_cast<int>(NativeKind::OwnSsl);
  }
  return 0;
}

}  // namespace

std::vector<std::string> pathsFromMaps(std::string_view maps) {
  std::vector<std::string> out;
  std::set<std::string> seen;
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string_view::npos) eol = maps.size();
    std::string_view line = maps.substr(pos, eol - pos);
    pos = eol + 1;
    size_t i = 0;
    for (int field = 0; field < 5; field++) {  // direccion perms offset dev inodo
      while (i < line.size() && line[i] != ' ' && line[i] != '\t') i++;
      while (i < line.size() && (line[i] == ' ' || line[i] == '\t')) i++;
    }
    std::string_view p = line.substr(std::min(i, line.size()));
    while (!p.empty() && (p.back() == '\r' || p.back() == ' ')) p.remove_suffix(1);
    constexpr std::string_view kDel = " (deleted)";
    if (p.size() > kDel.size() && p.substr(p.size() - kDel.size()) == kDel) p.remove_suffix(kDel.size());
    if (p.empty() || p[0] != '/') continue;
    if (seen.insert(std::string(p)).second) out.emplace_back(p);
  }
  return out;
}

std::vector<NativeLib> scanPaths(const std::vector<std::string>& paths) {
  std::set<std::pair<int, std::string>> found;
  for (const std::string& p : paths) {
    size_t slash = p.rfind('/');
    std::string_view f = std::string_view(p).substr(slash == std::string::npos ? 0 : slash + 1);
    if (int k = classify(p, f)) found.insert({k, p});
  }
  std::vector<NativeLib> out;
  for (const auto& [k, p] : found) out.push_back({static_cast<NativeKind>(k), p.substr(p.rfind('/') + 1), p});
  return out;
}

}  // namespace insp
