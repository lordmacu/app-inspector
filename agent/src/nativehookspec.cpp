#include "nativehookspec.h"

#include <algorithm>
#include <cstring>

namespace insp {

namespace {

int hexVal(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  return -1;
}

// Hex de hasta 16 digitos a u64; false si vacio, largo o con un caracter que no es hex.
bool hexU64(std::string_view s, uint64_t& v) {
  if (s.empty() || s.size() > 16) return false;
  v = 0;
  for (char c : s) {
    int d = hexVal(c);
    if (d < 0) return false;
    v = (v << 4) | static_cast<uint64_t>(d);
  }
  return true;
}

std::string_view basename(std::string_view p) {
  size_t slash = p.rfind('/');
  return slash == std::string_view::npos ? p : p.substr(slash + 1);
}

// Campo `path` de una linea de maps (tras los 5 campos: direccion perms offset dev inodo), sin " (deleted)".
std::string_view mapsPath(std::string_view line) {
  size_t i = 0;
  for (int field = 0; field < 5; field++) {
    while (i < line.size() && line[i] != ' ' && line[i] != '\t') i++;
    while (i < line.size() && (line[i] == ' ' || line[i] == '\t')) i++;
  }
  std::string_view p = line.substr(std::min(i, line.size()));
  while (!p.empty() && (p.back() == '\r' || p.back() == ' ')) p.remove_suffix(1);
  constexpr std::string_view kDel = " (deleted)";
  if (p.size() > kDel.size() && p.substr(p.size() - kDel.size()) == kDel) p.remove_suffix(kDel.size());
  return p;
}

// Parsea "lo-hi perms ...": lo, hi y si es ejecutable (perms[2] == 'x'). false si la linea no cuadra.
bool parseRange(std::string_view l, uint64_t& lo, uint64_t& hi, bool& exec) {
  size_t dash = l.find('-'), sp = l.find(' ');
  if (dash == std::string_view::npos || sp == std::string_view::npos || dash > sp || sp + 1 >= l.size()) return false;
  if (!hexU64(l.substr(0, dash), lo) || !hexU64(l.substr(dash + 1, sp - dash - 1), hi)) return false;
  std::string_view perms = l.substr(sp + 1);
  exec = perms.size() >= 3 && perms[2] == 'x';
  return true;
}

template <class F>
void forEachLine(std::string_view maps, F&& f) {
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string_view::npos) eol = maps.size();
    f(maps.substr(pos, eol - pos));
    pos = eol + 1;
  }
}

}  // namespace

bool parseHexPattern(std::string_view s, std::vector<uint8_t>& out) {
  out.clear();
  std::string digits;
  for (char c : s) {
    if (c == ' ' || c == '\t') continue;
    if (hexVal(c) < 0) return false;
    digits.push_back(c);
  }
  if (digits.empty() || digits.size() % 2 != 0 || digits.size() / 2 > kNhookMaxPattern) return false;
  for (size_t i = 0; i < digits.size(); i += 2)
    out.push_back(static_cast<uint8_t>((hexVal(digits[i]) << 4) | hexVal(digits[i + 1])));
  return true;
}

bool parseDumpSpec(std::string_view s, std::vector<DumpReg>& out, std::string& err) {
  out.clear();
  err.clear();
  if (s.empty()) {  // sin --dump: todos los registros de argumentos, sin deref
    for (uint8_t r = 0; r <= kNhookMaxReg; r++) out.push_back({r, 0});
    return true;
  }
  size_t pos = 0;
  while (pos <= s.size()) {
    size_t comma = s.find(',', pos);
    std::string_view tok = s.substr(pos, (comma == std::string_view::npos ? s.size() : comma) - pos);
    pos = (comma == std::string_view::npos ? s.size() : comma) + 1;
    if (tok.empty() || (tok[0] != 'x' && tok[0] != 'X')) { err = "registro inválido (usa x0..x7)"; return false; }
    tok.remove_prefix(1);
    size_t colon = tok.find(':');
    std::string_view regS = tok.substr(0, colon);
    if (regS.size() != 1 || regS[0] < '0' || regS[0] > '7') { err = "registro fuera de rango (x0..x7)"; return false; }
    uint8_t reg = static_cast<uint8_t>(regS[0] - '0');
    uint16_t bytes = 0;
    if (colon != std::string_view::npos) {
      std::string_view bS = tok.substr(colon + 1);
      if (bS.empty() || bS.size() > 3) { err = "tamaño de deref inválido"; return false; }
      uint32_t b = 0;
      for (char c : bS) { if (c < '0' || c > '9') { err = "tamaño de deref no numérico"; return false; } b = b * 10 + (c - '0'); }
      if (b > kNhookMaxDeref) { err = "deref de más de 256 bytes"; return false; }
      bytes = static_cast<uint16_t>(b);
    }
    out.push_back({reg, bytes});
    if (out.size() > 32) { err = "demasiados registros"; return false; }
    if (comma == std::string_view::npos) break;
  }
  return true;
}

NhookLoc parseLoc(std::string_view loc) {
  NhookLoc r;
  if (loc.size() >= 3 && loc[0] == '+' && loc[1] == '0' && (loc[2] == 'x' || loc[2] == 'X')) {
    r.kind = NhookLocKind::ModuleOffset;
    r.ok = hexU64(loc.substr(3), r.value);
    if (!r.ok) r.err = "offset inválido";
    return r;
  }
  if (loc.size() >= 2 && loc[0] == '+') {  // "+1234" (hex implícito)
    r.kind = NhookLocKind::ModuleOffset;
    r.ok = hexU64(loc.substr(1), r.value);
    if (!r.ok) r.err = "offset inválido";
    return r;
  }
  if (loc.size() >= 2 && loc[0] == '0' && (loc[1] == 'x' || loc[1] == 'X')) {
    r.kind = NhookLocKind::Absolute;
    r.ok = hexU64(loc.substr(2), r.value);
    if (!r.ok) r.err = "dirección inválida";
    return r;
  }
  r.kind = NhookLocKind::Pattern;
  r.ok = parseHexPattern(loc, r.pattern);
  if (!r.ok) r.err = "patrón inválido (1..64 bytes hex)";
  return r;
}

std::vector<std::pair<uint64_t, uint64_t>> execRegionsForModule(std::string_view maps, std::string_view moduleName) {
  std::vector<std::pair<uint64_t, uint64_t>> out;
  forEachLine(maps, [&](std::string_view l) {
    uint64_t lo, hi;
    bool exec;
    if (!parseRange(l, lo, hi, exec) || !exec) return;
    std::string_view p = mapsPath(l);
    if (p.empty() || basename(p) != moduleName) return;
    out.emplace_back(lo, hi);
  });
  return out;
}

uint64_t moduleBase(std::string_view maps, std::string_view moduleName) {
  uint64_t base = 0;
  bool any = false;
  forEachLine(maps, [&](std::string_view l) {
    uint64_t lo, hi;
    bool exec;
    if (!parseRange(l, lo, hi, exec)) return;
    std::string_view p = mapsPath(l);
    if (p.empty() || basename(p) != moduleName) return;
    if (!any || lo < base) { base = lo; any = true; }
  });
  return any ? base : 0;
}

std::vector<size_t> findPattern(const uint8_t* buf, size_t n, const uint8_t* pat, size_t plen) {
  std::vector<size_t> out;
  if (plen == 0 || n < plen) return out;
  for (size_t i = 0; i + plen <= n; i++)
    if (std::memcmp(buf + i, pat, plen) == 0) out.push_back(i);
  return out;
}

bool rangeExecutable(std::string_view maps, uint64_t addr, uint64_t len) {
  if (len == 0 || addr + len < addr) return false;
  uint64_t end = addr + len;
  bool found = false;
  forEachLine(maps, [&](std::string_view l) {
    if (found) return;
    uint64_t lo, hi;
    bool exec;
    if (!parseRange(l, lo, hi, exec)) return;
    if (addr >= lo && end <= hi) found = exec;  // una sola region contiene todo el rango
  });
  return found;
}

}  // namespace insp
