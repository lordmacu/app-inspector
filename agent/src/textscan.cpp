#include "textscan.h"

#include <string.h>
#include <time.h>

#include <algorithm>

namespace insp {

namespace {

// Cada 64 Ki posiciones de un lazo O(n*m): true si ya paso el tope del patron.
inline bool clockExpired(const Needle& nd, size_t i) noexcept {
  if (!nd.deadlineNs || (i & 0xFFFF) != 0 || i == 0) return false;
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  if (static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec) > nd.deadlineNs) nd.expired = true;
  return nd.expired;
}

inline uint16_t fold(uint16_t c) noexcept {
  if (c < 0x80) return (c >= 'A' && c <= 'Z') ? static_cast<uint16_t>(c + 32) : c;
  return (c >= 0xC0 && c <= 0xDE && c != 0xD7) ? static_cast<uint16_t>(c + 32) : c;  // Latin-1
}
inline uint8_t foldA(uint8_t c) noexcept { return (c >= 'A' && c <= 'Z') ? static_cast<uint8_t>(c + 32) : c; }


// Busca el patron como unidades de 16 bits (big/little endian) sobre bytes, en cualquier desplazamiento.
int32_t findUnits(const Needle& nd, const uint8_t* b, size_t n, bool be) noexcept {
  size_t m = nd.u16.size() * 2;
  if (m == 0 || n < m) return -1;
  if (!nd.ci) {
    const std::string& p = be ? nd.u16be : nd.u16le;
    auto* r = static_cast<const uint8_t*>(memmem(b, n, p.data(), p.size()));
    return r ? static_cast<int32_t>(r - b) : -1;
  }
  for (size_t i = 0; i + m <= n; i++) {
    if (clockExpired(nd, i)) return -1;
    size_t j = 0;
    for (; j < nd.u16.size(); j++) {
      uint16_t u = be ? static_cast<uint16_t>(b[i + 2 * j] << 8 | b[i + 2 * j + 1])
                      : static_cast<uint16_t>(b[i + 2 * j + 1] << 8 | b[i + 2 * j]);
      if (fold(u) != nd.u16[j]) break;
    }
    if (j == nd.u16.size()) return static_cast<int32_t>(i);
  }
  return -1;
}

}  // namespace

// UTF-8 estricto -> UTF-16. false si es invalido (truncado, sobrelargo, sustituto o > U+10FFFF).
bool utf8ToUtf16(std::string_view s, std::u16string& out) {
  out.clear();
  out.reserve(s.size());
  for (size_t i = 0; i < s.size();) {
    auto b = static_cast<uint8_t>(s[i]);
    uint32_t cp;
    size_t n;
    if (b < 0x80) { cp = b; n = 1; }
    else if (b >= 0xC2 && b <= 0xDF) { cp = b & 0x1F; n = 2; }
    else if (b >= 0xE0 && b <= 0xEF) { cp = b & 0x0F; n = 3; }
    else if (b >= 0xF0 && b <= 0xF4) { cp = b & 0x07; n = 4; }
    else return false;
    if (i + n > s.size()) return false;
    for (size_t k = 1; k < n; k++) {
      auto c = static_cast<uint8_t>(s[i + k]);
      if ((c & 0xC0) != 0x80) return false;
      cp = cp << 6 | (c & 0x3F);
    }
    if ((n == 3 && cp < 0x800) || (n == 4 && (cp < 0x10000 || cp > 0x10FFFF)) || (cp >= 0xD800 && cp <= 0xDFFF)) return false;
    if (cp >= 0x10000) {
      cp -= 0x10000;
      out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
      out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
    } else {
      out.push_back(static_cast<char16_t>(cp));
    }
    i += n;
  }
  return true;
}

bool prepareNeedle(const MemCmd& c, Needle& out, std::string& err) {
  const std::string& p = c.pattern;
  if (p.empty()) { err = "patrón vacío"; return false; }
  if (p.size() > kMaxTextPattern) { err = "patrón de más de 256 bytes"; return false; }
  out = Needle{};
  if (c.mode & MODE_RAW) {
    if (!(c.where & WHERE_BYTES)) { err = "un patrón en bytes crudos solo busca en byte[]"; return false; }
    out.raw = p;
    out.where = WHERE_BYTES;
    return true;
  }
  out.where = c.where & (WHERE_STRING | WHERE_CHARS | WHERE_BYTES);
  if (!out.where) { err = "falta dónde buscar"; return false; }
  if (!utf8ToUtf16(p, out.u16)) { err = "el patrón no es UTF-8 válido"; return false; }
  out.u8 = p;
  for (char16_t u : out.u16) {
    out.u16le.push_back(static_cast<char>(u & 0xFF));
    out.u16le.push_back(static_cast<char>(u >> 8));
    out.u16be.push_back(static_cast<char>(u >> 8));
    out.u16be.push_back(static_cast<char>(u & 0xFF));
  }
  out.ci = (c.mode & MODE_CI) != 0;
  if (out.ci) for (auto& u : out.u16) u = fold(u);
  return true;
}

int32_t findInChars(const Needle& nd, const uint16_t* s, size_t n) noexcept {
  size_t m = nd.u16.size();
  if (m == 0 || n < m || nd.expired) return -1;
  const uint16_t first = nd.u16[0];
  for (size_t i = 0; i + m <= n; i++) {
    if (clockExpired(nd, i)) return -1;
    if ((nd.ci ? fold(s[i]) : s[i]) != first) continue;
    size_t j = 1;
    for (; j < m; j++) if ((nd.ci ? fold(s[i + j]) : s[i + j]) != nd.u16[j]) break;
    if (j == m) return static_cast<int32_t>(i);
  }
  return -1;
}

int32_t findInBytesEnc(const Needle& nd, const uint8_t* b, size_t n, uint8_t* enc, int32_t* len) noexcept {
  *enc = kEncUtf8;
  *len = 0;
  if (nd.expired) return -1;
  if (!nd.raw.empty()) {
    *enc = kEncRaw;
    *len = static_cast<int32_t>(nd.raw.size());
    if (n < nd.raw.size()) return -1;
    auto* r = static_cast<const uint8_t*>(memmem(b, n, nd.raw.data(), nd.raw.size()));
    return r ? static_cast<int32_t>(r - b) : -1;
  }
  int32_t best = -1;
  *enc = kEncUtf8;
  *len = static_cast<int32_t>(nd.u8.size());
  size_t m = nd.u8.size();
  if (m && n >= m) {
    if (!nd.ci) {
      auto* r = static_cast<const uint8_t*>(memmem(b, n, nd.u8.data(), m));
      if (r) best = static_cast<int32_t>(r - b);
    } else {  // shortcut: en UTF-8 solo se pliega ASCII; el Latin-1 se pliega en String/char[] y en UTF-16
      for (size_t i = 0; i + m <= n; i++) {
        if (clockExpired(nd, i)) break;
        size_t j = 0;
        for (; j < m; j++) if (foldA(b[i + j]) != foldA(static_cast<uint8_t>(nd.u8[j]))) break;
        if (j == m) { best = static_cast<int32_t>(i); break; }
      }
    }
  }
  // LE y BE: un patron BE (00 63 00 6f ..) tambien cae un byte antes de un texto LE y uno LE un byte despues de un texto BE.
  // Si estan a un byte de distancia es el mismo texto visto desalineado: gana la posicion par (los textos suelen
  // empezar en offset par); si no, la menor.
  int32_t le = findUnits(nd, b, n, false), be = findUnits(nd, b, n, true);
  int32_t u = le;
  uint8_t ue = kEncUtf16le;
  if (le < 0 || (be >= 0 && (be - le == 1 || le - be == 1 ? (be % 2 == 0) : be < le))) { u = be; ue = kEncUtf16be; }
  if (u >= 0 && (best < 0 || u < best)) {
    best = u;
    *enc = ue;
    *len = static_cast<int32_t>(nd.u16.size() * 2);
  }
  return best;
}

int32_t findInBytes(const Needle& nd, const uint8_t* b, size_t n) noexcept {
  uint8_t e;
  int32_t l;
  return findInBytesEnc(nd, b, n, &e, &l);
}

void appendMutf8(std::string& out, const uint16_t* s, size_t n) {
  for (size_t i = 0; i < n; i++) {
    uint16_t c = s[i];
    if (c != 0 && c < 0x80) {
      out.push_back(static_cast<char>(c));
    } else if (c < 0x800) {
      out.push_back(static_cast<char>(0xC0 | (c >> 6)));
      out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
    } else {
      out.push_back(static_cast<char>(0xE0 | (c >> 12)));
      out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
    }
  }
}

void appendUtf8Std(std::string& out, const uint16_t* s, size_t n) {
  for (size_t i = 0; i < n; i++) {
    uint32_t cp = s[i];
    if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF)
      cp = 0x10000 + ((cp - 0xD800) << 10) + (s[++i] - 0xDC00);  // par suplente -> punto de codigo suplementario
    if (cp < 0x80) {
      out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
      out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {  // BMP o sustituto suelto: 3 bytes
      out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
      out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
  }
}

void HitTable::sortByTag() {
  std::sort(v_.begin(), v_.end(), [](const TextHit& a, const TextHit& b) { return a.tag < b.tag; });
}

int32_t HitTable::indexOfTag(jlong tag) const noexcept {
  size_t lo = 0, hi = v_.size();
  while (lo < hi) {
    size_t mid = lo + (hi - lo) / 2;
    if (v_[mid].tag < tag) lo = mid + 1; else hi = mid;
  }
  return lo < v_.size() && v_[lo].tag == tag ? static_cast<int32_t>(lo) : -1;
}

}  // namespace insp
