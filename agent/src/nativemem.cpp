#include "nativemem.h"

#include <sys/mman.h>

#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>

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

bool isDexMagic(const uint8_t* h, size_t n) {
  if (!h || n < 8) return false;
  if (std::memcmp(h, "cdex", 4) == 0) return true;
  if (std::memcmp(h, "dex\n", 4) != 0 || h[4] != '0' || h[7] != 0 ||
      h[5] < '0' || h[5] > '9' || h[6] < '0' || h[6] > '9') return false;
  unsigned ver = static_cast<unsigned>((h[5] - '0') * 10 + (h[6] - '0'));  // h[4]=='0'
  return ver >= 35 && ver <= 41;
}

namespace {
constexpr size_t kRetainMaxDex = 32;
constexpr uint64_t kRetainCapBytes = 256ull << 20;
std::mutex gRetainMu;
struct Held { void* p; size_t len; };
std::deque<Held> gHeld;  // orden de insercion: front = el mas viejo
uint64_t gHeldBytes = 0;
// Libera los mas viejos mientras pasemos de los topes, pero NUNCA el ultimo que queda (la copia recien agregada): asi
// la direccion que devuelve retainDex sigue mapeada aunque la copia sola exceda el cap.
void evictLocked() {
  while (gHeld.size() > 1 && (gHeld.size() > kRetainMaxDex || gHeldBytes > kRetainCapBytes)) {
    Held h = gHeld.front();
    gHeld.pop_front();
    munmap(h.p, h.len);
    gHeldBytes -= h.len;
  }
}
}  // namespace

uint64_t retainDex(const uint8_t* data, size_t len) {
  if (!data || len < 8 || !isDexMagic(data, len)) return 0;
  void* p = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (p == MAP_FAILED) return 0;
  std::memcpy(p, data, len);
  std::lock_guard<std::mutex> g(gRetainMu);
  gHeld.push_back({p, len});
  gHeldBytes += len;
  evictLocked();
  return reinterpret_cast<uint64_t>(p);
}

#ifdef INSPECTOR_TESTING
size_t retainedDexCount() { std::lock_guard<std::mutex> g(gRetainMu); return gHeld.size(); }
uint64_t retainedDexBytes() { std::lock_guard<std::mutex> g(gRetainMu); return gHeldBytes; }
void retainDexResetForTest() {
  std::lock_guard<std::mutex> g(gRetainMu);
  for (Held& h : gHeld) munmap(h.p, h.len);
  gHeld.clear();
  gHeldBytes = 0;
}
#endif

}  // namespace insp
