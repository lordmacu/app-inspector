#include "urlpattern.h"

#include <cstddef>

namespace insp {
namespace {

char lower(char c) { return (c >= 'A' && c <= 'Z') ? (char)(c + 32) : c; }

// Glob con '*' y comparacion de caracteres literales: sin distinguir mayusculas dentro de [ciFrom, ciTo) de `text`.
bool glob(std::string_view pat, std::string_view text, size_t ciFrom, size_t ciTo) {
  size_t p = 0, t = 0, star = std::string_view::npos, mark = 0;
  auto eq = [&](char pc, size_t ti) {
    char tc = text[ti];
    return pc == tc || (ti >= ciFrom && ti < ciTo && lower(pc) == lower(tc));
  };
  while (t < text.size()) {
    if (p < pat.size() && pat[p] == '*') { star = p++; mark = t; }
    else if (p < pat.size() && eq(pat[p], t)) { p++; t++; }
    else if (star != std::string_view::npos) { p = star + 1; t = ++mark; }
    else return false;
  }
  while (p < pat.size() && pat[p] == '*') p++;
  return p == pat.size();
}

}  // namespace

bool urlMatches(std::string_view pattern, std::string_view url) {
  size_t hs = url.find("://");
  size_t from = 0, to = 0;
  if (hs != std::string_view::npos) {
    from = hs + 3;
    to = url.find_first_of("/?#", from);
    if (to == std::string_view::npos) to = url.size();
  }
  return glob(pattern, url, from, to);
}

bool patternMayMatchHost(std::string_view pattern, std::string_view hostPort) {
  size_t star = pattern.find('*');
  size_t sch = pattern.find("://");
  if (sch == std::string_view::npos || (star != std::string_view::npos && star < sch)) {
    // Sin esquema explicito: el literal inicial (hasta el primer '*') tiene que poder ser prefijo de "http(s)://".
    std::string_view lit = pattern.substr(0, star);
    if (star == std::string_view::npos) return false;  // sin esquema ni comodin: ninguna URL completa
    for (std::string_view s : {std::string_view("https://"), std::string_view("http://")}) {
      if (lit.size() <= s.size() && glob(lit, s.substr(0, lit.size()), 0, s.size())) return true;
    }
    return false;
  }
  std::string_view rest = pattern.substr(sch + 3);
  std::string_view auth = rest.substr(0, rest.find('/'));
  std::string_view host = hostPort.substr(0, hostPort.rfind(':') == std::string_view::npos ? hostPort.size() : hostPort.rfind(':'));
  return glob(auth, hostPort, 0, hostPort.size()) || glob(auth, host, 0, host.size());
}

}  // namespace insp
