#include "nativemem.h"

#include <algorithm>
#include <cstdlib>

namespace insp {

namespace {
bool hex(std::string_view s, uint64_t& v) {
  if (s.empty() || s.size() > 16) return false;
  v = 0;
  for (char c : s) {
    int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    if (d < 0) return false;
    v = v << 4 | static_cast<uint64_t>(d);
  }
  return true;
}
}  // namespace

bool rangeReadable(std::string_view maps, uint64_t addr, uint64_t len) {
  if (len == 0 || addr + len < addr) return false;  // vacio o desbordado
  uint64_t end = addr + len;
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string_view::npos) eol = maps.size();
    std::string_view l = maps.substr(pos, eol - pos);
    pos = eol + 1;
    size_t dash = l.find('-'), sp = l.find(' ');
    if (dash == std::string_view::npos || sp == std::string_view::npos || dash > sp || sp + 1 >= l.size()) continue;
    uint64_t lo, hi;
    if (!hex(l.substr(0, dash), lo) || !hex(l.substr(dash + 1, sp - dash - 1), hi)) continue;
    if (addr >= lo && end <= hi) return l[sp + 1] == 'r';  // solo una region puede contener todo el rango
  }
  return false;
}

std::vector<size_t> findInBuffer(std::string_view hay, std::string_view needle) {
  std::vector<size_t> out;
  if (needle.empty() || needle.size() > hay.size()) return out;
  for (size_t pos = 0; (pos = hay.find(needle, pos)) != std::string_view::npos; pos++) out.push_back(pos);
  return out;
}

bool isScanSelfHit(uint64_t a, const void* pat, const void* buf, size_t n) {
  const uintptr_t sb = reinterpret_cast<uintptr_t>(buf);
  return a == reinterpret_cast<uintptr_t>(pat) || (a >= sb && a < sb + n);
}

std::vector<AddrRange> clipRegions(const std::vector<AddrRange>& regions, uint64_t from, uint64_t to, uint64_t after) {
  std::vector<AddrRange> out;
  const uint64_t lo0 = std::max(from, after), hi0 = to ? to : UINT64_MAX;
  for (const AddrRange& r : regions) {
    uint64_t lo = std::max(r.lo, lo0), hi = std::min(r.hi, hi0);
    if (hi > lo) out.push_back({lo, hi});
  }
  return out;
}

void writeNativeHits(WireWriter& w, uint32_t reqId, bool truncated, uint64_t scanned, const std::vector<NativeHit>& h, uint64_t scannedTo) {
  w.begin(MSG_NATIVE_HITS); w.u32(reqId); w.u8(truncated ? 1 : 0); w.u64(scanned); w.u16(static_cast<uint16_t>(h.size()));
  for (const NativeHit& x : h) {
    w.u64(x.addr); w.u8(x.patOff); w.u8(static_cast<uint8_t>(x.ctx.size()));
    for (uint8_t b : x.ctx) w.u8(b);
  }
  w.u64(scannedTo);
  w.end();
}

void writeModules(WireWriter& w, uint32_t reqId, const std::vector<NativeModule>& m, size_t maxFrame) {
  size_t room = maxFrame > 64 ? maxFrame - 64 : 0, n = 0;
  for (; n < std::min<size_t>(m.size(), 0xFFFF); n++) {
    size_t sz = 8 + m[n].name.size() + m[n].path.size() + 16;
    if (sz > room) break;
    room -= sz;
  }
  w.begin(MSG_MODULES); w.u32(reqId); w.u16(static_cast<uint16_t>(n));
  for (size_t i = 0; i < n; i++) { w.str(m[i].name); w.str(m[i].path); w.u64(m[i].base); w.u64(m[i].size); }
  w.end();
}

void writeNativeBytes(WireWriter& w, uint32_t reqId, uint64_t addr, const uint8_t* p, size_t n) {
  w.begin(MSG_NATIVE_BYTES); w.u32(reqId); w.u64(addr); w.u32(static_cast<uint32_t>(n));
  for (size_t i = 0; i < n; i++) w.u8(p[i]);
  w.end();
}

}  // namespace insp
