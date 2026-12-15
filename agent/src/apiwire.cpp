#include "apiwire.h"

#include <algorithm>

namespace insp {
namespace {

struct Rd {
  const uint8_t* p; size_t n; size_t off = 0;
  bool have(size_t k) const { return n - off >= k; }
  template <class T> bool num(T& v) {
    if (!have(sizeof(T))) return false;
    uint64_t x = 0;
    for (size_t i = 0; i < sizeof(T); i++) x |= (uint64_t)p[off + i] << (8 * i);
    off += sizeof(T);
    v = (T)x;
    return true;
  }
  bool str(std::string& s, bool noNul) {
    uint32_t len;
    if (!num(len) || len > kMaxApiName || !have(len)) return false;
    s.assign((const char*)p + off, len);
    off += len;
    return validUtf8(s, noNul);
  }
};

bool argsUtf8(const IValue& v) {
  if (v.kind == IV_STRING) return validUtf8(v.s, false);
  if (v.kind == IV_BOXED) return v.boxed && argsUtf8(*v.boxed);  // la clase boxed ya la valida readIValue (lista fija)
  if (v.kind == IV_STRINGS) { for (const auto& t : v.strs) if (!validUtf8(t, false)) return false; }
  return true;
}

}  // namespace

bool validUtf8(std::string_view s, bool noNul) {
  for (size_t i = 0; i < s.size();) {
    uint8_t c = (uint8_t)s[i];
    size_t k = c < 0x80 ? 0 : (c >= 0xC2 && c <= 0xDF) ? 1 : (c >= 0xE0 && c <= 0xEF) ? 2 : (c >= 0xF0 && c <= 0xF4) ? 3 : SIZE_MAX;
    if (k == SIZE_MAX || s.size() - i - 1 < k) return false;
    if (c == 0 && noNul) return false;
    uint32_t cp = k == 0 ? c : k == 1 ? c & 0x1F : k == 2 ? c & 0x0F : c & 0x07;
    for (size_t j = 1; j <= k; j++) {
      uint8_t d = (uint8_t)s[i + j];
      if ((d & 0xC0) != 0x80) return false;
      cp = cp << 6 | (d & 0x3F);
    }
    if ((k == 2 && cp < 0x800) || (k == 3 && (cp < 0x10000 || cp > 0x10FFFF)) || (cp >= 0xD800 && cp <= 0xDFFF)) return false;
    i += k + 1;
  }
  return true;
}

size_t maxApiCommandBytes(uint8_t type) { return type == CMD_CLASS_METHODS ? 4 + 4 + kMaxApiName + 1 : kMaxApiCommand; }

bool parseApiCmd(uint8_t type, const uint8_t* p, size_t n, ApiCmd& out) {
  if (!isApiCommand(type) || n > maxApiCommandBytes(type)) return false;
  ApiCmd c{type, 0};
  Rd r{p, n};
  if (!r.num(c.reqId) || c.reqId == 0) return false;
  if (type == CMD_CLASS_METHODS) {
    if (!r.str(c.classSig, true) || !r.num(c.flags) || c.flags > API_INHERITED) return false;
  } else {
    uint8_t nargs;
    if (!r.num(c.flags) || (c.flags & ~(API_ON_MAIN | API_STATIC | API_NEW_INST | API_PIN | API_OBSERVE | API_CONSTRUCT)) || !r.str(c.classSig, true) || !r.str(c.method, true) ||
        !r.str(c.sig, true) || !r.num(c.handle) || !r.num(c.timeoutMs) || c.timeoutMs > kMaxCallTimeoutMs ||
        !r.num(nargs) || nargs > kMaxApiArgs) return false;
    for (uint8_t i = 0; i < nargs; i++) {  // nargs <= 32: reservar no depende del cuerpo
      IValue v;
      if (!readIValue(p, n, r.off, v) || !argsUtf8(v)) return false;
      c.args.push_back(std::move(v));
    }
  }
  if (r.off != n) return false;
  out = std::move(c);
  return true;
}

void writeCallResultHead(WireWriter& w, uint32_t reqId, uint8_t status, uint64_t durNs, uint64_t handle) {
  w.begin(MSG_CALL_RESULT); w.u32(reqId); w.u8(status); w.u64(durNs); w.u64(handle);
}

size_t writeMethods(WireWriter& w, uint32_t reqId, uint8_t status, const std::vector<MethodOut>& m, size_t maxFrame) {
  size_t room = maxFrame > 16 ? maxFrame - 16 : 0, n = 0;  // 16 = len, tipo, reqId, status, n y holgura
  for (; n < std::min<size_t>(m.size(), 0xFFFF); n++) {
    size_t sz = 12 + 4 + m[n].cls.size() + m[n].name.size() + m[n].sig.size();
    if (sz > room) break;
    room -= sz;
  }
  w.begin(MSG_METHODS); w.u32(reqId); w.u8(status == 0 && n < m.size() ? 5 : status); w.u16((uint16_t)n);
  for (size_t i = 0; i < n; i++) { w.str(m[i].cls); w.str(m[i].name); w.str(m[i].sig); w.u32(m[i].mods); }
  w.end();
  return n;
}

}  // namespace insp
