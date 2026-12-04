#include "statewire.h"

namespace insp {

namespace {
struct Rd {
  const uint8_t* p;
  size_t n, off = 0;
  bool u8(uint8_t& v) { if (off + 1 > n) return false; v = p[off++]; return true; }
  bool u16(uint16_t& v) { if (off + 2 > n) return false; v = static_cast<uint16_t>(p[off] | p[off + 1] << 8); off += 2; return true; }
  bool u32(uint32_t& v) {
    if (off + 4 > n) return false;
    v = p[off] | p[off + 1] << 8 | p[off + 2] << 16 | static_cast<uint32_t>(p[off + 3]) << 24;
    off += 4;
    return true;
  }
  bool u64(uint64_t& v) {
    uint32_t lo, hi;
    if (!u32(lo) || !u32(hi)) return false;
    v = lo | static_cast<uint64_t>(hi) << 32;
    return true;
  }
  bool str(std::string& s, size_t max) {
    uint32_t len;
    if (!u32(len) || len > max || len > n - off) return false;
    s.assign(reinterpret_cast<const char*>(p + off), len);
    off += len;
    return true;
  }
};
constexpr size_t kMaxSig = 4096, kMaxField = 256;

bool validCls(const std::string& c) { return c.size() >= 3 && c.front() == 'L' && c.back() == ';' && c.find('|') == std::string::npos; }
bool validField(const std::string& f) {
  if (f.empty() || f.size() > kMaxField) return false;
  if (f == "*") return true;
  for (unsigned char ch : f) if (!(isalnum(ch) || ch == '_' || ch == '$')) return false;
  return true;
}
}  // namespace

bool parseStateCmd(uint8_t type, const uint8_t* p, size_t n, StateCmd& out) {
  out = StateCmd{};
  out.type = type;
  Rd r{p, n};
  if (!r.u32(out.reqId) || out.reqId == 0) return false;
  if (type == CMD_STATE_UNWATCH) return r.u16(out.watchId) && r.off == n;
  if (type == CMD_STATE_FRAMEWORKS) return r.u8(out.on) && out.on <= 1 && r.off == n;
  if (type != CMD_STATE_WATCH || !r.u8(out.kind)) return false;
  if (out.kind == STATE_KIND_NATIVE_HW || out.kind == STATE_KIND_NATIVE_POLL) {
    if (!r.str(out.module, 128) || !r.u64(out.value) || !r.u32(out.len) || !r.u32(out.periodMs) || r.off != n) return false;
    if (out.kind == STATE_KIND_NATIVE_HW) return (out.len == 1 || out.len == 2 || out.len == 4 || out.len == 8) && out.periodMs == 0;
    return out.len >= 1 && out.len <= 4096 && out.periodMs >= 20 && out.periodMs <= 60000;
  }
  if (out.kind != STATE_KIND_FIELD) { out.known = false; return true; }  // el resto no se lee
  if (!r.str(out.cls, kMaxSig) || !r.str(out.field, kMaxField) || !r.str(out.sig, kMaxSig) || !r.u8(out.flags)) return false;
  return r.off == n && validCls(out.cls) && validField(out.field) && out.sig.find('|') == std::string::npos && out.flags <= STATE_FLAG_INITIAL;
}

bool parseWatchLine(std::string_view line, StateCmd& out) {
  out = StateCmd{};
  out.type = CMD_STATE_WATCH;
  size_t a = line.find('|'), b = a == std::string_view::npos ? a : line.find('|', a + 1);
  size_t c = b == std::string_view::npos ? b : line.find('|', b + 1);
  if (c == std::string_view::npos || c + 1 != line.size()) return false;  // exactamente 4 columnas, la ultima vacia
  out.cls = std::string(line.substr(0, a));
  out.field = std::string(line.substr(a + 1, b - a - 1));
  out.sig = std::string(line.substr(b + 1, c - b - 1));
  return validCls(out.cls) && validField(out.field) && out.sig.size() <= kMaxSig;
}

}  // namespace insp
