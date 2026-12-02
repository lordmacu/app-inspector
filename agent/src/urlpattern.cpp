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

size_t authEnd(std::string_view s, size_t from) {
  size_t e = s.find_first_of("/?#", from);
  return e == std::string_view::npos ? s.size() : e;
}
// ":puerto" numerico al final (tras el ']' de un IPv6, si lo hay).
bool hasPort(std::string_view h) {
  size_t c = h.rfind(':');
  if (c == std::string_view::npos || c + 1 >= h.size()) return false;
  size_t br = h.rfind(']');
  if (br != std::string_view::npos && br > c) return false;
  for (size_t i = c + 1; i < h.size(); i++) if (h[i] < '0' || h[i] > '9') return false;
  return true;
}
std::string_view stripPort(std::string_view h) { return hasPort(h) ? h.substr(0, h.rfind(':')) : h; }

}  // namespace

// Con "://" en el patron, el '*' de la autoridad (hasta '/', '?' o '#') no cruza a la ruta: se compara por separado.
bool urlMatches(std::string_view pattern, std::string_view url) {
  if (url.size() > kMaxMatchUrl) return false;   // acota el costo del glob: jamas una respuesta falsa por una URL enorme
  size_t sch = pattern.find("://");
  size_t hs = url.find("://");
  if (sch == std::string_view::npos) {
    size_t from = 0, to = 0;
    if (hs != std::string_view::npos) { from = hs + 3; to = authEnd(url, from); }
    return glob(pattern, url, from, to);
  }
  if (hs == std::string_view::npos || !glob(pattern.substr(0, sch), url.substr(0, hs), 0, 0)) return false;
  size_t pa = sch + 3, pe = authEnd(pattern, pa), ua = hs + 3, ue = authEnd(url, ua);
  std::string_view uauth = url.substr(ua, ue - ua);
  if (!glob(pattern.substr(pa, pe - pa), uauth, 0, uauth.size())) return false;
  if (pe == pattern.size() && pe > pa && pattern[pe - 1] == '*') return true;   // "https://*": el ultimo '*' tambien toma la ruta
  return glob(pattern.substr(pe), url.substr(ue), 0, 0);
}

// Exacto en la autoridad (el resto del patron no depende del host). Si falta el puerto en un lado se compara solo el host.
bool patternMayMatchHost(std::string_view pattern, std::string_view hostPort) {
  size_t sch = pattern.find("://");
  if (sch == std::string_view::npos) {
    // Sin esquema explicito: el literal inicial (hasta el primer '*') tiene que poder ser prefijo de "http(s)://".
    size_t star = pattern.find('*');
    if (star == std::string_view::npos) return false;  // sin esquema ni comodin: ninguna URL completa
    std::string_view lit = pattern.substr(0, star);
    for (std::string_view s : {std::string_view("https://"), std::string_view("http://")}) {
      if (lit.size() <= s.size() && glob(lit, s.substr(0, lit.size()), 0, s.size())) return true;
    }
    return false;
  }
  std::string_view sc = pattern.substr(0, sch);
  if (!glob(sc, "https", 0, 0) && !glob(sc, "http", 0, 0)) return false;
  std::string_view auth = pattern.substr(sch + 3, authEnd(pattern, sch + 3) - (sch + 3));
  auto m = [](std::string_view a, std::string_view h) { return glob(a, h, 0, h.size()); };
  if (hasPort(auth) && hasPort(hostPort)) return m(auth, hostPort);
  return m(stripPort(auth), stripPort(hostPort)) || m(auth, hostPort);
}

}  // namespace insp
